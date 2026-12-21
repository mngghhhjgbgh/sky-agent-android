package com.skyagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import com.skyagent.app.AgentState
import com.skyagent.app.MainActivity
import com.skyagent.app.R
import com.skyagent.app.SkyAgentApp
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.audio.AudioPlayer
import com.skyagent.app.audio.AudioStreamer
import com.skyagent.app.audio.FullDuplexAudioRouter
import com.skyagent.app.capture.ScreenCapturer
import com.skyagent.app.capture.ScreenMetrics
import com.skyagent.app.live.GeminiLiveClient
import com.skyagent.app.live.LiveProtocol
import com.skyagent.app.local.LocalAgentController
import com.skyagent.app.overlay.OverlayController
import com.skyagent.app.settings.SecureSettings
import com.skyagent.app.tools.SpeculativeAction
import com.skyagent.app.tools.SpeculativeCommandRunner
import com.skyagent.app.tools.ToolExecutor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * 세션 전체를 소유하는 포그라운드 서비스.
 *  - MediaProjection 화면 캡처(1 FPS JPEG, 회전 시 VirtualDisplay/ImageReader 재조정)
 *  - AudioRecord 16kHz PCM 송신 / AudioTrack 24kHz PCM 재생 (일반 미디어 오디오 경로 — 통화 모드를 쓰지 않음)
 *  - FullDuplexAudioRouter: 마이크 20ms 프레임을 게이팅·버퍼링 없이 실시간으로 그대로 전송.
 *    모델이 말하는 중에 사용자가 말을 시작하면 서버 VAD(START_OF_ACTIVITY_INTERRUPTS)가 interrupted:true를
 *    보내고 AudioPlayer.flush()로 재생을 즉시 중단한다(기본 바지인/barge-in).
 *  - Gemini Live API WebSocket 세션
 *  - toolCall → AccessibilityService 실행 → toolResponse
 *  - v1.0.3 오버레이: 상시 플로팅 헤더 바는 제거하고 화면 가장자리 엣지 글로우 + 발화 중에만 뜨는 자막 버블 + 상시 커서만 표시
 *  - v1.0.5: 모든 오버레이 창 alpha 0.75f + FLAG_NOT_TOUCHABLE 로 AI 사용 중에도 사용자 터치 항상 통과,
 *    화면 하단 중앙에 현재 사용 중인 AI 배지(Gemini/ChatGPT/Claude가 사용 중) 상시 표시
 *  - v1.0.6: 전체 화면 오버레이 창 제거(테두리 14dp 스트립 4개 + 64dp 커서 창 + 소형 자막/배지) +
 *    접근성 서비스 연결 시 TYPE_ACCESSIBILITY_OVERLAY 신뢰 창 사용 → 합산 불투명도 0.8 초과로 인한
 *    터치 먹통·삼성 "최적화되어 있지 않습니다" 경고 원천 차단, 엣지 글로우는 View.alpha 하드웨어 애니메이션만 사용
 *  - v1.0.7: 엣지 글로우에 모서리 호 창 4개를 추가해 둥근 화면 모서리에서도 잘리지 않게 하고,
 *    알림을 DecoratedCustomViewStyle 로 감싸 알림창에서도 '💬 메시지 보내기' RemoteInput 채팅 입력이 되게 함,
 *    highlight_screen 도구 — 화면의 특정 버튼·위치를 누르지 않고 빛나는 링/박스(+라벨)로 표시
 *  - 음소거/중지 제어: 커스텀 RemoteViews 포그라운드 알림의 칩 버튼과 메인 앱 화면에서 제공
 */
class SkyForegroundService : Service() {

    private lateinit var overlay: OverlayController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var liveClient: GeminiLiveClient? = null
    private var localController: LocalAgentController? = null
    private var audioStreamer: AudioStreamer? = null
    private var audioPlayer: AudioPlayer? = null
    private var audioRouter: FullDuplexAudioRouter? = null
    private var screenCapturer: ScreenCapturer? = null
    private var mediaProjection: MediaProjection? = null
    private var toolExecutor: ToolExecutor? = null

    /** v1.1.1: 말이 끝나기 전에 부분 음성 인식으로 앞부분 명령을 즉시 선제 실행하는 엔진. */
    private var speculativeRunner: SpeculativeCommandRunner? = null

    private var apiKey: String = ""
    private var modelId: String = ""
    private var runMode: String = SecureSettings.RUN_MODE_GEMINI
    private var setupMessage: JSONObject? = null

    /** v1.1.0: 로컬 서버 비전 모델에 보낼 최신 화면 캡처(JPEG). */
    @Volatile
    private var latestJpeg: ByteArray? = null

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

    /** v1.1.2: 현재 setup 이 완료됐는지 / thinkingConfig 없이 재시도했는지 */
    @Volatile
    private var liveSetupCompleted: Boolean = false
    private var thinkingFallbackTried: Boolean = false

    /** v1.1.2: 현재 로컬 세션이 사용 중인 모델 파일 경로 (삭제 시 세션 중지 판단용) */
    @Volatile
    private var activeLocalModelPath: String = ""

    @Volatile
    private var currentToolName: String? = null

    private val reconnectRunnable = Runnable {
        if (running) connectLive()
    }

    override fun onCreate() {
        super.onCreate()
        overlay = OverlayController(
            context = this,
            isPlaybackActive = { (audioPlayer?.isActive() ?: false) || currentToolName != null },
            // v1.0.5: 하단 AI 배지 문구(Gemini/ChatGPT/Claude · v1.1.0 Local LLM)를 현재 모드·모델 ID로 판별한다.
            modelNameProvider = { badgeModelName() }
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // onStartCommand은 메인 스레드에서 불린다. 여기서 예외가 새어 나가면 앱 프로세스가 통째로 죽으므로
        // 명령 처리 전체를 한 번 더 감싼다.
        try {
            when (intent?.action) {
                ACTION_STOP -> {
                    stopAgent()
                    return START_NOT_STICKY
                }

                ACTION_TOGGLE_MUTE -> {
                    toggleMute()
                    return START_NOT_STICKY
                }

                // v1.0.6: 마이크를 못 쓸 때 채팅(텍스트)으로도 말을 전달한다. (알림 RemoteInput 포함)
                // v1.0.7: RemoteInput 답장 처리 뒤 알림을 다시 notify 해 시스템의 '전송 중' 상태를 해제하고
                //         알림 내용(상태 문구·칩)을 정상 유지한다.
                ACTION_SEND_TEXT -> {
                    val text = extractSendText(intent)
                    if (running) {
                        if (text.isNotBlank()) sendUserText(text)
                        refreshNotification()
                    } else {
                        stopSelf()
                    }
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
        } catch (t: Throwable) {
            Log.e(TAG, "onStartCommand failed", t)
            AgentState.recordCrash("서비스 시작 오류", t)
            try {
                updateStatus("시작 오류: ${t.message ?: t.javaClass.simpleName}", COLOR_RED)
                stopAgent()
            } catch (_: Throwable) {
            }
            return START_NOT_STICKY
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
        runMode = settings.runMode
        if (runMode == SecureSettings.RUN_MODE_GEMINI && apiKey.isBlank()) {
            Log.e(TAG, "Missing API key")
            AgentState.recordErrorMessage("시작", "Gemini API 키가 비어 있어요. 앱에서 API 키를 입력하고 저장해 주세요.")
            stopSelf()
            return
        }
        if (runMode == SecureSettings.RUN_MODE_LOCAL_LLM) {
            val path = settings.localModelPath
            if (path.isBlank() || !java.io.File(path).exists()) {
                Log.e(TAG, "Local model not selected")
                AgentState.recordErrorMessage("로컬 모델", "모델 파일이 없어요. '로컬 모델' 창에서 모델을 내려받고 '사용하기'를 누른 뒤 다시 시작해 주세요.")
                stopSelf()
                return
            }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "RECORD_AUDIO not granted in local mode")
                AgentState.recordErrorMessage("로컬 모드", "마이크(RECORD_AUDIO) 권한이 없어 음성 인식을 시작할 수 없어요. 앱에서 마이크 권한을 허용해 주세요.")
                stopSelf()
                return
            }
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
        if (!startForegroundSafely(fgType)) {
            stopSelf()
            return
        }

        running = true
        reconnectAttempts = 0
        thinkingFallbackTried = false
        liveSetupCompleted = false
        instance = this
        AgentState.running.value = true
        AgentState.muted.value = false
        AgentState.resetTranscript()
        overlay.show()
        overlay.updateTranscript(emptyList())
        overlay.setMuted(false)

        try {
            startSessionComponents(resultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "startAgent failed", t)
            AgentState.recordCrash("시작 중 오류", t)
            try {
                updateStatus("시작 중 오류: ${t.message ?: t.javaClass.simpleName}", COLOR_RED)
            } catch (_: Throwable) {
            }
            stopAgent()
        }
    }

    /**
     * 포그라운드 승격. 커스텀 RemoteViews 알림이 실패하면 커스텀 뷰 없는 기본 알림으로 한 번 더 시도해
     * startForeground 자체가 절대 앱을 죽이지 않게 한다.
     */
    private fun startForegroundSafely(fgType: Int): Boolean {
        val custom = try {
            buildNotification("세션 준비 중…")
        } catch (t: Throwable) {
            Log.e(TAG, "buildNotification(custom) failed", t)
            null
        }
        if (custom != null) {
            try {
                ServiceCompat.startForeground(this, SkyAgentApp.NOTIF_ID, custom, fgType)
                return true
            } catch (t: Throwable) {
                Log.e(TAG, "startForeground(custom notification) failed", t)
            }
        }
        return try {
            ServiceCompat.startForeground(
                this,
                SkyAgentApp.NOTIF_ID,
                buildSimpleNotification("세션 준비 중…"),
                fgType
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground(simple notification) failed", t)
            AgentState.recordCrash("포그라운드 시작 실패", t)
            try {
                updateStatus("포그라운드 시작 실패: ${t.message ?: ""}", COLOR_RED)
            } catch (_: Throwable) {
            }
            false
        }
    }

    /** 포그라운드 승격 뒤 세션 구성요소(MediaProjection·오디오·화면 캡처·Live 연결)를 차례로 시작한다. */
    private fun startSessionComponents(resultCode: Int, data: Intent?) {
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
        val isLocal = runMode != SecureSettings.RUN_MODE_GEMINI
        setupMessage = if (isLocal) null else LiveProtocol.buildSetupMessage(modelId, sw, sh, capW, capH)
        Log.i(TAG, "Screen ${sw}x${sh} capture ${capW}x${capH} dpi=$densityDpi mode=$runMode model=$modelId")

        if (!isLocal) {
            // 3) 오디오 출력(24kHz PCM) — Gemini Live 전용
            //    v1.0.2: AudioManager의 통화 모드(MODE_IN_COMMUNICATION·setCommunicationDevice·isSpeakerphoneOn 등)를
            //    전혀 건드리지 않는다(MODE_NORMAL 유지). AudioPlayer는 USAGE_MEDIA/CONTENT_TYPE_SPEECH로 재생해
            //    시스템이 '전화 통화 중'으로 표시하지 않고 통화 대역폭(협대역) 제한도 없다.
            val player = AudioPlayer()
            audioPlayer = player
            if (!player.start()) {
                updateStatus("오디오 출력 초기화 실패", COLOR_RED)
                stopAgent()
                return
            }

            // 4) 마이크 입력 (16kHz PCM) + 실시간 오디오 라우터
            //    v1.0.7: 바지인 모드 — 모델 발화 중에도 마이크 프레임을 지연 없이 그대로 전송한다.
            //    v1.1.1: AI 발화 중·종료 후 400ms 동안 소프트웨어 에코 게이트로 스피커 에코가 전송되지 않게 한다.
            val router = FullDuplexAudioRouter(
                sendAudio = { chunk -> liveClient?.sendAudio(chunk) },
                isAiSpeaking = { audioPlayer?.isActive() ?: false }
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
        }

        // 5) 화면 캡처 (1 FPS, 비율 유지 JPEG)
        //    v1.1.0: 로컬 모드에서는 Live API 전송 대신 최신 JPEG 를 보관해 비전(local server)에 쓴다.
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
                latestJpeg = jpeg
                if (!isLocal) liveClient?.sendVideoFrame(jpeg)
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

        // 5-b) v1.1.0 로컬 LLM(온디바이스) 모드 (v1.1.1: 로컬 서버 모드 삭제)
        if (isLocal) {
            startLocalSession()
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
                    updateStatus("듣는 중", COLOR_GREEN)
                }
            },
            // v1.0.5: 도구 실행 후 최신 화면 1장을 먼저 보내고 나서 toolResponse를 보낸다.
            onFreshFrame = { sendFreshScreenFrame() }
        )

        // 6-b) v1.1.1: 말이 끝나기 전 부분 인식 선제 실행 엔진
        speculativeRunner = SpeculativeCommandRunner(
            execute = { tool, args -> runSpeculativeTool(tool, args) },
            onStarted = { action -> onSpeculativeStarted(action) },
            onFinished = { action, message -> onSpeculativeFinished(action, message) }
        )

        updateStatus("연결 중…", COLOR_YELLOW)
        connectLive()
    }

    /**
     * v1.1.0: API 키 없이 도는 로컬 모드 세션을 시작한다. (v1.1.1: 온디바이스 로컬 LLM 전용)
     *  - 로컬 LLM(온디바이스) : MediaPipe tasks-genai 로 모델을 로드해 폰 안에서 추론
     * 음성 입력은 SpeechRecognizer(부분 인식 포함), 출력은 TextToSpeech, 화면 조작은 기존 접근성 도구 경로를 쓴다.
     */
    private fun startLocalSession() {
        val settings = SecureSettings(this)
        activeLocalModelPath = settings.localModelPath
        val controller = LocalAgentController(
            context = this,
            modelPath = settings.localModelPath,
            backend = settings.localModelBackend,
            updateStatus = { text, color ->
                if (running) updateStatus(text, color)
            },
            refreshTranscript = { overlay.updateTranscript(AgentState.turns.value) },
            onTurnEnded = { overlay.onTurnComplete() },
            showSpeculativeBadge = { text -> overlay.showSpeculativeBadge(text) }
        )
        localController = controller
        overlay.updateAiBadge(badgeModelName())
        updateStatus("로컬 모델 로딩 중…", COLOR_YELLOW)
        controller.start()
    }

    /** 하단 AI 배지 문구를 판별할 모델 이름/프로바이더 문자열. */
    private fun badgeModelName(): String = when (runMode) {
        SecureSettings.RUN_MODE_LOCAL_LLM -> "local-llm"
        else -> modelId
    }

    // ---------------------------------------------------------------- 화면 크기 변경

    /**
     * v1.0.5: 도구 실행 직후 최신 화면 캡처 1장을 1 FPS 주기를 기다리지 않고 즉시 Live API로 전송하고,
     * 전송이 끝날 때까지 기다린다. ToolExecutor가 이 호출이 끝난 직후에 sendToolResponse를 보내므로
     * 모델은 방금 바뀐 화면을 toolResponse와 함께 바로 보게 된다.
     */
    private suspend fun sendFreshScreenFrame(timeoutMs: Long = 900L): Boolean {
        val capturer = screenCapturer ?: return false
        val client = liveClient ?: return false
        if (!running) return false
        val deferred = CompletableDeferred<Boolean>()
        val accepted = try {
            capturer.requestFreshFrame { jpeg, cw, ch ->
                try {
                    if (cw > 0 && ch > 0 && (cw != captureWidth || ch != captureHeight)) {
                        captureWidth = cw
                        captureHeight = ch
                    }
                    client.sendVideoFrame(jpeg)
                    if (!deferred.isCompleted) deferred.complete(true)
                } catch (t: Throwable) {
                    Log.w(TAG, "fresh frame send failed", t)
                    if (!deferred.isCompleted) deferred.complete(false)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "fresh frame request failed", t)
            false
        }
        if (!accepted) return false
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() } == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun handleContentSizeChanged(newScreenW: Int, newScreenH: Int, newCapW: Int, newCapH: Int) {
        if (newScreenW <= 0 || newScreenH <= 0) return
        if (newScreenW == screenWidth && newScreenH == screenHeight && newCapW == captureWidth && newCapH == captureHeight) return
        screenWidth = newScreenW
        screenHeight = newScreenH
        captureWidth = newCapW
        captureHeight = newCapH
        Log.i(TAG, "Content size changed: screen=${newScreenW}x${newScreenH} capture=${newCapW}x${newCapH}")
        // 다음 재연결에 새 크기가 반영되도록 setup 메시지를 다시 만든다. (현재 세션은 유지)
        if (runMode == SecureSettings.RUN_MODE_GEMINI) {
            try {
                val model = modelId.ifBlank { SecureSettings(this).modelId }
                setupMessage = LiveProtocol.buildSetupMessage(
                    model, newScreenW, newScreenH, newCapW, newCapH,
                    includeThinkingConfig = !thinkingFallbackTried
                )
            } catch (t: Throwable) {
                Log.w(TAG, "rebuild setupMessage failed", t)
            }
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
        try {
            connectLiveInternal()
        } catch (t: Throwable) {
            Log.e(TAG, "connectLive failed", t)
            AgentState.recordCrash("Live 연결 오류", t)
            updateStatus("연결 오류 · 재연결 중…", COLOR_ORANGE)
            scheduleReconnect(2000L)
        }
    }

    private fun connectLiveInternal() {
        val old = liveClient
        liveClient = null
        try {
            old?.disconnect()
        } catch (_: Throwable) {
        }
        audioRouter?.resetForNewSession()
        speakingNotified = false
        speculativeRunner?.resetAll()

        val setup = setupMessage ?: return
        liveSetupCompleted = false

        val holder = arrayOfNulls<GeminiLiveClient>(1)
        val listener = object : GeminiLiveClient.Listener {
            private fun isCurrent(): Boolean = holder[0] === liveClient

            override fun onOpen() {
                if (!isCurrent()) return
                updateStatus("연결 중…", COLOR_YELLOW)
            }

            override fun onSetupComplete() {
                if (!isCurrent()) return
                liveSetupCompleted = true
                reconnectAttempts = 0
                updateStatus("듣는 중", COLOR_GREEN)
                AgentState.addToolLog("세션 연결됨")
                // 세션이 정상 연결됐으니 이전에 남아 있던 크래시 안내는 지운다.
                AgentState.clearCrash()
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
                // v1.0.7: 사용자가 말을 시작해 서버가 interrupted:true를 보내면 재생 중이던 모델 음성을
                // 즉시 비우고(대기 큐 + AudioTrack 버퍼 flush) 사용자의 새 발화를 듣는다.
                audioPlayer?.flush()
                speakingNotified = false
                // v1.1.1: 선제 실행의 발화 턴을 닫고 자막 한 줄도 정리한다.
                speculativeRunner?.onTurnEnd(clearResults = true)
                clearSpeculativeLine()
                // 끊긴 답변은 여기서 턴을 닫아, 뒤이어 들어오는 사용자의 새 말이 새 턴 자막으로 보이게 한다.
                AgentState.closeTurn()
                overlay.onTurnComplete()
                if (running && currentToolName == null) updateStatus("듣는 중", COLOR_GREEN)
            }

            override fun onTurnComplete() {
                if (!isCurrent()) return
                speakingNotified = false
                // v1.1.1: 선제 실행의 발화 턴을 닫고 자막 한 줄을 정리한다.
                speculativeRunner?.onTurnEnd(clearResults = true)
                clearSpeculativeLine()
                // 턴을 닫아 다음 자막이 새 턴으로 구분되게 한다.
                // 오버레이 자막 버블은 turnComplete + 재생 완료 후 약 2.0초 뒤 자동으로 사라진다.
                AgentState.closeTurn()
                overlay.onTurnComplete()
                if (running && currentToolName == null) {
                    updateStatus("듣는 중", COLOR_GREEN)
                }
            }

            override fun onInputTranscription(text: String) {
                if (!isCurrent()) return
                Log.i(TAG, "inputTranscription(+${text.length}): ${text.take(80)}")
                AgentState.appendUserText(text)
                overlay.updateTranscript(AgentState.turns.value)
                // v1.1.1: 말이 끝나기 전에도 완성된 앞부분 절을 곧바로 선제 실행한다.
                speculativeRunner?.onPartialDelta(text)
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
                if (retryWithoutThinkingIfNeeded()) {
                    scheduleReconnect(250L)
                    return
                }
                updateStatus("연결 끊김 ($code) · 재연결 중…", COLOR_ORANGE)
                scheduleReconnect(1200L)
            }

            override fun onFailure(t: Throwable) {
                if (!isCurrent() || !running) return
                if (retryWithoutThinkingIfNeeded()) {
                    scheduleReconnect(250L)
                    return
                }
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

    /**
     * v1.1.2: setup 이 thinkingConfig 때문에 거부된 경우(일부 모델/프리뷰) thinkingConfig 없이 한 번 더 시도한다.
     */
    private fun retryWithoutThinkingIfNeeded(): Boolean {
        if (liveSetupCompleted || thinkingFallbackTried) return false
        val current = setupMessage ?: return false
        val gc = current.optJSONObject("setup")?.optJSONObject("generationConfig") ?: return false
        if (!gc.has("thinkingConfig")) return false
        thinkingFallbackTried = true
        return try {
            setupMessage = LiveProtocol.buildSetupMessage(
                modelId, screenWidth, screenHeight, captureWidth, captureHeight,
                includeThinkingConfig = false
            )
            Log.i(TAG, "setup rejected — retrying without thinkingConfig")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "rebuild setup without thinkingConfig failed", t)
            false
        }
    }

    /**
     * v1.1.2: 사용자가 로컬 모델을 삭제할 때, 그 모델로 실행 중인 세션이 있으면 먼저 중지해
     * 네이티브 엔진이 파일 핸들을 놓게 한다. (삭제 후에는 용량도 즉시 반환된다)
     */
    fun onLocalModelDeleted(path: String) {
        val action = Runnable {
            if (!running) return@Runnable
            val selected = try {
                SecureSettings(this).localModelPath
            } catch (_: Throwable) {
                ""
            }
            if (runMode == SecureSettings.RUN_MODE_LOCAL_LLM &&
                (selected == path || activeLocalModelPath == path)
            ) {
                Log.i(TAG, "local model deleted while in use — stopping local session")
                stopAgent()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
    }

    // ---------------------------------------------------------------- v1.1.1 선제 실행

    /**
     * 선제 실행 도구 하나를 실행한다. Gemini Live 모드에서는 ToolExecutor.runDirect 로 실행하고
     * (Mutex 직렬화·화면 반영 대기·최신 프레임 전송 포함), 성공한 동작은 중복 방지 이력에 남긴다.
     */
    private suspend fun runSpeculativeTool(tool: String, args: JSONObject): String {
        val executor = toolExecutor ?: return "도구 실행기가 준비되지 않았어요"
        if (tool == SpeculativeCommandRunner.TOOL_SHUTTER) return runShutterSpeculative(executor)
        val resp = executor.runDirect(tool, args)
        val status = resp.optString("status", "")
        if (status == "ok") {
            try {
                executor.notifySpeculativeExecuted(tool, args)
            } catch (_: Throwable) {
            }
        }
        return resp.optString("message", "").ifBlank { if (status == "ok") "완료" else "실패($status)" }
    }

    /** "사진 찍어" 선제 실행: 카메라 앱이 앞에 떠 있을 때만 촬영 버튼을 찾아 누른다. */
    private suspend fun runShutterSpeculative(executor: ToolExecutor): String {
        val svc = SkyAccessibilityService.instance ?: return "접근성 서비스가 꺼져 있어 셔터를 누르지 못했어요"
        val fg = try {
            svc.foregroundAppInfo()
        } catch (_: Throwable) {
            null
        }
        val pkg = fg?.first.orEmpty()
        val appName = fg?.second.orEmpty()
        if (!pkg.contains("camera", ignoreCase = true) && !appName.contains("카메라")) {
            return "카메라가 아직 열려 있지 않아 셔터를 누르지 않았어요"
        }
        for (q in listOf("촬영", "사진 찍기", "셔터", "Shutter", "Take photo", "Capture")) {
            val qArgs = JSONObject().put("text", q)
            val r = executor.runDirect("tap_text", qArgs)
            if (r.optString("status") == "ok") {
                try {
                    executor.notifySpeculativeExecuted("tap_text", qArgs)
                } catch (_: Throwable) {
                }
                return "사진을 찍었어요"
            }
        }
        val tArgs = JSONObject().put("x", 500).put("y", 880)
        val r = executor.runDirect("tap", tArgs)
        return if (r.optString("status") == "ok") {
            try {
                executor.notifySpeculativeExecuted("tap", tArgs)
            } catch (_: Throwable) {
            }
            "셔터 버튼을 눌러 사진을 찍었어요"
        } else {
            "셔터 버튼을 찾지 못했어요"
        }
    }

    private fun onSpeculativeStarted(action: SpeculativeAction) {
        if (!running) return
        val tag = "⚡ 선제 실행: ${action.label}"
        AgentState.setSpeculativeLine(tag)
        overlay.updateTranscript(AgentState.turns.value)
        overlay.showSpeculativeBadge(tag)
        updateStatus(tag, COLOR_BLUE)
    }

    private fun onSpeculativeFinished(action: SpeculativeAction, message: String) {
        if (!running) return
        val line = "⚡ 선제 실행 완료: ${action.label}"
        AgentState.addToolLog("$line → ${message.take(70)}")
        AgentState.setSpeculativeLine(line)
        overlay.updateTranscript(AgentState.turns.value)
        // 본 AI(Gemini Live)에게 이미 실행된 앞부분을 알려 중복 실행을 막고 남은 단계만 잇게 한다.
        val sent = try {
            liveClient?.sendSystemContext(buildSpeculativeContext(action, message)) ?: false
        } catch (_: Throwable) {
            false
        }
        if (!sent) Log.w(TAG, "speculative context not sent (live not ready)")
        if (currentToolName == null) {
            val speaking = try {
                audioPlayer?.isActive() == true
            } catch (_: Throwable) {
                false
            }
            updateStatus(if (speaking) "말하는 중" else "듣는 중", COLOR_GREEN)
        }
    }

    private fun buildSpeculativeContext(action: SpeculativeAction, message: String): String {
        val argsText = action.args.entries.joinToString(", ") { "${it.key}=${it.value}" }
        return "[시스템 알림 — 선제 실행 완료] 사용자가 말을 끝내기 전에 앞부분 명령을 먼저 실행했어: " +
            "${action.tool}($argsText) → $message (사용자 말: \"${action.clause}\"). " +
            "화면은 이미 이 동작이 반영된 상태다. 이 앞부분을 다시 실행하지 말고, 사용자가 말을 마치면 " +
            "지금 화면에서 남은 단계만 이어서 실행하라."
    }

    private fun clearSpeculativeLine() {
        try {
            if (AgentState.speculativeLine.value.isNotEmpty()) {
                AgentState.setSpeculativeLine("")
                overlay.updateTranscript(AgentState.turns.value)
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 조작

    /**
     * 제스처(탭·스와이프) 실행 중 오버레이가 터치를 가로채지 않도록 터치 통과를 토글한다.
     * SkyAccessibilityService.dispatchPath에서 제스처 직전/직후에 호출된다.
     */
    fun setOverlayTouchThrough(enabled: Boolean) {
        overlay.setTouchThrough(enabled)
    }

    /**
     * v1.0.6: 접근성 서비스 연결/해제로 오버레이 호스트가 바뀌면(신뢰 창 TYPE_ACCESSIBILITY_OVERLAY ↔
     * 일반 오버레이 창 TYPE_APPLICATION_OVERLAY) 오버레이 창들을 새 호스트로 다시 붙인다.
     */
    fun onOverlayHostChanged() {
        try {
            overlay.onHostChanged()
        } catch (t: Throwable) {
            Log.w(TAG, "overlay host change failed", t)
        }
    }

    /**
     * 커서를 화면 픽셀 (x, y)까지 durationMs 동안 부드럽게 이동시킨다. 도착하면 onArrived 호출.
     * SkyAccessibilityService가 커서 이동 완료 후 실제 제스처를 보내는 데 쓴다.
     */
    fun moveCursorTo(x: Float, y: Float, durationMs: Long, onArrived: () -> Unit) {
        overlay.moveCursorTo(x, y, durationMs, onArrived)
    }

    /** 클릭 순간 커서가 톡 눌리는 바운스 + 원형 리플을 표시한다. */
    fun showTapPulse(x: Float, y: Float) {
        overlay.playTapPulse(x, y)
    }

    /** swipe 실행 경로에 이동하는 포인터 + 리플 이펙트를 표시한다. */
    fun showSwipeEffect(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        overlay.playSwipe(x1, y1, x2, y2, durationMs)
    }

    /**
     * v1.0.8: "화면에 표시해 줘" 요청(highlight_screen 도구) — 화면의 특정 버튼·위치·항목을
     * 누르지 않고 빛나는 도형(circle·box·underline·dot)과 선택적 라벨로 표시한다.
     * clearPrevious=true 면 기존 표시를 모두 지우고, false(기본)면 최대 6개까지 동시에 유지한다.
     * 터치를 가로막지 않는 작은 오버레이 창이다.
     */
    fun showHighlight(
        xNorm: Float,
        yNorm: Float,
        widthNorm: Float?,
        heightNorm: Float?,
        shape: String,
        label: String,
        durationMs: Long,
        clearPrevious: Boolean = false
    ): Boolean {
        if (!running) return false
        overlay.showHighlight(xNorm, yNorm, widthNorm, heightNorm, shape, label, durationMs, clearPrevious)
        return true
    }

    /** v1.0.7: 표시 중인 하이라이트를 모두 지운다. (clear_highlights 도구) */
    fun clearHighlights(): Boolean {
        if (!running) return false
        overlay.clearHighlights()
        return true
    }

    /**
     * v1.0.6: 채팅(텍스트)으로 사용자 명령을 보낸다. Gemini Live API 의 clientContent 로 전송하고
     * 자막(오버레이 + AgentState)에도 사용자 말로 잠깐 표시한다. 마이크가 음소거되어 있어도 동작한다.
     */
    fun sendUserText(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || !running) return false
        if (runMode != SecureSettings.RUN_MODE_GEMINI) {
            // v1.1.0: 로컬 LLM / 로컬 서버 모드 — 같은 로컬 에이전트 루프로 텍스트 명령을 전달한다.
            val ctrl = localController ?: return false
            return ctrl.sendTextMessage(t)
        }
        try {
            AgentState.appendUserText(t)
            overlay.updateTranscript(AgentState.turns.value)
        } catch (_: Throwable) {
        }
        return try {
            val ok = liveClient?.sendTextMessage(t) ?: false
            if (!ok) updateStatus("연결 대기 중… (채팅 메시지 대기)", COLOR_YELLOW)
            ok
        } catch (t2: Throwable) {
            Log.w(TAG, "sendUserText failed", t2)
            false
        }
    }

    /** ACTION_SEND_TEXT 인텐트에서 텍스트를 꺼낸다. (직접 extra 또는 알림 RemoteInput 결과) */
    private fun extractSendText(intent: Intent?): String {
        if (intent == null) return ""
        val direct = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        if (direct.isNotBlank()) return direct
        return try {
            val results = RemoteInput.getResultsFromIntent(intent) ?: return ""
            results.getCharSequence(KEY_REPLY_TEXT)?.toString().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    fun toggleMute() {
        if (!running) return
        val newMuted = !AgentState.muted.value
        AgentState.muted.value = newMuted
        audioStreamer?.muted = newMuted
        overlay.setMuted(newMuted)
        localController?.setMuted(newMuted)
        if (newMuted) {
            if (runMode == SecureSettings.RUN_MODE_GEMINI) liveClient?.sendAudioStreamEnd()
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
            localController?.stop()
        } catch (_: Throwable) {
        }
        localController = null
        activeLocalModelPath = ""
        latestJpeg = null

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

        try {
            speculativeRunner?.shutdown()
        } catch (_: Throwable) {
        }
        speculativeRunner = null
        AgentState.setSpeculativeLine("")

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
        refreshNotification()
    }

    /** 현재 상태로 알림을 즉시 다시 그린다. (RemoteInput 답장 처리 후 알림 갱신에도 쓴다) */
    private fun refreshNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(SkyAgentApp.NOTIF_ID, buildNotification(AgentState.status.value))
        } catch (t: Throwable) {
            Log.w(TAG, "notification refresh failed", t)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val muted = AgentState.muted.value

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 알림 액션: 마이크 끄기/켜기 토글 + AI 중지 (앱이 백그라운드여도 알림창에서 즉시 제어)
        val muteIntent = Intent(this, SkyForegroundService::class.java)
            .setAction(ACTION_TOGGLE_MUTE)
        val mutePendingIntent = PendingIntent.getService(
            this,
            REQ_MUTE,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, SkyForegroundService::class.java)
            .setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 상태 서브텍스트와 상태 점 색상
        val subStatus = when {
            muted -> "마이크 음소거됨"
            statusText == "듣는 중" || statusText == "말하는 중" -> "화면 보며 대화 중"
            else -> statusText
        }
        val dotRes = when {
            muted -> R.drawable.dot_notif_muted
            statusText.startsWith("실행 중") || statusText.contains("말하는") -> R.drawable.dot_notif_active
            statusText.contains("오류") || statusText.contains("실패") ||
                statusText.contains("끊김") || statusText.contains("종료") -> R.drawable.dot_notif_error
            statusText.contains("연결 중") || statusText.contains("준비 중") ||
                statusText.contains("전환") || statusText.contains("음소거") -> R.drawable.dot_notif_warn
            else -> R.drawable.dot_notif_running
        }

        // v1.0.4: RemoteViews 는 화이트리스트(@RemoteView) 뷰만 인플레이트할 수 있고,
        // 리플렉션 setInt("setBackgroundResource") 대신 1급 RemoteViews API 만 쓴다.
        //  - 상태 점: ImageView + setImageViewResource
        //  - 음소거 칩: 미리 만든 두 TextView(끄기/켜기) 중 하나만 setViewVisibility 로 표시
        // 실패하면 커스텀 뷰 없는 기본 알림으로 폴백한다.
        val rv = try {
            RemoteViews(packageName, R.layout.notification_sky_agent).apply {
                setOnClickPendingIntent(R.id.notif_root, pendingIntent)
                setTextViewText(R.id.notif_status, subStatus)
                setImageViewResource(R.id.notif_dot, dotRes)
                setViewVisibility(R.id.notif_btn_mute, if (muted) View.GONE else View.VISIBLE)
                setViewVisibility(R.id.notif_btn_mute_muted, if (muted) View.VISIBLE else View.GONE)
                setOnClickPendingIntent(R.id.notif_btn_mute, mutePendingIntent)
                setOnClickPendingIntent(R.id.notif_btn_mute_muted, mutePendingIntent)
                setOnClickPendingIntent(R.id.notif_btn_stop, stopPendingIntent)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "RemoteViews setup failed, using simple notification", t)
            return buildSimpleNotification(subStatus)
        }

        val builder = NotificationCompat.Builder(this, SkyAgentApp.NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Sky Agent")
            .setContentText(subStatus)
            // v1.0.7: DecoratedCustomViewStyle 을 써야 시스템 표준 알림 틀(헤더 + 커스텀 영역 + 액션 영역) 안에
            // 커스텀 RemoteViews 와 addAction() 으로 붙인 RemoteInput 액션이 함께 표시된다.
            // (setCustomContentView 만 단독으로 쓰면 SystemUI 가 RemoteInput 액션을 표시하지 않았다)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(rv)
            .setCustomBigContentView(rv)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        // v1.0.6/v1.0.7: 알림창에서도 바로 텍스트로 말을 보낼 수 있는 RemoteInput 답장 액션.
        // 알림을 펼치면 커스텀 카드 아래 시스템 표준 액션 영역에 '💬 메시지 보내기' 버튼이 나타나고,
        // 누르면 인라인 입력창 → 전송 시 ACTION_SEND_TEXT 로 서비스에 전달된다.
        // 실패해도 알림 생성에는 영향을 주지 않게 따로 감싼다.
        try {
            val replyIntent = Intent(this, SkyForegroundService::class.java)
                .setAction(ACTION_SEND_TEXT)
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val replyPendingIntent = PendingIntent.getService(
                this,
                REQ_REPLY,
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            )
            val remoteInput = RemoteInput.Builder(KEY_REPLY_TEXT)
                .setLabel("메시지 보내기…")
                .build()
            val replyAction = NotificationCompat.Action.Builder(
                R.drawable.ic_notification,
                "💬 메시지 보내기",
                replyPendingIntent
            )
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false)
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                .build()
            builder.addAction(replyAction)
        } catch (t: Throwable) {
            Log.w(TAG, "reply action add failed", t)
        }

        return builder.build()
    }

    /** 커스텀 RemoteViews 없이 플랫폼 기본 템플릿만 쓰는 최소 안전 알림. */
    private fun buildSimpleNotification(statusText: String): Notification {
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
            .setContentTitle("Sky Agent")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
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
        const val ACTION_SEND_TEXT = "com.skyagent.app.action.SEND_TEXT"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_TEXT = "text"
        const val KEY_REPLY_TEXT = "sky_agent_reply_text"

        private const val MAX_RECONNECTS = 5
        private const val REQ_MUTE = 11
        private const val REQ_STOP = 12
        private const val REQ_REPLY = 13

        private const val COLOR_GREEN = "#10B981"
        private const val COLOR_YELLOW = "#F59E0B"
        private const val COLOR_BLUE = "#3B82F6"
        private const val COLOR_ORANGE = "#F59E0B"
        private const val COLOR_RED = "#EF4444"
        private const val COLOR_GRAY = "#71717A"

        @Volatile
        var instance: SkyForegroundService? = null
            private set
    }
}
