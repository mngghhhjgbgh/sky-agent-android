package com.skyagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.skyagent.app.AgentState
import com.skyagent.app.MainActivity
import com.skyagent.app.R
import com.skyagent.app.SkyAgentApp
import com.skyagent.app.audio.AudioPlayer
import com.skyagent.app.audio.AudioStreamer
import com.skyagent.app.audio.FullDuplexAudioRouter
import com.skyagent.app.capture.ScreenCapturer
import com.skyagent.app.capture.ScreenMetrics
import com.skyagent.app.live.GeminiLiveClient
import com.skyagent.app.live.LiveProtocol
import com.skyagent.app.overlay.OverlayController
import com.skyagent.app.settings.SecureSettings
import com.skyagent.app.tools.ToolExecutor
import org.json.JSONObject

/**
 * 세션 전체를 소유하는 포그라운드 서비스.
 *  - MediaProjection 화면 캡처(1 FPS JPEG, 회전 시 VirtualDisplay/ImageReader 재조정)
 *  - AudioRecord 16kHz PCM 송신 / AudioTrack 24kHz PCM 재생 (통신 오디오 모드 + 하드웨어 AEC)
 *  - FullDuplexAudioRouter: 모델이 말하는 동안의 사용자 발화는 로컬에 버퍼링했다가
 *    turnComplete + 재생 종료 직후 새 턴 입력으로 이어서 전송 (모델 말은 끊지 않음, NO_INTERRUPTION)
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
    private var audioRouter: FullDuplexAudioRouter? = null
    private var screenCapturer: ScreenCapturer? = null
    private var mediaProjection: MediaProjection? = null
    private var toolExecutor: ToolExecutor? = null

    private var audioManager: AudioManager? = null
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var communicationDeviceSelected: Boolean = false

    private var apiKey: String = ""
    private var modelId: String = ""
    private var setupMessage: JSONObject? = null

    @Volatile
    private var screenWidth: Int = 0

    @Volatile
    private var screenHeight: Int = 0

    @Volatile
    private var captureWidth: Int = 0

    @Volatile
    private var captureHeight: Int = 0

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var reconnectAttempts: Int = 0
    private var speakingNotified = false

    @Volatile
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
        modelId = settings.modelId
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

            // API 34+: 캡처 영역 크기가 바뀌면(회전 등) 정확한 새 크기를 알려 준다.
            override fun onCapturedContentResize(width: Int, height: Int) {
                Log.i(TAG, "onCapturedContentResize ${width}x${height}")
                if (!running || width <= 0 || height <= 0) return
                val (capW, capH) = ScreenCapturer.outputSizeFor(width, height)
                handleContentSizeChanged(width, height, capW, capH)
                screenCapturer?.requestResize(width, height)
            }
        }, mainHandler)

        val metrics = resolveScreenMetrics()
        val sw = metrics.first
        val sh = metrics.second
        val densityDpi = metrics.third
        val (capW, capH) = ScreenCapturer.outputSizeFor(sw, sh)
        screenWidth = sw
        screenHeight = sh
        captureWidth = capW
        captureHeight = capH
        setupMessage = LiveProtocol.buildSetupMessage(modelId, sw, sh, capW, capH)
        Log.i(TAG, "Screen ${sw}x${sh} capture ${capW}x${capH} dpi=$densityDpi model=$modelId")

        // 3) 음성 통신 오디오 모드 + 출력(24kHz PCM)
        //    v1.0.1(재빌드): MODE_IN_COMMUNICATION + 통신 장치(스피커/헤드셋) 라우팅을 맞춰
        //    VOICE_COMMUNICATION 마이크와 USAGE_VOICE_COMMUNICATION 재생을 같은 통신 경로로 묶는다.
        //    → 갤럭시 등에서 모델 음성 재생 중에도 하드웨어 AEC가 동작하고 마이크가 뮤트되지 않는다.
        enterCommunicationAudio()
        val player = AudioPlayer()
        audioPlayer = player
        if (!player.start()) {
            updateStatus("오디오 출력 초기화 실패", COLOR_RED)
            stopAgent()
            return
        }

        // 4) 마이크 입력 (16kHz PCM) + 풀듀플렉스 라우터
        val router = FullDuplexAudioRouter(
            sendAudio = { chunk -> liveClient?.sendAudio(chunk) },
            isPlaybackActive = { (audioPlayer?.isActive() ?: false) || currentToolName != null },
            onBufferedSpeechStateChanged = { active ->
                if (currentToolName == null) {
                    if (active) {
                        updateStatus("말 듣는 중… (곧 이어서 처리)", COLOR_BLUE)
                    } else if (running) {
                        updateStatus("듣는 중", COLOR_GREEN)
                    }
                }
            }
        )
        audioRouter = router
        router.start()

        val streamer = AudioStreamer(
            onAudioChunk = { chunk -> router.onAudioChunkFromMic(chunk) }
        )
        audioStreamer = streamer
        if (!streamer.start()) {
            updateStatus("마이크를 열지 못했어요", COLOR_RED)
            stopAgent()
            return
        }

        // 5) 화면 캡처 (1 FPS, 비율 유지 JPEG)
        val capturer = ScreenCapturer(
            mediaProjection = projection,
            initialWidth = sw,
            initialHeight = sh,
            densityDpi = densityDpi,
            maxShortSide = ScreenCapturer.DEFAULT_MAX_SHORT_SIDE,
            jpegQuality = ScreenCapturer.DEFAULT_JPEG_QUALITY,
            screenSizeProvider = { ScreenMetrics.displaySize(this) },
            onFrame = { jpeg, cw, ch ->
                if (cw > 0 && ch > 0 && (cw != captureWidth || ch != captureHeight)) {
                    captureWidth = cw
                    captureHeight = ch
                }
                liveClient?.sendVideoFrame(jpeg)
            },
            onContentSizeChanged = { newSw, newSh, newCw, newCh ->
                handleContentSizeChanged(newSw, newSh, newCw, newCh)
            }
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
                if (running) {
                    val buffered = audioRouter?.hasBufferedSpeech() ?: false
                    updateStatus(if (buffered) "말 듣는 중… (곧 이어서 처리)" else "듣는 중", if (buffered) COLOR_ORANGE else COLOR_GREEN)
                }
            }
        )

        updateStatus("연결 중…", COLOR_YELLOW)
        connectLive()
    }

    // ---------------------------------------------------------------- 화면 크기 변경

    private fun handleContentSizeChanged(newScreenW: Int, newScreenH: Int, newCapW: Int, newCapH: Int) {
        if (newScreenW <= 0 || newScreenH <= 0) return
        if (newScreenW == screenWidth && newScreenH == screenHeight && newCapW == captureWidth && newCapH == captureHeight) return
        screenWidth = newScreenW
        screenHeight = newScreenH
        captureWidth = newCapW
        captureHeight = newCapH
        Log.i(TAG, "Content size changed: screen=${newScreenW}x${newScreenH} capture=${newCapW}x${newCapH}")
        // 다음 재연결에 새 크기가 반영되도록 setup 메시지를 다시 만든다. (현재 세션은 유지)
        try {
            val model = modelId.ifBlank { SecureSettings(this).modelId }
            setupMessage = LiveProtocol.buildSetupMessage(model, newScreenW, newScreenH, newCapW, newCapH)
        } catch (t: Throwable) {
            Log.w(TAG, "rebuild setupMessage failed", t)
        }
    }

    /** AccessibilityService의 get_ui_tree 결과에 현재 캡처 크기를 싣기 위한 값. */
    fun currentCaptureSize(): Pair<Int, Int> {
        val cw = captureWidth
        val ch = captureHeight
        if (cw > 0 && ch > 0) return cw to ch
        val (sw, sh) = ScreenMetrics.displaySize(this)
        return ScreenCapturer.outputSizeFor(sw, sh)
    }

    // ---------------------------------------------------------------- Live 세션

    private fun connectLive() {
        val old = liveClient
        liveClient = null
        try {
            old?.disconnect()
        } catch (_: Throwable) {
        }
        audioRouter?.resetForNewSession()
        speakingNotified = false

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
                audioRouter?.onModelActivity()
                audioPlayer?.enqueue(pcm)
                if (!speakingNotified) {
                    speakingNotified = true
                    updateStatus("말하는 중", COLOR_GREEN)
                }
            }

            override fun onInterrupted() {
                if (!isCurrent()) return
                // 서버가 명시적으로 interrupted:true를 보낸 경우에만 재생을 비운다.
                audioPlayer?.flush()
                speakingNotified = false
                updateStatus("듣는 중", COLOR_GREEN)
            }

            override fun onTurnComplete() {
                if (!isCurrent()) return
                speakingNotified = false
                audioRouter?.onTurnComplete()
                // 턴을 닫아 다음 자막이 새 턴으로 구분되게 한다. 마지막 대화는 화면에 유지된다.
                AgentState.closeTurn()
                overlay.updateTranscript(AgentState.turns.value)
                if (currentToolName == null) {
                    val buffered = audioRouter?.hasBufferedSpeech() ?: false
                    updateStatus(if (buffered) "말 듣는 중… (곧 이어서 처리)" else "듣는 중", if (buffered) COLOR_ORANGE else COLOR_GREEN)
                }
            }

            override fun onInputTranscription(text: String) {
                if (!isCurrent()) return
                Log.i(TAG, "inputTranscription(+${text.length}): ${text.take(80)}")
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
                // 툴 실행 동안에도 모델 턴이 끝나지 않았으므로 사용자 발화를 버퍼링해 둔다.
                audioRouter?.onModelActivity()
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

    /** tap/tap_text 실행 위치에 마우스 포인터 + 리플 이펙트를 표시한다. */
    fun showTapEffect(x: Float, y: Float) {
        overlay.playTap(x, y)
    }

    /** swipe 실행 경로에 이동하는 포인터 + 리플 이펙트를 표시한다. */
    fun showSwipeEffect(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        overlay.playSwipe(x1, y1, x2, y2, durationMs)
    }

    fun toggleMute() {
        if (!running) return
        val newMuted = !AgentState.muted.value
        AgentState.muted.value = newMuted
        audioStreamer?.muted = newMuted
        overlay.setMuted(newMuted)
        if (newMuted) {
            audioRouter?.clearPending()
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
            audioRouter?.stop()
        } catch (_: Throwable) {
        }
        audioRouter = null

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

        exitCommunicationAudio()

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

    // ---------------------------------------------------------------- 통신 오디오 모드

    private fun enterCommunicationAudio() {
        try {
            val am = getSystemService(AudioManager::class.java) ?: return
            audioManager = am
            previousAudioMode = am.mode
            try {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            } catch (t: Throwable) {
                Log.w(TAG, "set MODE_IN_COMMUNICATION failed", t)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val devices = am.availableCommunicationDevices
                    val preferred = devices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    } ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (preferred != null) {
                        communicationDeviceSelected = am.setCommunicationDevice(preferred)
                        Log.i(TAG, "Communication device type=${preferred.type} selected=$communicationDeviceSelected")
                    } else {
                        setSpeakerphoneLegacy(am, true)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "setCommunicationDevice failed", t)
                    setSpeakerphoneLegacy(am, true)
                }
            } else {
                setSpeakerphoneLegacy(am, true)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "enterCommunicationAudio failed", t)
        }
    }

    @Suppress("DEPRECATION")
    private fun setSpeakerphoneLegacy(am: AudioManager, on: Boolean) {
        try {
            am.isSpeakerphoneOn = on
        } catch (t: Throwable) {
            Log.w(TAG, "isSpeakerphoneOn($on) failed", t)
        }
    }

    private fun exitCommunicationAudio() {
        val am = audioManager ?: return
        audioManager = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (communicationDeviceSelected) {
                    am.clearCommunicationDevice()
                }
            } else {
                setSpeakerphoneLegacy(am, false)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "clear communication device failed", t)
        }
        communicationDeviceSelected = false
        try {
            am.mode = previousAudioMode
        } catch (t: Throwable) {
            Log.w(TAG, "restore audio mode failed", t)
        }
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
        val (w, h) = ScreenMetrics.displaySize(this)
        val dpi = ScreenMetrics.densityDpi(this)
        return Triple(w, h, dpi)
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
