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
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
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
import com.skyagent.app.memory.AgentMemoryStore
import com.skyagent.app.overlay.OverlayController
import com.skyagent.app.settings.SecureSettings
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

    // v1.1.5: 느린 인터넷 절약 모드(수동 설정 + 자동 적응형 저대역폭)
    @Volatile
    private var slowInternetSetting: Boolean = false
    @Volatile
    private var savingsModeActive: Boolean = false
    @Volatile
    private var lastCongestionAt: Long = 0L
    @Volatile
    private var lastSendFailureAt: Long = 0L
    @Volatile
    private var reconnectNoticeShown: Boolean = false

    /** v1.1.2: 현재 setup 이 완료됐는지 / thinkingConfig 없이 재시도했는지 */
    @Volatile
    private var liveSetupCompleted: Boolean = false
    private var thinkingFallbackTried: Boolean = false

    /** v1.1.4: 1011(Internal Error) 조기 안전 재연결 1회 시도 여부 · 첫 응답 수신 여부 · 연결 시작 시각 */
    @Volatile
    private var live1011FallbackTried: Boolean = false
    @Volatile
    private var liveGotResponse: Boolean = false
    @Volatile
    private var liveConnectStartedAt: Long = 0L

    /** v1.1.2: 현재 로컬 세션이 사용 중인 모델 파일 경로 (삭제 시 세션 중지 판단용) */
    @Volatile
    private var activeLocalModelPath: String = ""

    /** v1.1.3: 웨이크 워드로 시작된 세션인지 / 화면 공유 동의를 갖고 시작했는지 / 나중에 캡처를 덧붙였는지 */
    @Volatile
    private var startedByWakeWord: Boolean = false
    @Volatile
    private var sessionStartedWithProjection: Boolean = false
    @Volatile
    private var projectionAttachedLater: Boolean = false

    /** v1.1.3: 웨이크 워드 뒤에 이어 말한 첫 명령(세션이 준비되면 전달) */
    @Volatile
    private var pendingInitialText: String = ""

    @Volatile
    private var currentToolName: String? = null

    // v1.1.4: Gemini Live 모드 자동 작업 기록용 턴 상태
    private val memoryLock = Any()
    private val memoryTurnRequest = StringBuilder()
    private val memoryTurnOutput = StringBuilder()
    private val memoryTurnTools = ArrayList<String>()
    private var memoryTurnHadError = false
    private var memoryTurnHadTools = false
    private var memoryAwaitingUser = true

    private val reconnectRunnable = Runnable {
        if (running) connectLive()
    }

    /** v1.1.5: 2초마다 WebSocket 큐 적체·복구를 확인해 절약 모드를 자동 전환한다. */
    private val networkMonitorRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                updateAdaptiveCapture(SystemClock.elapsedRealtime())
            } catch (_: Throwable) {
            }
            mainHandler.postDelayed(this, NETWORK_MONITOR_INTERVAL_MS)
        }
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

                ACTION_START, ACTION_START_VOICE -> {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                    @Suppress("DEPRECATION")
                    val data: Intent? = intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                    startedByWakeWord = intent.getBooleanExtra(EXTRA_WAKE_WORD, false)
                    pendingInitialText = intent.getStringExtra(EXTRA_INITIAL_TEXT).orEmpty().trim()
                    startAgent(
                        resultCode,
                        data,
                        allowVoiceOnly = intent.action == ACTION_START_VOICE || startedByWakeWord
                    )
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
        if (running) stopAgent(resumeWake = false)
        super.onDestroy()
    }

    /** v1.1.3: 세션이 실행 중인지 (웨이크 워드 대기 서비스가 마이크를 양보할지 판단할 때 쓴다) */
    val isSessionRunning: Boolean
        get() = running

    // ---------------------------------------------------------------- 세션 시작

    private fun startAgent(resultCode: Int, data: Intent?, allowVoiceOnly: Boolean = false) {
        if (running) return

        val settings = SecureSettings(this)
        apiKey = settings.apiKey.trim()
        modelId = settings.modelId
        runMode = settings.runMode
        slowInternetSetting = settings.slowInternetMode
        if (runMode == SecureSettings.RUN_MODE_GEMINI && apiKey.isBlank()) {
            Log.e(TAG, "Missing API key")
            AgentState.recordErrorMessage("시작", "Gemini API 키가 비어 있어요. 앱에서 API 키를 입력하고 저장해 주세요.")
            resumeWakeWordIfEnabled()
            stopSelf()
            return
        }
        if (runMode == SecureSettings.RUN_MODE_LOCAL_LLM) {
            val path = settings.localModelPath
            if (path.isBlank() || !java.io.File(path).exists()) {
                Log.e(TAG, "Local model not selected")
                AgentState.recordErrorMessage("로컬 모델", "모델 파일이 없어요. '로컬 모델' 창에서 모델을 내려받고 '사용하기'를 누른 뒤 다시 시작해 주세요.")
                resumeWakeWordIfEnabled()
                stopSelf()
                return
            }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "RECORD_AUDIO not granted in local mode")
                AgentState.recordErrorMessage("로컬 모드", "마이크(RECORD_AUDIO) 권한이 없어 음성 인식을 시작할 수 없어요. 앱에서 마이크 권한을 허용해 주세요.")
                resumeWakeWordIfEnabled()
                stopSelf()
                return
            }
        }

        // v1.1.3: 화면 공유(MediaProjection) 동의 결과 정리.
        //  - 아직 쓰지 않은 동의 결과가 보관돼 있으면(웨이크 워드로 시작할 때) 함께 사용한다.
        //  - allowVoiceOnly(ACTION_START_VOICE)이고 동의 결과가 없으면 화면 캡처 없이 음성·접근성 모드로 시작한다.
        var projCode = resultCode
        var projData = data
        if (projCode == 0 || projData == null) {
            val pending = PendingProjectionHolder.peek()
            if (pending != null) {
                projCode = pending.first
                projData = pending.second
            }
        }
        val hasProjection = projCode != 0 && projData != null
        if (!hasProjection && !allowVoiceOnly) {
            updateStatus("화면 공유 권한을 받지 못했어요", COLOR_RED)
            resumeWakeWordIfEnabled()
            stopSelf()
            return
        }

        // 1) 포그라운드 승격.
        //    Android 14+: mediaProjection 타입은 화면 공유 동의 결과가 있을 때만 넣는다(동의 없이 넣으면 예외).
        val fgType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                if (hasProjection) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                if (hasProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

            else -> 0
        }
        if (!startForegroundSafely(fgType)) {
            resumeWakeWordIfEnabled()
            stopSelf()
            return
        }

        // 에이전트가 마이크를 쓰므로 호출 이름 대기 서비스는 내려간다.
        stopWakeWordServiceInternal()

        running = true
        reconnectAttempts = 0
        thinkingFallbackTried = false
        liveSetupCompleted = false
        live1011FallbackTried = false
        liveGotResponse = false
        liveConnectStartedAt = 0L
        savingsModeActive = false
        lastCongestionAt = 0L
        lastSendFailureAt = 0L
        reconnectNoticeShown = false
        sessionStartedWithProjection = hasProjection
        projectionAttachedLater = false
        instance = this
        AgentState.running.value = true
        AgentState.muted.value = false
        AgentState.screenCaptureActive.value = false
        AgentState.resetTranscript()
        overlay.show()
        overlay.updateTranscript(emptyList())
        overlay.setMuted(false)

        try {
            startSessionComponents(projCode, projData, hasProjection)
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
    private fun startSessionComponents(resultCode: Int, data: Intent?, withProjection: Boolean) {
        var hasProjection = withProjection
        // 2) MediaProjection (화면 공유 동의가 있을 때만)
        var projection: MediaProjection? = null
        if (hasProjection) {
            projection = try {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                mpm.getMediaProjection(resultCode, data ?: Intent())
            } catch (t: Throwable) {
                Log.e(TAG, "getMediaProjection failed", t)
                null
            }
            PendingProjectionHolder.clear()
            if (projection == null) {
                if (!startedByWakeWord) {
                    updateStatus("화면 공유 권한을 받지 못했어요", COLOR_RED)
                    stopAgent()
                    return
                }
                // 웨이크 워드 시작: 동의 토큰이 만료됐으면 화면 캡처 없이 계속 진행한다.
                hasProjection = false
                AgentState.addToolLog("화면 공유 동의가 만료되어 화면 캡처 없이 시작")
            }
        }
        val activeProjection = if (hasProjection) projection else null
        if (activeProjection != null) {
            mediaProjection = activeProjection
            activeProjection.registerCallback(object : MediaProjection.Callback() {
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
        }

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
        setupMessage = if (isLocal) null else LiveProtocol.buildSetupMessage(
            modelId, sw, sh, capW, capH,
            memorySection = currentMemorySection()
        )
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
            //    v1.1.1: AI 발화 중·종료 후 소프트웨어 에코 게이트로 스피커 에코가 전송되지 않게 한다.
            //    v1.1.4: AEC가 켜져 있으면 게이트를 적용하지 않아 보통 크기 목소리로도 즉시 끼어들 수 있다(바지인 복원).
            val router = FullDuplexAudioRouter(
                sendAudio = { chunk -> liveClient?.sendAudio(chunk) },
                isAiSpeaking = { audioPlayer?.isActive() ?: false },
                // v1.1.4: 하드웨어 AEC가 켜져 있으면 에코 게이트를 적용하지 않아 사용자 바지인을
                //         보통 크기 목소리에서도 즉시 서버로 전달한다.
                aecActive = { audioStreamer?.aecEnabled == true }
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

        // 5) 화면 캡처 (1 FPS, 비율 유지 JPEG) — 화면 공유 동의가 있을 때만
        if (activeProjection != null) {
            if (startScreenCapturer(activeProjection, sw, sh, densityDpi) == null) {
                updateStatus("화면 캡처를 시작하지 못했어요", COLOR_RED)
                stopAgent()
                return
            }
        } else {
            AgentState.screenCaptureActive.value = false
            AgentState.addToolLog("화면 캡처 없이 시작 (음성 + 접근성)")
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
                noteMemoryToolFinished(name, summary)
                if (running) {
                    updateStatus("듣는 중", COLOR_GREEN)
                }
            },
            // v1.0.5: 도구 실행 후 최신 화면 1장을 먼저 보내고 나서 toolResponse를 보낸다.
            onFreshFrame = { sendFreshScreenFrame() }
        )

        updateStatus("연결 중…", COLOR_YELLOW)
        connectLive()
    }

    /**
     * v1.1.3: 화면 캡처(1 FPS JPEG)를 시작한다. 공유 동의가 있는 세션 시작·나중에 덧붙인 캡처 모두 이 경로를 쓴다.
     */
    private fun startScreenCapturer(
        projection: MediaProjection,
        sw: Int,
        sh: Int,
        densityDpi: Int
    ): ScreenCapturer? {
        val isLocal = runMode != SecureSettings.RUN_MODE_GEMINI
        // v1.1.5: '느린 인터넷 절약 모드'가 켜져 있으면 처음부터 저대역폭 프로필로 시작한다.
        val startSavings = !isLocal && slowInternetSetting
        val capturer = ScreenCapturer(
            mediaProjection = projection,
            initialWidth = sw,
            initialHeight = sh,
            densityDpi = densityDpi,
            maxShortSide = if (startSavings) ScreenCapturer.SAVINGS_MAX_SHORT_SIDE else ScreenCapturer.DEFAULT_MAX_SHORT_SIDE,
            jpegQuality = if (startSavings) ScreenCapturer.SAVINGS_JPEG_QUALITY else ScreenCapturer.DEFAULT_JPEG_QUALITY,
            screenSizeProvider = { ScreenMetrics.displaySize(this) },
            onFrame = { jpeg, cw, ch ->
                if (cw > 0 && ch > 0 && (cw != captureWidth || ch != captureHeight)) {
                    captureWidth = cw
                    captureHeight = ch
                }
                latestJpeg = jpeg
                if (!isLocal) {
                    // v1.1.5: 전송 큐 적체·전송 실패를 감지해 절약 모드로 자동 전환/복귀
                    updateAdaptiveCapture(SystemClock.elapsedRealtime())
                    val ok = liveClient?.sendVideoFrame(jpeg) ?: false
                    if (!ok) lastSendFailureAt = SystemClock.elapsedRealtime()
                }
            },
            onContentSizeChanged = { newSw, newSh, newCw, newCh ->
                handleContentSizeChanged(newSw, newSh, newCw, newCh)
            }
        )
        if (startSavings) {
            capturer.setProfile(
                ScreenCapturer.SAVINGS_MAX_SHORT_SIDE,
                ScreenCapturer.SAVINGS_JPEG_QUALITY,
                ScreenCapturer.SAVINGS_FRAME_INTERVAL_MS
            )
        }
        savingsModeActive = startSavings
        screenCapturer = capturer
        if (!capturer.start()) {
            screenCapturer = null
            return null
        }
        AgentState.screenCaptureActive.value = true
        if (!isLocal) {
            mainHandler.removeCallbacks(networkMonitorRunnable)
            mainHandler.postDelayed(networkMonitorRunnable, NETWORK_MONITOR_INTERVAL_MS)
        }
        return capturer
    }

    // ---------------------------------------------------------------- v1.1.5: 적응형 저대역폭

    /**
     * v1.1.5: 느린 인터넷 적응형 저대역폭.
     *  - WebSocket 전송 큐 적체(queueSize > 1.5MB) 또는 전송 실패가 감지되면
     *    절약 모드(540px · JPEG 품질 45 · 2.2초 간격)로 자동 전환
     *  - 15초 동안 적체·실패가 없으면 원래 프로필(1080px · 품질 75 · 0.7초)로 복귀
     *  - 설정의 '느린 인터넷 절약 모드'가 켜져 있으면 회선과 무관하게 항상 절약 모드
     */
    private fun updateAdaptiveCapture(now: Long) {
        if (runMode != SecureSettings.RUN_MODE_GEMINI) return
        val capturer = screenCapturer ?: return
        val queue = liveClient?.queueSize() ?: 0L
        val failedRecently = lastSendFailureAt > 0L && (now - lastSendFailureAt) < CONGESTION_HOLD_MS
        val congested = queue > QUEUE_HIGH_BYTES || failedRecently
        if (congested) lastCongestionAt = now
        val wantSavings = slowInternetSetting ||
            (lastCongestionAt > 0L && (now - lastCongestionAt) < CONGESTION_HOLD_MS)
        if (wantSavings == savingsModeActive) return
        savingsModeActive = wantSavings
        if (wantSavings) {
            capturer.setProfile(
                ScreenCapturer.SAVINGS_MAX_SHORT_SIDE,
                ScreenCapturer.SAVINGS_JPEG_QUALITY,
                ScreenCapturer.SAVINGS_FRAME_INTERVAL_MS
            )
            Log.i(TAG, "adaptive capture → SAVINGS (queue=$queue slowSetting=$slowInternetSetting)")
            AgentState.addToolLog("느린 인터넷 절약 모드 켜짐 (540px · 품질 45 · 2.2초 간격)")
        } else {
            capturer.setProfile(
                ScreenCapturer.DEFAULT_MAX_SHORT_SIDE,
                ScreenCapturer.DEFAULT_JPEG_QUALITY,
                ScreenCapturer.FRAME_INTERVAL_MS
            )
            Log.i(TAG, "adaptive capture → NORMAL")
            AgentState.addToolLog("회선 회복 · 일반 화질로 복귀 (1080px · 품질 75)")
        }
    }

    /** v1.1.5: 설정 창의 '느린 인터넷 절약 모드' 토글 변경을 실행 중 세션에 즉시 반영한다. */
    fun onSlowInternetSettingChanged(enabled: Boolean) {
        slowInternetSetting = enabled
        if (!enabled) lastCongestionAt = 0L
        val action = Runnable {
            if (running) updateAdaptiveCapture(SystemClock.elapsedRealtime())
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
    }

    /** v1.1.5: 재연결 백오프 — 0.5s → 1s → 2s → 4s → 5s(최대) */
    private fun nextBackoffMs(): Long = minOf(500L shl reconnectAttempts.coerceAtMost(4), 5000L)

    private fun markNetworkCongestion() {
        val now = SystemClock.elapsedRealtime()
        lastSendFailureAt = now
        lastCongestionAt = now
        mainHandler.post {
            if (running) updateAdaptiveCapture(SystemClock.elapsedRealtime())
        }
    }

    /** v1.1.5: 자동 재연결 중임을 자막·상태로 한 번만 안내한다. */
    private fun showReconnectNotice() {
        if (reconnectNoticeShown) return
        reconnectNoticeShown = true
        try {
            AgentState.setAgentText("📶 연결이 끊겨 자동으로 다시 연결하고 있어요…")
            overlay.updateTranscript(AgentState.turns.value)
            AgentState.addToolLog("연결 끊김 · 자동 재연결 중")
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.1.3: 웨이크 워드로 화면 캡처 없이 시작한 세션에, 앱/알림에서 받은 화면 공유 동의를 덧붙인다.
     */
    fun attachMediaProjection(resultCode: Int, data: Intent?): Boolean {
        if (!running) return false
        if (resultCode == 0 || data == null) return false
        if (screenCapturer != null) return false
        return try {
            // Android 14+: MediaProjection을 쓰려면 FGS 타입에 mediaProjection이 포함돼 있어야 한다.
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            if (!startForegroundSafely(fgType)) return false

            val mpm = getSystemService(MediaProjectionManager::class.java)
            val projection = mpm.getMediaProjection(resultCode, data) ?: return false
            PendingProjectionHolder.clear()
            mediaProjection = projection
            projectionAttachedLater = true
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "attached MediaProjection stopped")
                    if (!running) return
                    // 나중에 덧붙인 캡처가 끝나면 화면 캡처만 해제하고 음성 세션은 계속한다.
                    try {
                        screenCapturer?.stop()
                    } catch (_: Throwable) {
                    }
                    screenCapturer = null
                    mediaProjection = null
                    AgentState.screenCaptureActive.value = false
                    updateStatus("화면 공유 종료됨 · 음성 모드 계속", COLOR_ORANGE)
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (!running || width <= 0 || height <= 0) return
                    val (capW, capH) = ScreenCapturer.outputSizeFor(width, height)
                    handleContentSizeChanged(width, height, capW, capH)
                    screenCapturer?.requestResize(width, height)
                }
            }, mainHandler)

            val (sw, sh, dpi) = resolveScreenMetrics()
            screenWidth = sw
            screenHeight = sh
            val (capW, capH) = ScreenCapturer.outputSizeFor(sw, sh)
            captureWidth = capW
            captureHeight = capH
            if (startScreenCapturer(projection, sw, sh, dpi) == null) {
                mediaProjection = null
                try {
                    projection.stop()
                } catch (_: Throwable) {
                }
                return false
            }
            AgentState.addToolLog("화면 공유 연결됨")
            if (runMode == SecureSettings.RUN_MODE_GEMINI) updateStatus("듣는 중", COLOR_GREEN)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "attachMediaProjection failed", t)
            AgentState.recordCrash("화면 공유 연결", t)
            false
        }
    }

    /**
     * v1.1.0: API 키 없이 도는 로컬 모드 세션을 시작한다. (v1.1.1: 온디바이스 로컬 LLM 전용)
     *  - 로컬 LLM(온디바이스) : LiteRT-LM(litertlm-android 0.21.0)으로 .litertlm 모델을 로드해 폰 안에서 추론
     * 음성 입력은 SpeechRecognizer(부분 인식 포함), 출력은 TTS 없이 자막·알림·상태 글로만 보여 주며,
     * 화면 조작은 기존 접근성 도구 경로를 쓴다. (v1.1.6)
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
            // v1.1.6: 로컬 모드는 글자 수에 비례한 유지 시간(4~8초)을 넘겨준다.
            onTurnEnded = { lingerMs -> overlay.onTurnComplete(lingerMs) }
        )
        localController = controller
        overlay.updateAiBadge(badgeModelName())
        updateStatus("로컬 모델 로딩 중…", COLOR_YELLOW)
        controller.start()
        // v1.1.3: 웨이크 워드 뒤에 이어 말한 명령이 있으면 로컬 모델이 준비되는 즉시 처리한다.
        val initial = pendingInitialText
        if (initial.isNotBlank()) {
            pendingInitialText = ""
            controller.sendTextMessage(initial)
        }
    }

    /** v1.1.6: 로컬 모드 비전 입력용 — 화면 캡처 스레드가 갱신하는 최신 화면 JPEG. */
    fun latestScreenJpeg(): ByteArray? = latestJpeg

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
                    val ok = client.sendVideoFrame(jpeg)
                    if (!ok) lastSendFailureAt = SystemClock.elapsedRealtime()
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
                    includeThinkingConfig = !thinkingFallbackTried,
                    memorySection = currentMemorySection()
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
        synchronized(memoryLock) { resetMemoryTurnLocked() }

        // v1.1.4: 재연결 때마다 최신 기억([기억하고 있는 내용])을 setup 시스템 프롬프트에 다시 싣는다.
        if (runMode == SecureSettings.RUN_MODE_GEMINI &&
            screenWidth > 0 && screenHeight > 0 && captureWidth > 0 && captureHeight > 0
        ) {
            try {
                setupMessage = LiveProtocol.buildSetupMessage(
                    modelId.ifBlank { SecureSettings(this).modelId },
                    screenWidth, screenHeight, captureWidth, captureHeight,
                    includeThinkingConfig = !thinkingFallbackTried,
                    memorySection = currentMemorySection()
                )
            } catch (t: Throwable) {
                Log.w(TAG, "refresh setupMessage memory failed", t)
            }
        }

        val setup = setupMessage ?: return
        liveSetupCompleted = false
        liveGotResponse = false
        liveConnectStartedAt = SystemClock.elapsedRealtime()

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
                reconnectNoticeShown = false
                lastSendFailureAt = 0L
                updateStatus(
                    if (screenCapturer != null) "듣는 중" else "듣는 중 · 화면 캡처 없음",
                    COLOR_GREEN
                )
                AgentState.addToolLog("세션 연결됨")
                // 세션이 정상 연결됐으니 이전에 남아 있던 크래시 안내는 지운다.
                AgentState.clearCrash()
                // v1.1.3: 웨이크 워드 뒤에 이어 말한 명령("스카이, 카메라 열어")이 있으면 첫 명령으로 보낸다.
                val initial = pendingInitialText
                if (initial.isNotBlank() && isCurrent()) {
                    pendingInitialText = ""
                    sendUserText(initial)
                }
            }

            override fun onAudioData(pcm: ByteArray) {
                if (!isCurrent()) return
                liveGotResponse = true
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
                // v1.1.4: 도구까지 진행했던 작업이 중단됐으면 중단됨으로 기록한다.
                recordMemoryTurn(prefixOverride = "중단됨")
                synchronized(memoryLock) { memoryAwaitingUser = true }
                // 끊긴 답변은 여기서 턴을 닫아, 뒤이어 들어오는 사용자의 새 말이 새 턴 자막으로 보이게 한다.
                AgentState.closeTurn()
                overlay.onTurnComplete()
                if (running && currentToolName == null) updateStatus("듣는 중", COLOR_GREEN)
            }

            override fun onTurnComplete() {
                if (!isCurrent()) return
                speakingNotified = false
                // v1.1.4: 사용자 요청 + 실행된 도구 흐름을 최근 작업 이력(TaskMemory)에 자동 저장한다.
                recordMemoryTurn()
                synchronized(memoryLock) { memoryAwaitingUser = true }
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
                noteMemoryUserDelta(text)
                AgentState.appendUserText(text)
                overlay.updateTranscript(AgentState.turns.value)
            }

            override fun onOutputTranscription(text: String) {
                if (!isCurrent()) return
                liveGotResponse = true
                noteMemoryOutput(text)
                AgentState.appendAgentText(text)
                overlay.updateTranscript(AgentState.turns.value)
            }

            override fun onToolCall(id: String, name: String, args: JSONObject) {
                if (!isCurrent()) return
                liveGotResponse = true
                noteMemoryToolCallStart()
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
                Log.w(TAG, "Live closed code=$code reason=${reason.take(300)}")
                // v1.1.4: 1011 Internal Error — 서버 reason 기록 + 조기 1회 안전 재연결
                if (code == 1011) {
                    handleLiveServer1011(reason)
                    return
                }
                if (retryWithoutThinkingIfNeeded()) {
                    scheduleReconnect(250L)
                    return
                }
                // v1.1.5: 비정상 종료(1006 등)·일시 단절은 짧은 백오프로 자동 재연결 + 자막 안내
                if (code == 1006 || code == 1005 || code == 1001) markNetworkCongestion()
                updateStatus("연결 끊김 ($code) · 자동 재연결 중…", COLOR_ORANGE)
                showReconnectNotice()
                scheduleReconnect(nextBackoffMs())
            }

            override fun onFailure(t: Throwable) {
                if (!isCurrent() || !running) return
                Log.w(TAG, "Live failure: ${t.message}", t)
                if (is1011Failure(t)) {
                    handleLiveServer1011(t.message ?: "Internal error")
                    return
                }
                if (retryWithoutThinkingIfNeeded()) {
                    scheduleReconnect(250L)
                    return
                }
                // v1.1.5: IOException·1006 등 네트워크 일시 단절 — 절약 모드로 전환하고 짧은 백오프로 자동 재연결
                markNetworkCongestion()
                try {
                    AgentState.recordErrorMessage("Gemini Live 오류", (t.message ?: t.javaClass.simpleName).take(200))
                } catch (_: Throwable) {
                }
                updateStatus("연결 오류 · 자동 재연결 중…", COLOR_ORANGE)
                showReconnectNotice()
                scheduleReconnect(nextBackoffMs())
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
        val ok = buildSafeSetupWithoutThinking()
        if (ok) Log.i(TAG, "setup rejected — retrying without thinkingConfig")
        return ok
    }

    /** v1.1.4: thinkingConfig 를 뺀 안전한 setup 메시지로 다시 만든다. */
    private fun buildSafeSetupWithoutThinking(): Boolean {
        return try {
            setupMessage = LiveProtocol.buildSetupMessage(
                modelId.ifBlank { SecureSettings(this).modelId },
                screenWidth, screenHeight, captureWidth, captureHeight,
                includeThinkingConfig = false,
                memorySection = currentMemorySection()
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "rebuild safe setup without thinkingConfig failed", t)
            false
        }
    }

    /** v1.1.4: 1011(Internal Error)를 cause 체인까지 확인해 판별한다. */
    private fun is1011Failure(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 5) {
            val m = cur.message.orEmpty()
            if (m.contains("1011") || m.lowercase().contains("internal error")) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    /** v1.1.4: 서버 오류(reason 포함)를 로그·자막·최근 오류 카드에 정확히 남긴다. */
    private fun recordLiveServerError(where: String, message: String) {
        val clean = message.trim().ifBlank { "사유 없음" }.take(220)
        try {
            AgentState.recordErrorMessage(where, clean)
        } catch (_: Throwable) {
        }
        try {
            AgentState.setAgentText("⚠ $clean")
            overlay.updateTranscript(AgentState.turns.value)
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.1.4: Gemini Live WebSocket 1011 Internal Error 처리.
     *  - 아직 첫 응답을 못 받았거나 세션 초기 15초 내의 첫 1011이면 thinkingConfig를 끈 안전 setup으로
     *    1회 자동 재연결한다.
     *  - 그 뒤에도 1011이 나면 일시적 Google 서버 장애로 보고 다른 모델을 안내한다.
     */
    private fun handleLiveServer1011(reason: String) {
        val cleanReason = reason.trim().replace(Regex("\\s+"), " ").ifBlank { "서버 내부 오류 (사유 없음)" }.take(220)
        Log.e(TAG, "Gemini Live 1011 Internal Error: reason=$reason")
        val early = !liveGotResponse ||
            (liveConnectStartedAt > 0L && SystemClock.elapsedRealtime() - liveConnectStartedAt <= 15_000L)
        if (!live1011FallbackTried && early) {
            live1011FallbackTried = true
            thinkingFallbackTried = true
            val rebuilt = buildSafeSetupWithoutThinking()
            Log.i(TAG, "1011 early fallback — safe setup without thinkingConfig rebuilt=$rebuilt")
            recordLiveServerError(
                "Gemini 1011",
                "Gemini 서버 내부 오류(1011): $cleanReason" +
                    if (rebuilt) " — thinking을 끈 안전 설정으로 자동 재연결합니다"
                    else " — 자동 재연결을 시도합니다"
            )
            liveSetupCompleted = false
            reconnectAttempts = 0
            updateStatus("서버 오류(1011) · 안전 모드로 재연결 중…", COLOR_ORANGE)
            scheduleReconnect(300L)
            return
        }
        recordLiveServerError(
            "Gemini 1011",
            "Gemini 서버 일시 오류(1011) — 다른 모델(gemini-live-1 / gemini-3.8-live)로 시도해 보세요 (사유: $cleanReason)"
        )
        updateStatus("Gemini 서버 오류(1011) · 재연결 중…", COLOR_ORANGE)
        scheduleReconnect(1500L)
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

    // ---------------------------------------------------------------- v1.1.4 영구 메모리 (자동 작업 기록)

    private fun currentMemorySection(): String = try {
        AgentMemoryStore.get(this).buildPromptSection()
    } catch (_: Throwable) {
        ""
    }

    private fun resetMemoryTurnLocked() {
        memoryTurnRequest.setLength(0)
        memoryTurnOutput.setLength(0)
        memoryTurnTools.clear()
        memoryTurnHadError = false
        memoryTurnHadTools = false
        memoryAwaitingUser = true
    }

    /** Gemini Live inputTranscription 조각 — 새 사용자 발화가 시작되면 이전 요청 상태를 초기화한다. */
    private fun noteMemoryUserDelta(delta: String) {
        if (delta.isEmpty()) return
        synchronized(memoryLock) {
            if (memoryAwaitingUser) {
                memoryTurnRequest.setLength(0)
                memoryTurnOutput.setLength(0)
                memoryTurnTools.clear()
                memoryTurnHadError = false
                memoryTurnHadTools = false
                memoryAwaitingUser = false
            }
            if (memoryTurnRequest.length < 400) memoryTurnRequest.append(delta)
        }
    }

    /** 채팅·웨이크 워드 텍스트 명령 — 전체 요청으로 새로 시작한다. */
    private fun noteMemoryUserFull(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        synchronized(memoryLock) {
            memoryTurnRequest.setLength(0)
            memoryTurnRequest.append(t.take(400))
            memoryTurnOutput.setLength(0)
            memoryTurnTools.clear()
            memoryTurnHadError = false
            memoryTurnHadTools = false
            memoryAwaitingUser = false
        }
    }

    private fun noteMemoryOutput(delta: String) {
        if (delta.isEmpty()) return
        synchronized(memoryLock) {
            if (memoryTurnRequest.isBlank()) return
            if (memoryTurnOutput.length < 500) memoryTurnOutput.append(delta)
        }
    }

    /** 새 도구 단계가 시작되면 직전 중간 멘트는 버리고 최종 응답만 남긴다. */
    private fun noteMemoryToolCallStart() {
        synchronized(memoryLock) {
            memoryTurnOutput.setLength(0)
        }
    }

    /** ToolExecutor.onToolFinished — 실행된 도구 흐름과 성공/실패 여부를 기록한다. */
    private fun noteMemoryToolFinished(name: String, summary: String) {
        if (name == "remember_memory" || name == "remember" || name == "save_memory" ||
            name == "forget_memory" || name == "forget" || name == "delete_memory"
        ) return
        synchronized(memoryLock) {
            if (memoryTurnRequest.isBlank()) return
            memoryTurnHadTools = true
            if (memoryTurnTools.size < 16) memoryTurnTools.add(name)
            if (!summary.startsWith("ok")) memoryTurnHadError = true
        }
    }

    /**
     * 지금까지 쌓인 사용자 요청 + 도구 실행 흐름 + 응답을 TaskMemory에 저장한다.
     * 도구가 하나도 실행되지 않은 잡담 턴은 저장하지 않는다.
     */
    private fun recordMemoryTurn(prefixOverride: String? = null) {
        val request: String
        val result: String
        val success: Boolean
        synchronized(memoryLock) {
            if (!memoryTurnHadTools || memoryTurnRequest.isBlank()) return
            request = memoryTurnRequest.toString().replace(Regex("\\s+"), " ").trim()
            if (request.isEmpty()) return
            val output = memoryTurnOutput.toString().replace(Regex("\\s+"), " ").trim()
            val flow = memoryTurnTools.joinToString(" → ").take(90)
            success = !memoryTurnHadError
            val statusWord = prefixOverride ?: if (success) "완료" else "실패"
            val detail = if (output.isNotEmpty()) output.take(80) else "도구 ${memoryTurnTools.size}단계 실행"
            result = buildString {
                append(statusWord)
                append(" · ").append(detail)
                if (flow.isNotEmpty()) append(" (").append(flow).append(")")
            }
        }
        try {
            AgentMemoryStore.get(this).recordTask(request, result, success = success)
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
        // v1.1.4: Gemini 모드 텍스트 명령도 새 작업 요청으로 기록한다.
        noteMemoryUserFull(t)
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

    fun stopAgent(resumeWake: Boolean = true) {
        val wasRunning = running
        running = false
        // v1.1.4: 세션을 멈추기 전에 아직 마무리 턴이 오지 않은 작업이 있으면 기록한다.
        recordMemoryTurn()
        synchronized(memoryLock) { resetMemoryTurnLocked() }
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
        AgentState.screenCaptureActive.value = false
        startedByWakeWord = false
        sessionStartedWithProjection = false
        projectionAttachedLater = false
        pendingInitialText = ""
        savingsModeActive = false
        lastCongestionAt = 0L
        lastSendFailureAt = 0L
        reconnectNoticeShown = false
        if (wasRunning) AgentState.status.value = "대기 중"
        overlay.updateStatus("대기 중", COLOR_GRAY)

        if (instance === this) instance = null
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
        // v1.1.3: 호출 이름 대기가 켜져 있으면 세션이 끝난 뒤 다시 조용히 듣기 시작한다.
        if (resumeWake) resumeWakeWordIfEnabled()
    }

    // ---------------------------------------------------------------- v1.1.3 웨이크 워드 연동

    private fun stopWakeWordServiceInternal() {
        try {
            stopService(Intent(this, WakeWordService::class.java))
        } catch (_: Throwable) {
        }
    }

    private fun resumeWakeWordIfEnabled() {
        try {
            val s = SecureSettings(this)
            if (!s.wakeWordEnabled) return
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            WakeWordService.start(this)
        } catch (_: Throwable) {
        }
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

        // v1.1.3: 화면 캡처 없이(웨이크 워드로) 시작한 세션에는 알림에서 바로 화면 공유를 허용하는 액션을 붙인다.
        if (screenCapturer == null) {
            try {
                val shareIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(MainActivity.EXTRA_REQUEST_SCREEN_SHARE, true)
                }
                val sharePI = PendingIntent.getActivity(
                    this,
                    REQ_SHARE,
                    shareIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(R.drawable.ic_notification, "화면 공유 허용", sharePI)
            } catch (t: Throwable) {
                Log.w(TAG, "screen share action add failed", t)
            }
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
        const val ACTION_START_VOICE = "com.skyagent.app.action.START_VOICE"
        const val ACTION_STOP = "com.skyagent.app.action.STOP"
        const val ACTION_TOGGLE_MUTE = "com.skyagent.app.action.TOGGLE_MUTE"
        const val ACTION_SEND_TEXT = "com.skyagent.app.action.SEND_TEXT"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_TEXT = "text"
        const val EXTRA_WAKE_WORD = "wake_word"
        const val EXTRA_INITIAL_TEXT = "initial_text"
        const val KEY_REPLY_TEXT = "sky_agent_reply_text"

        private const val MAX_RECONNECTS = 10
        /** v1.1.5: WebSocket 전송 큐가 이 바이트를 넘으면 느린 회선으로 보고 절약 모드로 전환 */
        private const val QUEUE_HIGH_BYTES = 1_500_000L
        /** v1.1.5: 적체·실패가 사라진 뒤 일반 화질로 복귀하기까지 기다리는 시간(ms) */
        private const val CONGESTION_HOLD_MS = 15_000L
        private const val NETWORK_MONITOR_INTERVAL_MS = 2_000L
        private const val REQ_MUTE = 11
        private const val REQ_STOP = 12
        private const val REQ_REPLY = 13
        private const val REQ_SHARE = 14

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
