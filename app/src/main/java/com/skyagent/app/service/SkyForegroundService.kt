package com.skyagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Path
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
import com.skyagent.app.AgentState
import com.skyagent.app.MainActivity
import com.skyagent.app.R
import com.skyagent.app.SecretRedactor
import com.skyagent.app.SkyAgentApp
import com.skyagent.app.TranscriptSanitizer
import com.skyagent.app.audio.AudioPlayer
import com.skyagent.app.audio.AudioStreamer
import com.skyagent.app.audio.BluetoothMicRouter
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.audio.FullDuplexAudioRouter
import com.skyagent.app.capture.CoordinateSpace
import com.skyagent.app.capture.ScreenCapturer
import com.skyagent.app.capture.FrameSource
import com.skyagent.app.capture.ScreenMetrics
import com.skyagent.app.capture.SomOverlayRenderer
import com.skyagent.app.capture.WindowCapturePolicy
import com.skyagent.app.capture.WindowScreenshotCapturer
import com.skyagent.app.i18n.L
import com.skyagent.app.live.AdaptiveNetworkPolicy
import com.skyagent.app.live.DualTransportLiveClient
import com.skyagent.app.live.FillerLoopWatchdog
import com.skyagent.app.live.GeminiLiveClient
import com.skyagent.app.live.LiveInteractionsWebRtcClient
import com.skyagent.app.live.LiveProtocol
import com.skyagent.app.live.LiveSessionClient
import com.skyagent.app.live.LiveTransportPolicy
import com.skyagent.app.live.PendingVideoFrame
import com.skyagent.app.live.PreToolSpeechGate
import com.skyagent.app.live.WebRtcFallbackPolicy
import com.skyagent.app.live.SelfHeardFilter
import com.skyagent.app.live.CompletionClaimGuard
import com.skyagent.app.live.UserTurnTracker
import com.skyagent.app.live.VideoFramePacer
import com.skyagent.app.memory.AgentMemoryStore
import com.skyagent.app.overlay.ActivityStatePolicy
import com.skyagent.app.overlay.AgentActivityState
import com.skyagent.app.overlay.ConnectionBadgeEvent
import com.skyagent.app.overlay.ConnectionBadgePolicy
import com.skyagent.app.overlay.ConnectionBadgeState
import com.skyagent.app.overlay.ConnectionIssue
import com.skyagent.app.overlay.ConnectionNoticePolicy
import com.skyagent.app.overlay.InkStrokeSpec
import com.skyagent.app.overlay.OverlayController
import com.skyagent.app.settings.ModelPresets
import com.skyagent.app.settings.SecureSettings
import com.skyagent.app.tools.CommandDeduplicator
import com.skyagent.app.tools.DiagnosticJournal
import com.skyagent.app.tools.ActionStallNudgePolicy
import com.skyagent.app.tools.QuestionMarkerPolicy
import com.skyagent.app.tools.PostActionVerification
import com.skyagent.app.tools.ScreenSettlePolicy
import com.skyagent.app.tools.TapDiagnosticLog
import com.skyagent.app.tools.TapTargetSnap
import com.skyagent.app.tools.TextSubmitGate
import com.skyagent.app.tools.ToolExecutor
import com.skyagent.app.tools.ToolStatus
import com.skyagent.app.tools.ToolStatusLabelPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32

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

    private var liveClient: LiveSessionClient? = null
    private var audioStreamer: AudioStreamer? = null
    private var audioPlayer: AudioPlayer? = null
    private var audioRouter: FullDuplexAudioRouter? = null
    /** v1.2.7-test (code 52): 블루투스 이어폰 마이크 자동 라우팅(SCO/BLE) — 세션 시작·기기 연결/해제 시 자동. */
    private var btMicRouter: BluetoothMicRouter? = null
    private var screenCapturer: ScreenCapturer? = null
    /** v1.2.8-test (code 53): API 34+ 창 단위 캡처(takeScreenshotOfWindow, HUD 제외). 실패 시 MediaProjection 폴백. */
    private var windowCapturer: WindowScreenshotCapturer? = null

    @Volatile
    private var windowCaptureActive: Boolean = false

    @Volatile
    private var windowCaptureReason: String = ""
    private var mediaProjection: MediaProjection? = null
    private var toolExecutor: ToolExecutor? = null

    /** v1.2.5: 채팅·알림 RemoteInput 으로 같은 글을 짧은 시간 안에 두 번 보내는 것(연타·이중 이벤트·중복 브로드캐스트)을 막는다. */
    private val chatSubmitGate = TextSubmitGate()

    /** v1.2.6: 에코로 되돌아온 AI 말을 inputTranscription 에서 걸러 내는 보조 필터. */
    private val selfHeardFilter = SelfHeardFilter()

    /** v1.2.6: 새 사용자 발화/채팅 턴 판정 — 같은 턴 안의 도구 중복 재실행을 막는다. */
    private val userTurnTracker = UserTurnTracker()

    /**
     * v1.2.9-test (code 66): 자막의 허위 완료 발화(전송·열기·누르기·토글·검색·완료 …) 경보·1회 정정 가드.
     * (code 47 의 전송 전용 SendClaimGuard 를 일반화한 CompletionClaimGuard)
     */
    private val completionClaimGuard = CompletionClaimGuard()

    /** v1.2.9-test (code 66): 정정 주입 직후 clientContent × 영상 인터리빙을 줄이기 위한 일시 프레임 정지(경과 시각). */
    @Volatile
    private var completionCorrectionVideoPauseUntil: Long = 0L

    /** v1.2.9-test (code 66): 허위 완료 정정 문구 — 모델 발화·오디오 재생이 잔잔해진 뒤 1회 주입하기 위해 보류한다. */
    @Volatile
    private var pendingClaimCorrection: String = ""
    @Volatile
    private var pendingClaimCorrectionAt: Long = 0L
    private val claimCorrectionFlushRunnable = Runnable { flushPendingClaimCorrection() }

    /** v1.2.6: 화면 프레임이 바뀔 때만 올라가는 revision (scroll/swipe 상태 가드·screen_changed 판정). */
    @Volatile
    private var frameRevision: Long = 0L

    @Volatile
    private var lastFrameDigest: Long = 0L

    @Volatile
    private var hasFrameDigest: Boolean = false

    @Volatile
    private var lastSentFrameDigest: Long = 0L

    /** v1.2.7 (code 45): 화면 프레임 1 FPS 페이싱·키프레임·재연결 강제 전송 정책. */
    private val videoPacer = VideoFramePacer()

    /** v1.2.8-test (code 53): WebSocket 경로 적응형 네트워크 모드(평소 1280/80/HIGH, 적체 시에만 일시 저하). */
    private val adaptiveNetwork = AdaptiveNetworkPolicy()

    private var appliedMaxLongSide: Int = AdaptiveNetworkPolicy.BASELINE.maxLongSide
    private var appliedJpegQuality: Int = AdaptiveNetworkPolicy.BASELINE.jpegQuality
    private var appliedVideoIntervalMs: Long = AdaptiveNetworkPolicy.BASELINE.videoIntervalMs

    @Volatile
    private var lastTransportNotice: String = ""

    /** v1.2.8-test (code 61): 현재 전송이 WebRTC(Live Interactions)인지 — WS 잠정 자막 표시 판단용. */
    @Volatile
    private var liveUsingWebRtc: Boolean = false

    /** v1.2.8-test (code 61): 수동 정지 후 서버의 남은 출력(오디오·전사·도구)을 폐기하는 중인지. */
    @Volatile
    private var suppressServerOutput: Boolean = false
    private val suppressTimeoutRunnable = Runnable { suppressServerOutput = false }

    /** v1.2.8-test (code 61): 무응답(사일런트 스톨) 단계 타이머 — 마지막 사용자 전사 기준 900/3000/7500ms. */
    private val thinkingRunnable = Runnable { applyStallActivity(AgentActivityState.THINKING) }
    private val thinkingSlowRunnable = Runnable { applyStallActivity(AgentActivityState.THINKING_SLOW) }
    private val waitingServerRunnable = Runnable { applyStallActivity(AgentActivityState.WAITING_SERVER) }

    /** v1.2.8-test (code 61): 확정 델타 없이 끊긴 잔정 발화가 화면에 고착되지 않도록 4초 뒤 자동 만료. */
    private val interimExpireRunnable = Runnable {
        try {
            if (AgentState.userInterim.value.isNotEmpty() || AgentState.userProvisional.value) {
                // v1.2.8-test (code 61): 4초 안에 확정 응답이 없으면 잔정 슬롯·잔정 표시를 둘 다 내린다.
                AgentState.clearInterim()
                overlay.updateTranscript(AgentState.turns.value)
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.8-test (code 61): 이번 사용자 턴에서 모델이 이미 응답(오디오·전사·툴·턴)을 시작했는지. */
    @Volatile
    private var modelRespondedInTurn: Boolean = false

    /** v1.2.9-test (code 65): 모델 자기 대기 멘트(필러) 무한 루프 감지 워치독 — 순수 Kotlin. */
    private val fillerWatchdog = FillerLoopWatchdog()

    /** v1.2.9-test (code 71): 행동 요청 턴의 사전 예고·중간 중계(오디오·전사)를 붙잡는 상한 게이트. */
    private val speechGate = PreToolSpeechGate()

    /** v1.2.9-test (code 71): "예고만 하고 멈춘 턴" 1회 넛지 정책. */
    private val actionStallNudge = ActionStallNudgePolicy()

    /** v1.2.9-test (code 71): 이번 사용자 턴의 toolCall 수 — 넛지 조건(toolCall 0회) 판정용. */
    @Volatile
    private var toolCallsThisUserTurn: Int = 0

    /** v1.2.9-test (code 71): 이번 사용자 턴의 원시 모델 출력 전사(넛지 판정용, 최대 400자). */
    private val userTurnOutputTranscript = StringBuilder()

    /** v1.2.9-test (code 71): 이번 턴에 CompletionClaimGuard 정정이 발행됐는지(넛지와 상호 배타). */
    @Volatile
    private var claimCorrectionIssuedThisTurn: Boolean = false

    /** v1.2.9-test (code 71): 예고-멈춤 넛지 보류 여부·시각. */
    @Volatile
    private var pendingStallNudge: Boolean = false
    @Volatile
    private var pendingStallNudgeAt: Long = 0L

    /** v1.2.10 (code 73): 보낼 넛지 문구(Intent-Only / Unfinished-Work) — 예약 시점에 결정해 둔다. */
    @Volatile
    private var pendingStallNudgeText: String = ""

    /** v1.2.10 (code 73): 이번 턴에 사용자 바지인·수동 정지가 있었다(Gemini R2 P1-2 — 인터럽트된 턴엔 넛지 금지). */
    @Volatile
    private var userInterruptedThisTurn: Boolean = false
    private val stallNudgeFlushRunnable = Runnable { flushPendingStallNudge() }

    /** v1.2.9-test (code 71): HOLDING 중 다음 청크가 없어도 1100ms 상한에 풀리게 하는 서비스 측 타이머 플래그. */
    @Volatile
    private var speechGateHoldTimerScheduled: Boolean = false

    /** v1.2.9-test (code 71 Round 2 P1-1): 타이머 예약 시점의 게이트 세대 토큰 — 낡은 콜백 무시용. */
    @Volatile
    private var speechGateHoldToken: Long = 0L

    /** v1.2.9-test (code 71 Round 2 P1-3): 예고-멈춤 넛지 세대 토큰 — 새 발화·인터럽트·리셋 시 증가. */
    @Volatile
    private var stallNudgeEpoch: Long = 0L
    @Volatile
    private var stallNudgeToken: Long = 0L

    private val speechGateHoldTimeoutRunnable: Runnable = Runnable {
        speechGateHoldTimerScheduled = false
        if (running) {
            try {
                if (speechGate.holdEpoch == speechGateHoldToken) {
                    speechGate.poll(SystemClock.uptimeMillis())
                    drainSpeechGateFlush()
                }
                if (speechGate.isHolding) {
                    // 아직 상한 미달이면 50ms 뒤 다시 확인한다(연속 예약 없음).
                    speechGateHoldTimerScheduled = true
                    speechGateHoldToken = speechGate.holdEpoch
                    mainHandler.removeCallbacks(speechGateHoldTimeoutRunnable)
                    mainHandler.postDelayed(speechGateHoldTimeoutRunnable, 50L)
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** v1.2.9-test (code 65): interactionStatus=IN_PROGRESS(배경 추론 모드의 중간 발화 세그먼트) 보류 중인지. */
    @Volatile
    private var interactionInProgress: Boolean = false

    /** v1.2.9-test (code 65): IN_PROGRESS 보류 후 이 시간 동안 새 출력·도구 호출이 없으면 강제로 턴을 닫는다. */
    private val interactionInProgressRunnable = Runnable {
        if (!running) return@Runnable
        if (interactionInProgress) {
            Log.w(TAG, "interactionStatus IN_PROGRESS safety timeout (${INTERACTION_IN_PROGRESS_TIMEOUT_MS}ms) — force-finalize turn")
            interactionInProgress = false
            handleModelTurnComplete("IDLE")
        }
    }

    /** v1.2.9-test (code 65): 채팅(realtimeInput.text) 전송 뒤 아직 서버 출력이 없을 때 clientContent 로 1회 폴백할 텍스트. */
    @Volatile
    private var pendingChatText: String = ""

    /** v1.2.9-test (code 65): realtimeInput.text 로 채팅을 보낸 uptimeMillis — 직후 400ms 안의 빈 turnComplete 는 이전 턴 잔여로 본다. */
    @Volatile
    private var pendingChatSentAt: Long = 0L

    /** v1.2.9-test (code 65): 채팅 텍스트가 3초 안에 응답을 못 받으면 clientContent(turnComplete=true)로 1회 재요청. */
    private val chatFallbackRunnable = Runnable {
        val t = pendingChatText
        if (!running || t.isEmpty()) return@Runnable
        if (modelRespondedInTurn) {
            pendingChatText = ""
            return@Runnable
        }
        pendingChatText = ""
        try {
            val ok = liveClient?.sendClientContent(t, turnComplete = true) ?: false
            Log.i(TAG, "chat text got no response in ${CHAT_TEXT_FALLBACK_MS}ms → clientContent fallback sent=$ok")
            if (ok) {
                AgentState.addToolLog(L.t("채팅 응답 재요청", "Retried chat request"))
                // v1.2.9-test (code 65): 폴백 직후 정기 화면 프레임이 clientContent 와 곧바로 인터리빙되지 않게 일시정지를 연장한다.
                chatTurnVideoPauseUntil = SystemClock.elapsedRealtime() + CHAT_VIDEO_PAUSE_MS
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.9-test (code 65): 채팅 턴의 첫 서버 반응까지 정기 화면 프레임 전송을 잠시 멈춘다(경과 시각, elapsedRealtime). */
    @Volatile
    private var chatTurnVideoPauseUntil: Long = 0L

    /** v1.2.9-test (code 65): 필러 루프 억제를 시작한 uptimeMillis — 0 이면 해당 없음. */
    @Volatile
    private var fillerSuppressedAt: Long = 0L

    /** v1.2.9-test (code 65): 필러 루프 억제 뒤 클린 재연결 에스컬레이션을 이미 예약했는지. */
    @Volatile
    private var fillerReconnectScheduled: Boolean = false

    private val fillerEscalationRunnable = Runnable {
        if (!running) return@Runnable
        val since = fillerSuppressedAt
        if (since <= 0L || !suppressServerOutput) return@Runnable
        if (SystemClock.uptimeMillis() - since < FILLER_ESCALATE_MS) return@Runnable
        if (fillerReconnectScheduled) return@Runnable
        fillerReconnectScheduled = true
        Log.w(TAG, "server kept streaming after filler-loop suppression — clean reconnect (no resumption)")
        cleanReconnectAfterFillerLoop()
    }

    private val listeningStatusRestoreRunnable = Runnable {
        if (running && currentToolName == null && !modelGenerating) {
            updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
        }
    }

    /** v1.2.8-test (code 61): 배치 진행 문구 상단 알림 스로틀(최소 1000ms 간격). */
    @Volatile
    private var lastProgressNotifyAt: Long = 0L

    /** v1.2.7 (code 45): 마지막으로 캡처된 화면 JPEG — 재연결 직후 전송· 진단용. */
    @Volatile
    private var lastFrameJpeg: ByteArray? = null

    @Volatile
    private var lastFrameCw: Int = 0

    @Volatile
    private var lastFrameCh: Int = 0

    /** v1.2.7 (code 45): 도구 실행 직후 캡처한 화면 스크린샷 — 다음 toolResponse 에 원자 첨부한다. */
    @Volatile
    private var pendingToolScreenshot: ByteArray? = null

    @Volatile
    private var pendingToolScreenshotAt: Long = 0L

    /** v1.2.7-test (code 50): pendingToolScreenshot 이 획득된 시점의 화면 상태 키(옛 캐시 프레임 검출용). */
    @Volatile
    private var pendingToolScreenshotStateKey: String = ""

    /** v1.2.7-test (code 50): pendingToolScreenshot 이 캐시 폴백이었는지. */
    @Volatile
    private var pendingToolScreenshotFromCache: Boolean = false

    /**
     * v1.2.8-test (code 59) #1: 도구 직후 캡처한 **Bitmap** — SoM 배지를 그린 뒤 JPEG 1회만 인코딩한다
     * (이중 압축 제거). 일부 캡처러가 Bitmap 을 못 주면 pendingToolScreenshot(JPEG) 로 폴백한다.
     */
    @Volatile
    private var pendingToolBitmap: Bitmap? = null

    @Volatile
    private var pendingToolBitmapAt: Long = 0L

    @Volatile
    private var pendingToolBitmapCw: Int = 0

    @Volatile
    private var pendingToolBitmapCh: Int = 0

    /** v1.2.7-test (code 50): 최근 탭·도구 로그 링 버퍼(최대 10건) — 진단 카드 "복사" 버튼용. */
    private val tapLog = com.skyagent.app.tools.TapDiagnosticLog(com.skyagent.app.tools.TapDiagnosticLog.DEFAULT_CAPACITY)

    @Volatile
    private var tapLogAtMs: Long = 0L

    /**
     * v1.2.7-test (code 48): 배지(SoM)가 그려진 toolResponse 를 보낸 시각.
     * 직후 잠깐(1.5초)은 배지 없는 정기 스트리밍 프레임을 보내지 않아 모델이 최신 무배지 화면에
     * 이전 번호표를 투사해 엉뚱한 tap_id 를 고르는 일을 막는다(toolResponse 의 배지 스크린샷이 최신).
     */
    @Volatile
    private var lastUiElementsResponseAt: Long = 0L

    /** v1.2.7 (code 45): 실기기 진단 지표. */
    @Volatile
    private var framesSentTotal: Long = 0L

    @Volatile
    private var lastFrameSendAt: Long = 0L

    @Volatile
    private var lastFrameSendReason: String = "-"

    @Volatile
    private var lastFrameSkipReason: String = "-"

    @Volatile
    private var lastFrameSentBytes: Int = 0

    // v1.2.10-test (code 75, Gemini Round 1 P0): 쿨다운·일시정지로 거절된 최신 프레임 1장을 보관하는 슬롯과 재전송 예약.
    private val pendingVideoSlot = PendingVideoFrame()
    private val videoSendLock = Any()
    private val videoResendRunnable = Runnable { flushPendingVideoFrame() }

    @Volatile
    private var framesRateLimitedTotal: Long = 0L

    @Volatile
    private var pendingResendsSentTotal: Long = 0L

    @Volatile
    private var dilemmaQuestionFlushedTotal: Long = 0L

    @Volatile
    private var dilemmaQuestionPlusActionToolTotal: Long = 0L

    @Volatile
    private var lastToolDiag: String = "-"

    @Volatile
    private var lastInputDiag: String = ""

    /** v1.2.8 (code 46): 마지막 도구의 단계별 ms 계측 요약(action/settle/capture/SoM/total). */
    @Volatile
    private var lastPerfDiag: String = ""

    /** v1.2.7-test (code 49): 진단 카드용 최근 탭 1줄 — "(x,y)→(x,y) 요소라벨(id) [snap]". */
    @Volatile
    private var lastTapDiag: String = ""

    /** v1.2.6: 소켓이 준비되지 않았을 때 잃어버린 toolResponse 를 재연결 직후 다시 보낸다. */
    private data class PendingToolResponse(
        val id: String,
        val name: String,
        val response: JSONObject,
        val atMs: Long,
        /** v1.2.7 (code 45): 도구 직후 화면 스크린샷 — 재전송 때도 parts.inlineData 로 함께 보낸다. */
        val screenshot: ByteArray? = null
    )

    private val pendingToolResponses = ArrayList<PendingToolResponse>()
    private val pendingToolLock = Any()

    /** v1.2.6: 모델이 현재 세그먼트를 생성 중인지 (GoAway 유휴 재연결 판정). */
    @Volatile
    private var modelGenerating: Boolean = false

    /** v1.2.6: GoAway 를 받았지만 아직 재연결하지 않은 상태. */
    @Volatile
    private var pendingGoAwayReconnect: Boolean = false

    @Volatile
    private var goAwayDeadlineAt: Long = 0L

    /** v1.2.6: outputTranscription 중복 조각 방지. */
    private var lastOutputDelta: String = ""
    private var lastOutputDeltaAt: Long = 0L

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
    private var reconnectNoticeShown: Boolean = false

    /** v1.1.11: 이번 실행에서 할당량 초과로 확인된 모델들 — 자동 전환 시 아직 시도하지 않은 모델을 고른다. */
    private val exhaustedModels = LinkedHashSet<String>()

    /** v1.1.11: 모든 프리셋 모델이 할당량 초과로 실패해 더 이상 재연결하지 않는 상태(무한 루프 방지) */
    @Volatile
    private var quotaExhaustedAll: Boolean = false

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
    /** v1.2.10-test (code 76): 마지막 도구 호출 이후 모델이 오디오를 냈는가 — 빈 전사 넛지(Mode B) 오발동 방지. */
    @Volatile
    private var modelSpokeAudioSinceLastTool: Boolean = false
    /** v1.2.10-test (code 76, Gemini Round 2 P1-1): 마이크에서 마지막으로 사용자 음성급 RMS 가 잡힌 uptimeMillis. */
    @Volatile
    private var lastMicSpeechMarkAt: Long = 0L

    // ---- v1.2.0: 세션 끊김 없이 이어가기 (컨텍스트 압축 + 세션 재개 핸들)
    /** 서버가 sessionResumptionUpdate 로 준 최신 재개 핸들. 재연결 시 setup.sessionResumption.handle 로 보낸다. */
    @Volatile
    private var resumptionHandle: String = ""
    /** setup 에 contextWindowCompression(slidingWindow) 을 포함할지. setup 거부 시 한 번 끄고 재연결한다. */
    @Volatile
    private var contextCompressionEnabled: Boolean = true
    /** v1.2.6: 도구 선언에 behavior:BLOCKING 을 포함할지. setup 거부 시 한 번 끄고 재연결한다. */
    @Volatile
    private var blockingFunctionsEnabled: Boolean = true
    @Volatile
    private var blockingFallbackTried: Boolean = false
    /** v1.2.7 (code 45): realtimeInputConfig.turnCoverage 명시 포함 여부 — setup 거부 시 한 번 끄고 재연결한다. */
    @Volatile
    private var turnCoverageEnabled: Boolean = true
    @Volatile
    private var turnCoverageFallbackTried: Boolean = false
    @Volatile
    private var compressionFallbackTried: Boolean = false
    @Volatile
    private var resumptionFallbackTried: Boolean = false
    /** v1.2.3: inputAudioTranscription 튜닝(언어 힌트·고유 명사 어휘) 포함 여부 — setup 거부 시 한 번 끄고 재연결한다. */
    @Volatile
    private var recognitionTuningEnabled: Boolean = true
    @Volatile
    private var recognitionFallbackTried: Boolean = false
    /** 이번 연결 시도가 저장된 재개 핸들을 싣고 시작됐는지 */
    @Volatile
    private var connectingWithHandle: Boolean = false
    /** WebSocket 이 열려 setup 을 보낸 뒤인지 (setup 거부와 단순 네트워크 단절을 가른다) */
    @Volatile
    private var liveSocketOpened: Boolean = false
    /** 핸들이 거부·만료되어 새 세션으로 폴백했을 때 setupComplete 뒤에 보여 줄 안내 */
    @Volatile
    private var pendingFreshSessionNotice: Boolean = false
    /**
     * v1.2.9-test (code 69): 마지막 새 사용자 턴 시각(elapsedRealtime).
     * 장시간 유휴 뒤 재연결에서는 이전 대화 컨텍스트(오래된 대상·도구 흔적)를 끊고 새 세션으로 시작한다.
     */
    @Volatile
    private var lastUserTurnAtElapsed: Long = 0L
    /**
     * v1.2.9-test (code 69.1 — Gemini Round 2 P0-3): 이번 사용자 발화 이후 유휴 회전을 이미 한 번 했는지.
     * 이게 없으면 15분 유휴 이후 GoAway 재연결이 올 때마다 매번 빈 세션을 또 회전시키고 안내를 반복한다.
     */
    @Volatile
    private var rotatedSinceLastUserTurn: Boolean = false
    /** goAway 를 받아 미리 재연결을 예약했는지 */
    @Volatile
    private var goAwayHandoffScheduled: Boolean = false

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

    /** v1.2.6: GoAway 뒤 유휴 상태가 될 때까지 재연결을 미루며 주기적으로 확인한다. */
    private val goAwayCheckRunnable = Runnable {
        maybeRunPendingGoAway()
    }

    /** v1.2.8-test (code 54): 하단 배지 연결 상태(순수 정책 ConnectionBadgePolicy 로 전이). */
    @Volatile
    private var connectionBadgeState: ConnectionBadgeState = ConnectionBadgeState.CONNECTING

    /** v1.2.8-test (code 54): 최종 연결 실패 배지("연결 실패")를 2초 보여 준 뒤 세션을 정리하는 러닝. */
    private val failStopRunnable = Runnable {
        if (running) {
            Log.i(TAG, "connection failed badge elapsed — stopping session")
            stopAgent()
        }
    }

    override fun onCreate() {
        super.onCreate()
        overlay = OverlayController(
            context = this,
            isPlaybackActive = { (audioPlayer?.isActive() ?: false) || currentToolName != null },
            // v1.0.5: 하단 AI 배지 문구(Gemini/ChatGPT/Claude)를 현재 모델 ID로 판별한다.
            modelNameProvider = { badgeModelName() },
            // v1.1.7: 배지를 눌러 연 오버레이 채팅 입력창에서 전송한 메시지를 Gemini Live로 보낸다.
            onChatMessage = { text -> sendChatMessage(text) }
        )
        // v1.2.8-test (code 61): 배지 우측 정지 버튼(■) → 진행 중인 묶음 작업·발화를 즉시 중단.
        overlay.onStopRequested = { manualBargeIn() }
        // v1.2.9-test (code 67): 화면 꺼짐/켜짐에 따라 오버레이 모션 프레임 루프를 중지/재개한다.
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenStateReceiver, filter)
            screenReceiverRegistered = true
        } catch (_: Throwable) {
        }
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
            AgentState.recordCrash(L.t("서비스 시작 오류", "Service start error"), t)
            try {
                updateStatus(
                    L.t("시작 오류: ${t.message ?: t.javaClass.simpleName}", "Start error: ${t.message ?: t.javaClass.simpleName}"),
                    COLOR_RED
                )
                stopAgent()
            } catch (_: Throwable) {
            }
            return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        if (running) stopAgent()
        try {
            if (screenReceiverRegistered) {
                unregisterReceiver(screenStateReceiver)
                screenReceiverRegistered = false
            }
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private var screenReceiverRegistered: Boolean = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> overlay.setScreenInteractive(false)
                    Intent.ACTION_SCREEN_ON -> overlay.setScreenInteractive(true)
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** 세션이 실행 중인지 */
    val isSessionRunning: Boolean
        get() = running

    // ---------------------------------------------------------------- 세션 시작

    private fun startAgent(resultCode: Int, data: Intent?) {
        if (running) return

        val settings = SecureSettings(this)
        apiKey = settings.apiKey.trim()
        modelId = settings.modelId
        AgentState.activeModel.value = modelId
        val projCode = resultCode
        val projData = data
        val hasProjection = projCode != 0 && projData != null
        // v1.2.8-test (code 59): 조기 반환 경로에서도 startForeground() 를 먼저 거쳐
        // startForegroundService() 계약(ForegroundServiceDidNotStartInTimeException)을 지킨다.
        val micOnlyFgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        if (apiKey.isBlank()) {
            Log.e(TAG, "Missing API key")
            AgentState.recordErrorMessage(
                L.t("시작", "Start"),
                L.t(
                    "Gemini API 키가 비어 있어요. 앱에서 API 키를 입력하고 저장해 주세요.",
                    "The Gemini API key is empty. Enter and save it in the app."
                )
            )
            stopSelfAfterForeground(micOnlyFgType)
            return
        }
        if (!hasProjection) {
            updateStatus(L.t("화면 공유 권한을 받지 못했어요", "Screen sharing permission was not granted"), COLOR_RED)
            stopSelfAfterForeground(micOnlyFgType)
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
            stopSelf()
            return
        }

        running = true
        exhaustedModels.clear()
        quotaExhaustedAll = false
        reconnectAttempts = 0
        thinkingFallbackTried = false
        liveSetupCompleted = false
        live1011FallbackTried = false
        liveGotResponse = false
        liveConnectStartedAt = 0L
        reconnectNoticeShown = false
        // v1.2.0: 세션 재개 상태 초기화
        resumptionHandle = ""
        // v1.2.9-test (code 69): 유휴 판정 기준 초기화
        lastUserTurnAtElapsed = 0L
        rotatedSinceLastUserTurn = false
        contextCompressionEnabled = true
        compressionFallbackTried = false
        resumptionFallbackTried = false
        // v1.2.3: 음성 인식 튜닝 기본 켜짐
        recognitionTuningEnabled = true
        recognitionFallbackTried = false
        // v1.2.6: 도구 BLOCKING 선언·턴/프레임/에코 필터 상태 초기화
        blockingFunctionsEnabled = true
        blockingFallbackTried = false
        // v1.2.7 (code 45): turnCoverage 명시 기본 켜짐 + 프레임 페이서·진단 상태 초기화
        turnCoverageEnabled = true
        turnCoverageFallbackTried = false
        selfHeardFilter.reset()
        userTurnTracker.reset()
        frameRevision = 0L
        lastFrameDigest = 0L
        lastSentFrameDigest = 0L
        hasFrameDigest = false
        lastUiElementsResponseAt = 0L
        videoPacer.onNewSession()
        clearPendingVideoFrame()
        framesRateLimitedTotal = 0L
        pendingResendsSentTotal = 0L
        dilemmaQuestionFlushedTotal = 0L
        dilemmaQuestionPlusActionToolTotal = 0L
        lastFrameJpeg = null
        lastFrameCw = 0
        lastFrameCh = 0
        pendingToolScreenshot = null
        clearPendingToolBitmap()
        pendingToolScreenshotAt = 0L
        pendingToolScreenshotStateKey = ""
        pendingToolScreenshotFromCache = false
        framesSentTotal = 0L
        lastFrameSendAt = 0L
        lastFrameSendReason = "-"
        lastFrameSkipReason = "-"
        lastFrameSentBytes = 0
        lastToolDiag = "-"
        lastInputDiag = ""
        lastPerfDiag = ""
        lastTapDiag = ""
        AgentState.setDiagnostics("")
        modelGenerating = false
        pendingGoAwayReconnect = false
        goAwayDeadlineAt = 0L
        lastOutputDelta = ""
        lastOutputDeltaAt = 0L
        synchronized(pendingToolLock) { pendingToolResponses.clear() }
        connectingWithHandle = false
        liveSocketOpened = false
        pendingFreshSessionNotice = false
        goAwayHandoffScheduled = false
        instance = this
        AgentState.running.value = true
        AgentState.muted.value = false
        AgentState.screenCaptureActive.value = false
        AgentState.resetTranscript()
        // v1.2.8-test (code 54): 핸드셰이크(setupComplete)를 기다리지 않고 글로우 테두리 + 하단 "연결 중" 배지를
        // 메인 스레드에서 즉시 붙인다. 무거운 구성요소 초기화·소켓 연결은 첫 프레임을 그린 뒤 시작한다.
        mainHandler.removeCallbacks(failStopRunnable)
        connectionBadgeState = ConnectionBadgePolicy.transition(connectionBadgeState, ConnectionBadgeEvent.SESSION_START)
        overlay.showNow(connectionBadgeState)
        overlay.updateTranscript(emptyList())
        overlay.setMuted(false)
        // v1.2.8-test (code 61): 자막 표시 설정·활동 상태 초기화·수동 정지 억제 해제.
        try {
            overlay.setCaptionsEnabled(SecureSettings(this).captionsEnabled)
            overlay.updateActivityState(AgentActivityState.LISTENING)
            suppressServerOutput = false
            mainHandler.removeCallbacks(suppressTimeoutRunnable)
            cancelStallTimers()
        } catch (_: Throwable) {
        }
        // WebRTC 모델이면 네이티브 라이브러리를 미리 데워 둔다(백그라운드, 실패해도 무시).
        if (LiveTransportPolicy.supportsWebRtc(modelId)) {
            try {
                Thread({ LiveInteractionsWebRtcClient.warmUp(applicationContext) }, "SkyWebRtcWarmUp").apply {
                    isDaemon = true
                    start()
                }
            } catch (_: Throwable) {
            }
        }

        mainHandler.postDelayed({
            if (!running) return@postDelayed
            try {
                startSessionComponents(projCode, projData, hasProjection)
            } catch (t: Throwable) {
                Log.e(TAG, "startAgent failed", t)
                AgentState.recordCrash(L.t("시작 중 오류", "Error while starting"), t)
                try {
                    updateStatus(
                        L.t("시작 중 오류: ${t.message ?: t.javaClass.simpleName}", "Error while starting: ${t.message ?: t.javaClass.simpleName}"),
                        COLOR_RED
                    )
                } catch (_: Throwable) {
                }
                stopAgent()
            }
        }, OVERLAY_FIRST_FRAME_DELAY_MS)
    }

    /**
     * v1.2.8-test (code 59) #5: AI 제스처 경로가 배지·채팅창 창과 겹치는지(오버레이 위임).
     * null = 아직 모름(호출자는 안전하게 패스스루를 토글).
     */
    fun overlapsBadgeWindow(left: Float, top: Float, right: Float, bottom: Float): Boolean? = try {
        overlay.overlapsBadgeWindow(left, top, right, bottom)
    } catch (_: Throwable) {
        null
    }

    /**
     * v1.2.8-test (code 59): startForegroundService() 로 시작된 서비스의 조기 반환용 —
     * 최소한 startForeground() 를 한 번 거친 뒤 포그라운드 해제하며 종료한다(계약 위반 크래시 방지).
     */
    private fun stopSelfAfterForeground(fgType: Int) {
        try {
            startForegroundSafely(fgType)
        } catch (_: Throwable) {
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    /**
     * 포그라운드 승격. 커스텀 RemoteViews 알림이 실패하면 커스텀 뷰 없는 기본 알림으로 한 번 더 시도해
     * startForeground 자체가 절대 앱을 죽이지 않게 한다.
     */
    private fun startForegroundSafely(fgType: Int): Boolean {
        val custom = try {
            buildNotification(L.t("세션 준비 중…", "Preparing session…"))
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
                buildSimpleNotification(L.t("세션 준비 중…", "Preparing session…")),
                fgType
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground(simple notification) failed", t)
            AgentState.recordCrash(L.t("포그라운드 시작 실패", "Foreground start failed"), t)
            try {
                updateStatus(
                    L.t("포그라운드 시작 실패: ${t.message ?: ""}", "Foreground start failed: ${t.message ?: ""}"),
                    COLOR_RED
                )
            } catch (_: Throwable) {
            }
            false
        }
    }

    /** 포그라운드 승격 뒤 세션 구성요소(MediaProjection·오디오·화면 캡처·Live 연결)를 차례로 시작한다. */
    private fun startSessionComponents(resultCode: Int, data: Intent?, withProjection: Boolean) {
        val hasProjection = withProjection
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
            if (projection == null) {
                updateStatus(L.t("화면 공유 권한을 받지 못했어요", "Screen sharing permission was not granted"), COLOR_RED)
                stopAgent()
                return
            }
        }
        val activeProjection = if (hasProjection) projection else null
        if (activeProjection != null) {
            mediaProjection = activeProjection
            activeProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped")
                    if (running) {
                        updateStatus(L.t("화면 공유가 종료됐어요", "Screen sharing ended"), COLOR_ORANGE)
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
        // v1.2.2: 좌표 매핑 기준 초기화 — 전체 화면 공유(원점 0,0, 영역 = 디스플레이 전체)
        CoordinateSpace.update(
            CoordinateSpace.Mapping(
                displayW = sw, displayH = sh,
                originX = 0, originY = 0,
                regionW = sw, regionH = sh,
                fullDisplay = true, reliable = true
            )
        )
        // v1.2.0: setup 메시지에 contextWindowCompression(slidingWindow) + sessionResumption 포함
        rebuildSetupMessage()
        Log.i(TAG, "Screen ${sw}x${sh} capture ${capW}x${capH} dpi=$densityDpi model=$modelId")

        // 3) Live API 연결을 먼저 시작한다(v1.2.8-test code 54): 소켓/WebRTC 협상은 백그라운드 스레드·OkHttp 가
        //    처리하므로 오디오·화면 캡처 초기화와 병렬로 진행된다. 연결 상태 배지는 "연결 중" 유지.
        mainHandler.removeCallbacks(failStopRunnable)
        applyBadgeEvent(ConnectionBadgeEvent.SESSION_START)
        updateStatus(L.t("연결 중…", "Connecting…"), COLOR_YELLOW)
        // 3-1) 도구 실행기 — 연결 전에 준비해 둔다(도착한 toolCall 을 놓치지 않는다).
        toolExecutor = ToolExecutor(
            onToolResult = { id, name, response -> sendOrQueueToolResponse(id, name, response) },
            onToolStarted = { name ->
                currentToolName = name
                // v1.2.7 (code 45): 새 도구가 시작되면 이전 도구 화면 스크린샷은 스테일이므로 버린다.
                pendingToolScreenshot = null
                clearPendingToolBitmap()
                lastToolDiag = L.t("$name 실행 중", "$name running")
                refreshDiagnostics()
                // v1.2.8-test (code 61): 내부 도구 이름 대신 사람 말 진행 문구("누르는 중" 등)를 상태·배지·알림에 보여 준다.
                cancelStallTimers()
                AgentState.clearInterim()
                val label = ToolStatusLabelPolicy.label(name, L.isKo)
                overlay.setExecutingLabel(label)
                updateStatus(label, COLOR_BLUE)
            },
            onToolFinished = { name, summary ->
                if (currentToolName == name) currentToolName = null
                lastToolDiag = "$name → ${summary.take(60)}"
                refreshDiagnostics()
                AgentState.addToolLog("$name → $summary")
                noteMemoryToolFinished(name, summary)
                if (running) {
                    setActivity(AgentActivityState.LISTENING)
                    updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
                    // v1.2.8-test (code 61): 도구가 끝난 뒤 서버가 다음 도구를 고르는 틈에도 무응답 안내 타이머를 새로 건다.
                    if (currentToolName == null) restartStallTimers()
                }
                maybeRunPendingGoAway()
            },
            // v1.2.8-test (code 61): 배치 스텝 진행 — 배지는 즉시, 상단 알림은 1초 스로틀.
            onToolProgress = { step, total, name ->
                if (running) {
                    val text = ToolStatusLabelPolicy.batchLabel(step, total, name, L.isKo)
                    lastToolDiag = text
                    overlay.setExecutingLabel(text)
                    AgentState.status.value = text
                    overlay.updateStatus(text, COLOR_BLUE)
                    refreshNotificationThrottled(force = false)
                }
            },
            // v1.0.5: 도구 실행 후 최신 화면 1장을 먼저 보내고 나서 toolResponse를 보낸다.
            onFreshFrame = { sendFreshScreenFrame() },
            frameRevisionProvider = { frameRevision },
            // v1.2.7 (code 45): 도구 후 화면 안정화 대기 중 즉시 1장 캡처해 frameRevision 을 갱신한다.
            probeScreen = { probeScreenCapture() },
            // v1.2.7-test (code 50): fresh 프레임이 획득된 시점의 화면 상태 키(캐시 폴백 검출).
            freshFrameStateKeyProvider = { pendingToolScreenshotStateKey },
            // v1.2.6: 접근성 UI 이벤트 시각(uptimeMillis) — 이벤트 기반 화면 안정화(150ms 무변화) 판정용.
            lastUiEventProvider = { SkyAccessibilityService.instance?.lastUiEventAt() ?: 0L },
            // v1.2.6 (code 47): open_app 스플래시/로딩 과도기 판정 — 상호작용 요소가 준비됐는지.
            openAppContentReady = {
                val svc = SkyAccessibilityService.instance
                if (svc == null) true else ScreenSettlePolicy.openAppContentReady(svc.interactiveElementCount())
            },
            // v1.2.8-test (code 59) #6: 40ms 폴링 대신 접근성 이벤트 푸시로 즉시 깨운다.
            awaitUiEvent = { baselineUptime, timeoutMs ->
                try {
                    SkyAccessibilityService.instance?.awaitUiEventAfter(baselineUptime, timeoutMs) ?: 0L
                } catch (_: Throwable) {
                    0L
                }
            },
            // v1.2.10-test (code 77): 목표·맥락·턴 상태 변경 시 메인 화면 목표 카드·진단 저널에 반영한다.
            onContextChanged = { publishContext() }
        )

        connectLive()

        // 4) 오디오 출력(24kHz PCM) — Gemini Live 전용
        //    v1.0.2: AudioManager의 통화 모드(MODE_IN_COMMUNICATION·setCommunicationDevice·isSpeakerphoneOn 등)를
        //    전혀 건드리지 않는다(MODE_NORMAL 유지). AudioPlayer는 USAGE_MEDIA/CONTENT_TYPE_SPEECH로 재생해
        //    시스템이 '전화 통화 중'으로 표시하지 않고 통화 대역폭(협대역) 제한도 없다.
        val player = AudioPlayer()
        audioPlayer = player
        if (!player.start()) {
            updateStatus(L.t("오디오 출력 초기화 실패", "Failed to initialize audio output"), COLOR_RED)
            stopAgent()
            return
        }

        // 5) 마이크 입력 (16kHz PCM) + 실시간 오디오 라우터
        //    v1.2.8-test (code 53): WebRTC 경로에서는 WebRTC ADM 이 마이크를 맡으므로 이 경로를 잠시 멈추고,
        //    WebSocket 경로(직행·폴백)에서는 [ensureAudioInput] 이 켠다.
        if (!ensureAudioInput()) {
            updateStatus(L.t("마이크를 열지 못했어요", "Couldn't open the microphone"), COLOR_RED)
            stopAgent()
            return
        }

        // 6) 화면 캡처 (1 FPS, 비율 유지 JPEG) — 화면 공유 동의가 있을 때만
        if (activeProjection != null) {
            if (startScreenCapturer(activeProjection, sw, sh, densityDpi) == null) {
                updateStatus(L.t("화면 캡처를 시작하지 못했어요", "Couldn't start screen capture"), COLOR_RED)
                stopAgent()
                return
            }
            // v1.2.8-test (code 53): Android 14+ 에서는 HUD 가 찍히지 않는 창 단위 캡처(takeScreenshotOfWindow)를
            // 우선 시도하고, 실패·미지원(API 26~33)·비전체화면 창이면 MediaProjection 으로 자동 폴백한다.
            startWindowCapturerIfAvailable()
            // v1.2.8-test (code 54): 캡처 준비보다 먼저 연결을 시작하므로, 이미 setupComplete 가 왔으면 상태를 갱신한다.
            if (liveSetupCompleted && running) {
                updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
            }
        } else {
            AgentState.screenCaptureActive.value = false
            AgentState.addToolLog(L.t("화면 캡처 없이 시작 (음성 + 접근성)", "Started without screen capture (voice + accessibility)"))
        }

    }

    /**
     * v1.2.10-test (code 77): 목표·맥락을 UI(AgentState.goalText/goalStatus)와 진단 저널에 반영한다.
     *  - 상태 코드: EXECUTING / AWAITING_CLARIFY / AWAITING_CONFIRM / INTERRUPTED / DONE(방금 완료) / "".
     *  - 값이 바뀔 때만 상태 플로우를 갱신한다(AgentState.setGoalContext).
     */
    private fun publishContext() {
        try {
            val summary = toolExecutor?.contextSummary().orEmpty()
            val goal = summary.substringBefore('|')
            val code = summary.substringAfter('|', "")
            val label = when (code) {
                "EXECUTING" -> L.t("실행 중", "Running")
                "AWAITING_CLARIFY" -> L.t("질문 답변 대기", "Waiting for answer")
                "AWAITING_CONFIRM" -> L.t("확인 대기", "Waiting for confirmation")
                "INTERRUPTED" -> L.t("중단됨", "Interrupted")
                "DONE" -> L.t("방금 완료", "Just finished")
                else -> ""
            }
            AgentState.setGoalContext(goal, label)
            DiagnosticJournal.onGoal(goal, label)
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.10-test (code 77): 메인 화면 '맥락 초기화' 1탭 — 진행 중 작업 취소·목표/확인/체크리스트 초기화.
     *  SendAttemptGuard(12초 중복 전송 방어)는 건드리지 않는다.
     */
    fun resetContext(): Boolean {
        if (!running) return false
        return try {
            val pending = toolExecutor?.onManualBargeIn().orEmpty()
            if (pending.isNotEmpty()) {
                val cancelledJson = JSONObject().apply {
                    put("status", "cancelled_by_user")
                    put("reason", "context_reset")
                }
                for ((id, name) in pending) {
                    try {
                        sendOrQueueToolResponse(id, name, cancelledJson)
                    } catch (_: Throwable) {
                    }
                }
            }
            try {
                speechGate.cancel()
            } catch (_: Throwable) {
            }
            val ok = toolExecutor?.resetContext() ?: false
            AgentState.clearInterim()
            publishContext()
            updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
            DiagnosticJournal.onUserTurn(L.t("맥락 초기화 버튼", "Context reset button"), independent = true)
            ok
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * v1.2.8-test (code 53): 서비스의 자체 마이크 입력 경로(AudioStreamer + FullDuplexAudioRouter + BluetoothMicRouter)를
     * 준비한다. 이미 있으면 그대로 두고 true. WebRTC 협상 중에는 멈췄다가 WebSocket 폴백 시 다시 켜는 데도 쓴다.
     */
    /**
     * v1.2.10-test (code 76, Gemini Round 2 P1-1): 마이크 PCM 한 조각에서 사용자 음성급 RMS 를 감지하면
     *  ActionScopeTracker 에 음성 활동을 알린다(지연/부분 전사 레이스에서 toolCall 보류 판정용).
     *  - 모델이 말하거나(에코 우려) 출력을 억제 중일 때는 세지 않는다(왕복 에코로 보류가 발동하지 않게).
     */
    private fun noteMicChunkForSpeechActivity(chunk: ByteArray) {
        try {
            if (modelGenerating || suppressServerOutput) return
            val now = SystemClock.uptimeMillis()
            if (now - lastMicSpeechMarkAt < 150L) return
            var acc = 0.0
            var n = 0
            var i = 0
            while (i + 1 < chunk.size) {
                val v = ((chunk[i + 1].toInt() shl 8) or (chunk[i].toInt() and 0xFF)).toShort().toInt()
                acc += v.toDouble() * v
                n++
                i += 8
            }
            if (n == 0) return
            val rms = kotlin.math.sqrt(acc / n)
            if (rms >= MIC_SPEECH_RMS) {
                lastMicSpeechMarkAt = now
                toolExecutor?.noteUserSpeechActivity()
            }
        } catch (_: Throwable) {
        }
    }

    private fun ensureAudioInput(): Boolean {
        if (audioRouter == null) {
            val router = FullDuplexAudioRouter(
                sendAudio = { chunk -> liveClient?.sendAudio(chunk) },
                isAiSpeaking = { audioPlayer?.isActive() ?: false },
                // v1.1.4: 하드웨어 AEC가 켜져 있으면 에코 게이트를 적용하지 않아 사용자 바지인을
                //         보통 크기 목소리에서도 즉시 서버로 전달한다.
                aecActive = { audioStreamer?.aecEnabled == true },
                // v1.2.6(code 44): 스피커·수화부여도 강제 차단하지 않고 적응형 게이트의 스피커 모드(열림 배수 1.20)로
                //         바지인을 허용한다. 유선/블루투스(A2DP 포함) 이어폰·헤드셋은 1.10 로 더 민감하게 받는다.
                // v1.2.7(code 45): 에코 윈도우 진입 시 audioStreamEnd 를 보내지 않는다 — AI 말 시작 순간
                //         사용자 발화의 앞부분이 서버에서 잘리던 원인. 게이트가 닫힌 동안엔 무음 프레임을 계속 보낸다.
                isSpeakerOutput = { isSpeakerOrBuiltinOutput() },
                // v1.2.9-test (code 64): AI 재생 중인 PCM 의 최근 RMS(재생 레퍼런스)를 에코 게이트에 넘긴다 —
                //  AI 발화 틈새에서 게이트가 바로 열려 스피커에서도 바지인이 통한다. 게이트 열림 판정에만 쓰고 재생은 건드리지 않는다.
                playbackRmsProvider = {
                    try {
                        audioPlayer?.recentPlaybackRms() ?: 0.0
                    } catch (_: Throwable) {
                        0.0
                    }
                }
                // v1.2.8-test (code 60): 발화 종료용 자동 audioStreamEnd(Hybrid VAD)를 중단했다 — 서버 VAD(900ms/LOW)
                //         보다 먼저 턴을 확정해 말이 중간에 끊기던 원인. audioStreamEnd 는 음소거(toggleMute) 때만 보낸다.
            )
            audioRouter = router
            router.start()
        }
        if (btMicRouter == null) {
            // v1.2.7-test (code 52): 블루투스 이어폰이 연결돼 있으면 설정 토글 없이 자동으로
            //  헤드셋 마이크(SCO/BLE)로 라우팅하고, 해제되면 폰 마이크로 원복한다.
            val btRouter = BluetoothMicRouter(applicationContext)
            btRouter.onRouteChanged = { label, routed ->
                try {
                    audioStreamer?.setBluetoothMicMode(routed)
                    refreshDiagnostics()
                    AgentState.addToolLog("🎧 $label")
                } catch (_: Throwable) {
                }
            }
            btMicRouter = btRouter
            btRouter.start()
        }
        if (audioStreamer == null) {
            val streamer = AudioStreamer(
                onAudioChunk = { chunk ->
                    // v1.2.10-test (code 76, Gemini Round 2 P1-1): 지연 전사 보류 창용 로컬 음성 활동 신호.
                    noteMicChunkForSpeechActivity(chunk)
                    audioRouter?.onAudioChunkFromMic(chunk)
                },
                bluetoothMicActive = { btMicRouter?.isRouted == true },
                // v1.2.8-test (code 59): reopen 재시도 소진으로 마이크 읽기를 포기하면 상태를 알린다(먹통 방지).
                onMicStopped = { reason ->
                    try {
                        Log.e(TAG, "microphone input stopped ($reason)")
                        AgentState.addToolLog(L.t("✦ 마이크 입력이 멈췄어요", "✦ Microphone input stopped"))
                        if (running) {
                            updateStatus(L.t("마이크를 다시 열지 못했어요", "Couldn't reopen the microphone"), COLOR_ORANGE)
                        }
                    } catch (_: Throwable) {
                    }
                }
            )
            audioStreamer = streamer
            if (!streamer.start()) {
                audioStreamer = null
                return false
            }
            streamer.setBluetoothMicMode(btMicRouter?.isRouted == true, reopenIfChanged = false)
        }
        return true
    }

    /**
     * v1.2.8-test (code 53): WebRTC 협상/사용 중에는 WebRTC ADM 이 마이크를 열므로 서비스의 자체 AudioRecord 경로를
     * 잠시 멈춰 마이크 중복 점유를 막는다. WebSocket 폴백·복귀 시 [ensureAudioInput] 이 다시 켠다.
     */
    private fun pauseAudioInputForWebRtc() {
        try {
            btMicRouter?.onRouteChanged = null
            btMicRouter?.stop()
        } catch (_: Throwable) {
        }
        btMicRouter = null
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
    }

    /** v1.2.8-test (code 53): DualTransport 가 전송 방식(WebRTC ↔ WebSocket 폴백)을 바꿀 때 호출된다. */
    private fun onLiveTransportChanged(isWebRtc: Boolean, label: String) {
        liveUsingWebRtc = isWebRtc
        try {
            if (isWebRtc) pauseAudioInputForWebRtc() else ensureAudioInput()
        } catch (t: Throwable) {
            Log.w(TAG, "transport audio switch failed", t)
        }
        if (label != lastTransportNotice) {
            lastTransportNotice = label
            try {
                AgentState.addToolLog("🔀 " + L.t("전송: ", "Transport: ") + label)
            } catch (_: Throwable) {
            }
        }
        refreshDiagnostics()
    }

    /** v1.2.8-test (code 53): 송신 적체를 샘플링해 적응형 네트워크 모드를 갱신한다(프레임 전달 때마다). */
    private fun sampleAdaptiveNetwork() {
        val backlog = try {
            liveClient?.sampleBacklogBytes() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        val waitMs = try {
            liveClient?.lastVideoWaitMs() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        adaptiveNetwork.onSample(backlog, waitMs)
        applyAdaptiveNetworkParams(force = false)
    }

    /** 적응형 파라미터가 바뀌면 캡처 인코딩·페이서 간격에 반영한다(기준값 1280px/JPEG80/1100ms 로 복귀 포함). */
    private fun applyAdaptiveNetworkParams(force: Boolean) {
        val params = adaptiveNetwork.params()
        if (!force &&
            params.maxLongSide == appliedMaxLongSide &&
            params.jpegQuality == appliedJpegQuality &&
            params.videoIntervalMs == appliedVideoIntervalMs
        ) return
        appliedMaxLongSide = params.maxLongSide
        appliedJpegQuality = params.jpegQuality
        appliedVideoIntervalMs = params.videoIntervalMs
        try {
            screenCapturer?.setEncoding(params.maxLongSide, params.jpegQuality)
        } catch (_: Throwable) {
        }
        try {
            videoPacer.setMinIntervalMs(params.videoIntervalMs)
        } catch (_: Throwable) {
        }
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
        // v1.2.7 (code 45): 긴 변 1280px · JPEG 80 — 업링크 병목으로 오디오 PCM 전송이 밀리는 것을 막는다.
        val capturer = ScreenCapturer(
            mediaProjection = projection,
            initialWidth = sw,
            initialHeight = sh,
            densityDpi = densityDpi,
            maxLongSide = ScreenCapturer.DEFAULT_MAX_LONG_SIDE,
            jpegQuality = ScreenCapturer.DEFAULT_JPEG_QUALITY,
            screenSizeProvider = { ScreenMetrics.displaySize(this) },
            stateKeyProvider = {
                try {
                    SkyAccessibilityService.instance?.screenStateKey() ?: ""
                } catch (_: Throwable) {
                    ""
                }
            },
            onFrame = { jpeg, cw, ch ->
                // v1.2.8-test (code 53): 창 단위 캡처(HUD 제외)가 활성일 때는 MediaProjection 프레임을 버린다.
                if (!windowCaptureActive) deliverFrame(jpeg, cw, ch, fresh = false)
            },
            onContentSizeChanged = { newSw, newSh, newCw, newCh ->
                handleContentSizeChanged(newSw, newSh, newCw, newCh)
            }
        )
        screenCapturer = capturer
        if (!capturer.start()) {
            screenCapturer = null
            return null
        }
        AgentState.screenCaptureActive.value = true
        return capturer
    }

    /** v1.1.5: 재연결 백오프 — 0.5s → 1s → 2s → 4s → 5s(최대) */
    private fun nextBackoffMs(): Long = minOf(500L shl reconnectAttempts.coerceAtMost(4), 5000L)

    /** v1.1.5: 자동 재연결 중임을 자막·상태로 한 번만 안내한다. */
    private fun showReconnectNotice() {
        if (reconnectNoticeShown) return
        reconnectNoticeShown = true
        try {
            val text = ConnectionNoticePolicy.notice(ConnectionIssue.DROPPED, null, L.isKo).captionText
            AgentState.setAgentText(text)
            overlay.updateTranscript(AgentState.turns.value)
            AgentState.addToolLog(text)
        } catch (_: Throwable) {
        }
    }

    /** v1.2.0: 세션 재개 안내 같은 시스템 안내를 자막·도구 로그에 짧게 남긴다. */
    private fun showSessionNotice(text: String) {
        if (text.isBlank()) return
        try {
            AgentState.addNoticeTurn(text)
            overlay.updateTranscript(AgentState.turns.value)
            overlay.onTurnComplete()
            AgentState.addToolLog(text)
        } catch (_: Throwable) {
        }
    }

    /** 하단 AI 배지 문구를 판별할 모델 이름/프로바이더 문자열. */
    private fun badgeModelName(): String = modelId

    // ---------------------------------------------------------------- 화면 크기 변경

    /**
     * v1.2.8-test (code 53): Android 14+(API 34) 접근성 `takeScreenshotOfWindow` 기반 창 캡처를 시작한다.
     *  - API 34 미만 · 접근성 서비스 없음이면 시작하지 않고 MediaProjection 폴백을 유지한다.
     *  - 창 캡처가 활성(windowCaptureActive=true)이면 ScreenCapturer(MediaProjection) 프레임은 버려지고,
     *    실패(스로틀링·FLAG_SECURE·무효 창)·비전체화면 창(분할 화면·팝업·다이얼로그)이면 정책이 MediaProjection 으로 폴백한다.
     *  - 진단 카드: "Capture: Window (API 34+, HUD excluded)" / "Capture: MediaProjection (fallback)".
     */
    private fun startWindowCapturerIfAvailable() {
        if (Build.VERSION.SDK_INT < WindowCapturePolicy.MIN_API) {
            windowCaptureActive = false
            windowCaptureReason = "api<34"
            return
        }
        if (SkyAccessibilityService.instance == null) {
            windowCaptureActive = false
            windowCaptureReason = "no_accessibility"
            return
        }
        try {
            val wc = WindowScreenshotCapturer(
                apiLevel = Build.VERSION.SDK_INT,
                ownPackage = packageName,
                windowsProvider = {
                    try {
                        SkyAccessibilityService.instance?.windowCaptureWindows() ?: emptyList()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                },
                accessibilityAvailable = { SkyAccessibilityService.instance != null },
                imeVisibleProvider = {
                    try {
                        SkyAccessibilityService.instance?.isImeVisibleForCapture() ?: false
                    } catch (_: Throwable) {
                        false
                    }
                },
                displaySizeProvider = { ScreenMetrics.displaySize(this) },
                stateKeyProvider = {
                    try {
                        SkyAccessibilityService.instance?.screenStateKey() ?: ""
                    } catch (_: Throwable) {
                        ""
                    }
                },
                encodingProvider = { appliedMaxLongSide to appliedJpegQuality },
                requestScreenshot = { windowId, executor, callback ->
                    try {
                        SkyAccessibilityService.instance?.requestWindowScreenshot(windowId, executor, callback) ?: false
                    } catch (_: Throwable) {
                        false
                    }
                },
                onFrame = { jpeg, cw, ch ->
                    if (windowCaptureActive) {
                        try {
                            deliverFrame(jpeg, cw, ch, fresh = false)
                        } catch (_: Throwable) {
                        }
                    }
                },
                onStateChanged = { active, reason ->
                    val wasActive = windowCaptureActive
                    windowCaptureActive = active
                    windowCaptureReason = reason
                    // v1.2.8-test (code 58): 창 캡처 프레임은 전체 디스플레이 캔버스(합성)라 좌표 매핑을
                    // 전체 화면 기준으로 고정한다. 양방향(창↔MediaProjection) 전환 시 매핑·setup 크기를 갱신.
                    // (콜백은 캡처 스레드에서 오므로 세션 상태는 메인 스레드에서 바꿉는다)
                    mainHandler.post {
                        try {
                            if (active) {
                                applyWindowCaptureCoordinateMapping()
                            } else if (wasActive) {
                                restoreMediaProjectionMapping()
                            }
                            refreshDiagnostics()
                        } catch (_: Throwable) {
                        }
                    }
                }
            )
            if (wc.start()) {
                windowCapturer = wc
            } else {
                windowCaptureReason = "start_failed"
            }
        } catch (t: Throwable) {
            Log.w(TAG, "window capturer start failed", t)
            windowCaptureActive = false
            windowCaptureReason = "start_failed"
        }
    }

    /** v1.2.8-test (code 58): 현재 활성 프레임 소스(창 캡처 우선, 아니면 MediaProjection)에 신선한 프레임을 요청한다. */
    private fun requestFreshFrameActive(onCaptured: (ByteArray, Int, Int) -> Unit): Boolean {
        val wc = windowCapturer
        if (windowCaptureActive && wc != null) {
            try {
                if (wc.requestFreshFrame(onCaptured)) return true
            } catch (_: Throwable) {
            }
        }
        val c = screenCapturer ?: return false
        return c.requestFreshFrame(onCaptured)
    }

    /** v1.2.8-test (code 59) #1: 도구 결과 스크린샷용 Bitmap 요청(활성 소스 우선). */
    private fun requestFreshShotActive(onCaptured: (Bitmap?, ByteArray?, Int, Int) -> Unit): Boolean {
        val wc = windowCapturer
        if (windowCaptureActive && wc != null) {
            try {
                var fellBack = false
                // v1.2.10-test (code 75, Gemini Round 2 P1): 창 캡처가 실패·비대상(IME·전환 등)으로 캐시 대신 null 을 주면
                //  액션 전 캐시 스크린샷을 toolResponse 에 싣지 않고 MediaProjection 신선 프레임으로 1회 폴백한다.
                val wrapped: (Bitmap?, ByteArray?, Int, Int) -> Unit = { b, j, cw, ch ->
                    if (b == null && j == null) {
                        val c = if (!fellBack) screenCapturer else null
                        if (c != null) {
                            fellBack = true
                            val retried = try {
                                c.requestFreshScreenshot(onCaptured)
                            } catch (_: Throwable) {
                                false
                            }
                            if (!retried) onCaptured(null, null, cw, ch)
                        } else {
                            onCaptured(null, null, cw, ch)
                        }
                    } else {
                        onCaptured(b, j, cw, ch)
                    }
                }
                if (wc.requestFreshScreenshot(wrapped)) return true
            } catch (_: Throwable) {
            }
        }
        val c = screenCapturer ?: return false
        return c.requestFreshScreenshot(onCaptured)
    }

    private fun activeFrameSource(): FrameSource? {
        val wc = windowCapturer
        if (windowCaptureActive && wc != null) return wc
        return screenCapturer
    }

    private fun activeFrameStateKey(): String = try {
        activeFrameSource()?.frameStateKey() ?: ""
    } catch (_: Throwable) {
        ""
    }

    /**
     * v1.2.8-test (code 58): 창 캡처(합성 포함) 프레임은 항상 전체 디스플레이 좌표계(검은 캔버스)다.
     * 따라서 좌표 매핑을 전체 화면 (0,0)-(dw,dh) 로 고정하고, setup 크기도 전체 화면 캡처 크기로 맞춘다.
     */
    private fun applyWindowCaptureCoordinateMapping() {
        val (dw, dh) = ScreenMetrics.displaySize(this)
        if (dw <= 0 || dh <= 0) return
        val (capW, capH) = ScreenCapturer.outputSizeFor(dw, dh)
        CoordinateSpace.update(
            CoordinateSpace.Mapping(
                displayW = dw, displayH = dh,
                originX = 0, originY = 0,
                regionW = dw, regionH = dh,
                fullDisplay = true, reliable = true
            )
        )
        if (dw != screenWidth || dh != screenHeight || capW != captureWidth || capH != captureHeight) {
            screenWidth = dw
            screenHeight = dh
            captureWidth = capW
            captureHeight = capH
            Log.i(TAG, "Window capture mapping: display=${dw}x${dh} capture=${capW}x${capH}")
            rebuildSetupMessage()
        }
    }

    /** v1.2.8-test (code 58): 창 캡처가 꺼지면 MediaProjection 캡처 영역 기준 매핑으로 되돌린다. */
    private fun restoreMediaProjectionMapping() {
        val c = screenCapturer ?: return
        try {
            val (rw, rh) = c.contentSize()
            val (cw, ch) = c.captureSize()
            if (rw > 0 && rh > 0) handleContentSizeChanged(rw, rh, cw, ch, fromWindowSwitch = true)
        } catch (_: Throwable) {
        }
    }

    private fun activeLastDeliveredWasCache(): Boolean = try {
        activeFrameSource()?.lastDeliveredWasCache() ?: false
    } catch (_: Throwable) {
        false
    }

    /**
     * v1.0.5: 도구 실행 직후 최신 화면을 한 장 캡처해 돌려준다. ToolExecutor가 이 호출 직후에 sendToolResponse 를 보낸다.
     * v1.2.7 (code 45): 이 최신 스크린샷은 toolResponse.functionResponses[].parts[].inlineData 로 원자 첨부된다.
     * realtimeInput.video 로도 보내되 1 FPS 페이서(VideoFramePacer)가 허용할 때만 나간다 — rate limit 초과로
     * 사라지던 '행동 직후 화면'이 이제는 응답에 직접 붙어 모델에게 확실히 보인다.
     */
    private suspend fun sendFreshScreenFrame(timeoutMs: Long = 900L): Boolean {
        if (screenCapturer == null && windowCapturer == null) return false
        if (liveClient == null) return false
        if (!running) return false
        // v1.2.8-test (code 58): MediaProjection 경로(폴백·API<34·IME 표시 중 등)에서는 HUD(하단 배지·자막·
        // 커서·글로우)가 캡처에 찍혀 버튼을 가린다. **도구 결과용 신선한 1장**을 찍는 이 순간에만
        // ~70ms 동언 alpha 0 으로 숨기고 복원한다(1 FPS 연속 프레임에는 적용하지 않아 깜박임 없음).
        val usingWindowSource = windowCaptureActive && windowCapturer != null
        // Round 3: 참조 카운트는 중첩 호출에서도 1:1 — begin 이 성공한 모든 호출이 finally 에서 end 를 부른다.
        //  await 중 취소(CancellationException)되어도 depthAcquired 가 먼저 서 있어 누수가 없다.
        var depthAcquired = false
        try {
            if (!usingWindowSource) {
                // v1.2.9-test (code 67): 참조 카운트 기반 HUD 숨김 — 8개 글로우 창은 숨기지 않는다(캡처 깜빡임 제거).
                //  begin 이 메인 핸들러 적용(또는 앞선 숨김 펜스) 완료를 콜백으로 알려 주면 합성 여유(40ms)만 비동기 대기한다.
                depthAcquired = true
                val firstHide = beginCaptureHudHideAndAwait()
                if (firstHide) {
                    try {
                        delay(CAPTURE_HUD_HIDE_SETTLE_MS)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    }
                }
            }
            val deferred = CompletableDeferred<Boolean>()
            // v1.2.10-test (code 75, Gemini Round 2 P1): 900ms 타임아웃 뒤에 뒤늦게 도착한 fresh 콜백은 버린다
            //  (지연 Bitmap 이 다음 toolResponse 에 스테일로 실리지 않게, Bitmap 은 recycle).
            val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
            val accepted = try {
                // v1.2.8-test (code 59) #1·#3: 도구 직후 화면은 Bitmap 으로 받아 배지를 그린 뒤 JPEG 1회만
                // 인코딩해 toolResponse.parts[].inlineData 로 **한 번만** 보낸다(realtimeInput.video 이중 전송 제거).
                requestFreshShotActive { bitmap, jpegFallback, cw, ch ->
                    try {
                        if (abandoned.get()) {
                            if (bitmap != null) {
                                try {
                                    bitmap.recycle()
                                } catch (_: Throwable) {
                                }
                            }
                            if (!deferred.isCompleted) deferred.complete(false)
                            return@requestFreshShotActive
                        }
                        // v1.2.7-test (code 50): 이 프레임이 획득된 시점의 화면 상태 키와 캐시 폴백 여부를 함께 보관한다.
                        pendingToolScreenshotStateKey = activeFrameStateKey()
                        pendingToolScreenshotFromCache = activeLastDeliveredWasCache()
                        if (bitmap != null) {
                            storePendingToolBitmap(bitmap, cw, ch)
                            noteFrameChangedFromSource(cw, ch)
                        } else if (jpegFallback != null) {
                            deliverFrame(jpegFallback, cw, ch, fresh = true)
                        }
                        if (!deferred.isCompleted) deferred.complete(bitmap != null || jpegFallback != null)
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
            val result = try {
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } catch (_: Throwable) {
                false
            }
            if (result != true) abandoned.set(true)
            return result == true
        } finally {
            if (depthAcquired) {
                try {
                    overlay.endCaptureHudHide()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** v1.2.9-test (code 67): HUD 숨김 시작 + 메인 스레드 적용 완료를 코루틴으로 비블로킹 대기한다. */
    private suspend fun beginCaptureHudHideAndAwait(): Boolean = suspendCancellableCoroutine { cont ->
        try {
            overlay.beginCaptureHudHide { owned ->
                try {
                    if (cont.isActive) cont.resumeWith(Result.success(owned))
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            try {
                if (cont.isActive) cont.resumeWith(Result.success(false))
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * v1.2.7 (code 45): 화면 안정화 대기(ToolExecutor.awaitScreenSettle) 중 지금 화면을 즉시 1장 찍어
     * frameRevision 을 갱신하게 한다. 도구 실행 중(currentToolName != null)이므로 realtimeInput.video 로는
     * 나가지 않고, 전환·애니메이션이 끝나 같은 화면이 반복되는지를 revision 으로 판정하는 데만 쓴다.
     */
    private fun probeScreenCapture() {
        if (screenCapturer == null && windowCapturer == null) return
        if (!running) return
        try {
            requestFreshFrameActive { jpeg, cw, ch ->
                try {
                    deliverFrame(jpeg, cw, ch, fresh = false)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.7 (code 45): 재연결·세션 재개 직후·새 사용자 발화 시작 시 최신 화면 1장을 강제로 보낸다.
     * (내용이 그대로여도 한 장 다시 보내 새 세션 컨텍스트에 현재 화면을 넣는다 — 1 FPS 쿨다운은 페이서가 지킨다)
     */
    private fun requestImmediateFrame() {
        if (screenCapturer == null && windowCapturer == null) return
        if (!running) return
        try {
            requestFreshFrameActive { jpeg, cw, ch ->
                try {
                    deliverFrame(jpeg, cw, ch, fresh = false, force = true)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.7 (code 45): 모든 화면 프레임 전송의 단일 통로.
     *  - 프레임 내용이 바뀐 경우에만 frameRevision 을 올려 scroll/swipe 상태 가드·screen_changed 에 쓴다.
     *  - 도구 실행 중에는 정기(비-fresh) 프레임을 보내지 않아 구 화면이 toolResponse 와 엇갈리는 것을 막는다.
     *  - realtimeInput.video 전송은 VideoFramePacer 로 1 FPS 쿨다운·키프레임(8초)·재연결 강제를 지킨다.
     *    (code 44 는 700ms 주기 + 도구 직후 추가 1장으로 1 FPS 를 넘겨 프레임이 조용히 드롭됐다)
     *  - fresh=true 프레임은 항상 마지막 프레임으로 보관되고, toolResponse.parts[].inlineData 로 원자 첨부된다.
     */
    private fun deliverFrame(jpeg: ByteArray, cw: Int, ch: Int, fresh: Boolean, force: Boolean = false): Boolean {
        if (cw > 0 && ch > 0 && (cw != captureWidth || ch != captureHeight)) {
            captureWidth = cw
            captureHeight = ch
        }
        lastFrameJpeg = jpeg
        lastFrameCw = cw
        lastFrameCh = ch
        // v1.2.8-test (code 59) #7: 프레임 소스가 있으면 테두리 글로우를 제외한 내용 다이제스트를 쓴다
        // (22fps 글로우 때문에 매 프레임 CRC 가 달라져 중복 생략이 무력화되던 문제 완화).
        val sourceDigest = try {
            activeFrameSource()?.lastDeliveredDigest() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        val digest = if (sourceDigest != 0L) sourceDigest else frameDigest(jpeg)
        val changed = !hasFrameDigest || digest != lastFrameDigest
        if (changed) {
            lastFrameDigest = digest
            hasFrameDigest = true
            frameRevision += 1L
        }
        if (fresh) {
            // v1.2.8-test (code 59) #3: 도구 직후 화면은 toolResponse.parts[].inlineData 로만 보낸다
            // (여기서 realtimeInput.video 로도 보내면 같은 이미지가 두 번 나가 업로드 대역폭을 낭비한다).
            pendingToolScreenshot = jpeg
            pendingToolScreenshotAt = SystemClock.elapsedRealtime()
            // v1.2.10-test (code 75): fresh 스크린샷이 나가면 보류 중인 정기 프레임은 구 화면이므로 즉시 폐기한다.
            clearPendingVideoFrame()
            return false
        }
        if (!force && currentToolName != null) {
            // v1.2.10-test (code 75): 도구 실행 중 캡처된 화면은 toolResponse fresh 경로가 나르므로 보류하지 않는다.
            clearPendingVideoFrame()
            return false
        }
        // v1.2.10-test (code 75, Gemini Round 2 P0): 가드(채팅·정정·SoM) 중 캡처는 보류하지 않고 폐기 후 skip —
        //  가드 만료 시점에 구 프레임(배지 없는 옛 화면)을 지연 발사하면 toolResponse SoM 앵커를 덮어쓴다.
        //  (보류 슬롯은 rate_limited·socket 재시도 전용. 가드 해제 후 최신 화면은 다음 정기 틱/새 캡처가 나른다.)
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            if (chatTurnVideoPauseUntil > 0L) {
                if (now < chatTurnVideoPauseUntil) {
                    clearPendingVideoFrame()
                    lastFrameSkipReason = "chat_turn_pause"
                    refreshDiagnostics()
                    return false
                }
                chatTurnVideoPauseUntil = 0L
            }
            if (completionCorrectionVideoPauseUntil > 0L) {
                if (now < completionCorrectionVideoPauseUntil) {
                    clearPendingVideoFrame()
                    lastFrameSkipReason = "correction_pause"
                    refreshDiagnostics()
                    return false
                }
                completionCorrectionVideoPauseUntil = 0L
            }
            if (lastUiElementsResponseAt > 0L && now - lastUiElementsResponseAt < SOM_TOOL_FRAME_GUARD_MS) {
                clearPendingVideoFrame()
                lastFrameSkipReason = "som_guard"
                refreshDiagnostics()
                return false
            }
        }
        // v1.2.10-test (code 75, Gemini Round 2 P0): decide→send→onSent→clear 를 videoSendLock 으로 직렬화한다
        //  (캡처 스레드 deliverFrame 과 mainHandler flushPendingVideoFrame 이 동시에 decide==true 를 받아
        //  2 FPS 버스트·순서 역전·ABA 유실을 만드는 것을 막는다).
        return synchronized(videoSendLock) {
            // v1.2.8-test (code 53): 송신 적체·비디오 대기 시간을 보고 적응형 네트워크 모드를 갱신한다.
            sampleAdaptiveNetwork()
            val kind = when {
                force -> VideoFramePacer.Kind.FORCE
                else -> VideoFramePacer.Kind.PERIODIC
            }
            // v1.2.8-test (code 59) #2: 판정은 마지막으로 **전송된** 프레임 다이제스트 기준으로 한다.
            val seqBefore = pendingVideoSlot.seq()
            val decision = videoPacer.decide(
                kind,
                now,
                digest,
                digest != videoPacer.lastSentDigestValue()
            )
            if (!decision.send) {
                lastFrameSkipReason = decision.reason
                refreshDiagnostics()
                if (decision.reason == "rate_limited") {
                    // v1.2.10-test (code 75, Gemini Round 1 P0): 쿨다운에 걸린 프레임을 버리지 않고 보류 슬롯에 넣어
                    // 쿨다운 만료(+30ms 마진) 시점에 다시 보낸다 — 1 FPS 하드 상한은 그대로 유지.
                    framesRateLimitedTotal += 1L
                    val f = pendingVideoSlot.offer(jpeg, cw, ch, digest, force, now)
                    val ttlLeft = PendingVideoFrame.TTL_MS - (now - f.queuedAtMs)
                    if (decision.retryAfterMs > ttlLeft) {
                        // P2: TTL 안에 쿨다운이 끝나지 않으면 헛기상 대신 즉시 폐기.
                        clearPendingVideoFrame()
                    } else {
                        scheduleVideoResend(decision.retryAfterMs)
                    }
                }
                return@synchronized false
            }
            val sent = try {
                liveClient?.sendVideoFrame(jpeg) ?: false
            } catch (_: Throwable) {
                false
            }
            if (sent) {
                // Gemini Round 2 P0: 세대 대조 clear — 전송 중 새 프레임이 들어왔으면 살린다.
                pendingVideoSlot.clearIfSeq(seqBefore)
                mainHandler.removeCallbacks(videoResendRunnable)
                videoPacer.onSent(now, digest)
                lastSentFrameDigest = digest
                framesSentTotal += 1L
                lastFrameSendAt = now
                lastFrameSendReason = decision.reason
                lastFrameSkipReason = "-"
                lastFrameSentBytes = jpeg.size
                refreshDiagnostics()
            } else {
                // v1.2.10-test (code 75): socket_not_ready/backlog — 250ms 간격 최대 2회 재시도(새 프레임이 써도 상한 유지).
                lastFrameSkipReason = "socket_not_ready"
                pendingVideoSlot.offer(jpeg, cw, ch, digest, force, now)
                if (pendingVideoSlot.canRetrySocket()) {
                    scheduleVideoResend(pendingVideoSlot.socketRetryDelay())
                } else {
                    pendingVideoSlot.clear()
                }
                refreshDiagnostics()
            }
            sent
        }
    }

    /** v1.2.10-test (code 75): 재전송 예약(이전 예약은 취소하고 가장 최근 결정으로 대체). */
    private fun scheduleVideoResend(delayMs: Long) {
        val d = delayMs.coerceAtLeast(1L)
        try {
            synchronized(videoSendLock) {
                mainHandler.removeCallbacks(videoResendRunnable)
                mainHandler.postDelayed(videoResendRunnable, d)
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.10-test (code 75): 보류 슬롯·예약 취소(fresh 스크린샷·가드 진입·도구 시작·세션 종료 시). */
    private fun clearPendingVideoFrame() {
        try {
            pendingVideoSlot.clear()
            mainHandler.removeCallbacks(videoResendRunnable)
        } catch (_: Throwable) {
        }
    }

    /** 아직 풀리지 않은 정기 프레임 가드(채팅·정정·SoM)가 있는가. */
    private fun periodicGuardActive(nowMs: Long): Boolean {
        if (chatTurnVideoPauseUntil > nowMs) return true
        if (completionCorrectionVideoPauseUntil > nowMs) return true
        if (lastUiElementsResponseAt > 0L && nowMs - lastUiElementsResponseAt < SOM_TOOL_FRAME_GUARD_MS) return true
        return false
    }

    /**
     * v1.2.10-test (code 75): 보류 슬롯의 최신 프레임을 쿨다운 만료 시점에 재전송한다(rate_limited·socket 재시도 전용).
     *  - Gemini Round 2 P0: deliverFrame 과 같은 videoSendLock 으로 decide→send→onSent 를 직렬화하고,
     *    전송 성공 뒤에는 clearIfSeq(seqBefore) 로 정리한다(전송 중 새 프레임이 들어오면 그 프레임은 살린다).
     *  - 가드(채팅·정정·SoM)나 도구 실행이 시작되면 보류본을 폐기한다(구 프레임 지연 발사 금지).
     *  - rate_limited 면 같은 프레임 최대 1회만 더 재예약, socket_not_ready 는 250ms×2회. TTL(1800ms) 초과 프레임은 버린다.
     */
    private fun flushPendingVideoFrame() {
        synchronized(videoSendLock) {
            if (!running) {
                pendingVideoSlot.clear()
                return
            }
            val now = SystemClock.elapsedRealtime()
            val f = pendingVideoSlot.peek(now) ?: return
            if (currentToolName != null || periodicGuardActive(now)) {
                clearPendingVideoFrame()
                return
            }
            val seqBefore = pendingVideoSlot.seq()
            val kind = if (f.force) VideoFramePacer.Kind.FORCE else VideoFramePacer.Kind.PERIODIC
            val decision = videoPacer.decide(kind, now, f.digest, f.digest != videoPacer.lastSentDigestValue())
            if (!decision.send) {
                lastFrameSkipReason = decision.reason
                refreshDiagnostics()
                when (decision.reason) {
                    "rate_limited" -> {
                        if (!pendingVideoSlot.canRetryRateLimited()) return
                        val ttlLeft = PendingVideoFrame.TTL_MS - (now - f.queuedAtMs)
                        if (decision.retryAfterMs > ttlLeft) {
                            clearPendingVideoFrame()
                        } else {
                            scheduleVideoResend(decision.retryAfterMs)
                        }
                    }
                    else -> pendingVideoSlot.clear() // unchanged 등 — 보낼 필요 없음
                }
                return
            }
            sampleAdaptiveNetwork()
            val sent = try {
                liveClient?.sendVideoFrame(f.jpeg) ?: false
            } catch (_: Throwable) {
                false
            }
            if (sent) {
                pendingVideoSlot.clearIfSeq(seqBefore)
                mainHandler.removeCallbacks(videoResendRunnable)
                videoPacer.onSent(now, f.digest)
                lastSentFrameDigest = f.digest
                framesSentTotal += 1L
                pendingResendsSentTotal += 1L
                lastFrameSendAt = now
                lastFrameSendReason = if (f.force) "resend_force" else "resend_${decision.reason}"
                lastFrameSkipReason = "-"
                lastFrameSentBytes = f.jpeg.size
                refreshDiagnostics()
            } else {
                lastFrameSkipReason = "socket_not_ready"
                if (pendingVideoSlot.canRetrySocket()) {
                    scheduleVideoResend(pendingVideoSlot.socketRetryDelay())
                } else {
                    pendingVideoSlot.clear()
                }
                refreshDiagnostics()
            }
        }
    }

    /** v1.2.8-test (code 59) #1: Bitmap 캡처를 보관한다(이전 것은 즉시 recycle). */
    private fun storePendingToolBitmap(bitmap: Bitmap, cw: Int, ch: Int) {
        val old = pendingToolBitmap
        pendingToolBitmap = bitmap
        pendingToolBitmapAt = SystemClock.elapsedRealtime()
        pendingToolBitmapCw = cw
        pendingToolBitmapCh = ch
        pendingToolScreenshot = null
        if (old != null && old !== bitmap) {
            try {
                old.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    private fun clearPendingToolBitmap() {
        val old = pendingToolBitmap
        pendingToolBitmap = null
        pendingToolBitmapAt = 0L
        pendingToolBitmapCw = 0
        pendingToolBitmapCh = 0
        if (old != null) {
            try {
                old.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * v1.2.8-test (code 59) #1: Bitmap 으로 받은 fresh 프레임을 frameRevision 에 반영한다.
     * 다이제스트는 테두리 글로우를 제외한 내용으로 계산(소스 다이제스트가 0 이면 Bitmap 에서 직접).
     */
    private fun noteFrameChangedFromSource(cw: Int, ch: Int) {
        if (cw > 0 && ch > 0 && (cw != captureWidth || ch != captureHeight)) {
            captureWidth = cw
            captureHeight = ch
        }
        val d = try {
            activeFrameSource()?.lastDeliveredDigest() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        if (d == 0L) return
        val changed = !hasFrameDigest || d != lastFrameDigest
        if (changed) {
            lastFrameDigest = d
            hasFrameDigest = true
            frameRevision += 1L
        }
    }

    /** v1.2.7 (code 45): 도구 응답용 스크린샷을 꺼낸다(5초 지난 스테일은 첨부하지 않는다). */
    private fun takePendingToolScreenshot(now: Long): ByteArray? {
        val jpeg = pendingToolScreenshot ?: return null
        pendingToolScreenshot = null
        if (now - pendingToolScreenshotAt > TOOL_SCREENSHOT_TTL_MS) return null
        return jpeg
    }

    /** v1.2.8-test (code 59): 도구 응답용 Bitmap 을 꺼낸다(5초 지난 스테일은 recycle 후 버린다). */
    private fun takePendingToolBitmap(now: Long): Bitmap? {
        val bmp = pendingToolBitmap ?: return null
        pendingToolBitmap = null
        if (now - pendingToolBitmapAt > TOOL_SCREENSHOT_TTL_MS) {
            try {
                bmp.recycle()
            } catch (_: Throwable) {
            }
            return null
        }
        return bmp
    }

    /**
     * v1.2.7 (code 45): 실기기 진단 요약 — 메인 화면 '진단' 카드에 보여 준다.
     * "지금 화면 프레임이 실제로 가는지 / 얼마 전에 몇 KB를 보냈는지 / 왜 건너뛰었는지"를 한눈에 보여
     * '모델이 화면을 못 보는 상황'과 '모델이 헛소리하는 상황'을 사용자가 구분할 수 있게 한다.
     */
    private fun refreshDiagnostics() {
        try {
            val now = SystemClock.elapsedRealtime()
            val sb = StringBuilder()
            sb.append(L.t("화면 전송", "Frames sent"))
                .append(" ").append(framesSentTotal).append(L.t("장", ""))
            if (lastFrameSendAt > 0L) {
                val ageSec = (now - lastFrameSendAt).coerceAtLeast(0L) / 1000.0
                val ageText = String.format(java.util.Locale.US, "%.1f", ageSec)
                sb.append(L.t(" · 최근 ", " · last ")).append(ageText).append(L.t("초 전 ", "s ago "))
                    .append(lastFrameSentBytes / 1024).append("KB(").append(lastFrameSendReason).append(")")
            } else {
                sb.append(L.t(" · 아직 전송 없음", " · none yet"))
            }
            if (lastFrameSkipReason != "-") {
                sb.append(L.t(" · 최근 스킵=", " · last skip=")).append(lastFrameSkipReason)
            }
            // v1.2.8-test (code 53): 캡처 방식(창 캡처 = HUD 제외 / MediaProjection 폴백) 1줄 + 활성 소스 통계.
            // v1.2.8-test (code 58): 폴백 사유를 항상 같은 줄에 표시한다(예: · ime_visible, · no_fullscreen_app_window).
            val wc = windowCapturer
            val usingWindow = windowCaptureActive && wc != null
            sb.append("\n").append(WindowCapturePolicy.captureLabel(usingWindow, windowCaptureReason))
            if (usingWindow) {
                val note = wc?.lastCompositeNote.orEmpty()
                if (note.isNotBlank()) sb.append(" · ").append(note)
                sb.append("\n").append(L.t("캡처(창) ", "capture(window) ")).append(wc?.framesCaptured ?: 0L)
                    .append(L.t("장 · 인코딩 실패 ", " · encode errors ")).append(wc?.encodeErrors ?: 0L)
                    .append(L.t(" · 마지막 ", " · last ")).append((wc?.lastFrameSize() ?: 0) / 1024).append("KB")
                if ((wc?.framesCaptured ?: 0L) == 0L) {
                    sb.append("\n⚠ ").append(L.t("아직 캡처된 화면이 없어요 — 화면 공유 상태를 확인하세요", "No captured frame yet — check screen sharing"))
                }
            } else {
                val c = screenCapturer
                if (c != null) {
                    sb.append("\n").append(L.t("캡처 ", "capture ")).append(c.framesCaptured)
                        .append(L.t("장 · 빈 이미지 ", " · empty ")).append(c.nullAcquires)
                        .append(L.t(" · 인코딩 실패 ", " · encode errors ")).append(c.encodeErrors)
                        .append(L.t(" · 마지막 ", " · last ")).append(c.lastFrameSize() / 1024).append("KB")
                    if (c.framesCaptured == 0L) {
                        sb.append("\n⚠ ").append(L.t("아직 캡처된 화면이 없어요 — 화면 공유 상태를 확인하세요", "No captured frame yet — check screen sharing"))
                    }
                } else {
                    sb.append("\n").append(L.t("화면 캡처 없음", "No screen capture"))
                }
            }
            sb.append("\n").append(L.t("모델 ", "model ")).append(modelId.ifBlank { "-" })
                .append(L.t(" · 페이서 전송 ", " · pacer sent ")).append(videoPacer.totalSentCount()).append(L.t("장", ""))
                .append(" · rate_limited ").append(framesRateLimitedTotal)
                .append(L.t(" · 보류 재전송 ", " · pending resends ")).append(pendingResendsSentTotal)
                .append(L.t(" · 보관 프레임 ", " · cached ")).append((lastFrameJpeg?.size ?: 0) / 1024)
                .append("KB(").append(lastFrameCw).append("×").append(lastFrameCh).append(")")
            // v1.2.8-test (code 53): 전송 방식(WebRTC / WebSocket 폴백) + 적응형 네트워크 상태 1줄.
            sb.append("\n").append("Transport: ").append(liveClient?.transportLabel ?: "WebSocket")
                .append(" · ").append(adaptiveNetwork.networkLabel())
            sb.append("\n").append(L.t("마지막 도구: ", "Last tool: ")).append(lastToolDiag)
            if (lastPerfDiag.isNotBlank()) {
                sb.append("\n").append(L.t("최근 실행: ", "Last timing: ")).append(lastPerfDiag)
            }
            if (lastTapDiag.isNotBlank()) {
                sb.append("\n").append(L.t("최근 탭: ", "Last tap: ")).append(lastTapDiag)
            }
            if (lastInputDiag.isNotBlank()) {
                sb.append("\n").append(L.t("마지막 입력: ", "Last input: ")).append(lastInputDiag)
            }
            // v1.2.7-test (code 52): 블루투스 이어폰 마이크 자동 라우팅 상태("BT mic: ...").
            sb.append("\n").append(btMicRouter?.statusLabel ?: "BT mic: -").append(" · ").append(L.t("모드 ", "mode ")).append(bluetoothMicModeLabel())
            AgentState.setDiagnostics(sb.toString())
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.9-test (code 66): 도구 응답의 구조화된 `verification` 블록과 기존 전송 신호를
     * [CompletionClaimGuard] 증거 원장에 반영한다.
     *  - verification.result=verified/unverified/failed + toggle_changed
     *  - sent_verified · send_checked · text_verified · tapped_target.label
     */
    private fun recordVerificationState(name: String, response: JSONObject) {
        try {
            val status = response.optString("status", "")
            val ver = response.optJSONObject("verification")
            val verResult = ver?.optString("result", "").orEmpty()
            val hasSent = response.has("sent_verified")
            val sentVerified: Boolean? = if (hasSent) response.optBoolean("sent_verified", false) else null
            val sendChecked = response.optBoolean("send_checked", false) && status != ToolStatus.TYPED_NOT_SENT
            val textVerified: Boolean? = if (response.has("text_verified")) response.optBoolean("text_verified", false) else null
            val submit = response.optBoolean("submitted", false) || response.optString("submit_method", "").isNotBlank()
            val toggleChanged = ver?.optBoolean("toggle_changed", false) ?: false
            val tt = response.optJSONObject("tapped_target")
            val label = tt?.optString("label", "").orEmpty().ifBlank { tt?.optString("res_id", "").orEmpty() }
            val ev = ver?.optJSONArray("evidence")
            var fgChanged = false
            if (ev != null) {
                for (i in 0 until ev.length()) {
                    if (ev.optString(i, "").startsWith("foreground_changed=")) {
                        fgChanged = true
                        break
                    }
                }
            }
            val signal = CompletionClaimGuard.ToolSignal(
                tool = CommandDeduplicator.canonicalToolName(name),
                verificationResult = verResult,
                status = status,
                submit = submit,
                textVerified = textVerified,
                sentVerified = sentVerified,
                sendChecked = sendChecked,
                toggleChanged = toggleChanged,
                targetLabel = label,
                screenChanged = response.optBoolean("screen_changed", false),
                foregroundChanged = fgChanged
            )
            completionClaimGuard.onToolSignal(signal, SystemClock.uptimeMillis())
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.9-test (code 66): 보류한 허위 완료 정정 문구를 모델 발화·오디오 재생이 잔잔해진 뒤 1회 주입한다.
     *  - 최대 CLAIM_CORRECTION_MAX_WAIT_MS 까지 기다린다(그 뒤에는 발화 중이어도 1회 주입).
     *  - 주입 성공 시 직후 정기 영상 프레임을 잠시 멈춰 clientContent × video 인터리빙을 줄인다.
     */
    private fun flushPendingClaimCorrection() {
        if (!running) {
            pendingClaimCorrection = ""
            return
        }
        val text = pendingClaimCorrection
        if (text.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val waited = now - pendingClaimCorrectionAt
        val busy = try {
            modelGenerating || interactionInProgress || (audioPlayer?.isActive() ?: false)
        } catch (_: Throwable) {
            false
        }
        if (busy) {
            if (waited < CLAIM_CORRECTION_MAX_WAIT_MS) {
                mainHandler.removeCallbacks(claimCorrectionFlushRunnable)
                mainHandler.postDelayed(claimCorrectionFlushRunnable, CLAIM_CORRECTION_RETRY_MS)
                return
            }
            // v1.2.9-test (code 66.2): 최대 대기 초과 — 발화 중 주입은 이중 발화·필러 루프 위험 →
            //  음성 정정은 폐기하고 경고 표시(오버레이·자막)만 남긴다.
            pendingClaimCorrection = ""
            Log.i(TAG, "completion claim correction dropped after ${waited}ms (model/audio busy)")
            return
        }
        pendingClaimCorrection = ""
        try {
            val injected = liveClient?.sendClientContent(text, turnComplete = true) ?: false
            Log.i(TAG, "completion claim correction injected=$injected (waited=${waited}ms)")
            if (injected) {
                completionClaimGuard.onCorrectionInjected()
                completionCorrectionVideoPauseUntil = SystemClock.elapsedRealtime() + CORRECTION_VIDEO_PAUSE_MS
            } else {
                completionClaimGuard.onModelTurnComplete()
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.9-test (code 66): 확인되지 않은 완료 단정이 자막에 나올 때 오버레이·상태에 짧은 경고를 띄운다. */
    private fun showCompletionClaimWarning(kind: CompletionClaimGuard.ClaimKind?) {
        val warn = CompletionClaimGuard.warningText(kind, L.isKo)
        try {
            updateStatus(warn, COLOR_ORANGE)
            AgentState.addToolLog("⚠ $warn")
            // 자막 버블에도 짧게 알린다(모델이 계속 말하면 다음 조각이 새 턴으로 이어 붙는다).
            AgentState.addNoticeTurn("⚠ $warn")
            overlay.updateTranscript(AgentState.turns.value)
        } catch (_: Throwable) {
        }
    }

    private fun frameDigest(jpeg: ByteArray): Long {
        return try {
            val crc = CRC32()
            crc.update(jpeg)
            crc.value
        } catch (_: Throwable) {
            jpeg.contentHashCode().toLong()
        }
    }

    /** v1.2.7: 현재 오디오 출력이 폰 내장 스피커/수화부인지(유선·블루투스 A2DP·BLE 헤드셋 등 외부 장치 아님) 판정한다. */
    private fun isSpeakerOrBuiltinOutput(): Boolean {
        return try {
            val am = getSystemService(AudioManager::class.java) ?: return true
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            var hasExternal = false
            for (d in devices) {
                when (d.type) {
                    // v1.2.7: 갤럭시 버즈 같은 일반 블루투스 이어폰(TYPE_BLUETOOTH_A2DP)도 외부 오디오
                    // 장치로 허용해 적응형 EchoGate + 바지인이 동작하게 한다. v1.2.6 까지는 A2DP 를
                    // 스피커로 분류해 AI 발화마다 마이크가 100% hardMute 되었다.
                    // TYPE_BUILTIN_SPEAKER/수화부만 남을 때만 hardMute 로 강제 차단한다.
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID -> hasExternal = true
                }
            }
            !hasExternal
        } catch (_: Throwable) {
            true
        }
    }

    /** v1.2.7-test (code 52): 진단 카드에 보여 줄 마이크 입력 모드. */
    private fun bluetoothMicModeLabel(): String =
        if (audioStreamer?.isBluetoothMicMode() == true) {
            L.t("블루투스 헤드셋 마이크", "Bluetooth headset mic")
        } else {
            L.t("폰 마이크", "phone mic")
        }

    // ---------------------------------------------------------------- v1.2.6 도구 응답 재연결 큐

    /**
     * toolResponse 를 보낸다. 소켓이 아직 준비되지 않아 보낼 수 없으면 큐에 보관해
     * 세션 재개(onSetupComplete) 직후 같은 id 로 다시 보낸다 — 응답이 사라져 서버가 같은
     * toolCall 을 재발행하는 일을 막는다.
     */
    private fun sendOrQueueToolResponse(id: String, name: String, response: JSONObject) {
        val now = SystemClock.elapsedRealtime()
        // v1.2.8 (code 46): 단계별 ms 계측(action_ms/settle_ms/capture_ms/som_count/tool_total_ms)을 진단 카드에 반영한다.
        recordPerfDiag(response)
        // v1.2.7-test (code 49): 탭 도구 결과를 진단 카드 최근 탭 1줄 + Logcat SkyTap 으로 남긴다.
        recordTapDiag(name, response)
        // v1.2.7-test (code 50): 모든 도구 결과를 최근 10건 링 버퍼에 남긴다(진단 카드 "최근 로그 10건 복사" 버튼).
        recordToolLog(name, response)
        // v1.2.9-test (code 66): 완료 검증 상태를 클레임 가드 원장에 반영한다(허위 완료 자막 방지).
        recordVerificationState(name, response)
        // v1.2.7 (code 45): 도구 실행 직후 캡처해 둔 화면 스크린샷을 toolResponse.parts[].inlineData 로 원자 첨부한다.
        // v1.2.8 (code 46): AI에게 보내는 JPEG 사본에만 Set-of-Mark 번호 배지를 그린다(사용자 화면에는 절대 안 그림).
        val screenshot = renderSomScreenshotBitmap(takePendingToolBitmap(now), takePendingToolScreenshot(now), response)
        val client = liveClient
        val sent = try {
            client?.sendToolResponse(id, name, response, screenshot) ?: false
        } catch (_: Throwable) {
            false
        }
        if (sent) {
            val shot = if (screenshot != null) screenshot.size / 1024 else 0
            lastToolDiag = "$name → ${response.optString("status", "?")} (${L.t("화면 첨부", "screenshot")} ${shot}KB)"
            refreshDiagnostics()
            // v1.2.9-test (code 71): 다음 생성 세그먼트의 사전 예고를 다시 붙잡기 위해 게이트를 재장전한다.
            armSpeechGateAfterToolResponse(name)
            return
        }
        synchronized(pendingToolLock) {
            val it = pendingToolResponses.iterator()
            while (it.hasNext()) {
                if (now - it.next().atMs > PENDING_TOOL_TTL_MS) it.remove()
            }
            while (pendingToolResponses.size >= MAX_PENDING_TOOL_RESPONSES) {
                pendingToolResponses.removeAt(0)
            }
            pendingToolResponses.add(PendingToolResponse(id, name, response, now, screenshot))
        }
        Log.i(TAG, "toolResponse queued (socket not ready): id=$id name=$name")
    }

    /**
     * v1.2.7-test (code 50): 도구 결과 한 줄을 [tapLog] 링 버퍼(최근 10건)에 남기고 AgentState.tapLogText 를 갱신한다.
     * 실기기에서 또 오클릭이 나면 진단 카드 "최근 로그 10건 복사" 로 이 내용을 그대로 붙여 넣을 수 있다.
     */
    private fun recordToolLog(name: String, response: JSONObject) {
        try {
            tapLogAtMs = SystemClock.elapsedRealtime()
            val status = response.optString("status", "?")
            val reason = response.optString("reason", "")
            val sb = StringBuilder()
            sb.append(name).append(' ').append(status)
            if (reason.isNotBlank()) sb.append(" reason=").append(reason)
            val req = response.optJSONArray("requested_norm")
            if (req != null) {
                val fx = response.optInt("normalizedX", 0)
                val fy = response.optInt("normalizedY", 0)
                sb.append(" (").append(req.optInt(0, 0)).append(',').append(req.optInt(1, 0)).append(")->(")
                    .append(fx).append(',').append(fy).append(')')
            }
            val tt = response.optJSONObject("tapped_target")
            if (tt != null) {
                val lbl = tt.optString("label", "").replace(' ', '_').take(20)
                val rid = tt.optString("res_id", "").take(24)
                if (lbl.isNotBlank() || rid.isNotBlank()) sb.append(" target=").append(lbl).append('/').append(rid)
                val tr = tt.optString("reason", "")
                if (tr.isNotBlank()) sb.append(" t=").append(tr)
            }
            val sug = response.optJSONObject("suggested")
            if (sug != null) {
                sb.append(" suggest=").append(sug.optString("label", "").replace(' ', '_').take(16))
                    .append(" tap_id=").append(response.optInt("suggested_tap_id", 0))
            }
            val perf = response.optJSONObject("perf")
            if (perf != null) {
                sb.append(" retries=").append(perf.optInt("capture_retries", 0))
                    .append(' ').append(perf.optLong("tool_total_ms", 0)).append("ms")
            }
            sb.append(" rev=").append(response.optInt("som_rev", 0))
            sb.append(' ').append(response.optInt("screenWidth", 0)).append('x').append(response.optInt("screenHeight", 0))
            if (response.has("screen_synced") && !response.optBoolean("screen_synced", true)) sb.append(" UNSYNCED")
            if (response.has("sent_verified")) sb.append(" sent_verified=").append(response.optBoolean("sent_verified", false))
            val elems = response.optJSONArray("ui_elements")?.length() ?: 0
            sb.append(" elems=").append(elems)
            tapLog.add(System.currentTimeMillis(), sb.toString())
            publishTapLog()
        } catch (_: Throwable) {
        }
    }

    /** v1.2.8-test (code 60): 진단 로그 머리말용 실제 설치본 버전 — 하드코딩된 옛 버전 표기를 없앤다. */
    private fun appVersionLabel(): String = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        val name = pi.versionName ?: "?"
        val code = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)
        "v$name (code $code)"
    } catch (_: Throwable) {
        "v?"
    }

    /** 진단 카드 "복사" 버튼이 읽는 텍스트(머리말+진단 요약+최근 로그 10건)를 AgentState 에 올린다. */
    private fun publishTapLog() {
        try {
            val d = AgentState.diagnostics.value
            val header = StringBuilder()
                .append("Sky Agent ")
                .append(appVersionLabel())
                .append(" log — ")
                .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            if (d.isNotBlank()) header.append('\n').append(d.replace('\n', ' '))
            AgentState.setTapLog(tapLog.format(header.toString()))
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.8 (code 46): toolResponse 의 perf(action_ms/settle_ms/capture_ms/som_count/tool_total_ms)를
     * 진단 카드용 최근 실행 요약으로 남긴다.
     */
    private fun recordPerfDiag(response: JSONObject) {
        val perf = response.optJSONObject("perf") ?: return
        lastPerfDiag = "action ${perf.optLong("action_ms", 0L)}ms · settle ${perf.optLong("settle_ms", 0L)}ms · " +
            "capture ${perf.optLong("capture_ms", 0L)}ms · SoM ${perf.optInt("som_count", 0)} · " +
            "total ${perf.optLong("tool_total_ms", 0L)}ms"
        refreshDiagnostics()
    }

    /**
     * v1.2.7-test (code 49): 탭 도구(tap·tap_id·tap_text) 결과를 진단 카드의 최근 탭 1줄과 Logcat SkyTap 에 남긴다.
     *  예: "(420,810)→(432,816) 보내기(send) [snap] · ok" — 실기기에서 또 빗나가면 바로 원인을 알 수 있다.
     */
    private fun recordTapDiag(name: String, response: JSONObject) {
        if (name != "tap" && name != "tap_id" && name != "tap_text" && name != "click_text") return
        try {
            val req = response.optJSONArray("requested_norm")
            val finalX = response.optInt("normalizedX", 0)
            val finalY = response.optInt("normalizedY", 0)
            val reqX = req?.optInt(0, finalX) ?: finalX
            val reqY = req?.optInt(1, finalY) ?: finalY
            val tt = response.optJSONObject("tapped_target")
            val label = tt?.optString("label", "") ?: ""
            val resId = if (tt != null && tt.has("res_id")) tt.optString("res_id", "") else response.optString("res_id", "")
            val snapped = tt?.optBoolean("snapped", false) ?: response.optBoolean("snapped", false)
            val foundTt = tt?.let { if (it.has("found")) it.optBoolean("found", false) else it.optBoolean("snapped", false) } ?: false
            val line = TapTargetSnap.diagLine(
                reqX, reqY, finalX, finalY, label, resId, snapped,
                foundTt && (label.isNotBlank() || resId.isNotBlank() || name == "tap_id")
            )
            val status = response.optString("status", "?")
            val reason = tt?.optString("reason", "") ?: ""
            lastTapDiag = "$line · $name · $status" + if (reason.isNotBlank()) " ($reason)" else ""
            Log.i(
                TAP_TAG,
                "name=$name req=($reqX,$reqY) final=($finalX,$finalY) snapped=$snapped status=$status " +
                    "reason=$reason label=$label res=$resId"
            )
            refreshDiagnostics()
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.8 (code 46): ui_elements 가 함께 오는 toolResponse 스크린샷에만 Set-of-Mark 번호 배지를 그린 사본을 만든다.
     * v1.2.8-test (code 59) #1: Bitmap 이 있으면 여기에 배지를 직접 그리고 JPEG 을 1회만 인코딩한다(이중 압축 제거).
     * Bitmap 이 없을 때만 예전처럼 JPEG 바이트를 디코딩해 그린다. 사용자 화면에는 아무것도 그리지 않는다.
     * [bitmap] 소유권은 이 함수(→SomOverlayRenderer.renderBitmap)로 넘어가 항상 recycle 된다.
     */
    private fun renderSomScreenshotBitmap(bitmap: Bitmap?, jpegFallback: ByteArray?, response: JSONObject): ByteArray? {
        var bmp = bitmap
        try {
            if (bmp == null && jpegFallback == null) return null
            val quality = appliedJpegQuality
            if (!response.has("ui_elements")) {
                return if (bmp != null) SomOverlayRenderer.renderBitmap(bmp, emptyList(), quality) else jpegFallback
            }
            lastUiElementsResponseAt = SystemClock.elapsedRealtime()
            val svc = SkyAccessibilityService.instance
            var badges = svc?.currentSomBadges() ?: emptyList()
            // v1.2.7-test (code 50): 캡처 프레임과 ui_elements 스캔이 다른 화면(screen_synced=false)이면
            //  옛 사진 위에 새 번호 배지를 그리지 않는다.
            // v1.2.8-test (code 58): 대신 **지금 화면에 그대로 남은** 번호표만 골라 그린다 — 배지 전멸로
            //  모델이 버튼 위치를 전혀 못 찾게 되는 것을 막는다(남은 게 없을 때만 생략).
            if (!response.optBoolean("screen_synced", true)) {
                val all = badges
                badges = try {
                    svc?.filterStableBadges(all) ?: emptyList()
                } catch (_: Throwable) {
                    emptyList()
                }
                if (badges.isEmpty()) {
                    response.put("badges_omitted", true)
                    return if (bmp != null) SomOverlayRenderer.renderBitmap(bmp, emptyList(), quality) else jpegFallback
                }
                response.put("badges_stable_only", true)
                response.put("badges_stable_count", badges.size)
            }
            return if (bmp != null) {
                SomOverlayRenderer.renderBitmap(bmp, badges, quality)
            } else {
                SomOverlayRenderer.render(jpegFallback!!, badges, quality)
            }
        } catch (_: Throwable) {
            if (bmp != null) {
                try {
                    bmp.recycle()
                } catch (_: Throwable) {
                }
                bmp = null
            }
            return jpegFallback
        }
    }

    /** 재연결 직후: 재개된 세션이면 보관해 둔 toolResponse 를 다시 보내고, 새 세션이면 버린다. */
    private fun flushPendingToolResponses(resumed: Boolean) {
        val client = liveClient ?: return
        val now = SystemClock.elapsedRealtime()
        synchronized(pendingToolLock) {
            if (!resumed) {
                pendingToolResponses.clear()
                return
            }
            val it = pendingToolResponses.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (now - entry.atMs > PENDING_TOOL_TTL_MS) {
                    it.remove()
                    continue
                }
                val sent = try {
                    client.sendToolResponse(entry.id, entry.name, entry.response, entry.screenshot)
                } catch (_: Throwable) {
                    false
                }
                if (sent) {
                    it.remove()
                    armSpeechGateAfterToolResponse(entry.name)
                }
            }
        }
    }

    // ---------------------------------------------------------------- v1.2.6 GoAway 유휴 재연결

    private fun parseTimeLeftMs(timeLeft: String): Long {
        val t = timeLeft.trim().lowercase()
        if (t.isEmpty()) return DEFAULT_GOAWAY_MS
        val m = Regex("(\\d+(?:\\.\\d+)?)\\s*(ms|s|m)?").find(t) ?: return DEFAULT_GOAWAY_MS
        val v = m.groupValues[1].toDoubleOrNull() ?: return DEFAULT_GOAWAY_MS
        return when (m.groupValues[2]) {
            "ms" -> v.toLong()
            "m" -> (v * 60_000.0).toLong()
            else -> (v * 1000.0).toLong()
        }
    }

    /**
     * v1.2.6: GoAway 를 받으면 즉시 끊지 않는다. 모델 발화·도구 실행·오디오 재생이 끝나고
     * 재개 핸들이 최신(resumable)이 된 유휴 시점에 재연결해 resumable=false 구간 롤백 재발행을 막는다.
     * timeLeft 마감 5초 전에는 강제로 재연결한다.
     */
    private fun handleGoAway(timeLeft: String) {
        if (!running || quotaExhaustedAll) return
        val ms = parseTimeLeftMs(timeLeft)
        val now = SystemClock.elapsedRealtime()
        pendingGoAwayReconnect = true
        goAwayDeadlineAt = now + maxOf(1000L, ms - GOAWAY_SAFETY_MARGIN_MS)
        Log.i(TAG, "GoAway timeLeft=$timeLeft (${ms}ms) — deferring reconnect until idle")
        updateStatus(L.t("세션 전환 준비 중 ($timeLeft)", "Preparing session handoff ($timeLeft)"), COLOR_ORANGE)
        maybeRunPendingGoAway()
    }

    private fun maybeRunPendingGoAway() {
        if (!pendingGoAwayReconnect || !running || quotaExhaustedAll) return
        if (goAwayHandoffScheduled) return
        val now = SystemClock.elapsedRealtime()
        val timeUp = goAwayDeadlineAt > 0L && now >= goAwayDeadlineAt
        val idle = (toolExecutor?.isBusy() != true) && currentToolName == null &&
            (audioPlayer?.isActive() != true) && !modelGenerating
        if (timeUp || (idle && resumptionHandle.isNotBlank())) {
            if (timeUp && resumptionHandle.isBlank()) {
                // 핸들이 없으면 새 세션으로 이어서 연결한다.
                Log.i(TAG, "GoAway deadline reached without resumption handle — reconnecting fresh")
            }
            pendingGoAwayReconnect = false
            goAwayHandoffScheduled = true
            mainHandler.removeCallbacks(goAwayCheckRunnable)
            updateStatus(L.t("세션을 이어서 다시 연결하는 중…", "Reconnecting seamlessly…"), COLOR_ORANGE)
            scheduleReconnect(150L)
            return
        }
        mainHandler.removeCallbacks(goAwayCheckRunnable)
        mainHandler.postDelayed(goAwayCheckRunnable, GOAWAY_CHECK_INTERVAL_MS)
    }

    /**
     * v1.2.2: 캡처 영역(regionW×regionH)이 바뀌었을 때 좌표 매핑과 표시 크기를 갱신한다.
     *  - region == 전체 디스플레이 크기(±2px)면 전체 화면 공유: origin=(0,0), 항상 정확.
     *  - 다르면 Android 14+ '앱 하나만 공유'(또는 비정상 크롭): 공식 API로 원점을 알 수 없으므로
     *    AccessibilityWindowInfo(TYPE_APPLICATION) 중 캡처 크기와 ±2px 일치하는 창이 정확히 하나일 때만
     *    그 (left, top)을 원점으로 추정한다. 추정 불가면 reliable=false로 두고 모델에 경고를 전달한다.
     */
    private fun handleContentSizeChanged(
        regionW: Int,
        regionH: Int,
        newCapW: Int,
        newCapH: Int,
        fromWindowSwitch: Boolean = false
    ) {
        if (regionW <= 0 || regionH <= 0) return
        // v1.2.8-test (code 58): 창 캡처 활성 중에는 합성 프레임이 전체 디스플레이 기준이므로
        // MediaProjection 의 (단일 앱 공유 등) 영역 변경으로 매핑을 덮어쓰지 않는다.
        if (windowCaptureActive && !fromWindowSwitch) return
        val (dw, dh) = ScreenMetrics.displaySize(this)
        if (dw <= 0 || dh <= 0) return
        val full = kotlin.math.abs(regionW - dw) <= 2 && kotlin.math.abs(regionH - dh) <= 2
        var ox = 0
        var oy = 0
        var reliable = true
        if (!full) {
            val origin = try {
                SkyAccessibilityService.instance?.findCapturedRegionOrigin(regionW, regionH)
            } catch (_: Throwable) {
                null
            }
            if (origin != null) {
                ox = origin.first
                oy = origin.second
            } else {
                reliable = false
            }
        }
        val mappingChanged = !full || ox != 0 || oy != 0 || !reliable
        val sizeChanged = dw != screenWidth || dh != screenHeight || newCapW != captureWidth || newCapH != captureHeight
        CoordinateSpace.update(
            CoordinateSpace.Mapping(
                displayW = dw, displayH = dh,
                originX = ox, originY = oy,
                regionW = regionW, regionH = regionH,
                fullDisplay = full, reliable = reliable
            )
        )
        if (!sizeChanged && !mappingChanged) return
        screenWidth = dw
        screenHeight = dh
        captureWidth = newCapW
        captureHeight = newCapH
        Log.i(
            TAG,
            "Content size changed: display=${dw}x${dh} region=${regionW}x${regionH} origin=($ox,$oy) full=$full reliable=$reliable capture=${newCapW}x${newCapH}"
        )
        // 다음 재연결에 새 크기가 반영되도록 setup 메시지를 다시 만든다. (현재 세션은 유지)
        // v1.2.0: 세션 재개 핸들·컨텍스트 압축 설정도 함께 반영한다.
        rebuildSetupMessage()
    }

    /**
     * v1.2.0: 현재 화면 크기·영구 메모리·세션 재개(핸들/압축) 설정을 반영해 setup 메시지를 다시 만든다.
     */
    private fun rebuildSetupMessage(includeThinking: Boolean = !thinkingFallbackTried) {
        if (screenWidth <= 0 || screenHeight <= 0 || captureWidth <= 0 || captureHeight <= 0) return
        try {
            setupMessage = LiveProtocol.buildSetupMessage(
                modelId.ifBlank { SecureSettings(this).modelId },
                screenWidth, screenHeight, captureWidth, captureHeight,
                includeThinkingConfig = includeThinking,
                memorySection = currentMemorySection(),
                includeContextWindowCompression = contextCompressionEnabled,
                resumptionHandle = resumptionHandle,
                includeRecognitionTuning = recognitionTuningEnabled,
                includeBlockingFunctions = blockingFunctionsEnabled,
                includeTurnCoverage = turnCoverageEnabled
            )
        } catch (t: Throwable) {
            Log.w(TAG, "rebuild setupMessage failed", t)
        }
    }

    /**
     * v1.2.2: 도구 결과·모델 프롬프트에 싣는 현재 좌표 매핑 정보.
     *  - screenWidth/screenHeight: 전체 디스플레이(px, 상태바·내비바·컷아웃 포함)
     *  - captureWidth/captureHeight: 지금 AI가 보는 JPEG 크기
     *  - capture_region: 캡처 영역 원점·크기·전체 화면 여부·신뢰 여부
     *  - capture_warning: 단일 앱 공유로 좌표가 어긋날 수 있을 때 주는 경고
     */
    fun coordinateInfoJson(): JSONObject {
        val (dw, dh) = ScreenMetrics.displaySize(this)
        val m = CoordinateSpace.current(this)
        val (cw, ch) = currentCaptureSize()
        val o = JSONObject()
            .put("screenWidth", dw)
            .put("screenHeight", dh)
            .put("captureWidth", cw)
            .put("captureHeight", ch)
        val region = JSONObject()
            .put("full_display", m.fullDisplay)
            .put("origin_x", m.originX)
            .put("origin_y", m.originY)
            .put("region_w", m.regionW)
            .put("region_h", m.regionH)
            .put("reliable", m.reliable)
        o.put("capture_region", region)
        if (!m.fullDisplay) {
            o.put(
                "capture_warning",
                if (m.reliable) {
                    "지금 화면 공유는 '앱 하나만 공유'입니다. 캡처 영역(${m.regionW}×${m.regionH}, 원점 ${m.originX},${m.originY})에 맞춰 좌표를 보정하고 있습니다."
                } else {
                    "지금 화면 공유는 '앱 하나만 공유'이고 캡처 영역 원점을 알 수 없어 좌표가 어긋날 수 있습니다. 사용자에게 화면 공유를 '전체 화면'으로 다시 시작해 달라고 짧게 안내하세요."
                }
            )
        } else if (!m.reliable) {
            o.put("capture_warning", "캡처 영역 매핑을 확인하지 못해 좌표가 어긋날 수 있습니다.")
        }
        return o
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
            Log.e(TAG, "connectLive failed: ${SecretRedactor.redactThrowable(t)}")
            AgentState.recordCrash(L.t("Live 연결 오류", "Live connection error"), t)
            updateStatus(L.t("연결 오류 · 재연결 중…", "Connection error · reconnecting…"), COLOR_ORANGE)
            scheduleReconnect(2000L)
        }
    }

    private fun connectLiveInternal() {
        if (quotaExhaustedAll) return
        // v1.2.8-test (code 54): 새 연결 시도(재연결 포함) — 배지는 "연결 중" 상태로 돌아간다.
        markConnecting()
        val old = liveClient
        liveClient = null
        try {
            old?.disconnect()
        } catch (_: Throwable) {
        }
        audioRouter?.resetForNewSession()
        speakingNotified = false
        selfHeardFilter.reset()
        userTurnTracker.onModelTurnComplete()
        // v1.2.8-test (code 57): 재연결(세션 재개·새 세션·WebRTC→WS 폴백)은 도구 실행기(toolExecutor)의
        //  ActionScopeGuard·TaskChecklist 를 리셋하지 않는다. 마지막 사용자 목표·부작용 허용을 그대로 쥐고
        //  rebuildSetupMessage() 의 [진행 중인 요청] 줄로 모델에게도 다시 알려 준다.
        //  (초기화는 사용자가 세션을 종료하는 stopAgent() → toolExecutor.shutdown() 에서만 일어난다.)
        // v1.2.8-test (code 53): 새 세션은 기준 화질(1280px/JPEG80/1100ms)에서 시작한다.
        adaptiveNetwork.reset()
        applyAdaptiveNetworkParams(force = true)
        // v1.2.7 (code 45): 새 소켓/세션 재개 — 이전 세션에 보낸 프레임 기억을 버리고 같은 화면이라도
        // 첫 프레임을 다시 보낸다(재연결 직후 모델이 화면을 말고 남게 되는 문제 차단).
        videoPacer.onNewSession()
        // v1.2.10-test (code 75): 이전 세션의 보류 프레임·예약을 폐기한다(새 세션에 구 화면 누출 방지).
        clearPendingVideoFrame()
        lastSentFrameDigest = 0L
        hasFrameDigest = false
        modelGenerating = false
        pendingGoAwayReconnect = false
        goAwayDeadlineAt = 0L
        mainHandler.removeCallbacks(goAwayCheckRunnable)
        lastOutputDelta = ""
        lastOutputDeltaAt = 0L
        synchronized(memoryLock) { resetMemoryTurnLocked() }

        // v1.2.9-test (code 69): 장시간 유휴 뒤 재연결이면 이전 세션 컨텍스트를 끊는다.
        //  - 1시간 넘게 이어진 세션은 contextWindowCompression 으로 압축돼도 옛 작업 대상·도구 흔적이 문맥에 남는다.
        //  - 진행 중 작업이 없고 마지막 사용자 발화로부터 IDLE_SESSION_ROTATE_MS 이상 지났으면 재개 핸들을 버리고
        //    새 세션으로 시작한다(장기 기억 facts 는 systemInstruction 으로 그대로 이어진다).
        if (resumptionHandle.isNotBlank() && !rotatedSinceLastUserTurn && shouldRotateIdleSession()) {
            resumptionHandle = ""
            rotatedSinceLastUserTurn = true
            pendingFreshSessionNotice = true
            Log.i(TAG, "idle session rotation — starting a fresh session without resumption handle")
            try {
                AgentState.addToolLog(L.t("오래 쉬었던 대화라 새 세션으로 시작합니다", "Started a fresh session after a long idle"))
            } catch (_: Throwable) {
            }
        }

        // v1.1.4: 재연결 때마다 최신 기억([장기 기억])을 setup 시스템 프롬프트에 다시 싣는다.
        // v1.2.0: 저장된 재개 핸들(sessionResumption.handle)과 컨텍스트 압축 설정도 함께 반영한다.
        rebuildSetupMessage()

        val setup = setupMessage ?: return
        connectingWithHandle = resumptionHandle.isNotBlank()
        liveSocketOpened = false
        goAwayHandoffScheduled = false
        liveSetupCompleted = false
        liveGotResponse = false
        liveConnectStartedAt = SystemClock.elapsedRealtime()

        val holder = arrayOfNulls<LiveSessionClient>(1)
        val listener = object : GeminiLiveClient.Listener {
            private fun isCurrent(): Boolean = holder[0] === liveClient

            override fun onOpen() {
                if (!isCurrent()) return
                liveSocketOpened = true
                updateStatus(L.t("연결 중…", "Connecting…"), COLOR_YELLOW)
            }

            override fun onSetupComplete() {
                if (!isCurrent()) return
                liveSetupCompleted = true
                liveSocketOpened = false
                // v1.2.8-test (code 54): 연결 완료 — 배지를 "제미나이가 사용 중"으로 전환한다.
                markConnected()
                // setup 이 성공했으니 다음 setup 거부 때도 폴백을 다시 쓸 수 있게 플래그를 되돌린다.
                // (압축이 거부됐으면 contextCompressionEnabled=false 가 유지되므로 다시 시도하지 않는다)
                compressionFallbackTried = false
                resumptionFallbackTried = false
                recognitionFallbackTried = false
                blockingFallbackTried = false
                turnCoverageFallbackTried = false
                reconnectAttempts = 0
                reconnectNoticeShown = false
                goAwayHandoffScheduled = false
                // v1.2.9-test (code 65): 새 세션(클린 재연결 포함) — 억제·필러 워치독·IN_PROGRESS 보류·채팅 폴백 상태를 초기화한다.
                suppressServerOutput = false
                mainHandler.removeCallbacks(suppressTimeoutRunnable)
                resetTurnGuardsForNewSession()
                modelGenerating = false
                // v1.2.10-test (code 76): 세션 시작·재개 직후 — 이전 턴 권한과 남은 배치를 닫는다(사용자 발화 없이 자발 호출 금지).
                try {
                    toolExecutor?.onSessionConnected()
                } catch (_: Throwable) {
                }
                // v1.2.6: 소켓이 없을 때 보관해 둔 toolResponse 가 있으면 재개 세션에 다시 보낸다.
                flushPendingToolResponses(connectingWithHandle)
                // v1.2.0: 재개 핸들로 연결됐으면 "세션을 이어서 연결했어요" 를 자막·상태로 짧게 알린다.
                if (connectingWithHandle) {
                    showSessionNotice("🔁 " + L.sessionResumedNotice())
                } else if (pendingFreshSessionNotice) {
                    pendingFreshSessionNotice = false
                    showSessionNotice("🔄 " + L.sessionFreshNotice())
                }
                updateStatus(
                    if (screenCapturer != null || windowCapturer != null) L.t("듣는 중", "Listening")
                    else L.t("듣는 중 · 화면 캡처 없음", "Listening · no screen capture"),
                    COLOR_GREEN
                )
                AgentState.addToolLog(L.t("세션 연결됨", "Session connected"))
                // 세션이 정상 연결됐으니 이전에 남아 있던 크래시 안내는 지운다.
                AgentState.clearCrash()
                // v1.2.7 (code 45): 새 세션(재개 포함)에는 이전에 보낸 화면이 없다 — 최신 화면 1장을 즉시 보낸다.
                videoPacer.onNewSession()
                clearPendingVideoFrame()
                lastSentFrameDigest = 0L
                pendingToolScreenshot = null
                clearPendingToolBitmap()
                requestImmediateFrame()
                refreshDiagnostics()
                maybeRunPendingGoAway()
            }

            /** v1.2.0: 서버가 세션 재개 핸들을 갱신해 주면 최신 핸들을 보관한다. */
            override fun onSessionResumptionUpdate(handle: String, resumable: Boolean) {
                if (!isCurrent()) return
                if (resumable && handle.isNotEmpty()) {
                    resumptionHandle = handle
                    Log.i(TAG, "session resumption handle updated (len=${handle.length})")
                    maybeRunPendingGoAway()
                } else if (!resumable) {
                    // v1.2.6: 생성·도구 실행 중에는 체크포인트가 없다 — 보관 중인 마지막 핸들은 유지한다.
                    Log.i(TAG, "session resumption resumable=false (checkpoint unavailable right now)")
                }
            }

            override fun onAudioData(pcm: ByteArray) {
                if (!isCurrent()) return
                // v1.2.8-test (code 61): 수동 정지 뒤 서버의 남은 응답 오디오는 재생하지 않는다(다음 턴까지).
                if (suppressServerOutput) {
                    // v1.2.9-test (code 65): 필러 루프 억제 뒤에도 서버가 계속 출력하면 클린 재연결로 에스컬레이션한다.
                    maybeEscalateFillerLoop()
                    return
                }
                // v1.2.9-test (code 65): 모델 응답이 시작됐다 — 채팅 폴백·화면 프레임 일시정지를 해제한다.
                noteServerResponseStarted()
                // v1.2.10-test (code 76): 모델이 실제로 말했다 — 전사가 아직 비어 있어도 질문·보고일 수 있으므로 넛지 금지 근거.
                modelSpokeAudioSinceLastTool = true
                liveGotResponse = true
                modelGenerating = true
                // v1.2.8-test (code 61): 이번 턴에 모델 응답이 시작됐다 — 늦게 온 WS 사용자 전사의 잔정 되돌림 방지.
                modelRespondedInTurn = true
                cancelStallTimers()
                AgentState.clearInterim()
                // v1.2.9-test (code 71): 행동 요청 턴에서 toolCall 전 사전 예고 오디오는 잠시 보류한다.
                val nowMs = SystemClock.uptimeMillis()
                val feed = try {
                    speechGate.feedAudio(pcm, nowMs).also { speechGate.poll(nowMs) }
                } catch (_: Throwable) {
                    PreToolSpeechGate.Feed.PASS
                }
                drainSpeechGateFlush()
                if (feed == PreToolSpeechGate.Feed.HELD) {
                    syncSpeechGateHoldTimer()
                    return
                }
                selfHeardFilter.recordModelAudio(nowMs)
                audioPlayer?.enqueue(pcm)
                if (currentToolName == null) setActivity(AgentActivityState.SPEAKING)
                if (!speakingNotified) {
                    speakingNotified = true
                    updateStatus(L.t("말하는 중", "Speaking"), COLOR_GREEN)
                }
            }

            override fun onInterrupted() {
                if (!isCurrent()) return
                // v1.0.7: 사용자가 말을 시작해 서버가 interrupted:true를 보내면 재생 중이던 모델 음성을
                // 즉시 비우고(대기 큐 + AudioTrack 버퍼 flush) 사용자의 새 발화를 듣는다.
                audioPlayer?.flush()
                // v1.2.9-test (code 71): 바지인 — 보류 중이던 사전 예고 버퍼를 즉시 폐기한다.
                userInterruptedThisTurn = true
                try {
                    speechGate.cancel()
                } catch (_: Throwable) {
                }
                // v1.2.6: 에코 윈도우를 즉시 끝내 사용자의 새 발화를 지연 없이 통과시키고,
                //         대기 중 도구는 취소·이미 실행된 도구는 stale 응답을 보내지 않게 한다.
                audioRouter?.onInterrupted()
                // v1.2.8-test (code 61): 묶음 작업·대기는 남은 스텝까지 즉시 취소된다.
                val cancelledTools = toolExecutor?.onInterrupted() ?: false
                userTurnTracker.onModelInterrupted()
                completionClaimGuard.onModelTurnComplete()
                modelGenerating = false
                modelRespondedInTurn = false
                speakingNotified = false
                suppressServerOutput = false
                mainHandler.removeCallbacks(suppressTimeoutRunnable)
                // v1.2.9-test (code 65): 인터럽트 — IN_PROGRESS 보류·채팅 폴백·필러 워치독 상태 정리.
                resetTurnGuardsForNewSession()
                cancelStallTimers()
                AgentState.clearInterim()
                setActivity(AgentActivityState.LISTENING)
                // v1.1.4: 도구까지 진행했던 작업이 중단됐으면 중단됨으로 기록한다.
                recordMemoryTurn(prefixOverride = L.t("중단됨", "Interrupted"))
                // v1.2.9-test (code 69): 바지인으로 모델 응답이 끊겼다 — 진행 중 목표를 INTERRUPTED 로(재연결 비주입).
                // v1.2.10-test (code 77, Gemini Round 1 RC-A8): 모델이 질문을 말하는 도중의 바지인이면 질문 대기(AWAITING_*)를
                //  유지한다 — 사용자의 다음 말은 "그 질문의 답"이다. 음성 출력 전사가 질문 어미를 담고 있으면 실행 중이었어도
                //  질문 대기로 올린다(바지인으로 끊긴 응답도 답을 기다린다).
                val interruptedOut = try {
                    userTurnOutputTranscript.toString()
                } catch (_: Throwable) {
                    ""
                }
                val questionHeard = interruptedOut.isNotBlank() &&
                    QuestionMarkerPolicy.isStrictDirectQuestion(interruptedOut) &&
                    !QuestionMarkerPolicy.isCourtesyClosingQuestion(interruptedOut)
                toolExecutor?.onModelInterrupted(manual = false, modelAskedQuestion = questionHeard)
                synchronized(memoryLock) { memoryAwaitingUser = true }
                // 끊긴 답변은 여기서 턴을 닫아, 뒤이어 들어오는 사용자의 새 말이 새 턴 자막으로 보이게 한다.
                AgentState.closeTurn()
                overlay.onTurnComplete()
                // v1.2.8-test (code 61): 묶음 작업을 끊은 직후 반쯤 바뀐 화면을 1 FPS 쿨다운을 기다리지 않고 1회 보낸다.
                if (cancelledTools) mainHandler.postDelayed({ requestImmediateFrame() }, BARGE_IN_FRAME_DELAY_MS)
                if (running && currentToolName == null) updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
                maybeRunPendingGoAway()
            }

            /** v1.2.6: 모델이 현재 세그먼트 생성을 마침(오디오 재생만 남음). */
            override fun onGenerationComplete() {
                if (!isCurrent()) return
                modelGenerating = false
                // v1.2.8-test (code 61): 생성 세그먼트가 끝났어도 오디오 재생이 남아 있으므로 SPEAKING 유지.
                maybeRunPendingGoAway()
            }

            override fun onTurnComplete() {
                if (!isCurrent()) return
                handleModelTurnComplete("")
            }

            /** v1.2.9-test (code 65): interactionStatus 와 함께 온 turnComplete (IN_PROGRESS = 배경 추론 중간 세그먼트). */
            override fun onTurnComplete(interactionStatus: String) {
                if (!isCurrent()) return
                handleModelTurnComplete(interactionStatus)
            }

            override fun onInputTranscription(text: String) {
                if (!isCurrent()) return
                // v1.1.7: 제어 토큰·제어문자·깨진 유니코드는 자막/기억에 넣기 전에 걸러 낸다.
                val clean = TranscriptSanitizer.cleanDelta(text)
                if (clean.isEmpty()) return
                val nowMs = SystemClock.uptimeMillis()
                // v1.2.6: AI 목소리 에코가 사용자 발화로 전사된 경우 자막·작업 기록에서 버린다.
                if (selfHeardFilter.isSelfHeard(clean, nowMs)) {
                    Log.i(TAG, "self-heard inputTranscription dropped: ${clean.take(80)}")
                    return
                }
                Log.i(TAG, "inputTranscription(+${clean.length}): ${clean.take(80)}")
                // v1.2.8-test (code 61): 새 발화 시작 — 수동 정지 억제 해제·무응답 타이머 리셋·활동 표시.
                //  잠정(interim) 자막 슬롯은 확정 델타가 왔으므로 바로 비운다.
                suppressServerOutput = false
                mainHandler.removeCallbacks(suppressTimeoutRunnable)
                AgentState.clearUserInterim()
                // v1.2.8-test (code 61): 도구 실행 중에는 무응답 타이머를 시작하지 않는다(EXECUTING를 THINKING 이 덮지 않게).
                if (currentToolName == null) {
                    cancelStallTimers()
                    restartStallTimers()
                }
                mainHandler.removeCallbacks(interimExpireRunnable)
                mainHandler.postDelayed(interimExpireRunnable, INTERIM_EXPIRE_MS)
                setActivity(AgentActivityState.LISTENING)
                if (currentToolName == null && AgentState.status.value != L.t("듣는 중", "Listening")) {
                    updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
                }
                // v1.2.6: 새 사용자 발화의 시작이면 도구 중복 차단 턴을 올린다(반복 요청이면 재실행 허용).
                val turnEvent = userTurnTracker.onInputDelta(clean, nowMs)
                // v1.2.9-test (code 69): 새 사용자 턴 시각 — 유휴 세션 회전 판정용.
                if (turnEvent.newTurn) {
                    lastUserTurnAtElapsed = SystemClock.elapsedRealtime()
                    rotatedSinceLastUserTurn = false
                }
                // v1.2.8-test (code 61): 새 사용자 턴이면 응답 플래그 초기화. WS 경로에서만 모델 응답 전까지
                //  잠정 스타일(기울임)로 보여 준다. 단 모델 응답이 이미 시작된 뒤 늦게 도착한 확정 조각은 되돌리지 않는다.
                if (turnEvent.newTurn) modelRespondedInTurn = false
                if (!liveUsingWebRtc && !modelRespondedInTurn) AgentState.markUserProvisional()
                // v1.2.7-test (code 51): 조각(delta)이 아니라 이번 턴의 누적 전체 발화를 넘겨야
                //  의도-범위 가드·체크리스트가 "인스타에서 디엠 눌러" 전체를 본다.
                val fullUtterance = userTurnTracker.currentUtterance()
                try {
                    if (turnEvent.newTurn) DiagnosticJournal.onUserTurn(fullUtterance)
                    else DiagnosticJournal.onUserUtterance(fullUtterance)
                } catch (_: Throwable) {
                }
                if (turnEvent.newTurn || turnEvent.repeatAllowed) {
                    if (turnEvent.newTurn) {
                        // v1.2.6 (code 47): 새 사용자 턴 — 전송 클레임 가드 초기화.
                        completionClaimGuard.onNewUserTurn()
                        // v1.2.9-test (code 65): 새 음성 턴 — 필러 워치독·채팅 폴백·IN_PROGRESS 보류 상태 초기화.
                        resetTurnGuardsForNewSession()
                        try {
                            fillerWatchdog.onUserTurn(nowMs)
                        } catch (_: Throwable) {
                        }
                    }
                    toolExecutor?.onNewUserTurn(turnEvent.repeatAllowed, fullUtterance)
                } else {
                    toolExecutor?.onUserUtterance(fullUtterance)
                }
                // v1.2.7 (code 45): 새 사용자 발화가 시작되면 최신 화면 1장을 다시 보내
                // "말을 들은 시점의 화면"이 모델 컨텍스트 끝에 오게 한다(1 FPS 쿨다운은 페이서가 지킨다).
                // v1.2.9-test (code 71): 새 사용자 턴이면 게이트·넛지 상태를 초기화하고, 발화가 쌓이는 동안
                //  "행동 요청 턴" 여부를 갱신한다(모델 첫 출력 전까지만 반영).
                if (turnEvent.newTurn) {
                    try {
                        onSpeechGateNewUserTurn()
                    } catch (_: Throwable) {
                    }
                }
                try {
                    updateSpeechGateEligibility(fullUtterance)
                } catch (_: Throwable) {
                }
                if (turnEvent.newTurn) requestImmediateFrame()
                lastInputDiag = clean.take(40)
                if (turnEvent.newTurn) refreshDiagnostics()
                noteMemoryUserDelta(clean)
                AgentState.appendUserText(clean)
                overlay.updateTranscript(AgentState.turns.value)
            }

            /**
             * v1.2.8-test (code 61): 잠정 사용자 전사(표시 전용).
             *  - Live Interactions(WebRTC)의 interim 델타: 서버 가설 전체 교체형이므로 항상 최신 값으로 교체한다.
             *  - WS interimInputTranscription: 있으면 그대로 잠정 슬롯에 넣는다.
             *  - 기억·UserTurnTracker·ActionScopeGuard·SendClaimGuard 에는 절대 넣지 않는다.
             */
            override fun onInputInterim(text: String) {
                if (!isCurrent()) return
                val clean = TranscriptSanitizer.cleanDelta(text)
                if (clean.isEmpty()) return
                val nowMs = SystemClock.uptimeMillis()
                if (selfHeardFilter.isSelfHeard(clean, nowMs)) return
                lastInputDiag = clean.take(40)
                // v1.2.8-test (code 61): 정지 직후 바로 새 말을 걸면 다음 모델 응답부터 억제를 푼다.
                suppressServerOutput = false
                mainHandler.removeCallbacks(suppressTimeoutRunnable)
                AgentState.setUserInterim(clean)
                overlay.updateTranscript(AgentState.turns.value)
                mainHandler.removeCallbacks(interimExpireRunnable)
                mainHandler.postDelayed(interimExpireRunnable, INTERIM_EXPIRE_MS)
                if (currentToolName == null) {
                    if (AgentState.status.value != L.t("듣는 중", "Listening")) {
                        updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
                    }
                    setActivity(AgentActivityState.LISTENING)
                    cancelStallTimers()
                    restartStallTimers()
                }
            }

            override fun onOutputTranscription(text: String) {
                if (!isCurrent()) return
                // v1.2.8-test (code 61): 수동 정지 뒤 남은 응답 전사는 버린다.
                if (suppressServerOutput) {
                    // v1.2.9-test (code 65): 필러 루프 억제 뒤에도 서버가 계속 전사를 보내면 클린 재연결로 에스컬레이션한다.
                    maybeEscalateFillerLoop()
                    return
                }
                val clean = TranscriptSanitizer.cleanDelta(text)
                if (clean.isEmpty()) return
                val nowMs = SystemClock.uptimeMillis()
                // v1.2.6: 같은 출력 조각이 연속으로 다시 오면(재연결·서버 중복) 자막에 두 번 붙이지 않는다.
                if (clean == lastOutputDelta && clean.length >= 2 && nowMs - lastOutputDeltaAt < OUTPUT_DUP_WINDOW_MS) {
                    Log.i(TAG, "duplicate outputTranscription chunk dropped: ${clean.take(60)}")
                    return
                }
                // v1.2.9-test (code 65): 모델 응답이 시작됐다 — 채팅 폴백 예약·화면 프레임 일시정지 해제.
                noteServerResponseStarted()
                // v1.2.9-test (code 65): 필러 루프 워치독 — toolCall 없이 맞장구·대기 멘트만 반복하면 즉시 끊는다.
                try {
                    val verdict = fillerWatchdog.onOutputDelta(clean, nowMs)
                    if (verdict.triggered) {
                        Log.w(TAG, "filler loop watchdog triggered: ${verdict.reason}")
                        stopFillerLoop(verdict.reason)
                        return
                    }
                } catch (_: Throwable) {
                }
                lastOutputDelta = clean
                lastOutputDeltaAt = nowMs
                liveGotResponse = true
                modelGenerating = true
                modelRespondedInTurn = true
                cancelStallTimers()
                AgentState.clearInterim()
                // v1.2.9-test (code 71): 이번 사용자 턴의 원시 전사 누적(예고-멈춤 넛지 판정용 — 게이트 앞단).
                if (userTurnOutputTranscript.length < USER_TURN_TRANSCRIPT_CAP) {
                    userTurnOutputTranscript.append(clean)
                }
                // v1.2.9-test (code 71): 행동 요청 턴에서 toolCall 전 사전 예고·중간 중계는 잠시 보류한다.
                val feed = try {
                    speechGate.feedTranscript(clean, nowMs).also { speechGate.poll(nowMs) }
                } catch (_: Throwable) {
                    PreToolSpeechGate.Feed.PASS
                }
                drainSpeechGateFlush()
                if (feed == PreToolSpeechGate.Feed.HELD) {
                    syncSpeechGateHoldTimer()
                    return
                }
                if (currentToolName == null) setActivity(AgentActivityState.SPEAKING)
                deliverOutputTranscript(clean, nowMs)
            }

            /** v1.2.8 (code 46): serverContent.modelTurn 수신 — 조건부 Hybrid VAD 대기 상태를 즉시 취소한다. */
            override fun onModelTurn() {
                if (!isCurrent()) return
                if (suppressServerOutput) return
                noteServerResponseStarted()
                modelRespondedInTurn = true
                cancelStallTimers()
                AgentState.clearInterim()
                audioRouter?.onModelTurn()
            }

            override fun onToolCall(id: String, name: String, args: JSONObject) {
                if (!isCurrent()) return
                // v1.2.8-test (code 61): 수동 정지 직후 도착한 남은 도구 호출은 실행하지 않고
                //  즉시 취소 응답만 보낸다(BLOCKING 모드 교착 방지 — 다음 사용자 발화·턴 종료로 억제 해제).
                if (suppressServerOutput) {
                    // v1.2.9-test (code 65): 억제 뒤에도 도구 호출이 계속 오면 클린 재연결로 에스컬레이션한다.
                    maybeEscalateFillerLoop()
                    try {
                        val cancelled = JSONObject()
                            .put("status", "cancelled_by_user")
                            .put("ok", false)
                            .put("action_performed", false)
                            .put("executed_now", false)
                            .put("completed_action", false)
                            .put("not_done_yet", true)
                            .put("message", L.t("사용자가 중단했습니다", "Stopped by the user"))
                        sendOrQueueToolResponse(id, name, cancelled)
                    } catch (_: Throwable) {
                    }
                    return
                }
                // v1.2.9-test (code 65): 이번 턴은 도구 호출이 왔다 — 필러 루프 워치독 조건 해제 + 응답 시작 표시.
                noteServerResponseStarted()
                // v1.2.10-test (code 76): 도구 호출 뒤 모델 발화 여부를 새로 센다.
                modelSpokeAudioSinceLastTool = false
                try {
                    fillerWatchdog.onToolCall()
                } catch (_: Throwable) {
                }
                // v1.2.9-test (code 71): 도구 호출이 왔다 — 보류 중이던 사전 예고(오디오·전사)는 폐기한다.
                // v1.2.10-test (code 75): 보류분이 **질문**이면 읽기 전용 조회 도구(get_ui_tree·get_screen_elements)에 한해
                //  폐기하지 않고 즉시 플러시한다(질문+도구 동시 호출로 질문이 사라지던 경로 제거). 액션 도구와 함께 온 질문은
                //  묻게 하고 동시에 실행하는 모순이므로 종전처럼 폐기하되 위반율을 로깅·계측한다.
                toolCallsThisUserTurn += 1
                try {
                    val readOnly = PreToolSpeechGate.isReadOnlyQueryTool(name)
                    val dropped = speechGate.onToolCall(SystemClock.uptimeMillis(), readOnly)
                    if (dropped.questionFlushed) {
                        dilemmaQuestionFlushedTotal += 1L
                        Log.i(TAG, "speech gate flushed dilemma question before read-only tool (${name.take(40)}, holdMs=${dropped.holdMs})")
                        drainSpeechGateFlush()
                    } else if (dropped.questionDropped) {
                        dilemmaQuestionPlusActionToolTotal += 1L
                        Log.w(TAG, "dilemma_question_plus_action_tool: question dropped with action tool ${name.take(40)} (${dropped.pcmBytes}B, ${dropped.transcriptChars} chars)")
                    } else if (!dropped.isEmpty) {
                        Log.i(TAG, "speech gate dropped pre-tool speech (${dropped.pcmBytes}B, ${dropped.transcriptChars} chars, holdMs=${dropped.holdMs})")
                    }
                } catch (_: Throwable) {
                }
                syncSpeechGateHoldTimer()
                liveGotResponse = true
                modelGenerating = true
                modelRespondedInTurn = true
                cancelStallTimers()
                AgentState.clearInterim()
                audioRouter?.onToolCall()
                noteMemoryToolCallStart()
                toolExecutor?.handleToolCall(id, name, args)
            }

            override fun onToolCallCancellation(ids: List<String>) {
                if (!isCurrent()) return
                toolExecutor?.cancel(ids)
            }

            override fun onGoAway(timeLeft: String) {
                if (!isCurrent()) return
                // v1.2.6: 즉시 끊지 않고 모델·도구·오디오가 유휴해지고 재개 핸들이 준비된 시점에 연결한다.
                handleGoAway(timeLeft)
            }

            override fun onClosed(code: Int, reason: String) {
                if (!isCurrent() || !running) return
                Log.w(TAG, "Live closed code=$code reason=${reason.take(300)}")
                pendingGoAwayReconnect = false
                mainHandler.removeCallbacks(goAwayCheckRunnable)
                modelGenerating = false
                modelRespondedInTurn = false
                // v1.2.8-test (code 61): 끊긴 세션의 무응답 타이머·잠정 자막·수동 정지 억제를 정리한다.
                cancelStallTimers()
                AgentState.clearInterim()
                suppressServerOutput = false
                mainHandler.removeCallbacks(suppressTimeoutRunnable)
                // v1.2.9-test (code 71): 세션이 끊겼다 — 게이트 버퍼·넛지 보류를 폐기한다.
                try {
                    speechGate.cancel()
                } catch (_: Throwable) {
                }
                clearPendingVideoFrame()
                syncSpeechGateHoldTimer()
                pendingStallNudge = false
                mainHandler.removeCallbacks(stallNudgeFlushRunnable)
                setActivity(AgentActivityState.LISTENING)
                // v1.2.8-test (code 54): 재연결·모델 전환으로 이어지는 종료는 "연결 중" 유지(터미널이면 아래에서 FAILED).
                markConnecting()
                // v1.1.11: 할당량 초과(1008/1011 quota, 429 등)면 다음 프리셋 모델로 자동 전환한다.
                if (isQuotaClosed(code, reason)) {
                    handleQuotaExceeded("code=$code reason=${reason.take(160)}")
                    return
                }
                // v1.2.8-test (code 54): 인증/권한 거절(401/403 등)은 재시도해도 같으므로 "연결 실패"를 보여 주고 정리한다.
                if (isTerminalAuthFailure(RuntimeException(reason))) {
                    // v1.2.8-test (code 61): 원문 코드Beskjeftigelse 사람 말 안내만 보여 준다.
                    val authNotice = ConnectionNoticePolicy.notice(ConnectionIssue.AUTH_FAILED, code, L.isKo)
                    updateStatus(authNotice.captionText, COLOR_RED)
                    markConnectionFailedAndStop("closed auth: ${reason.take(120)}")
                    return
                }
                // v1.2.0: goAway 로 이미 재연결을 예약했으면 곧바로 이어 붙인다.
                if (goAwayHandoffScheduled) {
                    scheduleReconnect(150L)
                    return
                }
                // v1.2.0: setup 단계에서 거부됐으면 컨텍스트 압축 → 재개 핸들 순으로 자동 폴백
                if (trySetupFallbacks(code, reason, fromFailure = false)) {
                    scheduleReconnect(250L)
                    return
                }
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
                // (재개 핸들이 저장돼 있으면 다음 연결이 자동으로 그 핸들을 실어 맥락을 이어 받는다)
                // v1.2.8-test (code 61): "연결 끊김 (1006)…" 같은 원문 코드 대신 사람 말로 안내한다.
                val closeNotice = ConnectionNoticePolicy.notice(ConnectionNoticePolicy.issueForCloseCode(code), code, L.isKo)
                updateStatus(closeNotice.captionText, COLOR_ORANGE)
                showReconnectNotice()
                scheduleReconnect(nextBackoffMs())
            }

            override fun onFailure(t: Throwable) {
                if (!isCurrent() || !running) return
                Log.w(TAG, "Live failure: ${SecretRedactor.redact(t.message.orEmpty()).take(300)}")
                clearPendingVideoFrame()
                pendingGoAwayReconnect = false
                mainHandler.removeCallbacks(goAwayCheckRunnable)
                modelGenerating = false
                modelRespondedInTurn = false
                // v1.2.8-test (code 61): 끊긴 세션의 무응답 타이머·잠정 자막·수동 정지 억제를 정리한다.
                cancelStallTimers()
                AgentState.clearInterim()
                suppressServerOutput = false
                mainHandler.removeCallbacks(suppressTimeoutRunnable)
                setActivity(AgentActivityState.LISTENING)
                // v1.2.8-test (code 54): 폴백·전환·재연결 중에는 "연결 중" 유지(터미널이면 아래에서 FAILED).
                markConnecting()
                // v1.1.11: HTTP 429 / RESOURCE_EXHAUSTED / quota 초과면 다음 프리셋 모델로 자동 전환한다.
                if (isQuotaFailure(t)) {
                    handleQuotaExceeded(t.message ?: "quota")
                    return
                }
                if (goAwayHandoffScheduled) {
                    scheduleReconnect(150L)
                    return
                }
                // v1.2.0: setup 거부(서버 오류)면 압축 → 재개 핸들 순으로 자동 폴백
                if (trySetupFallbacks(-1, t.message ?: "", fromFailure = true)) {
                    scheduleReconnect(250L)
                    return
                }
                if (is1011Failure(t)) {
                    handleLiveServer1011(t.message ?: "Internal error")
                    return
                }
                if (retryWithoutThinkingIfNeeded()) {
                    scheduleReconnect(250L)
                    return
                }
                // v1.2.8-test (code 54): 401/403·API 키 무효 같은 인증 오류는 재시도해도 같으므로 터미널 실패로 알린다.
                if (isTerminalAuthFailure(t)) {
                    try {
                        AgentState.recordErrorMessage(
                            L.t("연결 실패", "Connection failed"),
                            (t.message ?: "auth error").take(200)
                        )
                    } catch (_: Throwable) {
                    }
                    val authNotice = ConnectionNoticePolicy.notice(ConnectionIssue.AUTH_FAILED, null, L.isKo)
                    updateStatus(authNotice.captionText, COLOR_RED)
                    markConnectionFailedAndStop("auth failure: ${t.message?.take(120)}")
                    return
                }
                // v1.1.5: IOException·1006 등 네트워크 일시 단절 — 짧은 백오프로 자동 재연결
                try {
                    AgentState.recordErrorMessage(
                        L.t("Gemini Live 오류", "Gemini Live error"),
                        (t.message ?: t.javaClass.simpleName).take(200)
                    )
                } catch (_: Throwable) {
                }
                updateStatus(ConnectionNoticePolicy.notice(ConnectionIssue.DROPPED, null, L.isKo).captionText, COLOR_ORANGE)
                showReconnectNotice()
                scheduleReconnect(nextBackoffMs())
            }
        }

        // v1.2.8-test (code 53): 모델별 이중 전송(WebRTC 우선 → WebSocket 자동 폴백 / gemini-4-live 는 WS 직행).
        val client = DualTransportLiveClient(listener, applicationContext, modelId) { isWebRtc, label ->
            onLiveTransportChanged(isWebRtc, label)
        }
        holder[0] = client
        liveClient = client
        client.connect(apiKey, setup)
    }

    /**
     * v1.2.9-test (code 65): turnComplete 처리.
     *  interactionStatus == "IN_PROGRESS" 는 배경 추론 모드(thinking LOW+)의 **중간 발화 세그먼트**다 —
     *  턴을 닫지 않고 계속 생성 중으로 두며, 13초 무응답 탈출 타이머를 건다.
     *  IDLE · REQUIRES_ACTION(deprecated, 서버 처리 완료 의미) · UNSPECIFIED · 필드 없음은 모두 턴 종료로 처리한다.
     *  (제미나이 협업 리뷰: 공식 InteractionStatus enum 주석 "REQUIRES_ACTION — Deprecated: Use IDLE instead")
     */
    private fun handleModelTurnComplete(interactionStatus: String) {
        val status = interactionStatus.trim().uppercase()
        if (status == "IN_PROGRESS") {
            val nowMs = SystemClock.uptimeMillis()
            val verdict = try {
                fillerWatchdog.onTurnComplete(status, nowMs)
            } catch (_: Throwable) {
                FillerLoopWatchdog.Verdict(false)
            }
            if (verdict.triggered) {
                Log.w(TAG, "filler loop watchdog triggered on turnComplete: ${verdict.reason}")
                stopFillerLoop(verdict.reason)
                return
            }
            // 중간 세그먼트 — 턴을 닫지 않는다. 상태는 계속 생성 중(배지 "사용 중"), 오디오 재생은 이어 간다.
            speakingNotified = false
            modelGenerating = true
            interactionInProgress = true
            // v1.2.9-test (code 71): IN_PROGRESS 에서는 게이트의 HOLDING 을 유지한다(타이머 리셋 없음).
            try {
                speechGate.onTurnCompleteInProgress()
            } catch (_: Throwable) {
            }
            cancelStallTimers()
            mainHandler.removeCallbacks(interactionInProgressRunnable)
            mainHandler.postDelayed(interactionInProgressRunnable, INTERACTION_IN_PROGRESS_TIMEOUT_MS)
            Log.i(TAG, "turnComplete(IN_PROGRESS) — intermediate segment, keeping turn open")
            return
        }
        interactionInProgress = false
        mainHandler.removeCallbacks(interactionInProgressRunnable)
        // v1.2.9-test (code 65): 채팅 텍스트가 빈 턴(내용 0)으로 끝났으면 clientContent 로 1회 폴백한다.
        //  단, 전송 직후 400ms 안에 온 빈 turnComplete 는 이전 IN_PROGRESS 턴이 늦게 뱉은 IDLE 일 수 있어 폴백하지 않는다.
        if (pendingChatText.isNotEmpty() && !modelRespondedInTurn) {
            val t = pendingChatText
            pendingChatText = ""
            mainHandler.removeCallbacks(chatFallbackRunnable)
            val sinceSent = SystemClock.uptimeMillis() - pendingChatSentAt
            if (pendingChatSentAt > 0L && sinceSent < CHAT_STALE_IDLE_GUARD_MS) {
                Log.i(TAG, "empty turnComplete ${sinceSent}ms after chat text → treated as stale previous-turn end, no fallback")
            } else {
                try {
                    val ok = liveClient?.sendClientContent(t, turnComplete = true) ?: false
                    Log.i(TAG, "empty turn after chat text → clientContent fallback sent=$ok")
                    if (ok) {
                        AgentState.addToolLog(L.t("채팅 응답 재요청", "Retried chat request"))
                        chatTurnVideoPauseUntil = SystemClock.elapsedRealtime() + CHAT_VIDEO_PAUSE_MS
                    }
                } catch (_: Throwable) {
                }
            }
        }
        pendingChatText = ""
        pendingChatSentAt = 0L
        mainHandler.removeCallbacks(chatFallbackRunnable)
        chatTurnVideoPauseUntil = 0L
        try {
            fillerWatchdog.reset()
        } catch (_: Throwable) {
        }
        speakingNotified = false
        modelGenerating = false
        modelRespondedInTurn = false
        // v1.2.8-test (code 61): 턴 종료 — 무응답 타이머·잠정 자막·수동 정지 억제를 정리하고 듣기로 돌아간다.
        cancelStallTimers()
        AgentState.clearInterim()
        suppressServerOutput = false
        mainHandler.removeCallbacks(suppressTimeoutRunnable)
        setActivity(AgentActivityState.LISTENING)
        userTurnTracker.onModelTurnComplete()
        // v1.2.9-test (code 71): 턴 최종 종료 — 보류 중이던 마지막 발화(최종 결과 1문장·허용 질문 등)를 지금 재생·전달한다.
        try {
            speechGate.onTurnCompleteIdle(SystemClock.uptimeMillis())
        } catch (_: Throwable) {
        }
        drainSpeechGateFlush()
        syncSpeechGateHoldTimer()
        // v1.2.9-test (code 66.2): 완성된 턴 자막으로 허위 완료 클레임을 1회 판정하고, 필요하면 짧은 사실 정정을 보류한다.
        // v1.2.10-test (code 76): 동작 요청 턴에서만 판정한다 — 잡담·상태 질문·관찰·중지 턴의 "끝났어요"류 문장에
        //  CompletionClaimGuard 가 정정 clientContent 를 넣어 모델을 강제로 도구 호출하게 만드는 경로를 막는다.
        var claimCorrectionIssuedNow = false
        try {
            val claimGuardEligible = try {
                toolExecutor?.isActionRequestTurn() ?: true
            } catch (_: Throwable) {
                false
            }
            val outcome = if (claimGuardEligible) {
                completionClaimGuard.evaluateTurn(SystemClock.uptimeMillis(), L.isKo)
            } else {
                CompletionClaimGuard.Outcome(unverifiedClaim = false, shouldWarn = false, correctionText = null, matched = "")
            }
            if (outcome.shouldWarn) showCompletionClaimWarning(outcome.kind)
            if (outcome.correctionText != null) {
                claimCorrectionIssuedNow = true
                claimCorrectionIssuedThisTurn = true
                pendingClaimCorrection = outcome.correctionText
                pendingClaimCorrectionAt = SystemClock.uptimeMillis()
                mainHandler.removeCallbacks(claimCorrectionFlushRunnable)
                mainHandler.postDelayed(claimCorrectionFlushRunnable, CLAIM_CORRECTION_DELAY_MS)
            }
        } catch (_: Throwable) {
        }
        // v1.2.9-test (code 71): 행동 요청 턴인데 도구 호출 0회로 예고만 하고 끝났으면 1회 넛지(정정과 상호 배타).
        try {
            maybeScheduleActionStallNudge(claimCorrectionIssuedNow)
        } catch (_: Throwable) {
        }
        // v1.2.6 (code 47): 응답 세그먼트가 끝나면 클레임 가드 누적 자막만 비운다(상태·정정 횟수 유지).
        completionClaimGuard.onModelTurnComplete()
        // v1.1.4: 사용자 요청 + 실행된 도구 흐름을 활동 로그(ActivityLogEntry)에 자동 저장한다.
        recordMemoryTurn()
        // v1.2.9-test (code 69): 턴이 정상 종료됐다 — 진행 중 작업 수명주기를 닫는다(확인·승인 대기·배치 잔여는 유지).
        // v1.2.9-test (code 71 Round 2 P1-2): 허위 완료 정정·예고-멈춤 넛지를 주입할 턴이면 턴 권한(스코프)을
        //  보존해, 넛지에 응답한 모델의 도구 호출이 범위 초기화 때문에 오차단되지 않게 한다.
        toolExecutor?.onModelTurnComplete(keepForPendingWork = pendingStallNudge || pendingClaimCorrection.isNotEmpty())
        // v1.2.10-test (code 76): 도구 없이 말로 질문만 하고 턴을 끝냈으면(④ 경로 딜레마·받는 사람 확인 등)
        //  "답변 대기" 상태로 둔다 — 넛지 금지 + 다음 답변 턴("기본 카메라", "인스타", "지금 거" …)이 원래 요청을
        //  이어서 실행한다(비동작 발화 게이트에 답변이 막히지 않게).
        try {
            val turnOutput = userTurnOutputTranscript.toString()
            val actionTurn = try {
                toolExecutor?.isActionRequestTurn() ?: false
            } catch (_: Throwable) {
                false
            }
            if (!userInterruptedThisTurn && actionTurn && turnOutput.isNotBlank() &&
                QuestionMarkerPolicy.isStrictDirectQuestion(turnOutput) &&
                !QuestionMarkerPolicy.isCourtesyClosingQuestion(turnOutput)
            ) {
                toolExecutor?.onModelAskedQuestion()
                Log.i(TAG, "model asked a question and ended turn → awaiting answer (${turnOutput.take(60)})")
            }
        } catch (_: Throwable) {
        }
        synchronized(memoryLock) { memoryAwaitingUser = true }
        // 턴을 닫아 다음 자막이 새 턴으로 구분되게 한다.
        // 오버레이 자막 버블은 turnComplete + 재생 완료 후 약 2.0초 뒤 자동으로 사라진다.
        AgentState.closeTurn()
        overlay.onTurnComplete()
        if (running && currentToolName == null) {
            updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
        }
        maybeRunPendingGoAway()
    }

    /**
     * v1.2.9-test (code 71): 새 사용자 턴 시작 — 사전 발화 게이트·예고-멈춤 넛지 상태를 초기화한다.
     */
    private fun onSpeechGateNewUserTurn() {
        speechGate.beginUserTurn()
        actionStallNudge.onNewUserTurn()
        stallNudgeEpoch += 1
        toolCallsThisUserTurn = 0
        userTurnOutputTranscript.setLength(0)
        claimCorrectionIssuedThisTurn = false
        userInterruptedThisTurn = false
        modelSpokeAudioSinceLastTool = false
    }

    /**
     * v1.2.9-test (code 71): 사용자 발화(델타 누적분)로 "행동 요청 턴" 여부를 갱신한다(모델 첫 출력 전까지만 반영).
     *  - WS 계열 전송 && 강한 실행 동사 && 관찰 질문(OBSERVE_ONLY) 아님 && 확인/승인 대기 상태 아님 → 게이트 대상.
     */
    private fun updateSpeechGateEligibility(utterance: String) {
        try {
            val ws = !liveUsingWebRtc
            val status = toolExecutor?.currentGoalStatusForContext().orEmpty()
            speechGate.updateEligibility(PreToolSpeechGate.isActionRequestTurn(utterance, status, ws))
        } catch (_: Throwable) {
        }
    }

    /** v1.2.9-test (code 71): toolResponse 실제 전송 직후 게이트를 재장전한다(종결 시각 답변 도구 뒤에는 BYPASS). */
    private fun armSpeechGateAfterToolResponse(name: String) {
        try {
            if (suppressServerOutput || liveUsingWebRtc) return
            // Round 2 P1-4: 도구 응답이 확인 질문·승인 대기를 만들었으면(BYPASS) 허용된 1회 질문이
            //  1.1초 보류로 유실되지 않게 게이트를 열어 둔다.
            val status = toolExecutor?.currentGoalStatusForContext().orEmpty().uppercase()
            val awaiting = status == "AWAITING_CLARIFY" || status == "AWAITING_CONFIRM"
            speechGate.armAfterToolResponse(PreToolSpeechGate.isTerminalVisualTool(name), awaitingUserAnswer = awaiting)
        } catch (_: Throwable) {
        }
    }

    /** v1.2.9-test (code 71): 보류 중이던 사전 발화(오디오·전사)를 1회 플러시한다. */
    private fun drainSpeechGateFlush() {
        val f = try {
            speechGate.drainFlush()
        } catch (_: Throwable) {
            null
        } ?: return
        if (f.isEmpty) return
        // Round 2 P2-2: 자가 청취 필터(SelfHeardFilter.recordModelText)를 먼저 열어야 플러시 첫 음절이
        //  스피커 에코로 사용자 발화에 새는 것을 막는다 — 전사 전달 → 오디오 송출 → SPEAKING 순.
        val text = f.transcript
        if (text.isNotEmpty()) {
            deliverOutputTranscript(text, SystemClock.uptimeMillis())
        }
        for (chunk in f.pcmChunks) {
            try {
                audioPlayer?.enqueue(chunk)
            } catch (_: Throwable) {
            }
        }
        if (f.pcmChunks.isNotEmpty() && currentToolName == null) {
            try {
                setActivity(AgentActivityState.SPEAKING)
            } catch (_: Throwable) {
            }
        }
        Log.i(TAG, "speech gate flushed (${f.pcmBytes}B, ${f.transcript.length} chars, holdMs=${f.holdMs})")
    }

    /**
     * v1.2.9-test (code 71): 게이트가 HOLDING 이면 1100ms 상한 타이머를 걸고, HOLDING 이 아니면 내린다.
     *  - poll(nowMs) 는 청크가 들어올 때만 돌므로, 청크 1개 뒤 조용해져도 타이머가 상한을 풀어 준다.
     */
    private fun syncSpeechGateHoldTimer() {
        try {
            val holding = speechGate.isHolding
            if (holding && !speechGateHoldTimerScheduled) {
                speechGateHoldTimerScheduled = true
                speechGateHoldToken = speechGate.holdEpoch
                mainHandler.removeCallbacks(speechGateHoldTimeoutRunnable)
                mainHandler.postDelayed(speechGateHoldTimeoutRunnable, PreToolSpeechGate.HOLD_TIMEOUT_MS)
            } else if (!holding && speechGateHoldTimerScheduled) {
                speechGateHoldTimerScheduled = false
                mainHandler.removeCallbacks(speechGateHoldTimeoutRunnable)
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.9-test (code 71): 게이트를 통과해 실제로 재생·표시되는 출력 전사만 자막·가드·기억으로 보낸다. */
    private fun deliverOutputTranscript(clean: String, nowMs: Long) {
        try {
            selfHeardFilter.recordModelText(clean, nowMs)
            noteMemoryOutput(clean)
            AgentState.appendAgentText(clean)
            overlay.updateTranscript(AgentState.turns.value)
            try {
                DiagnosticJournal.onModelOutput(clean)
            } catch (_: Throwable) {
            }
            // v1.2.9-test (code 66.2): 자막은 누적만 하고, 판정은 turnComplete 시점의 완성 턴 자막으로 1회 한다
            //  (스트리밍 중간 조각의 "전송했"…이 뒤의 "나요?/는데"를 보기 전에 오탐하던 문제 방지).
            // v1.2.9-test (code 66.3): UI 경고 배지는 스트리밍 중에도 즉시 띄운다(정정 문구·횟수는 소모하지 않음).
            completionClaimGuard.append(clean)
            val warnOnly = completionClaimGuard.warnOnly(nowMs)
            if (warnOnly.shouldWarn) showCompletionClaimWarning(warnOnly.kind)
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.9-test (code 71): 행동 요청 턴인데 도구 호출 0회로 예고만 남기고 끝난(예고-멈춤) 경우,
     * 말 없이 바로 도구를 호출하도록 숨은 clientContent 1회 넛지를 예약한다(ActionStallNudgePolicy 6중 조건).
     *  - CompletionClaimGuard 정정이 발행된 턴에는 넛지를 넣지 않는다(상호 배타 — 정정 우선).
     */
    private fun maybeScheduleActionStallNudge(claimCorrectionIssuedNow: Boolean) {
        if (!running) return
        if (pendingClaimCorrection.isNotEmpty() || claimCorrectionIssuedNow || claimCorrectionIssuedThisTurn) return
        // v1.2.10 (code 73): 의도-범위 가드가 턴을 잠갔으면(예산·스톨·반복 차단) 정상 종료다 — 넛지 금지.
        val locked = try {
            toolExecutor?.isActionLocked() ?: false
        } catch (_: Throwable) {
            false
        }
        if (locked) return
        // v1.2.10 (code 73) Gemini R2 P1-2: 서버 진행 중(IN_PROGRESS)·모델 생성 중·사용자 바지인 턴엔 넛지 금지.
        if (interactionInProgress || modelGenerating || userInterruptedThisTurn) return
        val utterance = try {
            userTurnTracker.currentUtterance()
        } catch (_: Throwable) {
            ""
        }
        val status = try {
            toolExecutor?.currentGoalStatusForContext().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val intent = PreToolSpeechGate.analyzeActionRequestTurn(utterance)
        val unfinished = try {
            toolExecutor?.hasRemainingChecklistWork() ?: false
        } catch (_: Throwable) {
            false
        }
        val input = ActionStallNudgePolicy.Input(
            actionRequestTurn = intent.actionRequest,
            observeOnly = intent.observeOnly,
            goalStatus = status,
            toolCallsThisTurn = toolCallsThisUserTurn,
            claimCorrectionIssuedThisTurn = claimCorrectionIssuedThisTurn,
            outputTranscript = userTurnOutputTranscript.toString(),
            // v1.2.10 (code 73): 배치 체크리스트 잔여 · 멀티태스크 발화 신호 — 도구 호출 뒤 중간 멈춤도 깨운다.
            unfinishedWork = unfinished,
            multiTaskTurn = ActionStallNudgePolicy.isMultiTaskUtterance(utterance),
            userInterrupted = userInterruptedThisTurn,
            // v1.2.10-test (code 76): 모델이 말은 했는데 전사가 비어 있으면(질문·보고일 수 있음) 넛지 금지.
            modelSpokeAudioSinceLastTool = modelSpokeAudioSinceLastTool
        )
        val decision = actionStallNudge.decide(input) ?: return
        actionStallNudge.markSent(decision.kind)
        pendingStallNudge = true
        pendingStallNudgeText = decision.text
        pendingStallNudgeAt = SystemClock.uptimeMillis()
        stallNudgeToken = stallNudgeEpoch
        mainHandler.removeCallbacks(stallNudgeFlushRunnable)
        mainHandler.postDelayed(stallNudgeFlushRunnable, STALL_NUDGE_RETRY_MS)
        Log.i(
            TAG,
            "action stall nudge scheduled (kind=${decision.kind}, toolCalls=$toolCallsThisUserTurn, unfinished=$unfinished, transcript=${input.outputTranscript.take(60)})"
        )
    }

    /** v1.2.9-test (code 71): 예약된 예고-멈춤 넛지를 모델·오디오가 잔잔해진 뒤 1회 주입한다. */
    private fun flushPendingStallNudge() {
        if (!running || !pendingStallNudge) {
            pendingStallNudge = false
            return
        }
        // Round 2 P1-3: 그 사이 새 사용자 발화·인터럽트·리셋이 있었으면 낡은 넛지를 주입하지 않는다.
        if (stallNudgeToken != stallNudgeEpoch) {
            pendingStallNudge = false
            Log.i(TAG, "action stall nudge cancelled (turn changed)")
            return
        }
        val now = SystemClock.uptimeMillis()
        val waited = now - pendingStallNudgeAt
        // Round 2 P1-3: busy 는 모델 생성·IN_PROGRESS 만 본다. 방금 풀린 예고 발화 재생(SPEAKING/오디오)을
        //  busy 로 세면 1800ms 안에 넛지가 폐기되므로 제외한다(그 발화는 이어지는 넛지 응답으로 끊기는 게 의도).
        val busy = try {
            modelGenerating || interactionInProgress
        } catch (_: Throwable) {
            false
        }
        if (busy) {
            if (waited < STALL_NUDGE_MAX_WAIT_MS) {
                mainHandler.removeCallbacks(stallNudgeFlushRunnable)
                mainHandler.postDelayed(stallNudgeFlushRunnable, STALL_NUDGE_RETRY_MS)
                return
            }
            pendingStallNudge = false
            Log.i(TAG, "action stall nudge dropped after ${waited}ms (model/audio busy)")
            return
        }
        pendingStallNudge = false
        try {
            val nudgeText = pendingStallNudgeText.ifBlank { ActionStallNudgePolicy.NUDGE_TEXT }
            pendingStallNudgeText = ""
            val injected = liveClient?.sendClientContent(nudgeText, turnComplete = true) ?: false
            Log.i(TAG, "action stall nudge injected=$injected (waited=${waited}ms)")
            if (injected) {
                completionCorrectionVideoPauseUntil = SystemClock.elapsedRealtime() + STALL_NUDGE_VIDEO_PAUSE_MS
                // v1.2.9-test (code 71): 넛지 응답에서 다시 예고하며 도구를 부르는 경우까지 걸러내도록 게이트를 재장전한다.
                try {
                    speechGate.beginUserTurn()
                    updateSpeechGateEligibility(userTurnTracker.currentUtterance())
                    syncSpeechGateHoldTimer()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.9-test (code 65): 모델 응답이 시작됐을 때 채팅 폴백 예약·화면 프레임 일시정지를 해제한다. */
    private fun noteServerResponseStarted() {
        if (pendingChatText.isNotEmpty()) {
            pendingChatText = ""
            mainHandler.removeCallbacks(chatFallbackRunnable)
        }
        if (chatTurnVideoPauseUntil != 0L) chatTurnVideoPauseUntil = 0L
    }

    /** v1.2.9-test (code 65): 새 세션·인터럽트·새 사용자 턴에서 턴 보조 가드 상태를 초기화한다. */
    private fun resetTurnGuardsForNewSession() {
        interactionInProgress = false
        mainHandler.removeCallbacks(interactionInProgressRunnable)
        pendingChatText = ""
        pendingChatSentAt = 0L
        mainHandler.removeCallbacks(chatFallbackRunnable)
        chatTurnVideoPauseUntil = 0L
        completionCorrectionVideoPauseUntil = 0L
        pendingClaimCorrection = ""
        pendingClaimCorrectionAt = 0L
        mainHandler.removeCallbacks(claimCorrectionFlushRunnable)
        mainHandler.removeCallbacks(fillerEscalationRunnable)
        mainHandler.removeCallbacks(listeningStatusRestoreRunnable)
        fillerSuppressedAt = 0L
        fillerReconnectScheduled = false
        // v1.2.9-test (code 71): 인터럽트·재연결·새 턴 — 사전 발화 게이트 버퍼·예고-멈춤 넛지 보류를 폐기한다.
        try {
            speechGate.cancel()
        } catch (_: Throwable) {
        }
        syncSpeechGateHoldTimer()
        pendingStallNudge = false
        pendingStallNudgeAt = 0L
        stallNudgeEpoch += 1
        mainHandler.removeCallbacks(stallNudgeFlushRunnable)
        try {
            fillerWatchdog.reset()
        } catch (_: Throwable) {
        }
    }

    /** v1.2.9-test (code 65): 필러 루프 억제 뒤에도 서버가 계속 출력하면 클린 재연결로 에스컬레이션한다. */
    private fun maybeEscalateFillerLoop() {
        val since = fillerSuppressedAt
        if (since <= 0L || fillerReconnectScheduled) return
        val nowMs = SystemClock.uptimeMillis()
        val waited = nowMs - since
        if (waited >= FILLER_ESCALATE_MS) {
            fillerReconnectScheduled = true
            Log.w(TAG, "server kept streaming after filler-loop suppression — clean reconnect (no resumption)")
            cleanReconnectAfterFillerLoop()
        } else {
            mainHandler.removeCallbacks(fillerEscalationRunnable)
            mainHandler.postDelayed(fillerEscalationRunnable, FILLER_ESCALATE_MS - waited + 50L)
        }
    }

    /**
     * v1.2.9-test (code 65): 오염된 세션(필러 수십 개)을 끊고 세션 재개 핸들 없이 새 세션으로 재연결한다.
     *  - 남은 대기 도구가 있으면 cancelled 응답을 보내 BLOCKING 교착을 막는다.
     *  - 새 세션 setup 의 [진행 중인 요청] 컨텍스트로 마지막 사용자 목표를 이어 받는다.
     */
    private fun cleanReconnectAfterFillerLoop() {
        if (!running || quotaExhaustedAll) return
        try {
            val pending = toolExecutor?.onManualBargeIn().orEmpty()
            val cancelledJson = JSONObject().apply {
                put("status", "cancelled")
                put("reason", "repeat_loop_stopped")
                put("ok", false)
                put("action_performed", false)
                put("executed_now", false)
                put("completed_action", false)
                put("not_done_yet", true)
            }
            for ((id, name) in pending) {
                try {
                    sendOrQueueToolResponse(id, name, cancelledJson)
                } catch (_: Throwable) {
                }
            }
            audioPlayer?.flush()
            audioRouter?.onInterrupted()
        } catch (_: Throwable) {
        }
        resumptionHandle = ""
        reconnectAttempts = 0
        pendingGoAwayReconnect = false
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, 150L)
    }

    /**
     * v1.2.9-test (code 65): 모델이 toolCall 없이 맞장구·대기 멘트만 반복할 때(필러 루프) 즉시 끊는다.
     *  - 재생 flush + 진행 중·대기 도구 취소(cancelled 응답 전송 — 서버는 이 정지를 모른다: BLOCKING 교착 방지).
     *  - suppressServerOutput 으로 남은 출력·도구 호출을 버리고(도구 호출은 cancelled 응답), 2.5초 넘게 계속 오면
     *    클린 재연결로 에스컬레이션한다.
     */
    private fun stopFillerLoop(reason: String) {
        if (!running) return
        try {
            val pending = toolExecutor?.onManualBargeIn().orEmpty()
            val cancelledJson = JSONObject().apply {
                put("status", "cancelled")
                put("reason", "repeat_loop_stopped")
                put("ok", false)
                put("action_performed", false)
                put("executed_now", false)
                put("completed_action", false)
                put("not_done_yet", true)
                put("message", L.t("반복 응답을 멈췄습니다", "Stopped a repeating response"))
            }
            for ((id, name) in pending) {
                try {
                    sendOrQueueToolResponse(id, name, cancelledJson)
                } catch (_: Throwable) {
                }
            }
            audioPlayer?.flush()
            audioRouter?.onInterrupted()
            userInterruptedThisTurn = true
            userTurnTracker.onModelInterrupted()
            completionClaimGuard.onModelTurnComplete()
            // v1.2.9-test (code 69): 남은 응답을 끝냈으니 진행 중 작업은 중단 상태로 닫는다.
            toolExecutor?.onModelInterrupted(manual = true)
            modelGenerating = false
            modelRespondedInTurn = false
            speakingNotified = false
            interactionInProgress = false
            mainHandler.removeCallbacks(interactionInProgressRunnable)
            chatTurnVideoPauseUntil = 0L
            pendingChatText = ""
            mainHandler.removeCallbacks(chatFallbackRunnable)
            suppressServerOutput = true
            // v1.2.9-test (code 71): 필러 억제 — 보류 중이던 사전 발화 버퍼를 폐기한다(고스트 오디오 방지).
            try {
                speechGate.cancel()
            } catch (_: Throwable) {
            }
            syncSpeechGateHoldTimer()
            pendingStallNudge = false
            mainHandler.removeCallbacks(stallNudgeFlushRunnable)
            fillerSuppressedAt = SystemClock.uptimeMillis()
            fillerReconnectScheduled = false
            mainHandler.removeCallbacks(suppressTimeoutRunnable)
            mainHandler.postDelayed(suppressTimeoutRunnable, SUPPRESS_OUTPUT_TIMEOUT_MS)
            cancelStallTimers()
            mainHandler.removeCallbacks(interimExpireRunnable)
            AgentState.clearInterim()
            AgentState.closeTurn()
            overlay.onTurnComplete()
            setActivity(AgentActivityState.LISTENING)
            updateStatus(L.t("응답이 반복돼 멈췄어요", "Stopped a repeating response"), COLOR_ORANGE)
            AgentState.addToolLog(L.t("반복 응답을 중단함 ($reason)", "Stopped a repeating response ($reason)"))
            // 2.5초 뒤에도 서버가 계속 출력하면 클린 재연결로 에스컬레이션한다.
            mainHandler.removeCallbacks(fillerEscalationRunnable)
            mainHandler.postDelayed(fillerEscalationRunnable, FILLER_ESCALATE_MS)
            mainHandler.removeCallbacks(listeningStatusRestoreRunnable)
            mainHandler.postDelayed(listeningStatusRestoreRunnable, 2_500L)
        } catch (t: Throwable) {
            Log.w(TAG, "stopFillerLoop failed", t)
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (!running || quotaExhaustedAll) return
        if (reconnectAttempts >= MAX_RECONNECTS) {
            updateStatus(ConnectionNoticePolicy.notice(ConnectionIssue.TERMINAL, null, L.isKo).captionText, COLOR_RED)
            // v1.2.8-test (code 54): 재연결 한도까지 실패한 터미널 오류 — 배지에 "연결 실패"를 보여 주고 정리한다.
            markConnectionFailedAndStop("reconnect attempts exhausted ($MAX_RECONNECTS)")
            return
        }
        reconnectAttempts++
        // 재시도·폴백 중에는 "연결 실패"가 아니라 "연결 중"을 유지한다.
        markConnecting()
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    // ---------------------------------------------------------------- v1.2.8-test (code 54) 연결 배지 상태

    private fun setConnectionBadge(state: ConnectionBadgeState) {
        try {
            overlay.updateConnectionState(state)
        } catch (_: Throwable) {
        }
    }

    /** ConnectionBadgePolicy 전이를 적용해 배지 상태를 바꾼다(재시도·폴백 → CONNECTING, 완료 → ACTIVE, 터미널만 FAILED). */
    private fun applyBadgeEvent(event: ConnectionBadgeEvent) {
        connectionBadgeState = ConnectionBadgePolicy.transition(connectionBadgeState, event)
        setConnectionBadge(connectionBadgeState)
    }

    /** 연결 시도·WebRTC→WS 폴백·자동 재연결 중 — 배지 "연결 중". */
    private fun markConnecting() {
        mainHandler.removeCallbacks(failStopRunnable)
        applyBadgeEvent(ConnectionBadgeEvent.RECONNECTING)
    }

    /** setupComplete / interaction.connected — 배지 "제미나이가 사용 중". */
    private fun markConnected() {
        mainHandler.removeCallbacks(failStopRunnable)
        applyBadgeEvent(ConnectionBadgeEvent.CONNECTED)
    }

    /**
     * v1.2.8-test (code 54): 폴백·재시도까지 모두 실패한 터미널 오류(인증 실패·모든 모델 할당량 소진·재연결 한도).
     * 배지에 "연결 실패"를 잠깐(2초) 보여 준 뒤 세션을 정리한다.
     */
    private fun markConnectionFailedAndStop(detail: String) {
        if (!running) return
        Log.w(TAG, "terminal connection failure: $detail")
        applyBadgeEvent(ConnectionBadgeEvent.TERMINAL_FAILURE)
        mainHandler.removeCallbacks(failStopRunnable)
        mainHandler.postDelayed(failStopRunnable, CONNECTION_FAILED_BADGE_MS)
    }

    /** 401/403·API 키 무효·권한 거절처럼 다시 시도해도 같은 터미널 인증 오류인가. */
    private fun isTerminalAuthFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            val msg = cur.message.orEmpty()
            val code = WebRtcFallbackPolicy.parseHttpStatus(msg)
            if (code == 401 || code == 403) return true
            val s = msg.lowercase()
            if (s.contains("api_key_invalid") || s.contains("api key not valid") || s.contains("api key expired") ||
                s.contains("unauthenticated") || s.contains("permission_denied")
            ) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    // ---------------------------------------------------------------- v1.2.0 setup 폴백(압축·재개 핸들)

    /**
     * v1.2.0: setup 단계(소켓은 열려 setup 을 보냈지만 setupComplete 전)에서 서버가 거부/오류를 내면
     *  1) contextWindowCompression 없이 재연결 (핸들은 유지 — 압축만 거부된 경우 맥락을 살린다)
     *  2) 그래도 거부되면 재개 핸들을 비우고 새 세션으로 재연결 (핸들 만료·거부)
     * 각각 한 번씩만 시도하고, 폴백을 걸었으면 true 를 돌려 호출자가 곧바로 재연결하게 한다.
     * 단순 네트워크 단절(소켓이 열리기 전 실패 · 1006 · IOException)은 setup 거부가 아니므로 건드리지 않는다.
     */
    private fun trySetupFallbacks(code: Int, reason: String, fromFailure: Boolean): Boolean {
        if (liveSetupCompleted) return false
        val setupRejected = if (fromFailure) {
            liveSocketOpened && isSetupErrorFailure(reason)
        } else {
            liveSocketOpened && code != 1006
        }
        if (!setupRejected) return false
        // v1.2.8-test (code 59): 재개 핸들을 싣고 연결했는데 setup 이 거부됐다면, 현관 문제는 만료된 핸들이다.
        // 예전에는 압축→인식튜닝→BLOCKING→turnCoverage 를 순서대로 꺼 버린 뒤 5번째에야 핸들을 비워
        // 무관한 3개 기능이 영구 비활성화됐다. 이제는 핸들을 최우선으로 비우고, 혹시 앞서 꺼 둔 플래그가 있으면 모두 복구한다.
        if (connectingWithHandle && !resumptionFallbackTried) {
            resumptionFallbackTried = true
            resumptionHandle = ""
            pendingFreshSessionNotice = true
            restoreSetupFlagsAfterHandleFallback()
            Log.i(TAG, "setup rejected with resumption handle — clearing handle and starting a new session")
            AgentState.addToolLog(L.t("재개 토큰이 만료되어 새 세션으로 연결합니다", "Resume token expired — connecting a new session"))
            rebuildSetupMessage()
            return true
        }
        if (contextCompressionEnabled && !compressionFallbackTried) {
            compressionFallbackTried = true
            contextCompressionEnabled = false
            Log.i(TAG, "setup rejected — retrying without contextWindowCompression (code=$code reason=${reason.take(160)})")
            AgentState.addToolLog(L.t("세션 압축 미지원 감지 · 압축 없이 재연결", "Compression unsupported — reconnecting without it"))
            rebuildSetupMessage()
            return true
        }
        // v1.2.3: 음성 인식 튜닝(languageCodes/customVocabulary)이 거부되면 기본 inputAudioTranscription {} 로 재연결.
        if (recognitionTuningEnabled && !recognitionFallbackTried) {
            recognitionFallbackTried = true
            recognitionTuningEnabled = false
            Log.i(TAG, "setup rejected — retrying with plain inputAudioTranscription (code=$code reason=${reason.take(160)})")
            AgentState.addToolLog(L.t("음성 인식 설정 미지원 · 기본 설정으로 재연결", "Recognition hints unsupported — reconnecting with defaults"))
            rebuildSetupMessage()
            return true
        }
        // v1.2.6: 도구 behavior:BLOCKING 선언이 거부되면(미지원 모델) 기본 선언으로 재연결한다.
        if (blockingFunctionsEnabled && !blockingFallbackTried) {
            blockingFallbackTried = true
            blockingFunctionsEnabled = false
            Log.i(TAG, "setup rejected — retrying without function behavior:BLOCKING (code=$code reason=${reason.take(160)})")
            AgentState.addToolLog(L.t("도구 대기 모드 미지원 · 기본 설정으로 재연결", "Blocking tools unsupported — reconnecting with defaults"))
            rebuildSetupMessage()
            return true
        }
        // v1.2.7 (code 45): turnCoverage 명시가 거부되면(구형 모델) 빼고 재연결한다.
        if (turnCoverageEnabled && !turnCoverageFallbackTried) {
            turnCoverageFallbackTried = true
            turnCoverageEnabled = false
            Log.i(TAG, "setup rejected — retrying without realtimeInputConfig.turnCoverage (code=$code reason=${reason.take(160)})")
            AgentState.addToolLog(L.t("턴 비디오 설정 미지원 · 기본 설정으로 재연결", "turnCoverage unsupported — reconnecting with defaults"))
            rebuildSetupMessage()
            return true
        }
        return false
    }

    /**
     * v1.2.8-test (code 59): 재개 핸들 만료 폴백 시 기능 플래그를 일괄 복구한다.
     * (code 58 까지는 contextCompressionEnabled 만 되돌려 인식튜닝·BLOCKING 도구·turnCoverage 가 영구히 꺼졌다)
     */
    private fun restoreSetupFlagsAfterHandleFallback() {
        contextCompressionEnabled = true
        compressionFallbackTried = false
        recognitionTuningEnabled = true
        recognitionFallbackTried = false
        blockingFunctionsEnabled = true
        blockingFallbackTried = false
        turnCoverageEnabled = true
        turnCoverageFallbackTried = false
    }

    /** onFailure 메시지가 setup 거부성 오류(서버 오류 응답)인지 — 단순 IO/네트워크 단절과 구분한다. */
    private fun isSetupErrorFailure(message: String): Boolean {
        val m = message.lowercase()
        return m.contains("server error") || m.contains("http 4") || m.contains("invalid") ||
            m.contains("expired") || m.contains("unknown name") || m.contains("cannot find field") ||
            m.contains("invalid argument")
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

    /** v1.1.4: thinkingConfig 를 뺀 안전한 setup 메시지로 다시 만든다. (v1.2.0: 압축·재개 핸들 유지) */
    private fun buildSafeSetupWithoutThinking(): Boolean {
        return try {
            setupMessage = LiveProtocol.buildSetupMessage(
                modelId.ifBlank { SecureSettings(this).modelId },
                screenWidth, screenHeight, captureWidth, captureHeight,
                includeThinkingConfig = false,
                memorySection = currentMemorySection(),
                includeContextWindowCompression = contextCompressionEnabled,
                resumptionHandle = resumptionHandle,
                includeRecognitionTuning = recognitionTuningEnabled,
                includeBlockingFunctions = blockingFunctionsEnabled,
                includeTurnCoverage = turnCoverageEnabled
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
        val clean = message.trim().ifBlank { L.t("사유 없음", "No reason given") }.take(220)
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
        val cleanReason = reason.trim().replace(Regex("\\s+"), " ").ifBlank { L.t("서버 내부 오류 (사유 없음)", "Server internal error (no reason)") }.take(220)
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
                L.t(
                    "Gemini 서버 내부 오류(1011): $cleanReason" +
                        if (rebuilt) " — thinking을 끈 안전 설정으로 자동 재연결합니다"
                        else " — 자동 재연결을 시도합니다",
                    "Gemini server internal error (1011): $cleanReason" +
                        if (rebuilt) " — reconnecting automatically with a safe setup (thinking off)"
                        else " — trying to reconnect automatically"
                )
            )
            liveSetupCompleted = false
            reconnectAttempts = 0
            // v1.2.8-test (code 61): 원문 코드 대신 사람 말 안내.
            updateStatus(ConnectionNoticePolicy.notice(ConnectionIssue.SERVER_ERROR, 1011, L.isKo).captionText, COLOR_ORANGE)
            scheduleReconnect(300L)
            return
        }
        recordLiveServerError(
            "Gemini 1011",
            L.t(
                "Gemini 서버 일시 오류(1011) — 다른 모델(gemini-live-1 / gemini-3.8-live)로 시도해 보세요 (사유: $cleanReason)",
                "Gemini server temporary error (1011) — try another model (gemini-live-1 / gemini-3.8-live) (reason: $cleanReason)"
            )
        )
        updateStatus(ConnectionNoticePolicy.notice(ConnectionIssue.SERVER_ERROR, 1011, L.isKo).captionText, COLOR_ORANGE)
        scheduleReconnect(1500L)
    }

    // ---------------------------------------------------------------- v1.1.11 할당량 초과 시 자동 모델 전환

    /** 할당량 초과를 뜻하는 문구가 포함됐는지 (quota / RESOURCE_EXHAUSTED / HTTP 429 등). */
    private fun containsQuotaSignal(text: String): Boolean {
        val s = text.lowercase()
        return s.contains("quota") || s.contains("resource_exhausted") ||
            s.contains("resource exhausted") || s.contains("too many requests") ||
            s.contains("429") || s.contains("rate limit")
    }

    /** WebSocket close code·reason 이 할당량 초과인지: 429 이거나, 1008/1011 등 reason 에 quota 신호가 있을 때. */
    private fun isQuotaClosed(code: Int, reason: String): Boolean =
        code == 429 || containsQuotaSignal(reason)

    /** 예외 message·cause 체인 어디든 429/quota 신호가 있는지. */
    private fun isQuotaFailure(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            if (containsQuotaSignal(cur.message.orEmpty())) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    /** 이번 실행에서 아직 할당량 초과로 실패하지 않은 다음 프리셋 모델. 없으면 null. */
    private fun nextUntriedModel(): String? {
        for (id in ModelPresets.IDS) {
            if (ModelPresets.normalize(id) !in exhaustedModels) return id
        }
        return null
    }

    /**
     * v1.1.11: 현재 모델의 할당량 초과를 기록하고 아직 시도하지 않은 다음 프리셋 모델로 즉시 전환한다.
     *  - 전환 시 자막·상태·알림에 "할당량 초과 → {model}로 자동 전환" / "Quota reached — switched to {model}" 안내
     *  - 선택 모델을 SecureSettings 와 AgentState.activeModel 에도 반영해 UI에서 확인할 수 있게 한다.
     *  - 프리셋 6종을 모두 시도했으면 최종 안내 후 재연결을 멈춘다(무한 루프 방지).
     */
    private fun handleQuotaExceeded(detail: String) {
        val failed = modelId
        exhaustedModels.add(ModelPresets.normalize(failed))
        Log.w(TAG, "Quota exceeded for $failed ($detail)")
        mainHandler.removeCallbacks(reconnectRunnable)

        val next = nextUntriedModel()
        if (next == null) {
            quotaExhaustedAll = true
            val msg = L.t(
                "모든 모델의 무료 API 할당량을 다 썼어요. 다른 API 키를 입력해 주세요",
                "All preset models exceeded quota. Please switch your API key."
            )
            try {
                AgentState.recordErrorMessage(L.t("할당량 초과", "Quota exceeded"), msg)
            } catch (_: Throwable) {
            }
            try {
                AgentState.setAgentText("⚠ $msg")
                AgentState.closeTurn()
                overlay.updateTranscript(AgentState.turns.value)
                overlay.onTurnComplete()
                AgentState.addToolLog(msg)
            } catch (_: Throwable) {
            }
            updateStatus(msg, COLOR_RED)
            // v1.2.8-test (code 54): 모든 모델 할당량 소진 — "연결 실패" 배지를 2초 보여 주고 정리한다.
            markConnectionFailedAndStop("all models quota exceeded")
            return
        }

        // 다음 모델로 전환하고 선택 상태를 저장한다. (UI·다음 실행에도 반영)
        modelId = next
        try {
            SecureSettings(this).modelId = next
        } catch (_: Throwable) {
        }
        AgentState.activeModel.value = next
        thinkingFallbackTried = false
        live1011FallbackTried = false
        liveSetupCompleted = false
        liveGotResponse = false
        reconnectAttempts = 0
        reconnectNoticeShown = false
        // v1.2.0: 모델이 바뀌면 이전 세션의 재개 핸들은 쓸 수 없으므로 비운다.
        resumptionHandle = ""
        connectingWithHandle = false
        resumptionFallbackTried = false
        // v1.2.3: 모델이 바뀌면 새 모델이 음성 인식 튜닝을 지원할 수 있으므로 다시 시도한다.
        recognitionTuningEnabled = true
        recognitionFallbackTried = false
        blockingFunctionsEnabled = true
        blockingFallbackTried = false
        turnCoverageEnabled = true
        turnCoverageFallbackTried = false
        pendingFreshSessionNotice = false

        rebuildSetupMessage(includeThinking = true)

        val notice = L.t("할당량 초과 → ${next}로 자동 전환", "Quota reached — switched to $next")
        try {
            AgentState.recordErrorMessage(
                L.t("할당량 초과", "Quota exceeded"),
                L.t(
                    "무료 API 할당량 초과 — 다른 API 키를 입력하거나 모델을 변경해 주세요 ($failed → $next)",
                    "Free API quota exceeded — switch your API key or model ($failed → $next)"
                )
            )
        } catch (_: Throwable) {
        }
        try {
            AgentState.setAgentText("⚠ $notice")
            AgentState.closeTurn()
            overlay.updateTranscript(AgentState.turns.value)
            overlay.updateAiBadge(next)
            AgentState.addToolLog(notice)
        } catch (_: Throwable) {
        }
        updateStatus(notice, COLOR_ORANGE)
        scheduleReconnect(250L)
    }

    // ---------------------------------------------------------------- v1.1.4 영구 메모리 (자동 작업 기록)

    private fun currentMemorySection(): String = try {
        val base = AgentMemoryStore.get(this).buildPromptSection()
        val goal = ongoingGoalSection()
        when {
            goal.isEmpty() -> base
            base.isBlank() -> goal
            else -> base + "\n\n" + goal
        }
    } catch (_: Throwable) {
        ""
    }

    /**
     * v1.2.8-test (code 57): 재연결(새 세션) 때도 진행 중이던 목표 1줄을 setup 컨텍스트에 다시 붙인다.
     * v1.2.9-test (code 69): **지금 실제로 진행 중인 작업(activeGoal)일 때만** 붙인다.
     *  - v1.2.8 은 마지막 발화를 완료 후에도 무기한 `[진행 중인 요청]` 으로 주입해, 끝난 작업(예: "아니몬한테 디엠 보내줘")이
     *    다음 새 요청의 목표로 이어졌다. 이제 `ToolExecutor.currentGoalForContext()` 는 완료·중단·취소·TTL 만료 시 "" 다.
     *  - 확인 질문(clarify)·부작용 승인 대기 중에는 "대기" 전용 문구만 넣어 모델이 사용자 답을 기다리게 한다.
     *  - 프롬프트 예산을 지키기 위해 발화는 120자, 남은 단계는 80자로 줄인다.
     *  - 앱 표시 언어에 맞춰 한/영 중 하나만 넣는다(영문 모드에는 한글 문구 없음).
     */
    private fun ongoingGoalSection(): String {
        val goal = try {
            toolExecutor?.currentGoalForContext()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val step = try {
            toolExecutor?.currentStepForContext()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (goal.isEmpty() && step.isEmpty()) return ""
        val safeGoal = goal.replace(Regex("\\s+"), " ").take(120)
        val safeStep = step.replace(Regex("\\s+"), " ").take(80)
        if (goal.isEmpty()) {
            return L.t(
                "[진행 중인 작업]\n" +
                    "- 남은 단계: $safeStep\n" +
                    "- 연결이 끊겼다가 다시 이어졌다. 사용자가 말하기 전에는 스스로 도구를 호출하지 마라. 사용자가 \"계속해\"라고 하거나 같은 요청을 다시 말하면 이 작업만 이어서 마무리하라.",
                "[Work in progress]\n" +
                    "- Remaining step: $safeStep\n" +
                    "- The connection only dropped and resumed. Do NOT call tools on your own before the user speaks. When the user says \"continue\" or repeats the request, finish only this work."
            )
        }
        val status = try {
            toolExecutor?.currentGoalStatusForContext().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return when (status) {
            "AWAITING_CLARIFY" -> L.t(
                "[사용자 답변 대기 중]\n" +
                    "- 확인 질문을 하고 사용자의 답을 기다리는 중이다: \"$safeGoal\"\n" +
                    "- 사용자가 답하기 전에는 어떤 도구도 실행하지 마라. 단, 사용자가 이미 답했거나 다른 요청을 말했으면 이 대기 문구를 무시하고 새 지시를 바로 실행하라. 답이 오면 원래 요청을 그대로 이어서 처리하라.",
                "[Waiting for the user's answer]\n" +
                    "- You asked a clarifying question and are waiting for the user's answer: \"$safeGoal\"\n" +
                    "- Do not call any tool before the user answers — unless the user has already answered or stated a new request: then ignore this waiting note and act on the new instruction. When they reply, continue the original request."
            )
            "AWAITING_CONFIRM" -> L.t(
                "[사용자 승인 대기 중]\n" +
                    "- 부작용이 있는 동작이 막혀 사용자의 승인을 기다리는 중이다: \"$safeGoal\"\n" +
                    "- 사용자가 승인하기 전에는 그 동작을 실행하지 마라. 단, 사용자가 이미 승인했거나 다른 요청을 말했으면 이 대기 문구를 무시하고 새 지시를 바로 실행하라. 승인하면 바로 이어서 실행하라.",
                "[Waiting for the user's approval]\n" +
                    "- A side-effect action was blocked and you are waiting for the user's approval: \"$safeGoal\"\n" +
                    "- Do not run that action before the user approves — unless the user has already approved or stated a new request: then ignore this waiting note and act on the new instruction. On approval, execute it right away."
            )
            else -> L.t(
                "[진행 중인 작업]\n" +
                    "- 지금 처리하던 요청: \"$safeGoal\"\n" +
                    (if (safeStep.isNotEmpty()) "- 남은 단계: $safeStep\n" else "") +
                    "- 연결이 끊겼다가 다시 이어진 것이다. **사용자가 말하기 전에는 스스로 도구를 호출하지 마라.** 사용자가 \"계속해\", \"하던 거 다시 해\"라고 하거나 같은 요청을 다시 말하면 이 요청만 이어서 마무리하라. 다른 새 요청이 오면 그 요청만 처리하라.",
                "[Work in progress]\n" +
                    "- Request being handled right now: \"$safeGoal\"\n" +
                    (if (safeStep.isNotEmpty()) "- Remaining step: $safeStep\n" else "") +
                    "- The connection only dropped and resumed. Do NOT call tools on your own before the user speaks. If the user says \"continue\" or repeats the request, continue only this request. If they make a different new request, handle only that."
            )
        }
    }

    /**
     * v1.2.9-test (code 69): 오래 유휴한 뒤의 재연결이면 이전 세션 컨텍스트를 버린다.
     *  - 마지막 사용자 발화로부터 IDLE_SESSION_ROTATE_MS 이상 지났고 진행 중 작업·남은 단계가 없을 때만 true.
     *  - 진행 중 작업이 있으면 재개 핸들을 유지해 작업을 이어 간다.
     */
    private fun shouldRotateIdleSession(): Boolean {
        val last = lastUserTurnAtElapsed
        if (last <= 0L) return false
        if (SystemClock.elapsedRealtime() - last < IDLE_SESSION_ROTATE_MS) return false
        val activeGoal = try {
            toolExecutor?.currentGoalForContext()?.isNotEmpty() == true
        } catch (_: Throwable) {
            false
        }
        if (activeGoal) return false
        val step = try {
            toolExecutor?.currentStepForContext()?.isNotEmpty() == true
        } catch (_: Throwable) {
            false
        }
        return !step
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

    /** 채팅 텍스트 명령 — 전체 요청으로 새로 시작한다. */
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
     * 지금까지 쌓인 사용자 요청 + 도구 실행 흐름 + 응답을 활동 로그(ActivityLogEntry, UI 전용)에 저장한다.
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
            val statusWord = prefixOverride ?: if (success) L.t("완료", "Done") else L.t("실패", "Failed")
            val detail = if (output.isNotEmpty()) output.take(80)
            else L.t("도구 ${memoryTurnTools.size}단계 실행", "Ran ${memoryTurnTools.size} tool step(s)")
            result = buildString {
                append(statusWord)
                append(" · ").append(detail)
                if (flow.isNotEmpty()) append(" (").append(flow).append(")")
            }
        }
        try {
            AgentMemoryStore.get(this).recordActivity(request, result, success = success)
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

    /** v1.1.7: AI 제스처 실행 중 배지·채팅 오버레이를 터치 통과(FLAG_NOT_TOUCHABLE)로 전환/복원한다. */
    fun setAiGesturePassThrough(enabled: Boolean) {
        overlay.setAiGesturePassThrough(enabled)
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

    /**
     * v1.2.8 (code 46): 탭용 커서 이동 — 애니메이션 완료를 기다리지 않고 비동기로 띄운다.
     * 실제 탭 제스처는 호출 측(SkyAccessibilityService)이 이 호출 직후 병렬로 즉시 실행한다.
     */
    fun moveCursorForTap(x: Float, y: Float, durationMs: Long) {
        overlay.moveCursorForTap(x, y, durationMs)
    }

    /** 클릭 순간 커서가 톡 눌리는 바운스 + 원형 리플을 표시한다. */
    fun showTapPulse(x: Float, y: Float) {
        overlay.playTapPulse(x, y)
    }

    /** swipe 실행 경로에 이동하는 포인터 + 리플 이펙트를 표시한다. */
    fun showSwipeEffect(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        overlay.playSwipe(x1, y1, x2, y2, durationMs)
    }

    /** v1.2.2: draw_path/draw_shape 실행 중 커서가 실제 곡선(Path)을 따라 이동하는 이펙트. */
    fun showPathTrace(path: Path, durationMs: Long) {
        overlay.playPathTrace(path, durationMs)
    }

    /**
     * v1.2.8-test (code 62): draw_path/draw_shape 오버레이 잉크 — 정규화 0~1000 좌표 스펙 그룹을 화면 위에 그린다.
     * (아래 앱 터치는 통과, draw-in → hold → fade 는 InkOverlayView 가 처리)
     */
    fun showInk(specs: List<InkStrokeSpec>): Boolean {
        if (!running) return false
        return overlay.drawInk(specs)
    }

    /** v1.2.8-test (code 62): 바지인·■ 정지 — 아직 draw-in 중인 잉크 획만 빠르게 페이드아웃(완성된 그림은 유지). */
    fun cancelInkDrawIn() {
        if (!running) return
        try {
            overlay.cancelInkDrawIn()
        } catch (_: Throwable) {
        }
    }

    /** v1.2.8-test (code 62): 다른 앱으로 전환 — 화면 위 잉크를 즉시 지우고 창을 1×1 로 접는다. */
    fun clearInkOnAppSwitch() {
        if (!running) return
        try {
            overlay.clearInkOnAppSwitch()
        } catch (_: Throwable) {
        }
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

    /** v1.1.7: 오버레이 채팅 입력창(배지 탭)에서 온 메시지를 Gemini Live로 전달한다. */
    fun sendChatMessage(text: String): Boolean = sendUserText(text)

    /**
     * v1.0.6: 채팅(텍스트)으로 사용자 명령을 보낸다. Gemini Live API 의 clientContent 로 전송하고
     * 자막(오버레이 + AgentState)에도 사용자 말로 잠깐 표시한다. 마이크가 음소거되어 있어도 동작한다.
     */
    fun sendUserText(text: String, independent: Boolean = false): Boolean {
        val t = text.trim()
        if (t.isEmpty() || !running) return false
        // v1.2.9-test (code 65): 모델이 아직 응답 중이거나 IN_PROGRESS 보류 중이면, 강제 인터럽트가 보장되는
        //  clientContent(turnComplete=true)로 보낸다. 그 외에는 실시간 스트림(realtimeInput.text)으로 보낸다.
        val forceClientContent = interactionInProgress || modelGenerating
        // v1.2.5: 같은 텍스트가 1.5초 안에 다시 들어오면(전송 버튼 연타, IME Enter 이중 이벤트,
        // 알림 RemoteInput 중복 전달) 이미 보낸 명령으로 보고 조용히 무시한다 — 한 번의 명령이 두 턴으로 실행되지 않게.
        val now = SystemClock.elapsedRealtime()
        if (chatSubmitGate.isDuplicate(t, now)) {
            Log.i(TAG, "duplicate chat message ignored within ${TextSubmitGate.DEFAULT_WINDOW_MS}ms: ${t.take(40)}")
            return true
        }
        // v1.1.4: Gemini 모드 텍스트 명령도 새 작업 요청으로 기록한다.
        noteMemoryUserFull(t)
        try {
            // v1.2.8-test (code 61): 수동 정지 뒤 바로 새 텍스트 명령을 보내면 다음 모델 응답부터 억제를 푼다.
            suppressServerOutput = false
            mainHandler.removeCallbacks(suppressTimeoutRunnable)
            // v1.2.9-test (code 65): 새 채팅 턴 — 이전 턴의 필러 억제·IN_PROGRESS 보류·채팅 폴백 상태를 초기화한다.
            resetTurnGuardsForNewSession()
            modelRespondedInTurn = false
            // v1.2.8-test (code 61): 텍스트 명령 전송 전에 직전 음성의 잔여 잠정 자막(userInterim)을 비운다.
            AgentState.clearInterim()
            // v1.1.7: 채팅 명령은 새 턴으로 깔끔히 시작한다(이전 턴 자막과 섞이지 않게).
            AgentState.closeTurn()
            AgentState.appendUserText(t)
            overlay.updateTranscript(AgentState.turns.value)
            DiagnosticJournal.onUserTurn(t, independent)
        } catch (_: Throwable) {
        }
        return try {
            val ok = if (forceClientContent) {
                liveClient?.sendClientContent(t, turnComplete = true) ?: false
            } else {
                liveClient?.sendTextMessage(t) ?: false
            }
            // v1.2.5: 실제로 전송에 성공했을 때만 중복 창을 기록한다(연결 대기 중 실패 후 재시도는 허용).
            if (ok) {
                chatSubmitGate.record(t, now)
                // v1.2.6: 채팅 명령도 새 사용자 턴으로 기록한다(반복 표현이면 동일 명령 재실행 허용).
                val turnEvent = userTurnTracker.onChatText(t, now)
                // v1.2.9-test (code 69): 새 사용자 턴 시각 — 유휴 세션 회전 판정용.
                lastUserTurnAtElapsed = SystemClock.elapsedRealtime()
                rotatedSinceLastUserTurn = false
                // v1.2.6 (code 47): 새 사용자 턴 — 전송 클레임 가드 초기화.
                completionClaimGuard.onNewUserTurn()
                // v1.2.9-test (code 65): 채팅은 완성 문장 — 맥락 없는 새 요청(빠른 실행 칩 independent=true)으로 연다.
                toolExecutor?.onNewUserTurn(turnEvent.repeatAllowed, t, fromChat = true, independent = independent)
                // v1.2.9-test (code 71): 채팅 명령도 새 사용자 턴 — 게이트·넛지 초기화 후 행동 요청 여부를 판정한다.
                try {
                    onSpeechGateNewUserTurn()
                    updateSpeechGateEligibility(t)
                } catch (_: Throwable) {
                }
                // v1.2.9-test (code 65): 필러 워치독 새 턴 + 첫 서버 반응까지 화면 프레임 일시정지.
                val nowUptime = SystemClock.uptimeMillis()
                try {
                    fillerWatchdog.onUserTurn(nowUptime)
                } catch (_: Throwable) {
                }
                chatTurnVideoPauseUntil = SystemClock.elapsedRealtime() + CHAT_VIDEO_PAUSE_MS
                if (forceClientContent) {
                    // clientContent 는 즉시 생성을 시작하므로 폴백 예약을 걸지 않는다(중복 턴 방지).
                    pendingChatText = ""
                    pendingChatSentAt = 0L
                    mainHandler.removeCallbacks(chatFallbackRunnable)
                    Log.i(TAG, "chat text sent via clientContent (forced interrupt, modelGenerating/in-progress)")
                } else {
                    pendingChatText = t
                    pendingChatSentAt = nowUptime
                    mainHandler.removeCallbacks(chatFallbackRunnable)
                    mainHandler.postDelayed(chatFallbackRunnable, CHAT_TEXT_FALLBACK_MS)
                }
            }
            if (!ok) updateStatus(L.t("연결 대기 중… (채팅 메시지 대기)", "Waiting for connection… (chat message queued)"), COLOR_YELLOW)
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
        // v1.2.8-test (code 53): WebRTC 경로는 마이크 트랙을 직접 끄고 켠다.
        try {
            liveClient?.setMicrophoneEnabled(!newMuted)
        } catch (_: Throwable) {
        }
        overlay.setMuted(newMuted)
        if (newMuted) {
            liveClient?.sendAudioStreamEnd()
            updateStatus(L.t("음소거됨", "Muted"), COLOR_ORANGE)
        } else {
            updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
        }
    }

    fun stopAgent() {
        val wasRunning = running
        running = false
        // v1.2.8-test (code 61): 수동 정지 억제·무응답 타이머 정리. 첫 사용 안내는 세션을 한 번 마치면 본 것으로 처리.
        suppressServerOutput = false
        mainHandler.removeCallbacks(suppressTimeoutRunnable)
        resetTurnGuardsForNewSession()
        // v1.2.9-test (code 71): 세션 정지 — 사전 발화 게이트 버퍼를 폐기한다.
        try {
            speechGate.cancel()
        } catch (_: Throwable) {
        }
        clearPendingVideoFrame()
        speechGateHoldTimerScheduled = false
        cancelStallTimers()
        liveUsingWebRtc = false
        try {
            if (wasRunning) SecureSettings(this).hasSeenOverlayGuide = true
        } catch (_: Throwable) {
        }
        // v1.1.4: 세션을 멈추기 전에 아직 마무리 턴이 오지 않은 작업이 있으면 기록한다.
        recordMemoryTurn()
        synchronized(memoryLock) { resetMemoryTurnLocked() }
        try {
            pendingFreshSessionNotice = false
            goAwayHandoffScheduled = false
            connectingWithHandle = false
            liveSocketOpened = false
        } catch (_: Throwable) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        pendingGoAwayReconnect = false
        goAwayDeadlineAt = 0L
        modelGenerating = false
        synchronized(pendingToolLock) { pendingToolResponses.clear() }
        pendingToolScreenshot = null
        clearPendingToolBitmap()
        clearPendingVideoFrame()
        videoPacer.onNewSession()
        videoPacer.resetMinIntervalMs()
        adaptiveNetwork.reset()
        appliedMaxLongSide = AdaptiveNetworkPolicy.BASELINE.maxLongSide
        appliedJpegQuality = AdaptiveNetworkPolicy.BASELINE.jpegQuality
        appliedVideoIntervalMs = AdaptiveNetworkPolicy.BASELINE.videoIntervalMs
        try {
            screenCapturer?.setEncoding(appliedMaxLongSide, appliedJpegQuality)
        } catch (_: Throwable) {
        }
        lastTransportNotice = ""
        selfHeardFilter.reset()
        userTurnTracker.reset()
        AgentState.setDiagnostics("")

        val client = liveClient
        liveClient = null
        try {
            client?.disconnect()
        } catch (_: Throwable) {
        }

        try {
            windowCapturer?.stop()
        } catch (_: Throwable) {
        }
        windowCapturer = null
        windowCaptureActive = false
        windowCaptureReason = ""
        try {
            screenCapturer?.stop()
        } catch (_: Throwable) {
        }
        screenCapturer = null
        try {
            CoordinateSpace.clear()
        } catch (_: Throwable) {
        }

        try {
            // v1.2.7-test (code 52): 세션 종료 시 블루투스 통신 장치·SCO·모드를 반드시 원상 복구한다.
            //  콜백을 먼저 떼어 종료 중 진단/재오픈 콜백이 다시 돌지 않게 한다.
            btMicRouter?.onRouteChanged = null
            btMicRouter?.stop()
        } catch (_: Throwable) {
        }
        btMicRouter = null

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
        connectionBadgeState = ConnectionBadgePolicy.transition(connectionBadgeState, ConnectionBadgeEvent.STOPPED)
        AgentState.running.value = false
        AgentState.muted.value = false
        AgentState.screenCaptureActive.value = false
        reconnectNoticeShown = false
        if (wasRunning) AgentState.status.value = L.t("대기 중", "Idle")
        overlay.updateStatus(L.t("대기 중", "Idle"), COLOR_GRAY)

        if (instance === this) instance = null
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    /** v1.1.11: 앱 언어가 바뀌면 오버레이 배지·채팅 문구와 알림을 즉시 새 언어로 갱신한다. */
    fun onLanguageChanged() {
        try {
            overlay.refreshLanguage()
        } catch (_: Throwable) {
        }
        try {
            refreshNotification()
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 보조

    // ---------------------------------------------------------------- v1.2.8-test (code 61) 활동 상태·수동 바지인

    /** v1.2.8-test (code 61): 배지 우상 정지 버튼(■)·수동 바지인 — 진행 중인 묶음 작업·발화를 즉시 멈춘다. */
    fun manualBargeIn() {
        if (!running) return
        try {
            // v1.2.8-test (code 61): 서버는 이 정지를 모른다. 진행 중·대기 중인 호출을 모두 취소하고,
            //  BLOCKING 함수 호출 모드 서버가 응답을 영원히 기다리지 않도록 cancelled_by_user 를 즉시 보낸다.
            val pending = toolExecutor?.onManualBargeIn().orEmpty()
            val cancelled = pending.isNotEmpty()
            val cancelledJson = JSONObject().apply {
                put("status", "cancelled_by_user")
                put("reason", "The user stopped the action.")
            }
            for ((id, name) in pending) {
                try {
                    sendOrQueueToolResponse(id, name, cancelledJson)
                } catch (_: Throwable) {
                }
            }
            audioPlayer?.flush()
            audioRouter?.onInterrupted()
            userInterruptedThisTurn = true
            userTurnTracker.onModelInterrupted()
            completionClaimGuard.onModelTurnComplete()
            // v1.2.9-test (code 69): 사용자가 멈춘 작업 — 진행 중 목표를 INTERRUPTED 로(재연결 비주입).
            toolExecutor?.onModelInterrupted(manual = true)
            modelGenerating = false
            modelRespondedInTurn = false
            speakingNotified = false
            // v1.2.8-test (code 61): WS 에는 생성을 끊는 클라이언트 메시지가 없으므로 남은 출력(오디오·전사)을
            //  폐기하고, 남은 도구 호출은 실행하지 않고 취소 응답만 보낸다(8초 안전 타임아웃).
            suppressServerOutput = true
            mainHandler.removeCallbacks(suppressTimeoutRunnable)
            mainHandler.postDelayed(suppressTimeoutRunnable, SUPPRESS_OUTPUT_TIMEOUT_MS)
            // v1.2.9-test (code 65): 수동 정지 — IN_PROGRESS 보류·채팅 폴백·필러 워치독 상태 정리.
            resetTurnGuardsForNewSession()
            cancelStallTimers()
            mainHandler.removeCallbacks(interimExpireRunnable)
            AgentState.clearInterim()
            AgentState.closeTurn()
            overlay.onTurnComplete()
            setActivity(AgentActivityState.LISTENING)
            updateStatus(L.t("듣는 중", "Listening"), COLOR_GREEN)
            if (cancelled) {
                overlay.showBargeInStopped()
                AgentState.addToolLog(L.t("사용자가 중단함", "Stopped by user"))
                // 묶음 작업을 끊은 직후 반쯤 바뀐 화면을 바로 보낸다(1 FPS 쿨다운 우회는 페이서 규칙에 맡김).
                mainHandler.postDelayed({ requestImmediateFrame() }, BARGE_IN_FRAME_DELAY_MS)
            } else {
                AgentState.addToolLog(L.t("사용자가 말을 끊음", "User interrupted"))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "manualBargeIn failed", t)
        }
    }

    private fun setActivity(state: AgentActivityState) {
        try {
            overlay.updateActivityState(state)
        } catch (_: Throwable) {
        }
    }

    private fun cancelStallTimers() {
        mainHandler.removeCallbacks(thinkingRunnable)
        mainHandler.removeCallbacks(thinkingSlowRunnable)
        mainHandler.removeCallbacks(waitingServerRunnable)
    }

    /** 마지막 사용자 전사 이후 무응답 단계 타이머를 다시 시작한다(900ms → 3000ms → 7500ms). */
    private fun restartStallTimers() {
        cancelStallTimers()
        mainHandler.postDelayed(thinkingRunnable, ActivityStatePolicy.THINKING_DELAY_MS)
        mainHandler.postDelayed(thinkingSlowRunnable, ActivityStatePolicy.THINKING_SLOW_DELAY_MS)
        mainHandler.postDelayed(waitingServerRunnable, ActivityStatePolicy.WAITING_SERVER_DELAY_MS)
    }

    /**
     * v1.2.8-test (code 61): 무응답(사일런트 스톨) 단계 표시.
     *  - THINKING(900ms): 인디케이터만 3-dot 으로 (배지 문구는 기본 유지)
     *  - THINKING_SLOW(3000ms): "잠시 생각 중…"
     *  - WAITING_SERVER(7500ms): "응답 기다리는 중…"
     */
    private fun applyStallActivity(state: AgentActivityState) {
        if (!running || modelGenerating || currentToolName != null) return
        setActivity(state)
        val text = when (state) {
            AgentActivityState.THINKING -> L.t("듣는 중", "Listening")
            AgentActivityState.THINKING_SLOW -> L.t(ActivityStatePolicy.KO_THINKING_SLOW, ActivityStatePolicy.EN_THINKING_SLOW)
            AgentActivityState.WAITING_SERVER -> L.t(ActivityStatePolicy.KO_WAITING_SERVER, ActivityStatePolicy.EN_WAITING_SERVER)
            else -> L.t("듣는 중", "Listening")
        }
        AgentState.status.value = text
        overlay.updateStatus(text, if (state == AgentActivityState.THINKING) COLOR_GREEN else COLOR_ORANGE)
        refreshNotificationThrottled(force = state != AgentActivityState.THINKING)
    }

    /** v1.2.8-test (code 61): 진행 문구 알림 스로틀 — 상단 알림 notify() 를 최소 1000ms 간격으로만 호출. */
    private fun refreshNotificationThrottled(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgressNotifyAt < PROGRESS_NOTIFY_MIN_INTERVAL_MS) return
        lastProgressNotifyAt = now
        refreshNotification()
    }

    /** v1.2.8-test (code 61): 설정 창의 '자막 표시' 스위치 변경을 실행 중 오버레이에 즉시 반영한다. */
    fun onCaptionsSettingChanged(enabled: Boolean) {
        try {
            overlay.setCaptionsEnabled(enabled)
        } catch (_: Throwable) {
        }
    }

    private fun updateStatus(text: String, colorHex: String) {
        AgentState.status.value = text
        overlay.updateStatus(text, colorHex)
        refreshNotification()
    }

    /** 현재 상태로 알림을 즉시 다시 그린다. (RemoteInput 답장 처리 후 알림 갱신에도 쓴다)
     *  v1.2.8-test (code 59): 메인 핸들러에서만 반영하고, 세션이 멈춘 뒤 돌아온 지연 갱신은 버린다(좀비 알림 방지). */
    private fun refreshNotification() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refreshNotificationOnMain()
        } else {
            mainHandler.post { refreshNotificationOnMain() }
        }
    }

    private fun refreshNotificationOnMain() {
        if (!running) return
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
            muted -> L.t("마이크 음소거됨", "Microphone muted")
            statusText == L.t("듣는 중", "Listening") || statusText == L.t("말하는 중", "Speaking") ->
                L.t("화면 보며 대화 중", "Talking with screen view")
            else -> statusText
        }
        val lowerStatus = statusText.lowercase()
        val dotRes = when {
            muted -> R.drawable.dot_notif_muted
            L.isActiveStatus(statusText) -> R.drawable.dot_notif_active
            statusText.contains("끊김") || statusText.contains("종료") ||
                lowerStatus.contains("disconnect") || lowerStatus.contains("ended") ||
                L.isErrorStatus(statusText) -> R.drawable.dot_notif_error
            L.isWarnStatus(statusText) -> R.drawable.dot_notif_warn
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
                setTextViewText(R.id.notif_btn_mute, L.t("마이크 끄기", "Mute mic"))
                setTextViewText(R.id.notif_btn_mute_muted, L.t("마이크 켜기", "Unmute mic"))
                setTextViewText(R.id.notif_btn_stop, L.t("중지", "Stop"))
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
                .setLabel(L.t("메시지 보내기…", "Send a message…"))
                .build()
            val replyAction = NotificationCompat.Action.Builder(
                R.drawable.ic_notification,
                L.t("💬 메시지 보내기", "💬 Send message"),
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

        /** v1.2.8-test (code 61): 수동 정지 뒤 서버 출력 억제 안전 타임아웃(ms). */
        private const val SUPPRESS_OUTPUT_TIMEOUT_MS = 8000L

        /** v1.2.9-test (code 65): 채팅(realtimeInput.text) 무응답 시 clientContent 폴백까지 기다리는 시간(3.5초 — 늦은 1차 응답과의 충돌 방지). */
        private const val CHAT_TEXT_FALLBACK_MS = 3500L

        /** v1.2.9-test (code 65): 채팅 전송 직후 이 시간 안의 빈 turnComplete 는 이전 턴의 잔여 종료로 보고 폴백하지 않는다. */
        private const val CHAT_STALE_IDLE_GUARD_MS = 400L

        /** v1.2.9-test (code 65): 채팅 턴 시작 직후 첫 서버 반응까지 정기 화면 프레임을 멈추는 최대 시간. */
        private const val CHAT_VIDEO_PAUSE_MS = 3000L

        /** v1.2.9-test (code 66): 허위 완료 정정 주입 직후 정기 화면 프레임을 잠시 멈추는 시간(66.2: 1500→600ms). */
        private const val CORRECTION_VIDEO_PAUSE_MS = 600L

        /**
         * v1.2.9-test (code 66): 허위 완료 정정 주입 — 첫 시도 지연·발화/재생 대기 재확인 간격·최대 대기.
         * v1.2.9-test (code 66.3): Live TTS 가 실시간보다 빨라 turnComplete 가 재생 종료보다 2~5초 먼저 온다 —
         *  3초 캡을 turnComplete 부터 재면 긴 발화의 정정이 매번 폐기되므로, 오디오 드레인 상한 9초로 잡는다
         *  (오디오가 잔잔해진 뒤에는 250ms 재확인 간격 안에 곧바로 주입된다).
         */
        private const val CLAIM_CORRECTION_DELAY_MS = 250L
        private const val CLAIM_CORRECTION_RETRY_MS = 250L
        private const val CLAIM_CORRECTION_MAX_WAIT_MS = 9000L

        /** v1.2.9-test (code 71): 예고-멈춤 넛지 주입 재확인 간격·최대 대기·주입 뒤 영상 프레임 일시정지(ms). */
        private const val STALL_NUDGE_RETRY_MS = 200L
        /** v1.2.10-test (code 76, Gemini Round 2 P1-1): 마이크 사용자 음성 활동으로 보는 16-bit PCM RMS 기준. */
        private const val MIC_SPEECH_RMS = 1500.0
        private const val STALL_NUDGE_MAX_WAIT_MS = 1_800L
        private const val STALL_NUDGE_VIDEO_PAUSE_MS = 400L

        /** v1.2.9-test (code 71): 예고-멈춤 넛지 판정용 사용자 턴 출력 전사 누적 상한(자). */
        private const val USER_TURN_TRANSCRIPT_CAP = 400

        /** v1.2.9-test (code 65): interactionStatus=IN_PROGRESS 보류 뒤 새 출력이 없으면 턴을 강제 종료하는 시간. */
        private const val INTERACTION_IN_PROGRESS_TIMEOUT_MS = 13_000L

        /** v1.2.9-test (code 65): 필러 루프 억제 뒤에도 서버 출력이 계속되면 클린 재연결까지 기다리는 시간. */
        private const val FILLER_ESCALATE_MS = 2_500L

        /** v1.2.8-test (code 61): 배치 진행 문구의 상단 알림 갱신 최소 간격(ms). */
        private const val PROGRESS_NOTIFY_MIN_INTERVAL_MS = 1000L

        /** v1.2.8-test (code 61): 잔정 발화(userInterim) 자동 만료(ms) — 계정 없이 끊긴 잔정 텍스트 고착 방지. */
        private const val INTERIM_EXPIRE_MS = 4000L

        /** v1.2.8-test (code 61): 바지인 취소 직후 최신 화면 1장을 밀어 넣기 전 짧은 지연(ms). */
        private const val BARGE_IN_FRAME_DELAY_MS = 150L

        const val ACTION_START = "com.skyagent.app.action.START"
        const val ACTION_STOP = "com.skyagent.app.action.STOP"
        const val ACTION_TOGGLE_MUTE = "com.skyagent.app.action.TOGGLE_MUTE"
        const val ACTION_SEND_TEXT = "com.skyagent.app.action.SEND_TEXT"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_TEXT = "text"
        const val KEY_REPLY_TEXT = "sky_agent_reply_text"

        private const val MAX_RECONNECTS = 10

        /** v1.2.8-test (code 54): 오버레이 창을 붙인 뒤 첫 프레임(VSYNC)이 그려질 시간 — 그 뒤에 무거운 초기화 시작. */
        private const val OVERLAY_FIRST_FRAME_DELAY_MS = 48L

        /** v1.2.8-test (code 54): 최종 연결 실패 배지("연결 실패")를 보여 주는 시간. */
        private const val CONNECTION_FAILED_BADGE_MS = 2_000L

        /** v1.2.6: 재연결 중 보관하는 toolResponse 최대 개수·유지 시간. */
        private const val MAX_PENDING_TOOL_RESPONSES = 16
        private const val PENDING_TOOL_TTL_MS = 90_000L
        /** v1.2.7 (code 45): toolResponse 에 첨부하는 도구 직후 스크린샷의 유효 시간. */
        private const val TOOL_SCREENSHOT_TTL_MS = 5_000L

        /** v1.2.8-test (code 58): MediaProjection 폴백에서 HUD 를 숨기고 새 프레임이 합성될 때까지 기다리는 시간(ms).
         *  120Hz 기준 2~3프레임(~17~25ms) + VirtualDisplay 반영 여유. */
        private const val CAPTURE_HUD_HIDE_SETTLE_MS = 40L

        /** v1.2.7-test (code 48): 배지 toolResponse 직후 배지 없는 정기 프레임을 멀리하는 시간. */
        private const val SOM_TOOL_FRAME_GUARD_MS = 1_500L
        /** v1.2.7-test (code 49): 탭 진단 로그 태그 — 진단 카드의 최근 탭 1줄과 같은 내용. */
        private const val TAP_TAG = "SkyTap"
        /** v1.2.6: GoAway timeLeft 해석 실패 시 기본값·재연결 안전 여유·유휴 확인 주기. */
        private const val DEFAULT_GOAWAY_MS = 30_000L
        private const val GOAWAY_SAFETY_MARGIN_MS = 5_000L
        private const val GOAWAY_CHECK_INTERVAL_MS = 500L
        /** v1.2.9-test (code 69): 이 시간 이상 유휴 뒤 재연결이면 이전 대화 컨텍스트를 끊고 새 세션으로 시작한다. */
        private const val IDLE_SESSION_ROTATE_MS = 15L * 60L * 1000L
        /** v1.2.6: 같은 outputTranscription 조각이 이 시간 안에 연속 반복되면 한 번만 표시. */
        private const val OUTPUT_DUP_WINDOW_MS = 2_500L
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
