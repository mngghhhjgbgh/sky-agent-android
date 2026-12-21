package com.skyagent.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.skyagent.app.AgentState
import com.skyagent.app.MainActivity
import com.skyagent.app.R
import com.skyagent.app.ScreenShareConsentActivity
import com.skyagent.app.i18n.L
import com.skyagent.app.settings.SecureSettings

/**
 * v1.1.3: 호출 이름(웨이크 워드) 대기 서비스 — 빅스비/시리처럼 이름을 부르면 바로 시작한다.
 *
 *  - 경량 포그라운드 서비스(foregroundServiceType="microphone", IMPORTANCE_LOW + 무음 알림)로 조용히 대기한다.
 *  - SpeechRecognizer(ko-KR, EXTRA_PARTIAL_RESULTS=true)로 부분/전체 인식 결과를 받아
 *    설정한 이름(예: "스카이", "구름아")과 조사(야/아/이/님/이야…)를 WakeWordMatcher로 매칭한다.
 *  - 이름이 인식되면 즉시 마이크를 놓고(recognizer 해제) 에이전트를 시작한다.
 *      · 아직 소비하지 않은 화면 공유(MediaProjection) 동의 결과가 있으면 화면 캡처까지 함께 시작하고,
 *      · 없으면 v1.1.7부터 앱 화면(MainActivity)을 열지 않고 투명 액티비티(ScreenShareConsentActivity)로
 *        화면 공유 동의 팝업만 바로 띄운다. 동의하면 즉시 화면 공유 + 음성 풀 기능으로 시작하고,
 *        취소하면 다시 호출 대기로 돌아간다. (SYSTEM_ALERT_WINDOW가 없어 백그라운드 Activity 시작이
 *        막힐 수 있으면 고우선순위 fullScreenIntent 알림으로 폴백한다 — 탭하면 같은 동의 창이 뜬다)
 *  - 이름 뒤에 남은 말(예: "스카이, 카메라 열어")은 에이전트의 첫 명령으로 이어서 전달된다.
 *  - 에이전트가 중지되면 SkyForegroundService가 wakeWordEnabled를 확인해 이 서비스를 다시 시작한다.
 */
class WakeWordService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var listening = false

    @Volatile
    private var triggered = false

    private var consecutiveErrors = 0
    private var langFallbackTried = false

    private val watchdogRunnable = Runnable {
        if (triggered) return@Runnable
        Log.w(TAG, "wake-word recognizer watchdog timeout — restarting")
        listening = false
        recreateRecognizer()
        scheduleListening(250L)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent?.action == ACTION_STOP) {
                stopSelf()
                return START_NOT_STICKY
            }
            startWakeLoop()
        } catch (t: Throwable) {
            Log.e(TAG, "onStartCommand failed", t)
            AgentState.recordErrorMessage(
                L.t("웨이크 워드", "Wake word"),
                L.t(
                    "호출 대기 중 오류: ${t.message ?: t.javaClass.simpleName}",
                    "Error while waiting for the wake word: ${t.message ?: t.javaClass.simpleName}"
                )
            )
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        teardownRecognizer()
        AgentState.wakeWordListening.value = false
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 대기 시작

    private fun startWakeLoop() {
        val settings = SecureSettings(this)
        if (!settings.wakeWordEnabled) {
            stopSelf()
            return
        }
        if (SkyForegroundService.instance?.isSessionRunning == true) {
            // 이미 에이전트가 실행 중이면 마이크를 양보한다.
            stopSelf()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            AgentState.recordErrorMessage(
                L.t("웨이크 워드", "Wake word"),
                L.t(
                    "마이크 권한이 없어 호출 이름 듣기를 시작할 수 없어요.",
                    "Microphone permission is missing, so the wake word listener can't start."
                )
            )
            stopSelf()
            return
        }
        if (!promoteToForeground()) {
            stopSelf()
            return
        }
        triggered = false
        consecutiveErrors = 0
        AgentState.wakeWordListening.value = true
        scheduleListening(0L)
    }

    private fun promoteToForeground(): Boolean {
        return try {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    L.t("Sky Agent 웨이크 워드", "Sky Agent Wake Word"),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = L.t(
                        "호출 이름을 듣고 있는 동안 표시되는 조용한 알림",
                        "Quiet notification shown while listening for the wake word"
                    )
                    setShowBadge(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            }
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, buildWakeNotification(), fgType)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "wake-word foreground start failed", t)
            AgentState.recordErrorMessage(
                L.t("웨이크 워드", "Wake word"),
                L.t(
                    "백그라운드 호출 대기를 시작하지 못했어요: ${t.message ?: t.javaClass.simpleName}",
                    "Couldn't start the background wake word listener: ${t.message ?: t.javaClass.simpleName}"
                )
            )
            false
        }
    }

    private fun buildWakeNotification(): Notification {
        val names = SecureSettings.parseWakeNames(SecureSettings(this).wakeWordNames).joinToString(", ")
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPI = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPI = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(L.t("Sky Agent 웨이크 워드", "Sky Agent Wake Word"))
            .setContentText(L.t("'$names' 부르면 바로 시작해요", "Say \"$names\" to start right away"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPI)
            .addAction(0, L.t("대기 끄기", "Turn off listening"), stopPI)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    // ---------------------------------------------------------------- 음성 인식 루프

    private fun scheduleListening(delayMs: Long) {
        if (triggered) return
        mainHandler.postDelayed({
            if (!triggered && AgentState.wakeWordListening.value) startListening()
        }, delayMs.coerceAtLeast(0L))
    }

    private fun armWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
        if (!triggered) mainHandler.postDelayed(watchdogRunnable, LISTEN_WATCHDOG_MS)
    }

    private fun cancelWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        val existing = recognizer
        if (existing != null) return existing
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return null
        val r = try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (t: Throwable) {
            Log.w(TAG, "SpeechRecognizer create failed", t)
            null
        } ?: return null
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                consecutiveErrors = 0
            }

            override fun onBeginningOfSpeech() {
                armWatchdog()
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                listening = false
                cancelWatchdog()
                if (triggered) return
                handleError(error)
            }

            override fun onResults(results: Bundle?) {
                listening = false
                cancelWatchdog()
                if (triggered) return
                consecutiveErrors = 0
                val text = try {
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                if (text.isNotBlank() && checkWake(text)) return
                scheduleListening(200L)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (triggered) return
                val text = try {
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                // 부분 인식이 계속 들어오면 워치독을 미룬다.
                armWatchdog()
                if (text.isNotBlank() && checkWake(text)) return
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = r
        return r
    }

    private fun startListening() {
        if (triggered || listening) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        val r = ensureRecognizer()
        if (r == null) {
            consecutiveErrors++
            Log.w(TAG, "SpeechRecognizer unavailable (#$consecutiveErrors)")
            scheduleListening(if (consecutiveErrors >= 3) 5000L else 1200L)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            val recLang = if (L.isKo) "ko-KR" else "en-US"
            if (!langFallbackTried) putExtra(RecognizerIntent.EXTRA_LANGUAGE, recLang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, recLang)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
        }
        try {
            r.startListening(intent)
            listening = true
            armWatchdog()
        } catch (t: Throwable) {
            Log.w(TAG, "startListening failed", t)
            listening = false
            recreateRecognizer()
            consecutiveErrors++
            scheduleListening(if (consecutiveErrors >= 3) 3000L else 800L)
        }
    }

    private fun handleError(error: Int) {
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                // 조용한 구간 — 바로 다시 듣는다.
                consecutiveErrors = 0
                scheduleListening(200L)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                AgentState.recordErrorMessage(
                    L.t("웨이크 워드", "Wake word"),
                    L.t(
                        "마이크 권한이 없어 호출 이름 듣기를 멈췄어요.",
                        "Stopped listening for the wake word because microphone permission is missing."
                    )
                )
                stopSelf()
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                if (!langFallbackTried) {
                    langFallbackTried = true
                    recreateRecognizer()
                    scheduleListening(400L)
                } else {
                    consecutiveErrors++
                    recreateRecognizer()
                    scheduleListening(4000L)
                }
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER -> {
                consecutiveErrors++
                Log.w(TAG, "wake-word recognizer error $error (#$consecutiveErrors)")
                recreateRecognizer()
                scheduleListening(if (consecutiveErrors >= 3) 3000L else 600L)
            }
            else -> {
                consecutiveErrors++
                recreateRecognizer()
                scheduleListening(if (consecutiveErrors >= 3) 3000L else 700L)
            }
        }
    }

    private fun recreateRecognizer() {
        mainHandler.post {
            try {
                recognizer?.cancel()
            } catch (_: Throwable) {
            }
            try {
                recognizer?.destroy()
            } catch (_: Throwable) {
            }
            recognizer = null
        }
    }

    private fun teardownRecognizer() {
        listening = false
        try {
            recognizer?.cancel()
        } catch (_: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        recognizer = null
    }

    // ---------------------------------------------------------------- 웨이크 워드 판정

    /** 인식 문장에서 호출 이름을 찾으면 true. (이름이 없으면 false) */
    private fun checkWake(text: String): Boolean {
        val names = SecureSettings.parseWakeNames(SecureSettings(this).wakeWordNames)
        val hit = WakeWordMatcher.match(text, names) ?: return false
        triggerWake(hit)
        return true
    }

    private fun triggerWake(match: WakeWordMatcher.Match) {
        if (triggered) return
        triggered = true
        listening = false
        mainHandler.removeCallbacksAndMessages(null)
        // 에이전트가 마이크를 쓸 수 있도록 즉시 인식기를 해제한다.
        teardownRecognizer()
        AgentState.wakeWordListening.value = false

        val settings = SecureSettings(this)
        if (settings.apiKey.isBlank()) {
            alertAndResume(
                L.t(
                    "Gemini API 키가 설정되지 않아 시작할 수 없어요.",
                    "Can't start because the Gemini API key isn't set."
                )
            )
            return
        }

        // ① 아직 소비하지 않은 화면 공유 동의가 살아 있으면 화면 캡처까지 함께 시작한다.
        // ② 없으면 v1.1.7: 앱 화면 없이 투명 액티비티로 화면 공유 동의 팝업만 띄운다.
        //    동의하면 그 즉시 화면 공유 + 음성 풀 기능으로 시작한다.
        val pending = PendingProjectionHolder.peek()
        if (pending == null) {
            launchScreenShareConsent(match.remainder)
            return
        }
        val intent = Intent(this, SkyForegroundService::class.java)
            .setAction(SkyForegroundService.ACTION_START)
            .putExtra(SkyForegroundService.EXTRA_WAKE_WORD, true)
            .putExtra(SkyForegroundService.EXTRA_INITIAL_TEXT, match.remainder)
            .putExtra(SkyForegroundService.EXTRA_RESULT_CODE, pending.first)
            .putExtra(SkyForegroundService.EXTRA_PROJECTION_DATA, pending.second)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start agent from wake word", t)
            alertAndResume(
                L.t(
                    "에이전트를 시작하지 못했어요: ${t.message ?: t.javaClass.simpleName}",
                    "Couldn't start the agent: ${t.message ?: t.javaClass.simpleName}"
                )
            )
            return
        }
        // 에이전트가 시작되면 이 대기 서비스는 마이크를 비켜 주고 내려간다.
        // (에이전트가 중지되면 SkyForegroundService가 wakeWordEnabled를 확인해 다시 띄운다)
        stopSelf()
    }

    /**
     * v1.1.7: 화면 공유 동의만 받기 위해 앱 화면(MainActivity)이 아닌 투명 액티비티(ScreenShareConsentActivity)를 띄운다.
     *  - SYSTEM_ALERT_WINDOW가 있으면 백그라운드에서도 startActivity가 허용되므로 바로 동의 팝업만 뜬다.
     *  - 권한이 없거나 startActivity가 실패하면 조용히 실패하는 대신 고우선순위 알림
     *    (fullScreenIntent / 탭 시 동의 창)으로 폴백한다.
     */
    private fun launchScreenShareConsent(initialText: String) {
        val openIntent = Intent(this, ScreenShareConsentActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ScreenShareConsentActivity.EXTRA_WAKE_WORD, true)
            if (initialText.isNotBlank()) {
                putExtra(ScreenShareConsentActivity.EXTRA_INITIAL_TEXT, initialText)
            }
        }
        val overlayAllowed = try {
            Settings.canDrawOverlays(this)
        } catch (_: Throwable) {
            false
        }
        var launched = false
        if (overlayAllowed) {
            try {
                startActivity(openIntent)
                launched = true
            } catch (t: Throwable) {
                Log.w(TAG, "background startActivity for screen-share consent failed", t)
            }
        } else {
            Log.i(TAG, "overlay permission missing — using high-priority consent notification")
        }
        if (!launched) {
            showConsentNotification(openIntent)
        }
        // 대기 서비스는 내려가고, 동의를 취소하면 MainActivity가 wakeWordEnabled를 보고 다시 띄운다.
        stopSelf()
    }

    /** v1.1.4: 백그라운드 Activity 시작이 막힌 경우 — 고우선순위 알림으로 화면 공유 동의 창을 띄운다. */
    private fun showConsentNotification(openIntent: Intent) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CONSENT_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CONSENT_CHANNEL_ID,
                    L.t("Sky Agent 화면 공유 시작", "Sky Agent screen share request"),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = L.t(
                        "호출 이름을 부르면 화면 공유 동의 창을 띄우는 알림",
                        "Notification that opens the screen sharing consent dialog when the wake word is called"
                    )
                    setShowBadge(true)
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openPI = PendingIntent.getActivity(this, REQ_CONSENT, openIntent, flags)
            val notif = NotificationCompat.Builder(this, CONSENT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(L.t("Sky Agent 시작", "Start Sky Agent"))
                .setContentText(L.t("화면 공유를 허용하면 바로 시작해요", "Allow screen sharing to start right away"))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPI)
                .setFullScreenIntent(openPI, true)
                .build()
            nm.notify(CONSENT_NOTIF_ID, notif)
        } catch (t: Throwable) {
            Log.w(TAG, "consent notification failed", t)
        }
    }

    /** 시작하지 못했음을 조용히 알리고 잠시 뒤 다시 듣기로 돌아간다. */
    private fun alertAndResume(message: String) {
        try {
            AgentState.recordErrorMessage(L.t("웨이크 워드", "Wake word"), message)
            val nm = getSystemService(NotificationManager::class.java)
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentPI = PendingIntent.getActivity(
                this,
                REQ_OPEN,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(L.t("Sky Agent 웨이크 워드", "Sky Agent Wake Word"))
                .setContentText(message)
                .setAutoCancel(true)
                .setContentIntent(contentPI)
                .build()
            nm?.notify(ALERT_ID, notif)
        } catch (_: Throwable) {
        }
        mainHandler.postDelayed({
            triggered = false
            consecutiveErrors = 0
            AgentState.wakeWordListening.value = true
            scheduleListening(0L)
        }, 1500L)
    }

    companion object {
        private const val TAG = "WakeWordService"

        const val ACTION_STOP = "com.skyagent.app.action.WAKE_STOP"
        private const val CHANNEL_ID = "sky_agent_wake_channel"
        private const val CONSENT_CHANNEL_ID = "sky_agent_wake_consent_channel"
        private const val NOTIF_ID = 1002
        private const val ALERT_ID = 1003
        private const val CONSENT_NOTIF_ID = 1004
        private const val REQ_OPEN = 21
        private const val REQ_STOP = 22
        private const val REQ_CONSENT = 23
        private const val LISTEN_WATCHDOG_MS = 12_000L

        /** 설정에서 호출 이름 대기를 켤 때 호출한다. (마이크 권한이 없으면 시작하지 않는다) */
        fun start(context: Context) {
            try {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
                if (SkyForegroundService.instance?.isSessionRunning == true) return
                val intent = Intent(context, WakeWordService::class.java)
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.w(TAG, "WakeWordService.start failed", t)
                AgentState.recordErrorMessage(
                    L.t("웨이크 워드", "Wake word"),
                    L.t(
                        "호출 대기를 시작하지 못했어요: ${t.message ?: t.javaClass.simpleName}",
                        "Couldn't start listening for the wake word: ${t.message ?: t.javaClass.simpleName}"
                    )
                )
            }
        }

        /** 대기 서비스를 즉시 완전히 멈춘다. (설정 끄기·에이전트 시작 직전 마이크 양보) */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, WakeWordService::class.java))
            } catch (_: Throwable) {
            }
        }

        /** v1.1.4: 화면 공유 동의 폴백 알림을 닫는다. */
        fun cancelConsentNotification(context: Context) {
            try {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.cancel(CONSENT_NOTIF_ID)
            } catch (_: Throwable) {
            }
        }
    }
}
