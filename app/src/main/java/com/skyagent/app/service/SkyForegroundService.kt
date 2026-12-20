package com.skyagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.skyagent.app.AgentState
import com.skyagent.app.MainActivity
import com.skyagent.app.R
import com.skyagent.app.SkyAgentApp
import com.skyagent.app.audio.AudioPlayer
import com.skyagent.app.audio.AudioStreamer
import com.skyagent.app.capture.ScreenCapturer
import com.skyagent.app.live.GeminiLiveClient
import com.skyagent.app.live.LiveProtocol
import com.skyagent.app.overlay.OverlayController
import com.skyagent.app.settings.SecureSettings
import com.skyagent.app.tools.ToolExecutor
import org.json.JSONObject

/**
 * 세션 전체를 소유하는 포그라운드 서비스.
 *  - MediaProjection 화면 캡처(1 FPS JPEG)
 *  - AudioRecord 16kHz PCM 송신(모델 발화 중에도 계속) / AudioTrack 24kHz PCM 재생
 *  - 서버 interrupted:true일 때만 재생 비움 (activityHandling=NO_INTERRUPTION)
 *  - Gemini Live API WebSocket 세션
 *  - toolCall → AccessibilityService 실행 → toolResponse
 *  - 플로팅 오버레이 상태/음소거/중지
 */
class SkyForegroundService : Service() {

    private lateinit var overlay: OverlayController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var liveClient: GeminiLiveClient? = null
    private var audioStreamer: AudioStreamer? = null
    private var audioPlayer: AudioPlayer? = null
    private var screenCapturer: ScreenCapturer? = null
    private var mediaProjection: MediaProjection? = null
    private var toolExecutor: ToolExecutor? = null

    private var apiKey: String = ""
    private var setupMessage: JSONObject? = null

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var reconnectAttempts: Int = 0
    private var speakingNotified = false
    private var currentToolName: String? = null

    private val reconnectRunnable = Runnable {
        if (running) connectLive()
    }

    override fun onCreate() {
        super.onCreate()
        overlay = OverlayController(
            context = this,
            onToggleMute = { toggleMute() },
            onStop = { stopAgent() }
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAgent()
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_MUTE -> {
                toggleMute()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                startAgent(resultCode, data)
                return START_NOT_STICKY
            }

            else -> {
                if (!running) stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        if (running) stopAgent()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 세션 시작

    private fun startAgent(resultCode: Int, data: Intent?) {
        if (running) return

        val settings = SecureSettings(this)
        apiKey = settings.apiKey.trim()
        val modelId = settings.modelId
        if (apiKey.isBlank()) {
            Log.e(TAG, "Missing API key")
            stopSelf()
            return
        }

        // 1) 포그라운드 승격.
        //    Android 14+: mediaProjection|microphone 타입 명시 + 화면 공유 동의 결과를 받은 뒤여야 한다.
        val fgType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION

            else -> 0
        }
        try {
            ServiceCompat.startForeground(
                this,
                SkyAgentApp.NOTIF_ID,
                buildNotification("세션 준비 중…"),
                fgType
            )
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
            updateStatus("포그라운드 시작 실패: ${t.message ?: ""}", COLOR_RED)
            stopSelf()
            return
        }

        running = true
        reconnectAttempts = 0
        instance = this
        AgentState.running.value = true
        AgentState.muted.value = false
        AgentState.resetTranscript()
        overlay.show()
        overlay.updateTranscript(emptyList())
        overlay.setMuted(false)

        // 2) MediaProjection
        val projection = try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            mpm.getMediaProjection(resultCode, data ?: Intent())
        } catch (t: Throwable) {
            Log.e(TAG, "getMediaProjection failed", t)
            null
        }
        if (projection == null) {
            updateStatus("화면 공유 권한을 받지 못했어요", COLOR_RED)
            stopAgent()
            return
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped")
                if (running) {
                    updateStatus("화면 공유가 종료됐어요", COLOR_ORANGE)
                    stopAgent()
                }
            }
        }, mainHandler)

        val metrics = resolveScreenMetrics()
        val screenW = metrics.first
        val screenH = metrics.second
        val densityDpi = metrics.third
        setupMessage = LiveProtocol.buildSetupMessage(modelId, screenW, screenH)
        Log.i(TAG, "Screen ${screenW}x${screenH} dpi=$densityDpi model=$modelId")

        // 3) 오디오 출력 (24kHz PCM)
        val player = AudioPlayer()
        audioPlayer = player
        if (!player.start()) {
            updateStatus("오디오 출력 초기화 실패", COLOR_RED)
            stopAgent()
            return
        }

        // 4) 마이크 입력 (16kHz PCM)
        //    v1.0.1: 모델이 말하는 중에도 마이크 스트림을 계속 열어 두고 사용자의 말을 함께 듣는다.
        //    로컬 RMS 기반 강제 중단(barge-in)은 하지 않는다(activityHandling=NO_INTERRUPTION).
        val streamer = AudioStreamer(
            onAudioChunk = { chunk -> liveClient?.sendAudio(chunk) }
        )
        audioStreamer = streamer
        if (!streamer.start()) {
            updateStatus("마이크를 열지 못했어요", COLOR_RED)
            stopAgent()
            return
        }

        // 5) 화면 캡처 (1 FPS, 가로 최대 720px JPEG)
        val capturer = ScreenCapturer(
            mediaProjection = projection,
            width = screenW,
            height = screenH,
            densityDpi = densityDpi,
            maxWidth = 720,
            jpegQuality = 60,
            onFrame = { jpeg, _, _ -> liveClient?.sendVideoFrame(jpeg) }
        )
        screenCapturer = capturer
        if (!capturer.start()) {
            updateStatus("화면 캡처를 시작하지 못했어요", COLOR_RED)
            stopAgent()
            return
        }

        // 6) 도구 실행기 + Live API 연결
        toolExecutor = ToolExecutor(
            onToolResult = { id, name, response -> liveClient?.sendToolResponse(id, name, response) },
            onToolStarted = { name ->
                currentToolName = name
                updateStatus("실행 중: $name", COLOR_BLUE)
            },
            onToolFinished = { name, summary ->
                if (currentToolName == name) currentToolName = null
                AgentState.addToolLog("$name → $summary")
                if (running) updateStatus("듣는 중", COLOR_GREEN)
            }
        )

        updateStatus("연결 중…", COLOR_YELLOW)
        connectLive()
    }

    // ---------------------------------------------------------------- Live 세션

    private fun connectLive() {
        val old = liveClient
        liveClient = null
        try {
            old?.disconnect()
        } catch (_: Throwable) {
        }

        val setup = setupMessage ?: return

        val holder = arrayOfNulls<GeminiLiveClient>(1)
        val listener = object : GeminiLiveClient.Listener {
            private fun isCurrent(): Boolean = holder[0] === liveClient

            override fun onOpen() {
                if (!isCurrent()) return
                updateStatus("연결 중…", COLOR_YELLOW)
            }

            override fun onSetupComplete() {
                if (!isCurrent()) return
                reconnectAttempts = 0
                updateStatus("듣는 중", COLOR_GREEN)
                AgentState.addToolLog("세션 연결됨")
            }

            override fun onAudioData(pcm: ByteArray) {
                if (!isCurrent()) return
                audioPlayer?.enqueue(pcm)
                if (!speakingNotified) {
                    speakingNotified = true
                    updateStatus("말하는 중", COLOR_GREEN)
                }
            }

            override fun onInterrupted() {
                if (!isCurrent()) return
                // 서버가 명시적으로 interrupted:true를 보낸 경우에만 재생을 비운다.
                // 로컬 마이크 음성 감지로는 끊지 않는다(NO_INTERRUPTION).
                audioPlayer?.flush()
                speakingNotified = false
                updateStatus("듣는 중", COLOR_GREEN)
            }

            override fun onTurnComplete() {
                if (!isCurrent()) return
                speakingNotified = false
                // 턴을 닫아 다음 자막이 새 턴으로 구분되게 한다. 마지막 대화는 화면에 유지된다.
                AgentState.closeTurn()
                overlay.updateTranscript(AgentState.turns.value)
                if (currentToolName == null) updateStatus("듣는 중", COLOR_GREEN)
            }

            override fun onInputTranscription(text: String) {
                if (!isCurrent()) return
                AgentState.appendUserText(text)
                overlay.updateTranscript(AgentState.turns.value)
            }

            override fun onOutputTranscription(text: String) {
                if (!isCurrent()) return
                AgentState.appendAgentText(text)
                overlay.updateTranscript(AgentState.turns.value)
            }

            override fun onToolCall(id: String, name: String, args: JSONObject) {
                if (!isCurrent()) return
                toolExecutor?.handleToolCall(id, name, args)
            }

            override fun onToolCallCancellation(ids: List<String>) {
                if (!isCurrent()) return
                toolExecutor?.cancel(ids)
            }

            override fun onGoAway(timeLeft: String) {
                if (!isCurrent()) return
                updateStatus("세션 전환 예고 ($timeLeft)", COLOR_ORANGE)
            }

            override fun onClosed(code: Int, reason: String) {
                if (!isCurrent() || !running) return
                updateStatus("연결 끊김 ($code) · 재연결 중…", COLOR_ORANGE)
                scheduleReconnect(1200L)
            }

            override fun onFailure(t: Throwable) {
                if (!isCurrent() || !running) return
                updateStatus("연결 오류 · 재연결 중…", COLOR_ORANGE)
                scheduleReconnect(2000L)
            }
        }

        val client = GeminiLiveClient(listener)
        holder[0] = client
        liveClient = client
        client.connect(apiKey, setup)
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (!running) return
        if (reconnectAttempts >= MAX_RECONNECTS) {
            updateStatus("연결 실패 · 중지됨", COLOR_RED)
            return
        }
        reconnectAttempts++
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    // ---------------------------------------------------------------- 조작

    /**
     * 제스처(탭·스와이프) 실행 중 오버레이가 터치를 가로채지 않도록 터치 통과를 토글한다.
     * SkyAccessibilityService.dispatchPath에서 제스처 직전/직후에 호출된다.
     */
    fun setOverlayTouchThrough(enabled: Boolean) {
        overlay.setTouchThrough(enabled)
    }

    fun toggleMute() {
        if (!running) return
        val newMuted = !AgentState.muted.value
        AgentState.muted.value = newMuted
        audioStreamer?.muted = newMuted
        overlay.setMuted(newMuted)
        if (newMuted) {
            liveClient?.sendAudioStreamEnd()
            updateStatus("음소거됨", COLOR_ORANGE)
        } else {
            updateStatus("듣는 중", COLOR_GREEN)
        }
    }

    fun stopAgent() {
        val wasRunning = running
        running = false
        mainHandler.removeCallbacksAndMessages(null)

        val client = liveClient
        liveClient = null
        try {
            client?.disconnect()
        } catch (_: Throwable) {
        }

        try {
            screenCapturer?.stop()
        } catch (_: Throwable) {
        }
        screenCapturer = null

        try {
            audioStreamer?.stop()
        } catch (_: Throwable) {
        }
        audioStreamer = null

        try {
            audioPlayer?.stop()
        } catch (_: Throwable) {
        }
        audioPlayer = null

        try {
            toolExecutor?.shutdown()
        } catch (_: Throwable) {
        }
        toolExecutor = null

        val projection = mediaProjection
        mediaProjection = null
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }

        overlay.updateTranscript(emptyList())
        overlay.hide()
        AgentState.running.value = false
        AgentState.muted.value = false
        if (wasRunning) AgentState.status.value = "대기 중"
        overlay.updateStatus("대기 중", COLOR_GRAY)

        if (instance === this) instance = null
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    // ---------------------------------------------------------------- 보조

    private fun updateStatus(text: String, colorHex: String) {
        AgentState.status.value = text
        overlay.updateStatus(text, colorHex)
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(SkyAgentApp.NOTIF_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, SkyAgentApp.NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Sky Agent 실행 중")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun resolveScreenMetrics(): Triple<Int, Int, Int> {
        val dm = resources.displayMetrics
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val display = getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
                if (display != null) {
                    val displayContext = createDisplayContext(display)
                    val bounds = displayContext
                        .getSystemService(WindowManager::class.java)
                        .currentWindowMetrics
                        .bounds
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        return Triple(bounds.width(), bounds.height(), dm.densityDpi)
                    }
                }
            }
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        } catch (t: Throwable) {
            Log.w(TAG, "resolveScreenMetrics fallback", t)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    companion object {
        private const val TAG = "SkyForegroundService"

        const val ACTION_START = "com.skyagent.app.action.START"
        const val ACTION_STOP = "com.skyagent.app.action.STOP"
        const val ACTION_TOGGLE_MUTE = "com.skyagent.app.action.TOGGLE_MUTE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        private const val MAX_RECONNECTS = 5

        private const val COLOR_GREEN = "#22C55E"
        private const val COLOR_YELLOW = "#FACC15"
        private const val COLOR_BLUE = "#60A5FA"
        private const val COLOR_ORANGE = "#FB923C"
        private const val COLOR_RED = "#EF4444"
        private const val COLOR_GRAY = "#9CA3AF"

        @Volatile
        var instance: SkyForegroundService? = null
            private set
    }
}
