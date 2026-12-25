package com.skyagent.app.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.RoundedCorner
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.skyagent.app.AgentState
import com.skyagent.app.R
import com.skyagent.app.DialogTurn
import com.skyagent.app.TranscriptSanitizer
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.capture.ScreenMetrics
import com.skyagent.app.i18n.L
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * SYSTEM_ALERT_WINDOW / 접근성 오버레이 관리 (v1.0.13).
 *
 * v1.0.13 모서리 글로우 기기별 보정:
 *  - CornerGlowView 가 레이어 스트로크 두께(paint.strokeWidth)를 실제로 지정하게 했다.
 *    v1.0.8~v1.0.12 는 기본값 0(1px 헤어라인)으로 그려져 모서리만 가느다란 선으로 보였고,
 *    스트립의 16dp 글로우 띠와 이어지지 않았다.
 *  - 창 LayoutParams 의 파일 인셋(fit insets)을 끈다(API 30+: setFitInsetsTypes(0), setFitInsetsSides(0),
 *    setFitInsetsIgnoringVisibility(true)). 기본값(fitInsetsTypes = systemBars()) 때문에 오버레이의 부모
 *    프레임이 상태바·내비게이션 바만큼 줄어 하단 모서리·스트립 창이 화면 밖으로 밀리거나 잘리던 문제를 막는다.
 *    하단에 붙는 자막 버블·AI 배지는 시스템 바 하단 인셋을 직접 더해 종전과 같은 위치에 띄운다.
 *  - 모서리 반지름·중심을 Display.getRoundedCorner(API 31+)에서 받고(중심 좌표도 사용), 못 얻으면
 *    부착된 코너 창의 WindowInsets.getRoundedCorner 로 보완한다. 그래도 없으면 기본 18dp 로 폴백한다.
 *  - 글로우 바깥 경계를 화면 물리 경계에서 1.5dp 안쪽으로 인셋한다(호의 바깥 반지름 = max(0, radius - inset)).
 *    직선 스트립도 같은 인셋에서 시작해 코너·스트립이 1px 도 어긋나지 않고, 베젤·라운드 마스크에
 *    글로우 모서리가 먹히지 않는다. 반지름이 아주 작거나 0 이면 인셋 위치의 깔끔한 직각(L자)으로 잇는다.
 *  - API 34+ 에서 시스템이 실제 디스플레이 모양(WindowInsets.getDisplayShape)을 주면, 검증 후 그 곡선을
 *    따라 모양 안쪽으로만 그린다.
 *  - 둘레 좌표가 감소하는 변(아래·왼쪽)의 그라디언트 방향·위상과 좌하단 코너의 끝 둘레 좌표를 바로잡아
 *    네 변·네 모서리의 색이 같은 둘레 함수로 이어진다.
 *  - 배치 후 getLocationOnScreen 으로 8개 창의 실제 화면 좌표를 확인해, 시스템이 창을 밀었다면 그 차이만큼
 *    lp.x/lp.y 를 보정한다. (최대 2회)
 *
 * v1.0.8 유체 엣지·세밀 하이라이트:
 *  - 모서리 반지름을 모서리별 API 31+ `Display.getRoundedCorner` 실제 값 그대로 사용(각진 폰은 0~6dp 그대로,
 *    강제 28dp 하한 제거), 코너 창 크기는 글로우 두께(16dp) 이상만 유지.
 *  - 엣지 글로우는 스카이블루→시안→라벤더 블루 주기 팔레트가 테두리 둘레를 따라 천천히 흐르는 유체 글로우
 *    (단일 위상 애니메이터가 ~22fps 로 8개 뷰를 갱신) + 안쪽으로 번지는 다단계 알파 감쇄.
 *  - highlight_screen: shape circle(타원 포함)·box·underline·dot, 최소 12dp 부터의 세밀 크기,
 *    clear_previous(기본 false)로 최대 6개 동시 표시, clear_highlights 로 일괄 삭제.
 *
 * v1.0.7 모서리 글로우 잘림 해결:
 *  - 원인 1(시스템 바/컷아웃 클리핑): 모든 오버레이 창 LayoutParams 에
 *    FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS 와 layoutInDisplayCutoutMode
 *    (API 30+ ALWAYS, API 28~29 SHORT_EDGES)를 설정해 상단 펀치홀·상태바·하단 내비게이션 바 끝까지
 *    창이 잘리지 않게 했다.
 *  - 원인 2(둥근 모서리 곡률 미대응): 직선 스트립 4개만으로는 화면의 둥근 모서리에서 글로우 끝이
 *    잘려 보였다. 이제 모서리마다 실제 화면 모서리 반지름(API 31+ Display.getRoundedCorner, 실패 시 32dp)
 *    크기의 정사각 코너 창(CornerGlowView) 4개를 두고 90도 호를 그린다.
 *    직선 스트립은 양 끝을 코너 크기만큼 줄여 코너 창과 1px도 겹치지 않고 정확히 이어 붙이며,
 *    그라디언트는 화면 한 변 전체 기준으로 계산해 코너 호 양 끝의 색까지 스트립과 일치한다.
 *    숨쉬기/번쩍임 애니메이션은 컨트롤러의 단일 ValueAnimator 가 8개 글로우 뷰(스트립 4 + 코너 4)에
 *    같은 View.alpha 값을 동시에 적용해 한 바퀴가 균일하게 빛난다.
 *
 * v1.0.6 터치 먹통·"최적화되어 있지 않습니다" 경고 근본 해결:
 *  - 원인: Android 12+ InputDispatcher 는 터치 지점 위에 겹친 같은 UID 의 TYPE_APPLICATION_OVERLAY 창들의
 *    "합산 불투명도" opacity({A,B}) = 1 - (1-alphaA)(1-alphaB) 가 maximumObscuringOpacityForTouch(0.8) 를
 *    넘으면 그 터치를 신뢰할 수 없는 터치로 보고 버린다. v1.0.5 는 EdgeGlowView(alpha 0.75) 와
 *    ClickCursorView(alpha 0.75) 두 개의 MATCH_PARENT×MATCH_PARENT 전체 화면 창이 화면 어디서나 겹쳐
 *    1 - 0.25*0.25 = 0.9375 > 0.8 → 화면 전체 클릭이 먹통이 됐고, 삼성 One UI 는 이때
 *    "…은(는) 최신 버전의 안드로이드에 최적화되어 있지 않습니다. 화면 터치가 지연되거나 인식되지 않을 수 있습니다."
 *    시스템 경고를 띄운다. (단일 0.75 창 하나일 때는 0.75 <= 0.8 이라 통과 — 테두리만 있던 DroidPod 계열과 같은 조건)
 *  - 해결 1: 전체 화면 창을 없앴다. 엣지 글로우는 화면 끝 14dp 띠만 덮는 상·하·좌·우 4개의 서로 겹치지 않는 얇은 창,
 *    커서는 64dp×64dp 크기 창 하나로 분리해 창 자체를 WindowManager.updateViewLayout 으로 옮긴다.
 *    자막 버블·하단 AI 배지도 WRAP_CONTENT 소형 창이다. → 화면 중앙 95% 이상에는 오버레이 창이 아예 없다.
 *  - 해결 2: 접근성 서비스(SkyAccessibilityService)가 연결돼 있으면 그 서비스의 WindowManager 로
 *    TYPE_ACCESSIBILITY_OVERLAY 신뢰 창을 만든다. 신뢰 창은 untrusted touch 차단에서 예외라 합산 불투명도와
 *    무관하게 터치가 항상 아래 앱으로 전달된다. (연결 전/해제 후에는 TYPE_APPLICATION_OVERLAY 로 폴백하며,
 *    이때도 창들이 서로 겹치지 않고 각 alpha 0.75 <= 0.8 이라 통과한다)
 *  - 모든 창에 FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL 과 alpha 0.75f 를 유지한다.
 *  - 부하 감소: 엣지 글로우는 정적 1회 렌더 + View.alpha 하드웨어 속성 애니메이션, 커서 숨쉬기도 View.alpha 만
 *    사용한다. (v1.0.5 의 60~120fps 전체 화면 SweepGradient 재드로우 제거)
 */
class OverlayController(
    private val context: Context,
    private val isPlaybackActive: () -> Boolean = { false },
    /** 현재 세션의 모델 ID/프로바이더 이름(예: gemini-live-1, gpt-4o, claude-...). 하단 AI 배지 문구 판별에 쓴다. */
    private val modelNameProvider: () -> String = { "" },
    /** v1.1.7: 하단 AI 배지를 눌러 연 오버레이 채팅 입력창에서 '전송'한 메시지. */
    private val onChatMessage: (String) -> Unit = {}
) {

    private val appContext: Context = context
    private var hostContext: Context = context
    private var hostWm: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var hostType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private var density: Float = context.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f

    private val mainHandler = Handler(Looper.getMainLooper())

    private var sessionShown: Boolean = false
    // v1.2.8-test (code 56): 오버레이 표시가 요청됐지만 아직 호스트가 없어 보류 중 — 접근성 서비스가 연결되면 바로 붙인다.
    private var pendingShow: Boolean = false
    private var lastStatusActive: Boolean = false
    private var configRegistered: Boolean = false

    // ---- 순수 자막 버블
    private var subtitleRoot: LinearLayout? = null
    private var subtitleParams: WindowManager.LayoutParams? = null
    private var userLine: TextView? = null
    private var agentLine: TextView? = null
    private var subtitleVisible: Boolean = false
    private var lastSpeechActivityAt: Long = 0L

    // ---- 엣지 글로우: 상·하·좌·우 4개의 얇은 스트립 창 + 4개의 코너 호 창 (v1.0.8: 유체 흐름 + 모서리별 실제 곡률)
    private val edgeGlowViews = ArrayList<EdgeGlowView>(4)
    private val edgeGlowParams = ArrayList<WindowManager.LayoutParams>(4)
    private val cornerGlowViews = ArrayList<CornerGlowView>(4)
    private val cornerGlowParams = ArrayList<WindowManager.LayoutParams>(4)

    // ---- v1.0.13: 글로우 창 배치 자기검증용 목표 좌표(화면 px)와 시도 횟수
    private val edgeTargetX = IntArray(4)
    private val edgeTargetY = IntArray(4)
    private val cornerTargetX = IntArray(4)
    private val cornerTargetY = IntArray(4)
    private var glowVerifyAttempts = 0
    private var glowVerifyScheduled = false
    // v1.0.13: 모서리별 실제 기하 캐시 (회전 등으로 화면 크기가 바뀌면 다시 구한다)
    private var cornerShapeCache: Array<CornerShape>? = null
    private var cornerShapeCacheW = 0
    private var cornerShapeCacheH = 0
    private val glowVerifyRunnable = Runnable {
        try {
            verifyGlowPlacementLocked()
        } catch (t: Throwable) {
            Log.w(TAG, "glow placement verify failed", t)
        }
    }

    // ---- 엣지 글로우 모션 (v1.2.9-test code 67): 개별 ValueAnimator 3개 → 단일 Choreographer 프레임 루프
    //      + ContinuousOverlayMotionEngine(연속 위상 적분). active 전환·펄스에도 위상을 0으로 리셋하지 않는다.
    @Volatile
    private var targetActive: Boolean = false
    @Volatile
    private var targetIndicatorPeriodMs: Float = ActivityIndicatorView.periodMsOf(IndicatorMode.LISTENING)
    private val pendingPulseBits = AtomicInteger(0)
    private val captureHidePolicy = CaptureOverlayHidePolicy()
    private val motionEngine = ContinuousOverlayMotionEngine()
    private var choreographer: Choreographer? = null
    private var frameLoopRunning: Boolean = false
    private var lastRenderedMs: Long = Long.MIN_VALUE
    private var screenInteractive: Boolean = true

    // ---- 커서: 64dp × 64dp 소형 창
    private var cursorView: ClickCursorView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var cursorPlaced: Boolean = false
    private var cursorScreenX: Float = 0f
    private var cursorScreenY: Float = 0f

    // ---- 하단 AI 사용 중 배지 + v1.1.8: 같은 창 안에서 그 자리로 펼쳐지는 인라인 채팅 입력 바
    private var badgeRoot: FrameLayout? = null
    private var badgePill: LinearLayout? = null
    private var badgeLabel: TextView? = null
    /** v1.2.9-test (code 70): 교차 페이드용 두 번째 라벨(진입 중인 새 문구). 전환 종료 시 badgeLabel 과 교대한다. */
    private var badgeLabelAlt: TextView? = null
    /** 두 라벨을 겹쳐 두는 스택(±3dp 슬라이드가 위아래로 잘리지 않게 clipChildren=false). */
    private var badgeLabelStack: FrameLayout? = null
    /** 같은 스타일의 미부착 측정 전용 TextView — 라이브 뷰의 measure 캐시를 건드리지 않고 새 문구 폭을 잰다. */
    private var badgeLabelMeasurer: TextView? = null
    /** v1.2.8-test (code 61): 배지 좌측 미니 활동 인디케이터(점/3-dot/3-bar). */
    private var badgeIndicator: ActivityIndicatorView? = null
    /** v1.2.8-test (code 61): 실행·발화 중에만 배지 우측에 나타나는 정지 버튼(■). */
    private var badgeStopButton: FrameLayout? = null
    private var badgeDivider: View? = null
    private var badgeParams: WindowManager.LayoutParams? = null

    /** v1.2.8-test (code 61): 배지 활동 상태(연결 상태와 분리). 기본 LISTENING. */
    @Volatile
    private var activityState: AgentActivityState = AgentActivityState.LISTENING

    /** v1.2.8-test (code 61): EXECUTING 일 때 배지에 보여 줄 도구 진행 문구(예: "누르는 중 · 2/4"). */
    private var executingLabel: String = ""

    /** v1.2.8-test (code 61): 바지인 중단 직후 800ms 동안만 보여 주는 문구("중단됨"). */
    private var transientLabel: String = ""
    private val transientLabelRunnable = Runnable {
        try {
            transientLabel = ""
            applyBadgeVisualLocked()
        } catch (_: Throwable) {
        }
    }

    /** 정지 버튼 직후 연타로 배지 채팅이 열리지 않게 하는 쿨다운(ms). */
    private var stopCooldownUntil: Long = 0L

    /** v1.2.8-test (code 61): 배지 정지 버튼을 눌렀을 때 서비스가 받는 콜백(수동 바지인). */
    var onStopRequested: (() -> Unit)? = null

    /** v1.2.8-test (code 61): 자막 표시 설정(메인 설정 창에서 켜고 끔). 꺼져 있으면 플로팅 자막만 숨긴다. */
    @Volatile
    private var captionsEnabled: Boolean = true
    private var chatBar: LinearLayout? = null
    private var chatInput: EditText? = null
    private var chatSend: ImageView? = null
    private var chatClose: ImageView? = null
    private var chatPanelDrawable: GradientDrawable? = null
    /** 펼침/접힘 목표 상태와 애니메이션 상태 */
    private var chatExpanded: Boolean = false

    /** v1.2.5: 같은 채팅 글을 짧은 시간 안에 두 번 보내는 것(전송 버튼 연타·IME_ACTION_SEND + Enter 이중 이벤트)을 막는 디바운스 상태. */
    private var lastChatSentText: String = ""
    private var lastChatSentAt: Long = 0L
    private var badgeAnimator: ValueAnimator? = null
    /** v1.2.8-test (code 62): 하단 바 모션 — 등장/퇴장·라벨 크로스페이드·정지 버튼 폭·프레스 피드백 애니메이터 */
    private var badgeShowAnimator: ValueAnimator? = null
    private var badgeHideAnimator: ValueAnimator? = null
    private var labelAnimator: ValueAnimator? = null
    /** v1.2.9-test (code 70): 진행 중 라벨 전환의 경과(ms). 병합(45ms) 판정·프레임 계산용. */
    private var currentTransitionElapsedMs: Float = -1f
    /** v1.2.9-test (code 70): 취소된 애니메이터의 리스너가 상태를 덮어쓰지 않게 하는 세대 토큰. */
    private var labelAnimGeneration: Long = 0L
    /** 진행 중 라벨 전환이 도달할 최종 pill 폭(px). 펼침 시작 시 중간 폭 대신 이 값을 접힌 폭으로 쓴다. */
    private var lastLabelTargetWidthPx: Int = 0
    /** 45ms 병합 창이 끝나면 최신 문구로 즉시 재타깃하는 러넬(전환이 끝날 때까지 기다리지 않는다). */
    private val pendingLabelRunnable = Runnable {
        if (!sessionShown || pendingLabel == null) {
            pendingLabel = null
            return@Runnable
        }
        pendingLabel = null
        try {
            applyBadgeVisualLocked()
        } catch (_: Throwable) {
        }
    }
    private var stopAnimator: ValueAnimator? = null
    private var badgeLabelText: String = ""
    private var stopShown: Boolean = false
    private var stopProgress: Float = 0f
    private var hideAnimating: Boolean = false
    /** 채팅 펼침/접힘 애니메이션 진행 중 — 이 동안 배지 폭 보간은 진행하지 않는다(Round 6 Q6-1). */
    private var chatTransitioning: Boolean = false
    /** 배지 루트의 원래 paddingBottom — 등장/퇴장 슬라이드용 임시 여백의 기준값. */
    private var badgeBasePaddingBottom: Int = 0
    /** 전환 시작 직후(45ms) 연속 도착한 최신 문구 — 현재 전환이 끝나면 1회만 반영한다. */
    private var pendingLabel: String? = null
    private val pressAnimators = HashMap<View, ValueAnimator>()
    /** 접힌 배지의 마지막 실측 크기(px) — 이 크기에서 펼쳐진다 */
    private var collapsedW: Int = 0
    private var collapsedH: Int = 0
    /** v1.1.9: 키보드(IME) 추적·보정 상태 — 입력 바가 키보드에 가리지 않게 창을 키보드 위로 올린다 */
    private var imeHeightInsetsPx: Int = 0
    private var imeVisibleCached: Boolean = false
    private var imeManualLiftPx: Int = 0
    private var badgeCheckCount: Int = 0
    private var imeLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private val badgePlacementRunnable = Runnable {
        try {
            verifyBadgePlacementLocked()
        } catch (t: Throwable) {
            Log.w(TAG, "badge placement verify failed", t)
        }
    }

    /** v1.1.10: 자막창을 배지/입력창 바로 위(10dp)로 실시간 따라 올리기 위한 짧은 추적 루프 상태 */
    private var subtitleFollowUntil: Long = 0L
    private var subtitleFollowPosted: Boolean = false
    private var cachedScreenW: Int = 0
    private var cachedScreenH: Int = 0
    private val subtitleFollowRunnable: Runnable = Runnable {
        subtitleFollowPosted = false
        try {
            syncSubtitlePositionLocked()
        } catch (t: Throwable) {
            Log.w(TAG, "subtitle follow failed", t)
        }
        if (sessionShown && SystemClock.uptimeMillis() < subtitleFollowUntil &&
            subtitleRoot != null && badgeRoot != null
        ) {
            subtitleFollowPosted = true
            mainHandler.postDelayed(subtitleFollowRunnable, SUBTITLE_FOLLOW_STEP_MS)
        }
    }

    /** v1.1.7: AI 제스처 실행 중 true — 배지·채팅 입력창에 FLAG_NOT_TOUCHABLE 을 걸어 뒤쪽 앱으로 터치를 통과시킨다. */
    @Volatile
    private var aiGesturePassThrough: Boolean = false

    /**
     * v1.2.8-test (code 58): MediaProjection 폴백에서 도구 결과용 '신선한 화면 1장'을 찍는 아주 짧은 순간
     * HUD(하단 배지·자막·커서·페이딩 잉크)를 투명(alpha 0)으로 숨긴다.
     * v1.2.9-test (code 67): **8개 글로우 창은 캡처 때도 숨기지 않는다**(깜빡임의 주원인).
     *  - 숨김 상태는 Boolean 이 아니라 [captureHidePolicy] 참조 카운트로 관리한다.
     *  - 1 FPS 연속 스트림에는 절대 쓰지 않는다(매초 번쩍임 방지).
     */
    @Volatile
    private var captureHidden: Boolean = false

    // ---- 화면 하이라이트 표시 (v1.0.8): 여러 개 동시 표시(최대 6개) · 강조 영역 + 글로우 여백 + 라벨 크기만큼의 작은 창
    private class HighlightEntry(
        val view: HighlightOverlayView,
        val params: WindowManager.LayoutParams
    ) {
        var timeout: Runnable? = null
    }
    private val highlights = ArrayList<HighlightEntry>(MAX_HIGHLIGHTS)

    // ---- v1.2.8-test (code 62): 화면 위 잉크 드로잉 레이어(draw_path·draw_shape) — HUD 아래 레이어
    //  평소에는 1×1px(GONE) 로만 붙어 있고, 잉크가 생기면 그 순간에만 전체 화면으로 확장한다.
    //  (항상 전체 화면 투명 창을 띄워 두면 금융 앱 setFilterTouchesWhenObscured 에 걸릴 수 있어서)
    private var inkView: InkOverlayView? = null
    private var inkParams: WindowManager.LayoutParams? = null
    private var inkWindowExpanded: Boolean = false

    private var muted: Boolean = false

    private val hideCheckRunnable = Runnable {
        try {
            checkAndHideSubtitle()
        } catch (t: Throwable) {
            Log.w(TAG, "hide check failed", t)
        }
    }

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            postSafe {
                // v1.1.10: 회전 등 화면 크기 변경 시 캐시된 디스플레이 크기 무효화
                cachedScreenW = 0
                cachedScreenH = 0
                if (!sessionShown) return@postSafe
                // v1.2.8-test (code 62): 회전 중 진행 중인 폭/등장/채팅 애니메이터 고착 방지(Round 6 Q6-3)
                try {
                    badgeShowAnimator?.cancel(); badgeShowAnimator = null
                    cancelBadgeLabelTransitionLocked()
                    val root = badgeRoot
                    val lp = badgeParams
                    if (root != null && lp != null && !chatExpanded) {
                        lp.width = WindowManager.LayoutParams.WRAP_CONTENT
                        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                        hostWm.updateViewLayout(root, lp)
                        badgePill?.let { pl ->
                            pl.translationY = 0f
                            pl.alpha = 1f
                            pl.scaleX = 1f
                            pl.scaleY = 1f
                        }
                    }
                    if (chatTransitioning) {
                        badgeAnimator?.cancel()
                        chatTransitioning = false
                        if (chatExpanded) applyExpandFractionLocked(1f) else applyExpandFractionLocked(0f)
                    }
                } catch (_: Throwable) {
                }
                updateStripLayoutLocked()
                // v1.2.4: 회전·폴더블 펼침/접힘으로 화면 폭이 바뀌면 자막 버블 폭을 다시 계산한다.
                applySubtitleWidthLocked()
            }
        }

        override fun onLowMemory() {}
    }

    /**
     * 메인 스레드 Runnable 안에서 예외가 새어 나가면 앱 프로세스가 통째로 죽는다.
     * 오버레이 작업은 실패해도 앱은 살아 있어야 하므로 모든 post를 이 헴퍼로 감싼다.
     */
    private fun postSafe(block: () -> Unit) {
        mainHandler.post {
            try {
                block()
            } catch (t: Throwable) {
                Log.w(TAG, "overlay task failed", t)
            }
        }
    }

    fun canDraw(): Boolean = try {
        Settings.canDrawOverlays(appContext)
    } catch (_: Throwable) {
        false
    }

    /** v1.2.8-test (code 56): 접근성 서비스가 연결돼 TYPE_ACCESSIBILITY_OVERLAY 신뢰 창을 쓸 수 있는가. */
    private fun isAccessibilityOverlayAvailable(): Boolean = try {
        SkyAccessibilityService.instance != null
    } catch (_: Throwable) {
        false
    }

    /**
     * v1.2.8-test (code 56): 오버레이를 하나라도 그릴 수 있는 상태인가.
     *  - 접근성 서비스가 연결돼 있으면 SYSTEM_ALERT_WINDOW 없이도 TYPE_ACCESSIBILITY_OVERLAY 로 그린다.
     *  - 아니면 SYSTEM_ALERT_WINDOW(Settings.canDrawOverlays)가 있어야 TYPE_APPLICATION_OVERLAY 로 그린다.
     */
    fun canDrawAny(): Boolean = isAccessibilityOverlayAvailable() || canDraw()

    // ---------------------------------------------------------------- 호스트(창 타입) 결정

    /**
     * 오버레이 창을 얹을 호스트를 고른다.
     *  - 접근성 서비스가 연결돼 있으면 그 서비스의 WindowManager + TYPE_ACCESSIBILITY_OVERLAY(신뢰 창 → untrusted touch 예외)
     *  - 아니면 서비스 컨텍스트의 WindowManager + TYPE_APPLICATION_OVERLAY (alpha 0.75, 겹치지 않는 소형 창)
     */
    private fun resolveHostLocked() {
        val acc = try {
            SkyAccessibilityService.instance
        } catch (_: Throwable) {
            null
        }
        if (acc != null) {
            try {
                val wm = acc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                hostContext = acc
                hostWm = wm
                hostType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                density = acc.resources.displayMetrics.density.takeIf { it > 0f } ?: density
                return
            } catch (t: Throwable) {
                Log.w(TAG, "accessibility overlay host unavailable", t)
            }
        }
        hostContext = appContext
        hostWm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        hostType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        density = appContext.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    }

    private fun registerConfigCallback() {
        if (configRegistered) return
        try {
            appContext.registerComponentCallbacks(configCallbacks)
            configRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun unregisterConfigCallback() {
        if (!configRegistered) return
        try {
            appContext.unregisterComponentCallbacks(configCallbacks)
        } catch (_: Throwable) {
        }
        configRegistered = false
    }

    /**
     * v1.2.8-test (code 54): 시작 직후 하단 배지 상태(ConnectionBadgeState — overlay/ConnectionBadgeState.kt).
     *  - CONNECTING: 연결 시도 중(WebRTC→WS 폴백 포함) — "연결 중" / "Connecting"
     *  - ACTIVE: 연결 완료(setupComplete/interaction.connected) — "제미나이가 사용 중" (모델 표기)
     *  - FAILED: 최종 연결 실패 — "연결 실패" / "Connection failed" (잠깐 보여 준 뒤 정리)
     */
    @Volatile
    private var connectionBadgeState: ConnectionBadgeState = ConnectionBadgeState.CONNECTING

    /** v1.2.8-test (code 54): 현재 배지 상태에 맞는 문구(순수 정책 ConnectionBadgePolicy 사용). */
    private fun badgeTextForState(state: ConnectionBadgeState): String = ConnectionBadgePolicy.label(
        state = state,
        korean = L.isKo,
        activeLabel = usageBadgeLabel(modelNameProvider())
    )

    /**
     * v1.2.8-test (code 61): 연결 상태 + 활동 상태를 합친 배지 문구.
     *  - 연결 중/실패는 연결 문구가 최우선이며, 연결된 동안에는 기본 모델 라벨 + 활동 문구(실행·지연)만 잠시 바뀐다.
     */
    private fun computeBadgeText(): String {
        if (transientLabel.isNotEmpty()) return transientLabel
        return ActivityStatePolicy.badgeLabel(
            connection = connectionBadgeState,
            activity = activityState,
            executingLabel = executingLabel,
            defaultActiveLabel = usageBadgeLabel(modelNameProvider()),
            korean = L.isKo
        )
    }

    /** 배지 라벨·인디케이터·정지 버튼을 현재 상태에 맞게 반영한다(메인 스레드). */
    private fun applyBadgeVisualLocked() {
        val label = badgeLabel ?: return
        val newText = computeBadgeText()
        val showStop = ActivityStatePolicy.showsStopButton(connectionBadgeState, activityState)
        transitionBadgeLabelLocked(newText, showStop)
        val color = if (connectionBadgeState == ConnectionBadgeState.FAILED) COLOR_BADGE_FAILED else COLOR_TEXT_PRIMARY
        label.setTextColor(color)
        badgeLabelAlt?.setTextColor(color)
        try {
            val mode = ActivityStatePolicy.indicatorMode(connectionBadgeState, activityState)
            badgeIndicator?.setMode(mode)
            targetIndicatorPeriodMs = ActivityIndicatorView.periodMsOf(mode)
        } catch (_: Throwable) {
        }
        updateStopButtonLocked(showStop)
    }

    // ---------------------------------------------------------------- v1.2.8-test (code 62): 하단 바 부드러운 모션

    private fun animationsEnabled(): Boolean = try {
        ValueAnimator.areAnimatorsEnabled()
    } catch (_: Throwable) {
        true
    }

    private fun easeEmphasized(): PathInterpolator = PathInterpolator(
        OverlayMotionPolicy.EXPAND_X1, OverlayMotionPolicy.EXPAND_Y1,
        OverlayMotionPolicy.EXPAND_X2, OverlayMotionPolicy.EXPAND_Y2
    )

    private fun easeStandard(): PathInterpolator = PathInterpolator(
        OverlayMotionPolicy.EASE_X1, OverlayMotionPolicy.EASE_Y1,
        OverlayMotionPolicy.EASE_X2, OverlayMotionPolicy.EASE_Y2
    )

    private fun easeAccelExit(): PathInterpolator = PathInterpolator(0.4f, 0f, 1f, 1f)

    /**
     * v1.2.9-test (code 70): 배지 문구 전환 — 두 TextView 크로스페이드 + 폭 선행 보간.
     *
     *  - 옛 글자(active)는 70ms 아웃(alpha→0, 위로 3dp). 새 글자는 다른 TextView(alt)로 옮겨
     *    [OverlayMotionPolicy.badgeLabelFrame] 타임라인에 따라 페이드 인(아래→제자리)한다.
     *  - **늘어날 때**: pill 폭이 t=0부터 쿼틱 감속으로 먼저 자라고, 새 글자는 폭이 94% 준비된 뒤에야
     *    나타난다 → 창 폭보다 긴 글자가 오른쪽에서 잘리던 문제 제거.
     *  - **줄어들 때**: 옛 글자가 빠져나간 뒤부터 폭이 줄어든다(새 짧은 글자는 항상 들어감).
     *  - 전환 동안만 pill LayoutParams.width 를 px 로 보간하고, 끝나면 WRAP_CONTENT 로 복원한다.
     *    창은 WRAP_CONTENT 라 pill 폭을 그대로 따라가므로(터치 영역·자막 추적 동기 유지) 매 프레임
     *    WindowManager.updateViewLayout 를 직접 호출하지 않는다.
     *  - 진행 중 새 문구가 오면: 시작 45ms 안이면 마지막 것만 병합, 그 밖에는 현재 보이는 TextView 를
     *    이어받아(alpha·translation 유지) 세대 토큰으로 이전 애니메이터 리스너를 무효화하고 재시작한다(점프 0).
     *  - 정지 버튼(■) 최종 상태(showStop)까지 포함한 폭을 목표로 잡아 끝에서 WRAP 전환 시 2차 튐이 없다.
     */
    private fun transitionBadgeLabelLocked(newText: String, showStop: Boolean) {
        val front0 = badgeLabel ?: return
        val back0 = badgeLabelAlt ?: return
        val pill = badgePill ?: return
        val currentText = front0.text?.toString() ?: badgeLabelText
        if (newText == currentText && newText == badgeLabelText) return
        // 이미 진행 중인 전환의 목표 문구와 같으면 아무것도 하지 않는다(중복 갱신으로 전환이 늘어지지 않게).
        if (labelAnimator != null && back0.visibility == View.VISIBLE && back0.text?.toString() == newText) return
        // 펼침/접힘·첫 표시·모션 OFF: 애니메이션 없이 즉시 반영(펼쳐진 창이 배지 폭으로 줄지 않게)
        if (chatExpanded || chatTransitioning || chatBar?.visibility == View.VISIBLE || !animationsEnabled() ||
            badgeLabelText.isEmpty() || front0.width <= 0 || pill.width <= 0
        ) {
            cancelBadgeLabelTransitionLocked(frontText = newText)
            return
        }
        if (labelAnimator != null) {
            // 새 글자가 이미 옛 글자보다 진하게 보이면 승격한다(연속 취소 시 점프 0).
            if (back0.visibility == View.VISIBLE && back0.alpha > front0.alpha) {
                badgeLabel = back0
                badgeLabelAlt = front0
            }
            // leading-edge 즉시 시작 + 시작 직후(45ms) 연속 도착은 마지막 것만 병합.
            // 전환 종료까지 기다리지 않고 병합 창이 끝나는 즉시(최대 ~45ms) 최신 문구로 재타깃한다.
            if (currentTransitionElapsedMs in 0f..OverlayMotionPolicy.LABEL_COALESCE_MS.toFloat() && newText != currentText) {
                pendingLabel = newText
                val delay = (OverlayMotionPolicy.LABEL_COALESCE_MS - currentTransitionElapsedMs).toLong().coerceAtLeast(8L)
                mainHandler.removeCallbacks(pendingLabelRunnable)
                mainHandler.postDelayed(pendingLabelRunnable, delay)
                return
            }
        }
        val active = badgeLabel ?: return
        val incoming = badgeLabelAlt ?: return
        val outStartAlpha = if (labelAnimator != null) active.alpha.coerceIn(0f, 1f) else 1f
        val outStartTransDp = if (labelAnimator != null) active.translationY / density else 0f
        // 이전 애니메이터 무효화(취소도 세대 토큰으로 무시)
        labelAnimGeneration += 1L
        labelAnimator?.cancel()
        labelAnimator = null
        pendingLabel = null
        currentTransitionElapsedMs = -1f
        val oldText = active.text?.toString() ?: currentText
        incoming.text = newText
        // 폭 측정은 미부착 측정 전용 TextView 로 한다(라이브 뷰 measure 캐시·레이아웃 상태 무변경).
        val labelW = measureLabelWidthPx(newText)
        val screenW = try { ScreenMetrics.displaySize(appContext).first } catch (_: Throwable) { dp(360) }
        val targetW = computePillWidthForLabelLocked(labelW, showStop).coerceAtMost((screenW - dp(24)).coerceAtLeast(dp(160)))
        val startW = currentPillWidthPxLocked(pill, active, showStop)
        val growing = targetW > startW
        val minor = OverlayMotionPolicy.isMinorLabelUpdate(oldText, newText)
        val timeline = OverlayMotionPolicy.badgeLabelTimeline(growing, minor)
        // 새 글자는 inStart 전까지 GONE: FrameLayout 폭 측정에 끼어들어 ■ 정지 버튼 폭을 밀어내지 않게 한다.
        incoming.visibility = View.GONE
        incoming.alpha = 0f
        incoming.translationY = dpf(timeline.slideDp)
        active.visibility = View.VISIBLE
        active.alpha = outStartAlpha
        active.translationY = dpf(outStartTransDp)
        lastLabelTargetWidthPx = targetW
        // 전환 동안만 pill 폭을 명시적으로 보간한다(상위 타입 LP 사용 — 부모 타입과 무관하게 동작).
        val plp = pill.layoutParams
        if (plp != null) {
            plp.width = startW
            pill.layoutParams = plp
        }
        val gen = labelAnimGeneration
        var lastWidth = startW
        val anim = ValueAnimator.ofFloat(0f, timeline.totalMs.toFloat())
        anim.duration = timeline.totalMs.coerceAtLeast(1L)
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener { va ->
            if (gen != labelAnimGeneration) return@addUpdateListener
            try {
                val elapsed = (va.animatedValue as Float).coerceIn(0f, timeline.totalMs.toFloat())
                currentTransitionElapsedMs = elapsed
                val f = OverlayMotionPolicy.badgeLabelFrame(elapsed, timeline, outStartAlpha, outStartTransDp)
                active.alpha = f.outAlpha
                active.translationY = dpf(f.outSlideDp)
                // 아웃이 끝나면 옛 글자는 GONE — INVISIBLE 로 두면 FrameLayout 측정에 계속 끼어들어
                // 줄어드는 동안 ■ 버튼이 0폭으로 눌린다.
                if (f.outAlpha <= 0.001f && active.visibility != View.GONE) active.visibility = View.GONE
                if (f.inStarted) {
                    if (incoming.visibility != View.VISIBLE) incoming.visibility = View.VISIBLE
                    incoming.alpha = f.inAlpha
                    incoming.translationY = dpf(f.inSlideDp)
                }
                val w = (startW + (targetW - startW) * f.widthProgress).roundToInt().coerceAtLeast(1)
                if (w != lastWidth) {
                    lastWidth = w
                    val lp = pill.layoutParams
                    if (lp != null) {
                        lp.width = w
                        pill.layoutParams = lp
                    }
                }
            } catch (_: Throwable) {
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (labelAnimator !== animation || gen != labelAnimGeneration) return
                labelAnimator = null
                currentTransitionElapsedMs = -1f
                lastLabelTargetWidthPx = 0
                active.visibility = View.GONE
                active.alpha = 0f
                active.translationY = 0f
                incoming.visibility = View.VISIBLE
                incoming.alpha = 1f
                incoming.translationY = 0f
                badgeLabel = incoming
                badgeLabelAlt = active
                badgeLabelText = newText
                val lp = pill.layoutParams
                if (lp != null && lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                    pill.layoutParams = lp
                }
                val pending = pendingLabel
                pendingLabel = null
                if (pending != null) {
                    mainHandler.removeCallbacks(pendingLabelRunnable)
                    try {
                        applyBadgeVisualLocked()
                    } catch (_: Throwable) {
                    }
                }
            }
        })
        labelAnimator = anim
        anim.start()
    }

    /** 진행 중 라벨 전환을 무효화하고 front 를 [frontText] 로 즉시 스냅한다(펼침·퇴장·모션 OFF). */
    private fun cancelBadgeLabelTransitionLocked(frontText: String? = null) {
        labelAnimGeneration += 1L
        labelAnimator?.cancel()
        labelAnimator = null
        pendingLabel = null
        mainHandler.removeCallbacks(pendingLabelRunnable)
        currentTransitionElapsedMs = -1f
        lastLabelTargetWidthPx = 0
        val front = badgeLabel
        val back = badgeLabelAlt
        if (frontText != null && front != null) {
            if (front.text?.toString() != frontText) front.text = frontText
            badgeLabelText = frontText
        }
        front?.let {
            it.visibility = View.VISIBLE
            it.alpha = 1f
            it.translationY = 0f
            badgeLabelText = frontText ?: it.text?.toString() ?: badgeLabelText
        }
        back?.let {
            it.visibility = View.GONE
            it.alpha = 0f
            it.translationY = 0f
        }
        val pill = badgePill
        val plp = pill?.layoutParams
        if (plp != null && plp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
            plp.width = ViewGroup.LayoutParams.WRAP_CONTENT
            pill.layoutParams = plp
        }
    }

    /** 미부착 측정 전용 TextView 로 새 문구의 실제 폭(px)을 잰다(maxWidth 로 상한). */
    private fun measureLabelWidthPx(newText: String): Int {
        val m = badgeLabelMeasurer ?: return dp(80)
        m.text = newText
        m.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return m.measuredWidth.coerceAtLeast(0).coerceAtMost(maxBadgeLabelWidthPx())
    }

    /** 라벨 최대 가로 폭(px) — 인디케이터 23dp + 정지 버튼 49dp + 패딩 최대 32dp + 여백을 빼고 화면 밖 확장을 막는다. */
    private fun maxBadgeLabelWidthPx(): Int = try {
        val (sw, _) = ScreenMetrics.displaySize(appContext)
        (sw - dp(128)).coerceAtLeast(dp(80))
    } catch (_: Throwable) {
        dp(240)
    }

    /** 라벨 [labelW] px + 현재 pill 패딩·인디케이터 + 정지 버튼 최종 폭(showStop)으로 pill 목표 폭을 계산한다. */
    private fun computePillWidthForLabelLocked(labelW: Int, showStop: Boolean): Int {
        val pill = badgePill ?: return labelW
        val indW = (badgeIndicator?.layoutParams as? LinearLayout.LayoutParams)?.let { it.width + it.marginEnd }
            ?: (dp(16) + dp(7))
        // applyStopProgressLocked(p=1) 최종값과 정확히 같은 합: stop 38dp + divider 1dp + margin 9dp + 1dp
        val stopW = if (showStop) dp(38) + dp(1) + dp(9) + dp(1) else 0
        return pill.paddingLeft + pill.paddingRight + indW + labelW + stopW
    }

    /** 현재 pill 폭(px) — 보간 중이면 진행 중 LayoutParams 폭, 아니면 실측 폭. */
    private fun currentPillWidthPxLocked(pill: View, label: TextView, showStop: Boolean): Int {
        val lpW = pill.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT
        if (lpW > 0) return lpW
        if (pill.width > 0) return pill.width
        val lw = if (label.width > 0) label.width else label.measuredWidth
        return computePillWidthForLabelLocked(lw, showStop)
    }


    /**
     * ■ 정지 버튼 + 1dp 구분선 등장/퇴장 — 폭(0↔30dp)·마진·알파·스케일(0.8↔1.0)을 함께 보간한다.
     * 퇴장 시작 순간 isEnabled=false 로 연타 오열림을 막는다(code 61 400ms 쿨다운 유지).
     */
    private fun updateStopButtonLocked(show: Boolean) {
        if (stopShown == show && stopAnimator == null) {
            applyStopProgressLocked(if (show) 1f else 0f, show)
            return
        }
        stopShown = show
        val stop = badgeStopButton ?: return
        val divider = badgeDivider ?: return
        stopAnimator?.cancel()
        stopAnimator = null
        stop.isEnabled = show
        val from = stopProgress.coerceIn(0f, 1f)
        val to = if (show) 1f else 0f
        if (!animationsEnabled() || from == to) {
            applyStopProgressLocked(to, show)
            return
        }
        val dur = if (show) OverlayMotionPolicy.STOP_IN_MS else OverlayMotionPolicy.STOP_OUT_MS
        val anim = ValueAnimator.ofFloat(from, to)
        anim.duration = dur
        anim.interpolator = if (show) easeEmphasized() else easeAccelExit()
        var cancelled = false
        anim.addUpdateListener { va ->
            try {
                applyStopProgressLocked((va.animatedValue as Float).coerceIn(0f, 1f), show)
            } catch (_: Throwable) {
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (cancelled) return
                stopAnimator = null
                applyStopProgressLocked(to, show)
            }
        })
        stopAnimator = anim
        anim.start()
    }

    private fun applyStopProgressLocked(p: Float, show: Boolean) {
        val stop = badgeStopButton ?: return
        val divider = badgeDivider ?: return
        stopProgress = p
        val vis = if (p > 0.001f) View.VISIBLE else View.GONE
        try {
            if (stop.visibility != vis) stop.visibility = vis
            if (divider.visibility != vis) divider.visibility = vis
            stop.alpha = p
            val sc = OverlayMotionPolicy.STOP_START_SCALE + (1f - OverlayMotionPolicy.STOP_START_SCALE) * p
            stop.scaleX = sc
            stop.scaleY = sc
            divider.alpha = p
            val stopLp = stop.layoutParams as? LinearLayout.LayoutParams
            if (stopLp != null) {
                stopLp.width = (dp(38) * p).roundToInt().coerceAtLeast(0)
                stopLp.height = dp(16)
                stop.layoutParams = stopLp
            }
            val divLp = divider.layoutParams as? LinearLayout.LayoutParams
            if (divLp != null) {
                divLp.width = (dp(1) * p).roundToInt().coerceAtLeast(0)
                divLp.height = dp(14)
                divLp.marginStart = (dp(9) * p).roundToInt().coerceAtLeast(0)
                divLp.marginEnd = (dp(1) * p).roundToInt().coerceAtLeast(0)
                divider.layoutParams = divLp
            }
            if (p <= 0.001f || !show) stop.isEnabled = show
        } catch (_: Throwable) {
        }
    }

    /** 버튼 터치 프레스 피드백 — DOWN 시 0.96 으로 눌리고 UP/CANCEL 시 1.0 으로 부드럽게 복귀. */
    private fun attachPressFeedback(view: View, skipWhenExpanded: Boolean = false) {
        view.setOnTouchListener { v, e ->
            try {
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> if (!(skipWhenExpanded && chatExpanded)) {
                        animatePressLocked(v, OverlayMotionPolicy.PRESS_SCALE, OverlayMotionPolicy.PRESS_IN_MS)
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> if (!(skipWhenExpanded && chatExpanded)) {
                        animatePressLocked(v, 1f, OverlayMotionPolicy.PRESS_OUT_MS)
                    }
                }
            } catch (_: Throwable) {
            }
            false
        }
    }

    private fun animatePressLocked(view: View, target: Float, durationMs: Long) {
        pressAnimators.remove(view)?.cancel()
        if (!animationsEnabled()) {
            view.scaleX = target
            view.scaleY = target
            return
        }
        val from = view.scaleX
        if (abs(from - target) < 0.001f) return
        val a = ValueAnimator.ofFloat(from, target)
        a.duration = OverlayMotionPolicy.durationFor(durationMs, true)
        a.interpolator = easeStandard()
        a.addUpdateListener { va ->
            try {
                val s = va.animatedValue as Float
                view.scaleX = s
                view.scaleY = s
            } catch (_: Throwable) {
            }
        }
        pressAnimators[view] = a
        a.start()
    }

    /** 배지 등장: 아래 10dp 에서 올라오며(Round 6 P0-4: 창 y IPC 없이 알약 translationY + 임시 하단 패딩) 0.94 → 1.0 + 페이드 인. */
    private fun animateBadgeEntranceLocked() {
        val root = badgeRoot ?: return
        val pill = badgePill ?: return
        badgeShowAnimator?.cancel()
        badgeShowAnimator = null
        badgeHideAnimator?.cancel()
        badgeHideAnimator = null
        hideAnimating = false
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
        if (!animationsEnabled()) {
            pill.alpha = 1f
            pill.translationY = 0f
            pill.scaleX = 1f
            pill.scaleY = 1f
            return
        }
        // Round 8 P1-2: 창 높이/위치 relayout 없이(점프 0px) 알약 transform 만으로 10dp 슬라이드.
        val slide = dpf(OverlayMotionPolicy.SHOW_SLIDE_DP)
        pill.alpha = 0f
        pill.scaleX = OverlayMotionPolicy.SHOW_START_SCALE
        pill.scaleY = OverlayMotionPolicy.SHOW_START_SCALE
        pill.translationY = -slide
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = OverlayMotionPolicy.SHOW_MS
        anim.interpolator = easeEmphasized()
        var cancelled = false
        anim.addUpdateListener { va ->
            try {
                val t = (va.animatedValue as Float).coerceIn(0f, 1f)
                pill.alpha = t
                val sc = OverlayMotionPolicy.SHOW_START_SCALE + (1f - OverlayMotionPolicy.SHOW_START_SCALE) * t
                pill.scaleX = sc
                pill.scaleY = sc
                pill.translationY = -slide * (1f - t)
            } catch (_: Throwable) {
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (cancelled || badgeShowAnimator !== animation) return
                badgeShowAnimator = null
                try {
                    pill.alpha = 1f
                    pill.scaleX = 1f
                    pill.scaleY = 1f
                    pill.translationY = 0f
                } catch (_: Throwable) {
                }
            }
        })
        badgeShowAnimator = anim
        anim.start()
    }

    /** 퇴장 애니메이션 도중·직후 show() 가 오면 지체 없이 정리하고 새로 띄운다. */
    private fun abortPendingHideLocked() {
        badgeHideAnimator?.cancel()
        badgeHideAnimator = null
        badgeShowAnimator?.cancel()
        badgeShowAnimator = null
        if (hideAnimating || badgeRoot != null) {
            hideAnimating = false
            removeAllOverlaysLocked()
        }
        hideAnimating = false
    }

    /** hide() — 배지 퇴장(아래로 10dp + 0.95 스케일 + 페이드 170ms) 후 모든 창을 정리한다. */
    private fun beginHideLocked() {
        val root = badgeRoot
        val lp = badgeParams
        sessionShown = false
        stopFrameLoopLocked()
        pendingShow = false
        connectionBadgeState = ConnectionBadgeState.CONNECTING
        activityState = AgentActivityState.LISTENING
        executingLabel = ""
        transientLabel = ""
        mainHandler.removeCallbacks(transientLabelRunnable)
        badgeShowAnimator?.cancel()
        badgeShowAnimator = null
        cancelBadgeLabelTransitionLocked()
        stopAnimator?.cancel()
        stopAnimator = null
        if (root == null || lp == null || !animationsEnabled() || chatExpanded) {
            finishHideCleanupLocked()
            return
        }
        badgeHideAnimator?.cancel()
        hideAnimating = true
        val slide = dpf(10f)
        val pill = badgePill
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = OverlayMotionPolicy.HIDE_MS
        anim.interpolator = easeAccelExit()
        var cancelled = false
        anim.addUpdateListener { va ->
            try {
                val t = (va.animatedValue as Float).coerceIn(0f, 1f)
                root.alpha = 1f - t
                val sc = 1f - 0.05f * t
                root.scaleX = sc
                root.scaleY = sc
                pill?.translationY = slide * t
            } catch (_: Throwable) {
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (cancelled || badgeHideAnimator !== animation) return
                badgeHideAnimator = null
                hideAnimating = false
                finishHideCleanupLocked()
            }
        })
        badgeHideAnimator = anim
        anim.start()
    }

    private fun finishHideCleanupLocked() {
        hideAnimating = false
        unregisterConfigCallback()
        removeAllOverlaysLocked()
        cursorPlaced = false
        lastSpeechActivityAt = 0L
        muted = false
    }

    /** v1.2.8-test (code 61): 활동 상태(듣는 중/생각 중/실행 중/말하는 중) 갱신 — 즉시 반영. */
    fun updateActivityState(state: AgentActivityState) {
        activityState = state
        if (state != AgentActivityState.EXECUTING) executingLabel = ""
        // v1.2.8-test (code 61): 새 실행·발화가 시작되면 800ms "중단됨" 임시 문구를 즉시 걷어낸다.
        if (state == AgentActivityState.EXECUTING || state == AgentActivityState.SPEAKING) {
            transientLabel = ""
            mainHandler.removeCallbacks(transientLabelRunnable)
        }
        val action = Runnable {
            try {
                if (sessionShown) applyBadgeVisualLocked()
            } catch (_: Throwable) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else postSafe { action.run() }
    }

    /** v1.2.8-test (code 61): 실행 중 도구 진행 문구 설정(예: "누르는 중" · "누르는 중 · 2/4"). */
    fun setExecutingLabel(text: String) {
        executingLabel = text
        activityState = AgentActivityState.EXECUTING
        transientLabel = ""
        mainHandler.removeCallbacks(transientLabelRunnable)
        val action = Runnable {
            try {
                if (sessionShown) applyBadgeVisualLocked()
            } catch (_: Throwable) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else postSafe { action.run() }
    }

    /** v1.2.8-test (code 61): 바지인으로 중단됐을 때 800ms 동안만 배지에 "중단됨"을 보여 준다. */
    fun showBargeInStopped() {
        postSafe {
            if (!sessionShown) return@postSafe
            transientLabel = ActivityStatePolicy.stoppedLabel(L.isKo)
            applyBadgeVisualLocked()
            mainHandler.removeCallbacks(transientLabelRunnable)
            mainHandler.postDelayed(transientLabelRunnable, TRANSIENT_LABEL_MS)
        }
    }

    /** v1.2.8-test (code 61): 자막 표시 설정. 꺼져 있으면 플로팅 자막만 숨긴다(배지·대화 기록은 유지). */
    fun setCaptionsEnabled(enabled: Boolean) {
        captionsEnabled = enabled
        if (!enabled) {
            postSafe {
                try {
                    hideSubtitleImmediatelyLocked()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun show(state: ConnectionBadgeState = ConnectionBadgeState.CONNECTING) {
        connectionBadgeState = state
        postSafe { showLockedInternal() }
    }

    /**
     * v1.2.8-test (code 54): mainHandler.post 를 거치지 않고 메인 스레드에서 즉시 오버레이 창을 붙인다.
     * 시작 직후 글로우 테두리·하단 배지를 연결 완료(setupComplete)를 기다리지 않고 바로 띄우기 위한 것.
     * 메인 스레드가 아니면 mainHandler 로 넘긴다. WindowManager.addView 는 메인 스레드에서만 안전하다.
     */
    fun showNow(state: ConnectionBadgeState = ConnectionBadgeState.CONNECTING) {
        connectionBadgeState = state
        val action = { showLockedInternal() }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                action()
            } catch (t: Throwable) {
                Log.w(TAG, "overlay showNow failed", t)
            }
        } else {
            postSafe(action)
        }
    }

    private fun showLockedInternal() {
        if (sessionShown) return
        // v1.2.8-test (code 62): 퇴장 애니메이션 중에 다시 show() 가 들어오면 즉시 정리하고 새로 붙인다.
        abortPendingHideLocked()
        resolveHostLocked()
        // v1.1.10: 새 세션 시작 시 화면 크기 캐시 초기화
        cachedScreenW = 0
        cachedScreenH = 0
        val trusted = hostType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        if (!trusted && !canDraw()) {
            // v1.2.8-test (code 56): '다른 앱 위에 표시' 권한이 없어도 접근성 서비스가 연결되면
            //  (showNow 직후 연결되는 레이스 포함) TYPE_ACCESSIBILITY_OVERLAY 로 바로 붙일 수 있도록
            //  요청을 기억해 두고 조용히 기다린다. onHostChanged 가 서비스 연결 시 재시도한다.
            pendingShow = true
            Log.w(TAG, "Overlay waiting for accessibility overlay host (no SYSTEM_ALERT_WINDOW)")
            return
        }
        pendingShow = false
        sessionShown = true
        registerConfigCallback()
        addAllOverlaysLocked()
        animateBadgeEntranceLocked()
    }

    /**
     * v1.2.8-test (code 54): 하단 배지 문구를 연결 상태에 맞게 바꾼다(연결 중 → 제미나이가 사용 중 / 연결 실패).
     * 메인 스레드면 즉시 반영한다(상태 전환 지연 방지).
     */
    fun updateConnectionState(state: ConnectionBadgeState) {
        connectionBadgeState = state
        val action = Runnable {
            try {
                if (!sessionShown) return@Runnable
                applyBadgeVisualLocked()
            } catch (_: Throwable) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else postSafe { action.run() }
    }

    /**
     * 접근성 서비스 연결/해제 등으로 오버레이 호스트(접근성 신뢰 창 ↔ 일반 오버레이 창)가 바뀌면
     * 기존 창을 정리하고 새 호스트로 다시 만든다. 세션 중이 아니면 아무 일도 하지 않는다.
     */
    fun onHostChanged() {
        postSafe {
            if (!sessionShown) {
                // v1.2.8-test (code 56): 접근성 서비스가 세션 시작 뒤에 늦게 연결된 경우,
                //  '다른 앱 위에 표시' 없이 보류 중이던 오버레이 요청을 지금 접근성 신뢰 창으로 붙인다.
                if (pendingShow) showLockedInternal()
                return@postSafe
            }
            val acc = try {
                SkyAccessibilityService.instance
            } catch (_: Throwable) {
                null
            }
            val newType = if (acc != null)
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            if (acc === hostContext && newType == hostType) return@postSafe
            if (!canDrawAny()) {
                // 접근성 서비스도 끊겼고 오버레이 권한도 없다 — 남은 창만 정리한다.
                //  sessionShown 은 유지해 접근성 서비스가 다시 연결되면 새 호스트로 다시 붙인다.
                removeAllOverlaysLocked()
                return@postSafe
            }
            removeAllOverlaysLocked()
            resolveHostLocked()
            addAllOverlaysLocked()
        }
    }

    private fun addAllOverlaysLocked() {
        // v1.2.8-test (code 62): 잉크 레이어를 가장 먼저 붙여 HUD(글로우·커서·자막·배지) 아래에 깔리게 한다.
        addInkOverlayLocked()
        addEdgeGlowLocked()
        addCursorOverlayLocked()
        addSubtitleWindowLocked()
        addAiBadgeLocked()
        ensureFrameLoopStateOnMain()
    }

    private fun removeAllOverlaysLocked() {
        // v1.2.8-test (code 62): 하단 바 모션 애니메이터·프레스 애니메이터 정리(누수·유령 제거 방지)
        badgeShowAnimator?.cancel(); badgeShowAnimator = null
        badgeHideAnimator?.cancel(); badgeHideAnimator = null
        cancelBadgeLabelTransitionLocked()
        stopAnimator?.cancel(); stopAnimator = null
        for (a in pressAnimators.values) {
            try { a.cancel() } catch (_: Throwable) { }
        }
        pressAnimators.clear()
        badgeLabelText = ""
        stopShown = false
        stopProgress = 0f
        hideAnimating = false
        mainHandler.removeCallbacks(hideCheckRunnable)
        mainHandler.removeCallbacks(glowVerifyRunnable)
        glowVerifyScheduled = false
        glowVerifyAttempts = 0
        cornerShapeCache = null
        cornerShapeCacheW = 0
        cornerShapeCacheH = 0
        subtitleVisible = false
        captureHidden = false
        stopFrameLoopLocked()
        captureHidePolicy.reset()
        pendingPulseBits.set(0)
        motionEngine.resetClock()
        for (v in edgeGlowViews) {
            try {
                hostWm.removeView(v)
            } catch (_: Throwable) {
            }
        }
        edgeGlowViews.clear()
        edgeGlowParams.clear()
        for (v in cornerGlowViews) {
            try {
                hostWm.removeView(v)
            } catch (_: Throwable) {
            }
        }
        cornerGlowViews.clear()
        cornerGlowParams.clear()
        clearHighlightsLocked()
        removeInkOverlayLocked()

        val cv = cursorView
        cursorView = null
        cursorParams = null
        if (cv != null) {
            try {
                cv.clear()
                hostWm.removeView(cv)
            } catch (_: Throwable) {
            }
        }

        // v1.1.10: 자막 위치 연동(팔로우) 콜백 정리
        mainHandler.removeCallbacks(subtitleFollowRunnable)
        subtitleFollowPosted = false
        subtitleFollowUntil = 0L

        val sub = subtitleRoot
        subtitleRoot = null
        subtitleParams = null
        userLine = null
        agentLine = null
        if (sub != null) {
            try {
                sub.animate().cancel()
                hostWm.removeView(sub)
            } catch (_: Throwable) {
            }
        }

        // v1.1.9: 배지/입력 바의 키보드(IME) 보정 상태도 함께 초기화한다.
        mainHandler.removeCallbacks(badgePlacementRunnable)
        badgeAnimator?.cancel()
        badgeAnimator = null
        val badge = badgeRoot
        badgeRoot = null
        badgePill = null
        badgeLabel = null
        badgeLabelAlt = null
        badgeLabelStack = null
        badgeLabelMeasurer = null
        badgeIndicator = null
        badgeDivider = null
        badgeStopButton = null
        badgeParams = null
        badgeTouchRect = null
        chatBar = null
        chatInput = null
        chatClose = null
        chatSend = null
        chatPanelDrawable = null
        chatExpanded = false
        collapsedW = 0
        collapsedH = 0
        imeHeightInsetsPx = 0
        imeVisibleCached = false
        imeManualLiftPx = 0
        badgeCheckCount = 0
        if (badge != null) {
            try {
                badge.setOnApplyWindowInsetsListener(null)
                imeLayoutListener?.let { l ->
                    try {
                        badge.viewTreeObserver.removeOnGlobalLayoutListener(l)
                    } catch (_: Throwable) {
                    }
                }
                imeLayoutListener = null
            } catch (_: Throwable) {
            }
            try {
                val imm = hostContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(badge.windowToken, 0)
            } catch (_: Throwable) {
            }
            try {
                hostWm.removeView(badge)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 모든 오버레이 창의 공통 LayoutParams: 터치 불가·포커스 불가·alpha 0.75.
     * v1.0.7: 상단 펀치홀/컷아웃·상태바·하단 내비게이션 바 끝까지 창이 잘리지 않도록
     * FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS 와 layoutInDisplayCutoutMode 를 설정한다.
     *  - API 30+: LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS (모든 변의 컷아웃 영역까지 확장 허용)
     *  - API 28~29: LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES (세로 모드 상·하단 펀치홀 영역 허용)
     */
    private fun baseLp(w: Int, h: Int, winTitle: String): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w,
            h,
            hostType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = OVERLAY_WINDOW_ALPHA
            title = winTitle
            // v1.2.9-test (code 68.5.2): lp.title(setTitle)를 설정한다. AccessibilityWindowInfo.getTitle() 은 AOSP
            //  WindowState.getTitle() 을 따르며(system private 인 accessibilityTitle 이 비어 있으면 lp.title 사용).
            //  공개 SDK 에서는 accessibilityTitle 필드에 접근할 수 없어 title 로 식별한다.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // v1.0.13: 오버레이 창은 시스템 바 fit 인셋을 받지 않고 디스플레이 전체 (0,0)-(w,h) 를
                // 좌표 기준으로 쓴다. (기본값 fitInsetsTypes = systemBars() 때문에 부모 프레임이
                // 내비게이션 바·상태바만큼 줄어 하단 모서리·스트립 창이 화면 밖으로 밀리거나 잘렸다)
                setFitInsetsTypes(0)
                setFitInsetsSides(0)
                setFitInsetsIgnoringVisibility(true)
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

    /**
     * v1.0.13: baseLp 에서 fitInsetsTypes 를 0 으로 했으므로, 하단(BOTTOM) 기준으로 띄우는 오버레이
     * (자막 버블·하단 AI 배지)는 시스템 바(내비게이션 바·제스처 바) 하단 인셋을 직접 더해 종전과 같은
     * 위치(시스템 바 바로 위)에 띄운다. API 30 미만은 시스템이 알아서 fit 하므로 0 을 돌려준다.
     */
    private fun systemBarBottomInsetPx(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        return try {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                wm.maximumWindowMetrics.windowInsets
                    .getInsets(WindowInsets.Type.systemBars()).bottom.coerceAtLeast(0)
            } else {
                0
            }
        } catch (_: Throwable) {
            0
        }
    }

    /** v1.1.7: 화면 위쪽(상태바/컷아웃) 인셋 px — 채팅 입력창을 그 아래에 띄우는 데 쓴다. */
    private fun systemBarTopInsetPx(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return dp(32)
        return try {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.maximumWindowMetrics?.windowInsets
                ?.getInsets(WindowInsets.Type.systemBars())?.top?.coerceAtLeast(0) ?: dp(32)
        } catch (_: Throwable) {
            dp(32)
        }
    }

    // ---------------------------------------------------------------- 자막 전용 버블

    private fun addSubtitleWindowLocked() {
        if (subtitleRoot != null) return
        try {
            // v1.1.7: 자막 깨짐·잘림 수정 — 창 너비를 화면 폭에 맞춰 고정하고(양옆 16dp 여백),
            // 줄 수를 넉넉히(나 4줄 · Sky 6줄) 잡아 최신 발화가 잘리지 않게 한다.
            // v1.2.4: 태블릿·폴더블·가로 회전처럼 넓은 화면에서는 최대 480dp로 제한한다.
            //         (세로 폰에서는 기존과 같은 "화면 폭 - 32dp", 창은 CENTER_HORIZONTAL 로 중앙 정렬)
            val bubbleWidth = subtitleBubbleWidthPx()

            val container = LinearLayout(hostContext).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(11), dp(16), dp(12))
                background = subtitleBackground()
                visibility = View.GONE
                alpha = 0f
                isClickable = false
                isFocusable = false
            }

            val user = makeSubtitleLine(
                color = 0xFFD4D4D8.toInt(),
                sizeSp = 12f,
                maxLines = 4,
                lineSpacingMult = 1.35f
            )
            val agent = makeSubtitleLine(
                color = 0xFFF4F4F5.toInt(),
                sizeSp = 13f,
                maxLines = 6,
                lineSpacingMult = 1.4f
            )
            container.addView(
                user,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            container.addView(
                agent,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            )

            val lp = baseLp(
                bubbleWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                "SkyAgentSubtitle"
            ).apply {
                // v1.1.10: 배지가 배치되기 전 초기값. 이후 syncSubtitlePositionLocked() 가
                // 하단 배지/입력창의 실제 화면 상단 바로 위(10dp)로 subtitleLp.y 를 실시간 동기한다.
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(SUBTITLE_BOTTOM_MARGIN_DP) + systemBarBottomInsetPx()
            }

            // v1.1.10: 자막 높이가 바뀌면(줄 수 변화) 상단 상태바 클램프를 다시 계산해 재배치한다.
            container.addOnLayoutChangeListener { _, l, top, r, b, ol, ot, or_, ob ->
                if ((r - l) != (or_ - ol) || (b - top) != (ob - ot)) {
                    try {
                        syncSubtitlePositionLocked()
                    } catch (_: Throwable) {
                    }
                }
            }

            hostWm.addView(container, lp)
            subtitleRoot = container
            subtitleParams = lp
            userLine = user
            agentLine = agent
            subtitleVisible = false
        } catch (t: Throwable) {
            Log.w(TAG, "subtitle overlay add failed", t)
        }
    }

    /**
     * v1.2.4: 현재 화면 폭 기준 자막 버블 폭(px).
     *  - 회전·폴더블 상태가 반영된 디스플레이 전체 폭(ScreenMetrics.displaySize)을 쓴다.
     *  - 세로 폰은 기존과 동일하게 "화면 폭 - 32dp", 넓은 화면은 최대 480dp(SubtitleLayout).
     */
    private fun subtitleBubbleWidthPx(): Int {
        val (screenW, _) = ScreenMetrics.displaySize(appContext)
        val widthPx = if (screenW > 0) screenW else context.resources.displayMetrics.widthPixels
        return SubtitleLayout.bubbleWidthPx(widthPx, density)
    }

    /**
     * v1.2.4: 화면 폭이 바뀌었을 때(회전·폴더블 펼침/접힘) 자막 버블 폭을 다시 계산해 적용한다.
     * 폭이 바뀌면 창을 다시 배치하고, 배지/입력창 위 10dp 위치도 다시 맞춘다.
     */
    private fun applySubtitleWidthLocked() {
        val sub = subtitleRoot ?: return
        val subLp = subtitleParams ?: return
        val w = subtitleBubbleWidthPx()
        if (subLp.width != w) {
            subLp.width = w
            try {
                hostWm.updateViewLayout(sub, subLp)
            } catch (_: Throwable) {
            }
        }
        syncSubtitlePositionLocked()
    }

    private fun subtitleBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpf(22f)
        setColor(Color.parseColor("#E60D0D10"))
        setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#1FFFFFFF"))
    }

    private fun makeSubtitleLine(
        color: Int,
        sizeSp: Float,
        maxLines: Int,
        lineSpacingMult: Float = 1f
    ): TextView = TextView(hostContext).apply {
        setTextColor(color)
        textSize = sizeSp
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setHorizontallyScrolling(false)
        // v1.1.7: 한국어 줄바꿈이 단어 중간에서 어색하게 끊기지 않게 고품질 줄바꿈 사용
        breakStrategy = Layout.BREAK_STRATEGY_HIGH_QUALITY
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        setLineSpacing(0f, lineSpacingMult)
        setTextIsSelectable(false)
        isClickable = false
        isFocusable = false
        visibility = View.GONE
    }

    /**
     * 자막 조각이 들어올 때마다 호출: 현재 턴의 발화 내용을 버블에 반영하고
     * 부드럽게 페이드 인한 뒤, 2.0초 무음/완료 타이머를 다시 시작한다.
     */
    fun updateTranscript(turns: List<DialogTurn>) {
        // v1.2.8-test (code 61): 잠정(interim) 전사·잠정 표시 플래그 스냅샷(표시 전용 — 기억·가드에는 쓰지 않음).
        val interimSnap = AgentState.userInterim.value
        val provisionalSnap = AgentState.userProvisional.value
        postSafe {
            if (!sessionShown) return@postSafe
            // v1.2.8-test (code 61): 자막 설정이 꺼져 있거나 인라인 채팅을 펼친 동안에는 플로팅 자막을 숨긴다.
            if (!captionsEnabled || chatExpanded) {
                hideSubtitleImmediatelyLocked()
                return@postSafe
            }
            val current = turns.lastOrNull()
            // v1.1.7: 제어문자·<noise>·깨진 유니코드 등이 자막에 그대로 나오지 않게 정리한다.
            val curUser = TranscriptSanitizer.cleanDisplay(current?.userText.orEmpty())
            val curAgent = TranscriptSanitizer.cleanDisplay(current?.agentText.orEmpty())
            val curInterim = TranscriptSanitizer.cleanDisplay(interimSnap)
            if (curUser.isEmpty() && curAgent.isEmpty() && curInterim.isEmpty()) {
                hideSubtitleImmediatelyLocked()
                return@postSafe
            }

            // 줄 수(나 4줄 · Sky 6줄) 안에 들어가도록 뒤쪽(최신) 글자를 남기고 앞을 줄인다.
            val userShown = tailTrim(curUser, SUBTITLE_USER_MAX_CHARS)
            val interimShown = tailTrim(curInterim, SUBTITLE_USER_MAX_CHARS)
            val agentShown = tailTrim(curAgent, SUBTITLE_AGENT_MAX_CHARS)
            userLine?.apply {
                if (userShown.isNotEmpty() || interimShown.isNotEmpty()) {
                    // v1.2.8-test (code 61): 잠정 발화(interim, 또는 WS 잠정 표시 중)는 기울임+저불투명,
                    //  확정된 사용자 말은 기존 색 그대로 보여 준다.
                    text = buildUserCaption(userShown, interimShown, provisional = provisionalSnap && interimShown.isEmpty())
                    visibility = View.VISIBLE
                } else {
                    text = ""
                    visibility = View.GONE
                }
            }
            agentLine?.apply {
                text = if (agentShown.isNotEmpty()) "Sky · $agentShown" else ""
                visibility = if (agentShown.isNotEmpty()) View.VISIBLE else View.GONE
            }

            // v1.1.7: WRAP_CONTENT 높이 창이 글자 변경 뒤 반쯤 잘리지 않도록 즉시 재측정·재배치한다.
            subtitleRoot?.let { root ->
                root.requestLayout()
                try {
                    subtitleParams?.let { lp -> hostWm.updateViewLayout(root, lp) }
                } catch (_: Throwable) {
                }
            }

            // v1.1.10: 자막이 새로 뜰 때도 하단 배지/입력창 바로 위(10dp)에 맞춘다.
            syncSubtitlePositionLocked()

            showSubtitleLocked()
            lastSpeechActivityAt = SystemClock.uptimeMillis()
            scheduleHideCheck(SUBTITLE_LINGER_MS)
        }
    }

    /**
     * turnComplete 수신: AI 턴이 끝났음을 알린다.
     * 아직 AudioPlayer 재생이 남아 있으면 재생이 끝난 뒤부터 약 2.0초 뒤에 사라진다.
     */
    fun onTurnComplete() {
        postSafe {
            if (!subtitleVisible) return@postSafe
            lastSpeechActivityAt = SystemClock.uptimeMillis()
            scheduleHideCheck(SUBTITLE_LINGER_MS)
        }
    }

    private fun showSubtitleLocked() {
        val v = subtitleRoot ?: return
        // v1.1.10: 자막이 나타나는 순간에도 배지/입력창 상단 바로 위로 맞춘 뒤 페이드 인한다.
        syncSubtitlePositionLocked()
        val wasVisible = subtitleVisible
        v.animate().cancel()
        subtitleVisible = true
        v.visibility = View.VISIBLE
        if (wasVisible) {
            if (v.alpha < 1f) {
                v.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(140)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .start()
            }
            return
        }
        v.alpha = 0f
        v.translationY = dpf(6f)
        v.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(SUBTITLE_FADE_IN_MS)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .start()
    }

    private fun scheduleHideCheck(delayMs: Long) {
        mainHandler.removeCallbacks(hideCheckRunnable)
        mainHandler.postDelayed(hideCheckRunnable, delayMs.coerceAtLeast(0L))
    }

    private fun checkAndHideSubtitle() {
        if (!subtitleVisible) return
        val now = SystemClock.uptimeMillis()
        val playbackActive = try {
            isPlaybackActive()
        } catch (_: Throwable) {
            false
        }
        if (playbackActive) {
            lastSpeechActivityAt = now
            scheduleHideCheck(PLAYBACK_POLL_MS)
            return
        }
        val elapsed = now - lastSpeechActivityAt
        if (elapsed >= SUBTITLE_LINGER_MS) {
            fadeOutSubtitleLocked()
        } else {
            scheduleHideCheck(SUBTITLE_LINGER_MS - elapsed + 30L)
        }
    }

    private fun fadeOutSubtitleLocked() {
        val v = subtitleRoot ?: return
        if (!subtitleVisible) return
        subtitleVisible = false
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .translationY(dpf(5f))
            .setDuration(SUBTITLE_FADE_OUT_MS)
            .setInterpolator(AccelerateInterpolator(1.2f))
            .withEndAction {
                try {
                    val view = subtitleRoot ?: return@withEndAction
                    if (!subtitleVisible) {
                        view.visibility = View.GONE
                        view.alpha = 0f
                        view.translationY = 0f
                    }
                } catch (_: Throwable) {
                }
            }
            .start()
    }

    private fun hideSubtitleImmediatelyLocked() {
        mainHandler.removeCallbacks(hideCheckRunnable)
        subtitleVisible = false
        val v = subtitleRoot ?: return
        v.animate().cancel()
        v.alpha = 0f
        v.translationY = 0f
        v.visibility = View.GONE
    }

    /**
     * v1.2.8-test (code 61): 사용자 자막 줄을 만든다.
     *  - 확정 말은 기본 색, 잠정 발화(interim)는 기울임 + 저불투명(#A1A1AA, alpha 0.62).
     *  - WS 처럼 델타만 오는 경우(provisional=true)에는 모델 응답 전까지 확정 말도 잠정 스타일로 보여 준다.
     */
    private fun buildUserCaption(confirmed: String, interim: String, provisional: Boolean): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(L.t("나", "You")).append(" · ")
        if (confirmed.isNotEmpty()) {
            if (provisional) appendProvisionalSpan(sb, confirmed) else sb.append(confirmed)
        }
        if (interim.isNotEmpty()) {
            if (confirmed.isNotEmpty()) sb.append(" ")
            appendProvisionalSpan(sb, interim)
        }
        return sb
    }

    private fun appendProvisionalSpan(sb: SpannableStringBuilder, text: String) {
        val start = sb.length
        sb.append(text)
        val end = sb.length
        sb.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(COLOR_USER_INTERIM), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** 자막이 길어지면 최신 부분이 보이도록 뒤쪽 maxChars만 남긴다. */
    private fun tailTrim(text: String, maxChars: Int): String {
        return if (text.length <= maxChars) text else "…" + text.takeLast(maxChars)
    }

    // ---------------------------------------------------------------- 하단 AI 사용 중 배지 + 인라인 확장 채팅 바 (v1.1.8, v1.1.9 미니멀 다크 리디자인)

    /**
     * v1.1.8: 하단 "Gemini가 사용 중" 배지와 채팅 입력 바를 **하나의 오버레이 창**으로 합쳤다.
     *  - 접힌 상태: 작은 알약 배지(라벨)만 보이고 창 크기도 그만큼 작다.
     *  - 배지를 누르면 별도 창을 띄우지 않고 그 자리에서 창의 폭·높이와 내용의 알파/스케일을
     *    ValueAnimator 로 부드럽게 보간해 플로팅 입력 바(+)로 펼쳐진다.
     *  - 닫기(×) 또는 전송하면 같은 자리에서 부드럽게 접혀 원래의 작은 배지로 돌아간다.
     *  - 펼쳐진 동안에만 FLAG_NOT_FOCUSABLE 을 풀어 키보드로 입력할 수 있고, alpha 0.75 와
     *    AI 제스처 중 FLAG_NOT_TOUCHABLE 규칙은 v1.1.7 그대로 유지한다.
     *  - v1.1.9: 차분한 단색 다크 미니멀 UI(그라디언트·글로우 점·번쩍이는 포커스 링 제거)와
     *    펼친 동안 창이 키보드(IME) 위로 확실히 올라가는 fit 인셋 + 실측 보정을 적용했다.
     */
    private fun addAiBadgeLocked() {
        if (badgeRoot != null) return
        try {
            val root = FrameLayout(hostContext).apply {
                clipChildren = true
                clipToPadding = false
            }

            // --- 접힌 상태: 작은 "Gemini가 사용 중" 알약 배지 (v1.1.9: 단색 다크 미니멀)
            val pill = LinearLayout(hostContext).apply {
                orientation = LinearLayout.HORIZONTAL
                // v1.2.9-test (code 70): 폭 보간 중에도 내용(인디케이터·라벨·정지 버튼)이 가운데 유지된다.
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = badgeBackground()
                isClickable = true
                isFocusable = false
                contentDescription = L.t("Sky Agent 채팅 입력 열기", "Open Sky Agent chat input")
                setOnClickListener { onBadgeTapped() }
            }
            // v1.2.8-test (code 61): 좌측 미니 활동 인디케이터 (듣는 중 점 호흡 / 생각 중 3-dot / 실행 중 링 / 말하는 중 3-bar).
            val indicator = ActivityIndicatorView(hostContext).apply {
                contentDescription = null
                isClickable = false
                isFocusable = false
            }
            pill.addView(
                indicator,
                LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(7) }
            )
            val labelStyle: () -> TextView = {
                TextView(hostContext).apply {
                    setTextColor(COLOR_TEXT_PRIMARY)
                    textSize = 11.5f
                    maxLines = 1
                    includeFontPadding = false
                    letterSpacing = 0.01f
                    // v1.2.9-test (code 70): 아주 긴 문구는 화면 밖으로 넘치지 않고 말줄임(잘림·줄바꿈 방지).
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = maxBadgeLabelWidthPx()
                    // v1.2.8-test (code 61): 스텝 숫자(2/4) 가 바뀔 때 배지 폼이 떨리지 않게 고정폭 숫자.
                    fontFeatureSettings = "tnum"
                    isClickable = false
                    isFocusable = false
                }
            }
            val label = labelStyle().apply {
                // v1.2.8-test (code 54): 시작 직후에는 "연결 중" — 연결 완료 시 updateConnectionState(ACTIVE) 로 바뀐다.
                text = badgeTextForState(connectionBadgeState)
            }
            val labelAlt = labelStyle().apply {
                text = ""
                alpha = 0f
                visibility = View.GONE
            }
            // v1.2.9-test (code 70): 두 라벨을 겹쳐 crossfade 한다. ±3dp 슬라이드가 잘리지 않게 상하 클리핑을 끈다.
            val labelStack = FrameLayout(hostContext).apply {
                clipChildren = false
                clipToPadding = false
                addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
                addView(labelAlt, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
            }
            pill.addView(labelStack)
            // v1.2.9-test (code 70): 폭 측정 전용(미부착) — 라이브 TextView 의 measure 상태를 오염시키지 않는다.
            val labelMeasurer = labelStyle()

            // v1.2.8-test (code 61): 실행·발화 중에만 나타나는 우측 정지 버튼(■).
            val divider = View(hostContext).apply {
                setBackgroundColor(COLOR_BORDER)
                visibility = View.GONE
            }
            pill.addView(
                divider,
                LinearLayout.LayoutParams(dp(1), dp(14)).apply {
                    marginStart = dp(9)
                    marginEnd = dp(1)
                    gravity = Gravity.CENTER_VERTICAL
                }
            )
            val stop = FrameLayout(hostContext).apply {
                visibility = View.GONE
                isClickable = true
                isFocusable = false
                contentDescription = L.t("실행 중단", "Stop")
                setOnClickListener { onBadgeStopTappedLocked() }
            }
            val stopSquare = View(hostContext).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpf(2f)
                    setColor(COLOR_TEXT_PRIMARY)
                }
            }
            stop.addView(
                stopSquare,
                FrameLayout.LayoutParams(dp(9), dp(9), Gravity.CENTER)
            )
            // Round 6 Q6-2: 아이콘(9dp)은 그대로 두고 클릭 폭을 38dp 로 넓혀 ■ 오터치(채팅 열림)를 줄인다.
            pill.addView(
                stop,
                LinearLayout.LayoutParams(dp(38), dp(16))
            )
            root.addView(
                pill,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )

            // --- 펼친 상태: 차분한 단색 다크 인라인 입력 바 (v1.1.9 미니멀)
            val panelBg = chatPanelBackground()
            val bar = LinearLayout(hostContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(8), 0)
                background = panelBg
                visibility = View.GONE
                alpha = 0f
                isClickable = true
                isFocusable = false
                contentDescription = L.t("Gemini에게 메시지 입력", "Message Gemini")
            }

            val input = EditText(hostContext).apply {
                hint = L.t("Gemini에게 말하기…", "Talk to Gemini…")
                setHintTextColor(COLOR_TEXT_TERTIARY)
                setTextColor(COLOR_TEXT_PRIMARY)
                textSize = 14.5f
                setSingleLine(true)
                includeFontPadding = false
                letterSpacing = 0f
                background = null
                setPadding(0, 0, dp(4), 0)
                minimumHeight = 0
                imeOptions = EditorInfo.IME_ACTION_SEND
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setOnEditorActionListener { _, actionId, event ->
                    if (actionId == EditorInfo.IME_ACTION_SEND ||
                        (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                    ) {
                        sendChatInputLocked()
                        true
                    } else {
                        false
                    }
                }
            }
            bar.addView(
                input,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            )

            val send = ImageView(hostContext).apply {
                setImageResource(R.drawable.ic_chat_send)
                setColorFilter(COLOR_SEND_ICON)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
                background = sendButtonBackground()
                contentDescription = L.t("보내기", "Send")
                isClickable = true
                alpha = 0.35f
                setOnClickListener { sendChatInputLocked() }
            }
            bar.addView(
                send,
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(4) }
            )

            val close = ImageView(hostContext).apply {
                setImageResource(R.drawable.ic_chat_close)
                setColorFilter(COLOR_TEXT_SECONDARY)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
                background = iconButtonBackground()
                contentDescription = L.t("닫기", "Close")
                isClickable = true
                setOnClickListener { collapseChatLocked() }
            }
            bar.addView(
                close,
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(2) }
            )
            chatClose = close

            root.addView(
                bar,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    dp(CHAT_BAR_HEIGHT_DP),
                    Gravity.CENTER_VERTICAL
                )
            )

            // 입력 내용에 따라 전송 버튼의 활성 느낌을 바꾼다.
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    try {
                        val hasText = !s.isNullOrBlank()
                        send.alpha = if (hasText) 1f else 0.35f
                        send.isEnabled = hasText
                    } catch (_: Throwable) {
                    }
                }

                override fun afterTextChanged(s: Editable?) {}
            })
            // v1.1.9: 포커스 시에도 과한 발광 없이 1dp 보더 색만 차분하게 바뀐다.
            input.setOnFocusChangeListener { _, hasFocus ->
                try {
                    chatPanelDrawable?.setStroke(
                        dp(1f).coerceAtLeast(1),
                        if (hasFocus) COLOR_BORDER_FOCUS else COLOR_BORDER
                    )
                } catch (_: Throwable) {
                }
            }

            val lp = baseLp(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                "SkyAgentAiBadge"
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(BADGE_BOTTOM_MARGIN_DP) + systemBarBottomInsetPx()
                // v1.1.8: 배지 창만 사용자 터치를 받는다(평소 FLAG_NOT_FOCUSABLE 유지, alpha 0.75 유지).
                flags = flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                if (aiGesturePassThrough) {
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
            hostWm.addView(root, lp)
            badgeRoot = root
            badgeBasePaddingBottom = root.paddingBottom
            badgePill = pill
            badgeLabel = label
            badgeLabelAlt = labelAlt
            badgeLabelStack = labelStack
            badgeLabelMeasurer = labelMeasurer
            badgeIndicator = indicator
            badgeDivider = divider
            badgeStopButton = stop
            badgeLabelText = label.text.toString()
            // v1.2.8-test (code 62): 버튼 프레스 피드백(0.96 스케일) — 배지·정지·보내기·닫기
            attachPressFeedback(pill, skipWhenExpanded = true)
            attachPressFeedback(stop)
            attachPressFeedback(send)
            attachPressFeedback(close)
            applyBadgeVisualLocked()
            chatBar = bar
            chatInput = input
            chatSend = send
            chatPanelDrawable = panelBg
            badgeParams = lp
            // v1.2.8-test (code 59) #5: 배지·채팅창 창의 화면 좌표 영역을 캐시 — AI 탭/스와이프가 이 영역과
            // 겹칠 때만 패스스루(FLAG_NOT_TOUCHABLE)를 토글하기 위해서다.
            val updateRect = { _: View ->
                try {
                    val loc = IntArray(2)
                    root.getLocationOnScreen(loc)
                    if (root.width > 0 && root.height > 0) {
                        badgeTouchRect = Rect(loc[0], loc[1], loc[0] + root.width, loc[1] + root.height)
                    }
                } catch (_: Throwable) {
                }
            }
            root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> updateRect(v) }
            root.post { updateRect(root) }

            // v1.1.9: 키보드(IME) 인셋·전역 레이아웃 변화를 추적해 입력 바를 키보드 위로 유지한다.
            //   - API 30+: OnApplyWindowInsetsListener 의 ime() 인셋을 읽는다.
            //   - 보조: 전역 레이아웃마다 WindowInsets + getWindowVisibleDisplayFrame 을 함께 확인한다.
            root.setOnApplyWindowInsetsListener { _, insets ->
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        imeHeightInsetsPx = insets.getInsets(WindowInsets.Type.ime()).bottom.coerceAtLeast(0)
                    } else {
                        @Suppress("DEPRECATION")
                        val sysBottom = insets.systemWindowInsetBottom
                        val thresh = systemBarBottomInsetPx() + dp(IME_FALLBACK_THRESHOLD_DP)
                        imeHeightInsetsPx = if (sysBottom > thresh) sysBottom else 0
                    }
                    onBadgeInsetsOrLayoutChangedLocked(root)
                } catch (_: Throwable) {
                }
                insets
            }
            val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        root.rootWindowInsets?.let { insets ->
                            imeHeightInsetsPx = insets.getInsets(WindowInsets.Type.ime()).bottom.coerceAtLeast(0)
                        }
                    }
                    onBadgeInsetsOrLayoutChangedLocked(root)
                } catch (_: Throwable) {
                }
            }
            imeLayoutListener = layoutListener
            root.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
            try {
                root.requestApplyInsets()
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AI badge overlay add failed", t)
        }
    }

    /** v1.1.9: 차분한 단색 다크 알약 배지 (#141820 + 1dp #2A303C). */
    private fun badgeBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(COLOR_SURFACE)
        cornerRadius = dpf(999f)
        setStroke(dp(1f).coerceAtLeast(1), COLOR_BORDER)
    }

    /** v1.1.9: 펼친 입력 바 배경 — 단색 다크 서페이스 + 얇은 단색 보더(포커스 시에도 차분한 #475569). */
    private fun chatPanelBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(COLOR_SURFACE)
        cornerRadius = dpf(CHAT_BAR_CORNER_RADIUS_DP)
        setStroke(dp(1f).coerceAtLeast(1), COLOR_BORDER)
    }

    /** v1.1.9: 단정한 단색 원형 전송 버튼 배경(#E4E4E7). */
    private fun sendButtonBackground(): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(COLOR_SEND_BG)
    }

    /** v1.1.9: 군더더기 없는 은은한 원형 리플 배경(닫기 ×). */
    private fun iconButtonBackground(): Drawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(0x1FFFFFFF), null, mask)
    }

    // ---------------------------------------------------------------- v1.1.8 배지 탭 → 그 자리에서 펼쳐지는 인라인 입력 바

    private fun onBadgeTapped() {
        if (aiGesturePassThrough) return
        // v1.2.8-test (code 61): 정지 버튼 직후 연타가 배지 본체에 닿아 채팅이 열리지 않게 400ms 쿨다운.
        if (SystemClock.uptimeMillis() < stopCooldownUntil) return
        if (chatExpanded) return
        expandChatLocked()
    }

    /** v1.2.8-test (code 61): 배지 우측 정지 버튼(■) — 진행 중인 묶음 작업·발화를 즉시 중단한다. */
    private fun onBadgeStopTappedLocked() {
        if (aiGesturePassThrough) return
        if (!stopShown || stopProgress < 0.99f) return
        stopCooldownUntil = SystemClock.uptimeMillis() + STOP_OPEN_COOLDOWN_MS
        try {
            badgeRoot?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } catch (_: Throwable) {
        }
        try {
            onStopRequested?.invoke()
        } catch (_: Throwable) {
        }
    }

    private fun expandedBarWidthPx(): Int {
        val screenW = context.resources.displayMetrics.widthPixels
        return min(screenW - dp(32), dp(420)).coerceAtLeast(dp(220))
    }

    private fun expandedBarHeightPx(): Int = dp(CHAT_BAR_HEIGHT_DP)

    private fun expandChatLocked() {
        if (!sessionShown) return
        val root = badgeRoot ?: return
        val lp = badgeParams ?: return
        val bar = chatBar ?: return
        if (chatExpanded && badgeAnimator == null) {
            focusChatInputLocked()
            return
        }
        // 접힌 배지의 실제 크기를 기준으로 그 자리에서 자라난다.
        if (lp.width == WindowManager.LayoutParams.WRAP_CONTENT && root.width > 0) {
            // v1.2.9-test (code 70): 라벨 폭 전환 중이면 아직 중간 픽셀인 root.width 대신 최종 목표 폭을 쓰고
            // 전환을 즉시 끝내(WRAP 복원) 펼침이 튀지 않게 한다.
            val transitionTarget = if (labelAnimator != null) lastLabelTargetWidthPx else 0
            if (labelAnimator != null) cancelBadgeLabelTransitionLocked(frontText = computeBadgeText())
            collapsedW = if (transitionTarget > 0) transitionTarget else root.width
            collapsedH = root.height
        }
        if (collapsedW <= 0) collapsedW = dp(112)
        if (collapsedH <= 0) collapsedH = dp(30)
        chatExpanded = true
        bar.visibility = View.VISIBLE
        mainHandler.removeCallbacks(badgePlacementRunnable)
        imeVisibleCached = false
        imeManualLiftPx = 0
        badgeCheckCount = 0
        // 이 창이 열려 있는 동안만 포커스를 받아 키보드로 입력할 수 있다.
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        lp.flags = if (aiGesturePassThrough) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        // v1.1.9: 펼친 동안만 FLAG_LAYOUT_NO_LIMITS 를 풀고 내비게이션 바 + IME fit 인셋을 켠다.
        applyExpandedWindowInsetsLocked(lp)
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        // fit 프레임 기준 여백 — 키보드가 없으면 접힌 배지와 같은 높이(28dp)로 둔다.
        lp.y = dp(BADGE_BOTTOM_MARGIN_DP)
        try {
            hostWm.updateViewLayout(root, lp)
        } catch (_: Throwable) {
        }
        try {
            root.requestApplyInsets()
        } catch (_: Throwable) {
        }
        // v1.1.10: 펼침 애니메이션과 뒤이은 키보드 상승 동안 자막이 배지 상단을 따라간다.
        scheduleSubtitleFollowLocked()
        scheduleBadgePlacementCheckLocked(BADGE_CHECK_DELAY_MS)
        animateBadgeExpansion(expand = true)
    }

    private fun collapseChatLocked() {
        val root = badgeRoot ?: return
        val lp = badgeParams ?: return
        if (!chatExpanded && badgeAnimator == null) return
        // 키보드부터 내려 원래 배지 자리로 접힐 공간을 만든다.
        try {
            val imm = hostContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(root.windowToken, 0)
            chatInput?.let { input ->
                imm?.hideSoftInputFromWindow(input.windowToken, 0)
            }
        } catch (_: Throwable) {
        }
        chatInput?.let { input ->
            try {
                input.clearFocus()
            } catch (_: Throwable) {
            }
        }
        chatExpanded = false
        mainHandler.removeCallbacks(badgePlacementRunnable)
        imeVisibleCached = false
        imeManualLiftPx = 0
        badgeCheckCount = 0
        // 더 이상 포커스를 받지 않는다(키보드 내려감, 뒤 앱 방해 없음).
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        // v1.1.9: fit 인셋을 끄고 원래의 하단 배지 위치(28dp + 내비게이션 바)로 되돌린다.
        applyCollapsedWindowInsetsLocked(lp)
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        try {
            hostWm.updateViewLayout(root, lp)
        } catch (_: Throwable) {
        }
        // v1.1.10: 접히는 동안에도 자막이 배지 상단을 따라 내려온다.
        scheduleSubtitleFollowLocked()
        animateBadgeExpansion(expand = false)
    }

    /**
     * v1.1.8: 배지 ↔ 입력 바 전환. 창의 폭·높이를 프레임마다 보간하고
     * 접힌 배지는 빠르게 사라지며 입력 바는 살짝 커지며 나타난다(같은 자리에서 펼쳐지는 느낌).
     */
    private fun animateBadgeExpansion(expand: Boolean) {
        val root = badgeRoot ?: return
        val lp = badgeParams ?: return
        if (badgePill == null || chatBar == null) return
        badgeAnimator?.cancel()
        chatTransitioning = true
        cancelBadgeLabelTransitionLocked()
        val targetF = if (expand) 1f else 0f
        val curW = lp.width.takeIf { it > 0 } ?: if (expand) collapsedW else expandedBarWidthPx()
        val curH = lp.height.takeIf { it > 0 } ?: if (expand) collapsedH else expandedBarHeightPx()
        val startF = currentExpandFraction(curW, curH)
        // v1.2.8-test (code 62): 펼침=EASE_EMPHASIZED_DECEL · 접힘=EASE_STANDARD, 시스템 모션 설정 존중
        val fullMs = if (expand) OverlayMotionPolicy.EXPAND_MS else OverlayMotionPolicy.COLLAPSE_MS
        val anim = ValueAnimator.ofFloat(startF, targetF)
        anim.duration = OverlayMotionPolicy.durationFor(
            (fullMs * abs(targetF - startF)).toLong().coerceAtLeast(90L), animationsEnabled()
        )
        anim.interpolator = if (expand) easeEmphasized() else easeStandard()
        var cancelled = false
        anim.addUpdateListener { va ->
            try {
                val f = (va.animatedValue as Float).coerceIn(0f, 1f)
                applyExpandFractionLocked(f)
            } catch (t: Throwable) {
                Log.w(TAG, "badge animation frame failed", t)
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
                if (badgeAnimator === animation) chatTransitioning = false
            }

            override fun onAnimationEnd(animation: Animator) {
                chatTransitioning = false
                if (cancelled) return
                try {
                    if (badgeAnimator === animation) badgeAnimator = null
                    if (expand && chatExpanded) {
                        applyExpandFractionLocked(1f)
                        focusChatInputLocked()
                        // v1.1.9: 펼침이 끝난 뒤 키보드가 올라오면 인셋 콜백이 다시 계산한다.
                        badgeCheckCount = 0
                        scheduleBadgePlacementCheckLocked(BADGE_CHECK_DELAY_MS)
                    } else if (!expand && !chatExpanded) {
                        applyExpandFractionLocked(0f)
                        // 완전히 접히면 창을 원래의 WRAP_CONTENT 배지 크기로 되돌린다.
                        lp.width = WindowManager.LayoutParams.WRAP_CONTENT
                        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                        try {
                            hostWm.updateViewLayout(root, lp)
                        } catch (_: Throwable) {
                        }
                        badgePill?.let { p ->
                            p.visibility = View.VISIBLE
                            p.alpha = 1f
                            p.scaleX = 1f
                            p.scaleY = 1f
                        }
                        chatBar?.let { b ->
                            b.visibility = View.GONE
                            b.alpha = 0f
                        }
                        // 펼침 동안 미뤄 둔 배지 폭을 최종 문구 기준으로 맞춘다.
                        try {
                            cancelBadgeLabelTransitionLocked(frontText = computeBadgeText())
                        } catch (_: Throwable) {
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "badge animation end failed", t)
                }
            }
        })
        badgeAnimator = anim
        anim.start()
    }

    /** 현재 창 크기(px)로부터 접힘(0)~펼침(1) 진행률을 역산한다(중간에 방향을 바꿔도 튀지 않게). */
    private fun currentExpandFraction(w: Int, h: Int): Float {
        val cw = collapsedW.toFloat().coerceAtLeast(1f)
        val ch = collapsedH.toFloat().coerceAtLeast(1f)
        val ew = expandedBarWidthPx().toFloat()
        val eh = expandedBarHeightPx().toFloat()
        val fw = ((w - cw) / (ew - cw).coerceAtLeast(1f)).coerceIn(0f, 1f)
        val fh = ((h - ch) / (eh - ch).coerceAtLeast(1f)).coerceIn(0f, 1f)
        return max(fw, fh)
    }

    private fun applyExpandFractionLocked(f: Float) {
        val root = badgeRoot ?: return
        val lp = badgeParams ?: return
        val pill = badgePill ?: return
        val bar = chatBar ?: return
        val cw = collapsedW.toFloat().coerceAtLeast(1f)
        val ch = collapsedH.toFloat().coerceAtLeast(1f)
        val ew = expandedBarWidthPx().toFloat()
        val eh = expandedBarHeightPx().toFloat()
        val w = (cw + (ew - cw) * f).roundToInt()
        val h = (ch + (eh - ch) * f).roundToInt()
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            try {
                hostWm.updateViewLayout(root, lp)
            } catch (_: Throwable) {
            }
        }
        // 접힌 배지는 빠르게 사라지고(0~45%), 입력 바는 살짝 커지며(94%→100%) 뒤따라 나타난다.
        val pillFade = (1f - f * 2.2f).coerceIn(0f, 1f)
        pill.alpha = pillFade
        val pillScale = 0.9f + 0.1f * pillFade
        pill.scaleX = pillScale
        pill.scaleY = pillScale
        // alpha 0 인 배지가 터치를 가로채지 않도록 INVISIBLE 로 내린다.
        pill.visibility = if (pillFade <= 0.001f) View.INVISIBLE else View.VISIBLE

        val barT = ((f - 0.22f) / 0.78f).coerceIn(0f, 1f)
        bar.alpha = barT
        val barScale = 0.94f + 0.06f * barT
        bar.scaleX = 1f
        bar.scaleY = barScale
        bar.visibility = if (barT <= 0.001f) View.INVISIBLE else View.VISIBLE

        // v1.1.10: 배지/입력창이 펼쳐지거나 접히는 매 프레임, 자막도 그 상단 바로 위(10dp)로 함께 움직인다.
        syncSubtitlePositionLocked()
    }

    // ---------------------------------------------------------------- v1.1.9 키보드(IME) 위로 입력창 올리기

    /**
     * v1.1.9: 펼친 동안의 창 LayoutParams.
     *  - FLAG_LAYOUT_NO_LIMITS 를 해제해야 WindowManager 가 창을 키보드 위로 밀어 올린다.
     *  - Android 11+ 는 fitInsetsTypes 에 ime() 를 포함(내비게이션 바 + 키보드)하고
     *    BOTTOM 변만 fit 해서 Gravity.BOTTOM 창을 시스템이 키보드 바로 위로 올려 주게 한다.
     *    → 시스템 fit 이 이미 올려 주므로 lp.y 에 IME 높이를 더하지 않는다(이중 상승 방지).
     *  - 구형 API / fit 이 적용되지 않는 기기는 verifyBadgePlacementLocked 가 실측 차이만큼만 보정한다.
     */
    private fun applyExpandedWindowInsetsLocked(lp: WindowManager.LayoutParams) {
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.setFitInsetsTypes(WindowInsets.Type.navigationBars() or WindowInsets.Type.ime())
            lp.setFitInsetsSides(WindowInsets.Side.BOTTOM)
            lp.setFitInsetsIgnoringVisibility(false)
        }
    }

    /** v1.1.9: 접힌 배지 — fit 인셋을 끄고(FLAG_LAYOUT_NO_LIMITS 복원) 원래 하단 여백 28dp + 내비게이션 바 위치로 돌린다. */
    private fun applyCollapsedWindowInsetsLocked(lp: WindowManager.LayoutParams) {
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.setFitInsetsTypes(0)
            lp.setFitInsetsSides(0)
            lp.setFitInsetsIgnoringVisibility(true)
        }
        lp.y = dp(BADGE_BOTTOM_MARGIN_DP) + systemBarBottomInsetPx()
    }

    /** 현재 뷰에 전달된 창 기준 IME 인셋 높이(px). 시스템이 창을 이미 위로 올린 경우 0 일 수 있다. */
    private fun currentImeInsetBottomPxLocked(root: View): Int {
        return try {
            val insets = root.rootWindowInsets ?: return imeHeightInsetsPx
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.ime()).bottom.coerceAtLeast(0)
            } else {
                @Suppress("DEPRECATION")
                val sysBottom = insets.systemWindowInsetBottom
                val thresh = systemBarBottomInsetPx() + dp(IME_FALLBACK_THRESHOLD_DP)
                if (sysBottom > thresh) sysBottom else 0
            }
        } catch (_: Throwable) {
            imeHeightInsetsPx
        }
    }

    /**
     * v1.1.9: 키보드·내비게이션 바에 가리지 않은 화면 하단(px)을 구한다.
     *  - getWindowVisibleDisplayFrame: fit 인셋이 적용된 창은 키보드 위 displayFrame 을,
     *    fit 이 적용되지 않은 창은 IME visible inset 을 빼 계산된 하단을 돌려준다.
     *  - insets.getInsets(ime()).bottom 이 직접 양수로 들어오는 기기 값도 함께 최솟값으로 합친다.
     */
    private fun badgeVisibleBottomPxLocked(root: View): Int {
        val (_, screenH) = ScreenMetrics.displaySize(appContext)
        val thresh = systemBarBottomInsetPx() + dp(IME_FALLBACK_THRESHOLD_DP)
        var visibleBottom = screenH
        try {
            val rect = Rect()
            root.getWindowVisibleDisplayFrame(rect)
            if (rect.bottom in 1..screenH) visibleBottom = rect.bottom
        } catch (_: Throwable) {
        }
        val imeByInsets = currentImeInsetBottomPxLocked(root)
        if (imeByInsets > thresh) {
            val byInsets = (screenH - imeByInsets).coerceAtLeast(0)
            if (byInsets < visibleBottom) visibleBottom = byInsets
        }
        return visibleBottom
    }

    private fun badgeGapPxLocked(imeVisible: Boolean): Int =
        dp(if (imeVisible) CHAT_IME_GAP_DP else BADGE_BOTTOM_MARGIN_DP)

    /** 인셋·전역 레이아웃이 바뀔 때마다 호출. 펼친 상태에서만 키보드 위 자리를 다시 계산한다. */
    private fun onBadgeInsetsOrLayoutChangedLocked(root: View) {
        // v1.1.10: 접힘/펼침과 무관하게 배지 레이아웃이 바뀌면 자막을 배지 바로 위로 다시 맞춘다.
        syncSubtitlePositionLocked()
        scheduleSubtitleFollowLocked()
        if (!chatExpanded) return
        val lp = badgeParams ?: return
        if (badgeAnimator != null) return
        val (_, screenH) = ScreenMetrics.displaySize(appContext)
        val thresh = systemBarBottomInsetPx() + dp(IME_FALLBACK_THRESHOLD_DP)
        val visibleBottom = badgeVisibleBottomPxLocked(root)
        val imeVisible = (screenH - visibleBottom) > thresh
        if (imeVisible != imeVisibleCached) {
            imeVisibleCached = imeVisible
            imeManualLiftPx = 0
            badgeCheckCount = 0
            val gap = badgeGapPxLocked(imeVisible)
            if (lp.y != gap) {
                lp.y = gap
                try {
                    hostWm.updateViewLayout(root, lp)
                } catch (_: Throwable) {
                }
            }
        }
        scheduleBadgePlacementCheckLocked(BADGE_CHECK_DELAY_MS)
    }

    private fun scheduleBadgePlacementCheckLocked(delayMs: Long) {
        mainHandler.removeCallbacks(badgePlacementRunnable)
        mainHandler.postDelayed(badgePlacementRunnable, delayMs.coerceAtLeast(0L))
    }

    /**
     * v1.1.9: 창의 실제 화면 하단(getLocationOnScreen + height)을 '가리지 않은 하단 - 여백'과 비교한다.
     *  - 시스템 fit 이 정상이면 차이 0 → 아무것도 하지 않는다(이중 상승 없음).
     *  - fit 이 모자란 기기는 부족분(delta)만큼만 lp.y 를 보정한다(과하게 올라가 있으면 내린다).
     */
    private fun verifyBadgePlacementLocked() {
        if (!chatExpanded) {
            syncSubtitlePositionLocked()
            return
        }
        val root = badgeRoot ?: return
        val lp = badgeParams ?: return
        if (badgeAnimator != null) {
            syncSubtitlePositionLocked()
            scheduleBadgePlacementCheckLocked(BADGE_CHECK_DELAY_MS)
            return
        }
        if (badgeCheckCount >= BADGE_CHECK_MAX_ATTEMPTS) {
            syncSubtitlePositionLocked()
            return
        }
        badgeCheckCount++
        val (_, screenH) = ScreenMetrics.displaySize(appContext)
        val thresh = systemBarBottomInsetPx() + dp(IME_FALLBACK_THRESHOLD_DP)
        val visibleBottom = badgeVisibleBottomPxLocked(root)
        val imeVisible = (screenH - visibleBottom) > thresh
        val gap = badgeGapPxLocked(imeVisible)
        if (imeVisible != imeVisibleCached) {
            imeVisibleCached = imeVisible
            imeManualLiftPx = 0
            badgeCheckCount = 1
            lp.y = gap
            try {
                hostWm.updateViewLayout(root, lp)
            } catch (_: Throwable) {
            }
            scheduleBadgePlacementCheckLocked(BADGE_CHECK_DELAY_MS)
            // v1.1.10: 배지가 키보드 위로 옮겨진 뒤 자막도 같은 프레임 변화를 따라가게 한다.
            scheduleSubtitleFollowLocked()
            return
        }
        val loc = IntArray(2)
        try {
            root.getLocationOnScreen(loc)
        } catch (_: Throwable) {
            return
        }
        val viewH = if (root.height > 0) root.height else lp.height
        val actualBottom = loc[1] + viewH
        val desiredBottom = visibleBottom - gap
        val delta = actualBottom - desiredBottom
        if (abs(delta) <= dp(2)) {
            // v1.1.10: 배지 위치가 안정적이어도 자막은 배지 상단 기준으로 다시 맞춘다.
            syncSubtitlePositionLocked()
            return
        }
        val newY = (lp.y + delta).coerceAtLeast(gap)
        if (newY != lp.y) {
            lp.y = newY
            imeManualLiftPx = (newY - gap).coerceAtLeast(0)
            try {
                hostWm.updateViewLayout(root, lp)
            } catch (_: Throwable) {
            }
            scheduleBadgePlacementCheckLocked(BADGE_CHECK_DELAY_MS)
            scheduleSubtitleFollowLocked()
        }
    }

    // ---------------------------------------------------------------- v1.1.10 자막창 동반 상승 (배지/입력창 바로 위 10dp)

    /**
     * v1.1.10: 자막창(SkyAgentSubtitle)을 하단 배지/입력창(badgeRoot)의 실제 화면 상단 바로 위
     * **10dp** 에 항상 오도록 실시간 동기한다.
     *
     *  - 자막 창은 baseLp() 그대로 FLAG_LAYOUT_NO_LIMITS + fit 인셋 0 이라 `Gravity.BOTTOM` 의
     *    `subtitleLp.y` 가 **디스플레이 전체 하단(화면 맨 아래)** 기준이다.
     *  - 배지 창은 접힌 동안 같은 전체 화면 기준이지만, 펼쳐진 동안에는 fit 인셋(내비게이션 바·IME)이
     *    적용돼 WindowManager 가 프레임을 키보드 위로 올리고(필요 시 verifyBadgePlacementLocked 가
     *    lp.y 를 보정), 펼침 애니메이션 동안에는 창 높이도 매 프레임 바뀐다.
     *  - 그래서 두 창이 어떤 경로로 움직이든(펼침 애니메이션·키보드 상승·수동 보정) 차이가 나지 않도록
     *    `badgeRoot.getLocationOnScreen()` 으로 배지 창의 **실제 화면 상단 위치**를 읽어
     *    `subtitleLp.y = (화면 높이 - badgeTopOnScreen) + 10dp` 로 맞춘다.
     *    (배지 창의 마지막 레이아웃 하단 + 현재 적용 중인 높이로 상단을 예측해, 높이 애니메이션
     *     프레임에서도 한 프레임 늦지 않게 따라간다.)
     *  - 자막이 상태바 위로 넘치지 않도록 `maxY` 클램프도 건다.
     */
    /**
     * v1.1.10: 전체 디스플레이 크기(px). 자막 추적이 매 프레임 불러도 부담이 없도록 캐시하고
     * 화면 회전 등 구성 변경 시 무효화한다.
     */
    private fun screenSizeCachedLocked(): Pair<Int, Int> {
        if (cachedScreenW > 0 && cachedScreenH > 0) return cachedScreenW to cachedScreenH
        val (w, h) = ScreenMetrics.displaySize(appContext)
        if (w > 0 && h > 0) {
            cachedScreenW = w
            cachedScreenH = h
        }
        return w to h
    }

    private fun syncSubtitlePositionLocked() {
        val sub = subtitleRoot ?: return
        val subLp = subtitleParams ?: return
        val badge = badgeRoot ?: return
        val badgeLp = badgeParams ?: return
        val (_, screenH) = screenSizeCachedLocked()
        if (screenH <= 0) return
        val gap = dp(SUBTITLE_BADGE_GAP_DP)
        val badgeTop = badgeTopOnScreenLocked(badge, badgeLp, screenH)
        if (badgeTop <= 0) return
        val desiredY = screenH - badgeTop + gap
        val statusTop = systemBarTopInsetPx()
        val subH = when {
            sub.height > 0 -> sub.height
            sub.measuredHeight > 0 -> sub.measuredHeight
            else -> 0
        }.coerceAtLeast(0)
        // 자막 상단(화면 y = screenH - subtitleLp.y - subH)이 상태바 아래에 머물도록 y 상한을 건다.
        val maxY = (screenH - statusTop - dp(SUBTITLE_TOP_MARGIN_DP) - subH).coerceAtLeast(0)
        val y = desiredY.coerceIn(0, maxY)
        if (subLp.y != y) {
            subLp.y = y
            try {
                hostWm.updateViewLayout(sub, subLp)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * v1.1.10: 배지 창의 실제 화면 상단 좌표(px).
     *  - 1순위: `getLocationOnScreen()` 의 배치된 위치. 창 하단(고정) + 현재 적용 중인 높이(lp.height 가
     *    애니메이션으로 바뀐 직후면 그 값)를 빼서 다음 레이아웃의 상단을 한 프레임 앞서 계산한다.
     *  - 폴백: 아직 배치 전이거나 위치를 못 읽으면 창 프레임 기준(접힘=전체 화면, 펼침=가리지 않은 하단)으로 계산.
     */
    private fun badgeTopOnScreenLocked(badge: View, badgeLp: WindowManager.LayoutParams, screenH: Int): Int {
        val badgeH = if (badgeLp.height > 0) badgeLp.height else badge.height
        if (badgeH <= 0) return 0
        if (badge.height > 0) {
            try {
                val loc = IntArray(2)
                badge.getLocationOnScreen(loc)
                if (loc[1] > 0 && loc[1] < screenH) {
                    val bottomOnScreen = loc[1] + badge.height
                    val predictedTop = bottomOnScreen - badgeH
                    return if (predictedTop > 0) predictedTop else loc[1]
                }
            } catch (_: Throwable) {
            }
        }
        val frameBottom = if (chatExpanded) badgeVisibleBottomPxLocked(badge) else screenH
        return frameBottom - badgeLp.y - badgeH
    }

    /** v1.1.10: 키보드·배지 애니메이션이 움직이는 동안 짧게 ~16ms 간격으로 자막 위치를 따라 붙인다. */
    private fun scheduleSubtitleFollowLocked(windowMs: Long = SUBTITLE_FOLLOW_WINDOW_MS) {
        val until = SystemClock.uptimeMillis() + windowMs
        if (until > subtitleFollowUntil) subtitleFollowUntil = until
        if (!subtitleFollowPosted) {
            subtitleFollowPosted = true
            mainHandler.postDelayed(subtitleFollowRunnable, SUBTITLE_FOLLOW_STEP_MS)
        }
    }

    private fun focusChatInputLocked() {
        val input = chatInput ?: return
        try {
            input.requestFocus()
            input.postDelayed({
                try {
                    val imm = hostContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Throwable) {
                }
            }, 40L)
        } catch (_: Throwable) {
        }
    }

    private fun sendChatInputLocked() {
        val input = chatInput ?: return
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        // v1.2.5: 같은 글을 짧은 시간 안에 다시 보내려는 중복 이벤트는 버린다.
        if (text == lastChatSentText && now - lastChatSentAt in 0 until CHAT_SEND_DEBOUNCE_MS) {
            input.setText("")
            return
        }
        lastChatSentText = text
        lastChatSentAt = now
        // v1.2.5: 입력창을 콜백보다 먼저 비워 연타·엔터 중복 이벤트에서 같은 글이 두 번 전송되지 않게 한다.
        input.setText("")
        try {
            onChatMessage(text)
        } catch (t: Throwable) {
            Log.w(TAG, "chat send failed", t)
        }
        collapseChatLocked()
    }

    /**
     * v1.1.7: AI 제스처(tap·tap_text·swipe) 실행 직전에 배지·채팅 입력창에 FLAG_NOT_TOUCHABLE 을 걸고
     * 제스처가 끝나면 복원한다. AI 는 이 배지를 절대 누를 수 없고 터치는 100% 뒤쪽 앱 화면으로 통과한다.
     * 다른 스레드에서 불려도 메인 스레드에서 즉시 창 플래그를 바꾸고, 끝날 때까지 짧게 기다린다(sync).
     */
    /** v1.2.8-test (code 59) #5: 배지·채팅창 창의 최근 화면 좌표(px). 레이아웃이 바뀌면 갱신된다. */
    @Volatile
    private var badgeTouchRect: Rect? = null

    /**
     * v1.2.8-test (code 59) #5: AI 제스처 경로(탭·스와이프)가 배지/채팅창 영역과 겹치는지.
     * @return true=겹침(패스스루 필요) / false=안 겹침(토글 불필요) / null=아직 모름(안전하게 토글)
     */
    fun overlapsBadgeWindow(left: Float, top: Float, right: Float, bottom: Float, slopPx: Float = 24f): Boolean? {
        val r = badgeTouchRect ?: return null
        return left <= r.right + slopPx && right >= r.left - slopPx &&
            top <= r.bottom + slopPx && bottom >= r.top - slopPx
    }

    fun setAiGesturePassThrough(enabled: Boolean) {
        val action = Runnable {
            aiGesturePassThrough = enabled
            applyBadgeTouchFlagsLocked()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                action.run()
            } catch (t: Throwable) {
                Log.w(TAG, "pass-through flag update failed", t)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(150, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
    }

    private fun applyBadgeTouchFlagsLocked() {
        val lp = badgeParams ?: return
        val badge = badgeRoot ?: return
        // v1.2.8-test (code 59) #5: 최신 화면 좌표를 함께 갱신한다(IME·회전으로 위치가 바뀌었을 수 있음).
        try {
            val loc = IntArray(2)
            badge.getLocationOnScreen(loc)
            if (badge.width > 0 && badge.height > 0) {
                badgeTouchRect = Rect(loc[0], loc[1], loc[0] + badge.width, loc[1] + badge.height)
            }
        } catch (_: Throwable) {
        }
        lp.flags = if (aiGesturePassThrough) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        try {
            hostWm.updateViewLayout(badge, lp)
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.8-test (code 58): MediaProjection 폴백 캡처 순간 HUD 를 alpha 0 으로 숨기기/복원.
     * v1.2.9-test (code 67): 참조 카운트 기반 비블로킹 API 로 교체.
     *  - [beginCaptureHudHide] 가 true 를 돌려줬을 때만 이 호출이 숨김을 소유하며, finally 에서 [endCaptureHudHide] 를 부른다.
     *  - 호출 스레드와 무관하게 메인 핸들러의 최앞줄에 적용을 올린다(CountDownLatch 150ms 대기 제거).
     *  - 8개 글로우 창은 건드리지 않는다(캡처 깜빡임 방지).
     */
    fun beginCaptureHudHide(onApplied: ((Boolean) -> Unit)? = null): Boolean {
        val transition = try {
            captureHidePolicy.beginHudHide()
        } catch (_: Throwable) {
            false
        }
        if (transition) {
            val action = Runnable {
                try {
                    applyCaptureHiddenLocked()
                } catch (t: Throwable) {
                    Log.w(TAG, "capture hide update failed", t)
                } finally {
                    try {
                        onApplied?.invoke(true)
                    } catch (_: Throwable) {
                    }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.postAtFrontOfQueue(action)
        } else {
            // 이미 다른 캡처가 숨김을 소유 중 — 앞선 숨김 적용(메인 최앞줄) 뒤에 콜백이 오도록 펜스를 건다.
            //  (Round 3: B 가 숨김 적용 전에 캡처를 시작하는 레이스를 막는다. 소유권과 무관하게 end 는 1:1 로 호출한다.)
            val action = Runnable {
                try {
                    onApplied?.invoke(false)
                } catch (_: Throwable) {
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
        }
        return transition
    }

    /** 참조 카운트 감소. 마지막 호출(1→0)일 때만 HUD 를 복원한다. */
    fun endCaptureHudHide() {
        val restore = try {
            captureHidePolicy.endHudHide()
        } catch (_: Throwable) {
            false
        }
        if (restore) {
            val action = Runnable {
                try {
                    applyCaptureHiddenLocked()
                } catch (t: Throwable) {
                    Log.w(TAG, "capture hide restore failed", t)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
        }
    }

    /** 구 API 호환 — true 면 begin, false 면 end. */
    fun setCaptureHidden(hidden: Boolean): Boolean {
        return if (hidden) beginCaptureHudHide() else {
            endCaptureHudHide()
            true
        }
    }

    private fun applyCaptureHiddenLocked() {
        val hidden = captureHidePolicy.isHudHidden()
        captureHidden = hidden
        try {
            badgeRoot?.alpha = if (hidden) 0f else 1f
        } catch (_: Throwable) {
        }
        try {
            subtitleRoot?.let { v ->
                v.alpha = if (hidden) 0f else if (subtitleVisible) 1f else 0f
            }
        } catch (_: Throwable) {
        }
        try {
            cursorView?.alpha = if (hidden) 0f else 1f
        } catch (_: Throwable) {
        }
        // v1.2.8-test (code 62): 잉크는 캡처에서 숨기지 않는다 — 모델이 자기가 그린 그림을 보고 후속 지시를 판단하고,
        //  매 도구마다 70ms 깜빡임도 없다. 단 clear/바지인으로 페이드 중인 잔상만은 가려 "아직 안 지워졌다" 오판을 막는다.
        try {
            val ink = inkView
            if (ink != null) {
                ink.alpha = if (hidden && ink.hasFadingOrClearingStroke()) 0f else 1f
            }
        } catch (_: Throwable) {
        }
        // 8개 글로우 창은 캡처 숨김 대상에서 제외한다(CaptureOverlayHidePolicy.isGlowHidden() == false).
    }

    /** 모델이 바뀌었을 때 배지 문구를 즉시 갱신한다. (연결 중/실패 표시 중에는 상태 문구를 유지) */
    fun updateAiBadge(modelName: String) {
        postSafe {
            if (!sessionShown) return@postSafe
            if (connectionBadgeState == ConnectionBadgeState.ACTIVE) {
                // v1.2.9-test (code 70): 직접 대입(애니·폭 보간 우회) 대신 공용 전환 경로로 통일한다.
                applyBadgeVisualLocked()
            }
        }
    }

    /** v1.1.11: 앱 언어가 바뀌면 배지·채팅 입력창 문구를 즉시 새 언어로 갱신한다. */
    fun refreshLanguage() {
        postSafe {
            try {
                if (!sessionShown) return@postSafe
                badgePill?.contentDescription = L.t("Sky Agent 채팅 입력 열기", "Open Sky Agent chat input")
                badgeStopButton?.contentDescription = L.t("실행 중단", "Stop")
                // v1.2.8-test (code 61): 언어를 바꾸면 연결·활동 문구와 중단 문구까지 현재 언어로 다시 계산한다.
                applyBadgeVisualLocked()
                chatBar?.contentDescription = L.t("Gemini에게 메시지 입력", "Message Gemini")
                chatInput?.hint = L.t("Gemini에게 말하기…", "Talk to Gemini…")
                chatSend?.contentDescription = L.t("보내기", "Send")
                chatClose?.contentDescription = L.t("닫기", "Close")
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------------------------------------------------------- 엣지 글로우 (스트립 4개 + 코너 호 4개 = 8개 창)

    private fun addEdgeGlowLocked() {
        if (edgeGlowViews.isNotEmpty() || cornerGlowViews.isNotEmpty()) return
        val t = dp(GLOW_THICKNESS_DP).coerceAtLeast(1)
        val edges = listOf(
            EdgeGlowView.Edge.TOP,
            EdgeGlowView.Edge.BOTTOM,
            EdgeGlowView.Edge.LEFT,
            EdgeGlowView.Edge.RIGHT
        )
        for (edge in edges) {
            try {
                val v = EdgeGlowView(hostContext, edge)
                val horizontal = edge == EdgeGlowView.Edge.TOP || edge == EdgeGlowView.Edge.BOTTOM
                val lp = baseLp(
                    if (horizontal) 1 else t,
                    if (horizontal) t else 1,
                    "SkyAgentEdgeGlow_${edge.name}"
                )
                hostWm.addView(v, lp)
                edgeGlowViews.add(v)
                edgeGlowParams.add(lp)
            } catch (th: Throwable) {
                Log.w(TAG, "edge glow($edge) add failed", th)
            }
        }
        val corners = listOf(
            CornerGlowView.Corner.TOP_LEFT,
            CornerGlowView.Corner.TOP_RIGHT,
            CornerGlowView.Corner.BOTTOM_LEFT,
            CornerGlowView.Corner.BOTTOM_RIGHT
        )
        for (corner in corners) {
            try {
                val v = CornerGlowView(hostContext, corner)
                val lp = baseLp(1, 1, "SkyAgentEdgeGlow_${corner.name}")
                hostWm.addView(v, lp)
                cornerGlowViews.add(v)
                cornerGlowParams.add(lp)
            } catch (th: Throwable) {
                Log.w(TAG, "edge glow($corner) add failed", th)
            }
        }
        updateStripLayoutLocked()
    }

    /**
     * v1.0.13: 모서리 하나의 실제 기하(디스플레이 좌표계 px).
     *  - radiusPx == 0 이면 각진 모서리.
     *  - centerXPx / centerYPx 는 모서리 원 중심의 디스플레이 좌표.
     *  - certain=false 는 시스템에서 모서리 정보를 못 얻어 기본값(18dp)으로 폴백한 상태.
     */
    private data class CornerShape(
        val radiusPx: Float,
        val centerXPx: Float,
        val centerYPx: Float,
        val certain: Boolean
    )

    /**
     * 모서리별 실제 화면 곡률(반지름 + 중심)을 구한다. (API 31+ Display.getRoundedCorner — 모서리마다 따로)
     *  - 반환 배열 순서: [TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT]
     *  - 반지름(radius)뿐 아니라 `RoundedCorner.getCenter()` 의 중심 좌표도 함께 쓴다. 시스템이 준 중심이
     *    비정상(대칭 위치에서 크게 벗어남)이면 대칭 중심으로 보정한다.
     *  - 시스템이 RoundedCorner 객체를 하나라도 돌려주면(radius 0 = 라운드 없음 포함) 그 정보를 신뢰하고,
     *    돌려주지 않은(null) 모서리는 "라운드 없음(0)"으로 본다.
     *  - API 30 이하이거나 시스템이 라운드 코너 정보를 전혀 주지 않은 경우만 기본 18dp 로 폴백한다.
     *    (폴백 상태는 certain=false 로 표시해 두었다가, 창이 붙은 뒤 WindowInsets.getRoundedCorner 로
     *     한 번 더 조회해 실제 값이 나오면 그 값으로 바꾼다)
     */
    private fun resolveCornerShapes(screenW: Int, screenH: Int): Array<CornerShape> {
        val minSide = min(screenW, screenH).coerceAtLeast(1)
        val maxRadius = (minSide / 2.2f).coerceAtLeast(1f)
        val out = Array(4) { CornerShape(0f, 0f, 0f, false) }
        var apiAnswered = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                if (display != null) {
                    // 0=TOP_LEFT, 1=TOP_RIGHT, 2=BOTTOM_LEFT, 3=BOTTOM_RIGHT
                    val positions = intArrayOf(
                        RoundedCorner.POSITION_TOP_LEFT,
                        RoundedCorner.POSITION_TOP_RIGHT,
                        RoundedCorner.POSITION_BOTTOM_LEFT,
                        RoundedCorner.POSITION_BOTTOM_RIGHT
                    )
                    for (i in positions.indices) {
                        val rc = try {
                            display.getRoundedCorner(positions[i])
                        } catch (_: Throwable) {
                            null
                        }
                        if (rc == null) continue
                        apiAnswered = true
                        val rad = rc.radius.toFloat()
                        if (rad <= 0f) {
                            // 시스템이 "라운드 없음"을 알려준 모서리 → 각진 모서리(0)
                            continue
                        }
                        val r = rad.coerceIn(0.5f, maxRadius)
                        val symX = if (i == 0 || i == 2) r else screenW.toFloat() - r
                        val symY = if (i <= 1) r else screenH.toFloat() - r
                        val center = rc.center
                        var cx = center?.x?.toFloat() ?: symX
                        var cy = center?.y?.toFloat() ?: symY
                        val tol = max(2f, r * 0.05f)
                        if (abs(cx - symX) > tol) cx = symX
                        if (abs(cy - symY) > tol) cy = symY
                        out[i] = CornerShape(r, cx, cy, true)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (apiAnswered) return out
        val fb = dpf(DEFAULT_CORNER_RADIUS_DP).coerceIn(0.5f, maxRadius)
        for (i in out.indices) {
            val symX = if (i == 0 || i == 2) fb else screenW.toFloat() - fb
            val symY = if (i <= 1) fb else screenH.toFloat() - fb
            out[i] = CornerShape(fb, symX, symY, false)
        }
        return out
    }

    /**
     * 8개 글로우 창(직선 스트립 4 + 코너 호 4)을 현재 화면 크기(회전 반영)에 맞춰 배치한다. (v1.0.13)
     *
     *  - 모서리마다 실제 반지름 r_i(px)와 중심 (cx_i, cy_i)를 따로 쓴다.
     *  - 글로우 바깥 경계를 화면 물리 경계에서 inset(1.5dp) 만큼 안쪽으로 띄운다.
     *      · 코너 호: 중심은 그대로 두고 호의 반지름을 `r - inset - 스트로크/2` 로 줄인다
     *        → 가장 바깥 레이어의 바깥 경계 반지름 = r - inset (물리 라운드 경계 안쪽에 딱 붙는다).
     *      · 직선 스트립: 창 두께를 `t + inset` 로 하고 레이어를 `inset` 안쪽에서 시작한다.
     *      · 반지름이 아주 작거나 0 이면(호가 성립하지 않음) 인셋 위치의 직각(L자)으로 잇는다.
     *  - 코너 창 크기 c_i = max(ceil(r_i), inset + t) — 정수 px 로 맞춰 스트립 끝점과 1px 도 어긋나지 않는다.
     *      · 상·하 스트립: 좌우로 cTL·cTR 만큼 줄인 폭. 좌·우 스트립: 위아래로 cTL·cBL 만큼 줄인 높이.
     *      · 코너 창 사각형과 스트립 창 사각형은 경계만 맞닿고 1px도 겹치지 않는다.
     *  - 색은 화면 전체 둘레(시계 방향, 왼쪽 위=0)를 FLOW_CYCLES 개 주기로 나눠 각 스트립의 로컬 0 에
     *    해당하는 둘레 좌표(pBase)를 넘겨준다. 코너는 경로 시작·모서리 중앙·끝 접점의 둘레 좌표를 받아
     *    같은 팔레트·같은 위상으로 이어지므로 이음매 없이 물결처럼 흐른다.
     */
    private fun updateStripLayoutLocked() {
        if (edgeGlowViews.isEmpty() && cornerGlowViews.isEmpty()) return
        val (w, h) = ScreenMetrics.displaySize(appContext)
        if (w <= 0 || h <= 0) return
        val t = dp(GLOW_THICKNESS_DP).coerceAtLeast(1)                     // 글로우 띠 두께(시각적 두께)
        val inset = dpf(GLOW_EDGE_INSET_DP).roundToInt().coerceAtLeast(1) // 화면 물리 경계 안쪽 여유
        val stripThick = t + inset                                         // 직선 스트립 창 두께(여유 포함)
        val cachedShapes = cornerShapeCache
        val shapes = if (cachedShapes != null && cornerShapeCacheW == w && cornerShapeCacheH == h) {
            cachedShapes
        } else {
            resolveCornerShapes(w, h).also {
                cornerShapeCache = it
                cornerShapeCacheW = w
                cornerShapeCacheH = h
            }
        }
        val cTL = max(ceil(shapes[0].radiusPx).toInt(), inset + t)
        val cTR = max(ceil(shapes[1].radiusPx).toInt(), inset + t)
        val cBL = max(ceil(shapes[2].radiusPx).toInt(), inset + t)
        val cBR = max(ceil(shapes[3].radiusPx).toInt(), inset + t)
        val perimeter = 2f * (w + h).toFloat()
        val cycleLen = (perimeter / FLOW_CYCLES).coerceAtLeast(1f)

        for (i in edgeGlowViews.indices) {
            val v = edgeGlowViews.getOrNull(i) ?: continue
            val lp = edgeGlowParams.getOrNull(i) ?: continue
            try {
                when (v.edge) {
                    EdgeGlowView.Edge.TOP -> {
                        v.setFlowGeometry(cTL.toFloat(), cycleLen, 1, t.toFloat(), inset.toFloat())
                        lp.x = cTL; lp.y = 0
                        lp.width = (w - cTL - cTR).coerceAtLeast(1); lp.height = stripThick
                    }
                    EdgeGlowView.Edge.BOTTOM -> {
                        // 둘레 좌표: 왼쪽 위=0, 시계 방향. 아래 변은 오른쪽→왼쪽으로 둘레가 커진다.
                        // 로컬 0(왼쪽 끝)의 둘레 = 2w + h - cBL, 진행 방향 = -1 (둘레 감소).
                        v.setFlowGeometry((2 * w + h - cBL).toFloat(), cycleLen, -1, t.toFloat(), inset.toFloat())
                        lp.x = cBL; lp.y = (h - stripThick).coerceAtLeast(0)
                        lp.width = (w - cBL - cBR).coerceAtLeast(1); lp.height = stripThick
                    }
                    EdgeGlowView.Edge.LEFT -> {
                        // 왼쪽 변은 아래→위로 둘레가 커진다. 로컬 0(위 끝)의 둘레 = 2w + 2h - cTL, 방향 = -1.
                        v.setFlowGeometry((perimeter - cTL).toFloat(), cycleLen, -1, t.toFloat(), inset.toFloat())
                        lp.x = 0; lp.y = cTL
                        lp.width = stripThick; lp.height = (h - cTL - cBL).coerceAtLeast(1)
                    }
                    EdgeGlowView.Edge.RIGHT -> {
                        v.setFlowGeometry((w + cTR).toFloat(), cycleLen, 1, t.toFloat(), inset.toFloat())
                        lp.x = (w - stripThick).coerceAtLeast(0); lp.y = cTR
                        lp.width = stripThick; lp.height = (h - cTR - cBR).coerceAtLeast(1)
                    }
                }
                edgeTargetX[i] = lp.x
                edgeTargetY[i] = lp.y
                hostWm.updateViewLayout(v, lp)
            } catch (th: Throwable) {
                Log.w(TAG, "edge glow strip layout failed", th)
            }
        }

        for (i in cornerGlowViews.indices) {
            val v = cornerGlowViews.getOrNull(i) ?: continue
            val lp = cornerGlowParams.getOrNull(i) ?: continue
            try {
                val size = when (v.corner) {
                    CornerGlowView.Corner.TOP_LEFT -> cTL
                    CornerGlowView.Corner.TOP_RIGHT -> cTR
                    CornerGlowView.Corner.BOTTOM_LEFT -> cBL
                    CornerGlowView.Corner.BOTTOM_RIGHT -> cBR
                }
                val winX = when (v.corner) {
                    CornerGlowView.Corner.TOP_LEFT -> 0
                    CornerGlowView.Corner.TOP_RIGHT -> (w - cTR).coerceAtLeast(0)
                    CornerGlowView.Corner.BOTTOM_LEFT -> 0
                    CornerGlowView.Corner.BOTTOM_RIGHT -> (w - cBR).coerceAtLeast(0)
                }
                val winY = when (v.corner) {
                    CornerGlowView.Corner.TOP_LEFT -> 0
                    CornerGlowView.Corner.TOP_RIGHT -> 0
                    CornerGlowView.Corner.BOTTOM_LEFT -> (h - cBL).coerceAtLeast(0)
                    CornerGlowView.Corner.BOTTOM_RIGHT -> (h - cBR).coerceAtLeast(0)
                }
                val shape = when (v.corner) {
                    CornerGlowView.Corner.TOP_LEFT -> shapes[0]
                    CornerGlowView.Corner.TOP_RIGHT -> shapes[1]
                    CornerGlowView.Corner.BOTTOM_LEFT -> shapes[2]
                    CornerGlowView.Corner.BOTTOM_RIGHT -> shapes[3]
                }
                // 경로 시작(위/오른쪽/아래 변 접점) · 모서리 중앙(둘레 꼭짓점) · 끝(왼쪽 변 접점)의 둘레 좌표
                val pStart: Float
                val pMid: Float
                val pEnd: Float
                // v1.2.9-test (code 67): 시작→끝 둘레 변화량(부호 있음). TOP_LEFT 는 둘레 0 을 지나는 반대 방향(-),
                //  BOTTOM_LEFT 는 code 66 의 pEnd 오기(perimeter - cBL → 실제 접점은 2w + h + cBL)를 바로잡는다.
                val pDelta: Float
                when (v.corner) {
                    CornerGlowView.Corner.TOP_LEFT -> {
                        pStart = cTL.toFloat(); pMid = perimeter; pEnd = perimeter - cTL
                        pDelta = -2f * cTL
                    }
                    CornerGlowView.Corner.TOP_RIGHT -> {
                        pStart = (w - cTR).toFloat(); pMid = w.toFloat(); pEnd = (w + cTR).toFloat()
                        pDelta = 2f * cTR
                    }
                    CornerGlowView.Corner.BOTTOM_RIGHT -> {
                        pStart = (w + h - cBR).toFloat(); pMid = (w + h).toFloat(); pEnd = (w + h + cBR).toFloat()
                        pDelta = 2f * cBR
                    }
                    CornerGlowView.Corner.BOTTOM_LEFT -> {
                        // 아래 변 접점 (cBL, h) 의 둘레 = 2w + h - cBL, 왼쪽 변 접점 (0, h - cBL) 의 둘레 = 2w + h + cBL
                        pStart = (2 * w + h - cBL).toFloat(); pMid = (2 * w + h).toFloat(); pEnd = (2 * w + h + cBL).toFloat()
                        pDelta = 2f * cBL
                    }
                }
                lp.x = winX; lp.y = winY; lp.width = size; lp.height = size
                // 모서리 원 중심을 코너 창 로컬 좌표로 변환해 그대로 넘긴다.
                v.setGeometry(
                    shape.radiusPx,
                    shape.centerXPx - winX,
                    shape.centerYPx - winY,
                    t.toFloat(),
                    inset.toFloat(),
                    cycleLen,
                    pStart, pMid, pEnd,
                    pDelta
                )
                cornerTargetX[i] = winX
                cornerTargetY[i] = winY
                hostWm.updateViewLayout(v, lp)
            } catch (th: Throwable) {
                Log.w(TAG, "edge glow corner layout failed", th)
            }
        }

        // v1.0.13: 배치 후 실제 화면 좌표를 검증(어긋나면 보정)하고 디스플레이 모양 경로를 반영한다.
        glowVerifyAttempts = 0
        scheduleGlowVerifyLocked()
    }

    private fun scheduleGlowVerifyLocked() {
        if (glowVerifyScheduled) return
        glowVerifyScheduled = true
        mainHandler.postDelayed(glowVerifyRunnable, GLOW_VERIFY_DELAY_MS)
    }

    /**
     * v1.0.13: 8개 글로우 창이 실제로 목표한 화면 좌표에 배치됐는지 getLocationOnScreen 으로 확인한다.
     * 일부 제조사/버전에서 시스템 바 인셋·컷아웃 보정 등으로 창이 밀려 배치되면 그 차이만큼 lp.x/lp.y 를
     * 보정해 다시 배치한다. (최대 GLOW_VERIFY_MAX_ATTEMPTS 회)
     */
    private fun verifyGlowPlacementLocked() {
        glowVerifyScheduled = false
        if (!sessionShown) return
        if (glowVerifyAttempts >= GLOW_VERIFY_MAX_ATTEMPTS) return
        var moved = false
        val loc = IntArray(2)
        for (i in edgeGlowViews.indices) {
            val v = edgeGlowViews.getOrNull(i) ?: continue
            val lp = edgeGlowParams.getOrNull(i) ?: continue
            try {
                v.getLocationOnScreen(loc)
                val dx = edgeTargetX[i] - loc[0]
                val dy = edgeTargetY[i] - loc[1]
                if (dx != 0 || dy != 0) {
                    lp.x += dx
                    lp.y += dy
                    hostWm.updateViewLayout(v, lp)
                    moved = true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "edge glow strip placement check failed", t)
            }
        }
        for (i in cornerGlowViews.indices) {
            val v = cornerGlowViews.getOrNull(i) ?: continue
            val lp = cornerGlowParams.getOrNull(i) ?: continue
            try {
                v.getLocationOnScreen(loc)
                val dx = cornerTargetX[i] - loc[0]
                val dy = cornerTargetY[i] - loc[1]
                if (dx != 0 || dy != 0) {
                    lp.x += dx
                    lp.y += dy
                    hostWm.updateViewLayout(v, lp)
                    moved = true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "edge glow corner placement check failed", t)
            }
        }
        refineCornerShapesFromWindowLocked()
        refreshDisplayShapePathsLocked()
        if (moved) {
            glowVerifyAttempts++
            scheduleGlowVerifyLocked()
        }
    }

    /**
     * v1.0.13: 폴백(18dp) 상태인 모서리는, 창이 붙은 뒤 그 창의 rootWindowInsets.getRoundedCorner 로
     * 한 번 더 실제 값을 조회해 보완한다(Display API 가 null 을 준 기기 대비).
     * WindowInsets 의 RoundedCorner 는 창 좌표계이므로 창의 화면 위치를 더해 디스플레이 좌표로 바꾼다.
     */
    private fun refineCornerShapesFromWindowLocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val cache = cornerShapeCache ?: return
        if (cornerShapeCacheW <= 0 || cornerShapeCacheH <= 0) return
        var changed = false
        for (i in cornerGlowViews.indices) {
            val shape = cache.getOrNull(i) ?: continue
            if (shape.certain) continue
            val v = cornerGlowViews.getOrNull(i) ?: continue
            try {
                val insets = v.rootWindowInsets ?: continue
                val pos = when (v.corner) {
                    CornerGlowView.Corner.TOP_LEFT -> RoundedCorner.POSITION_TOP_LEFT
                    CornerGlowView.Corner.TOP_RIGHT -> RoundedCorner.POSITION_TOP_RIGHT
                    CornerGlowView.Corner.BOTTOM_LEFT -> RoundedCorner.POSITION_BOTTOM_LEFT
                    CornerGlowView.Corner.BOTTOM_RIGHT -> RoundedCorner.POSITION_BOTTOM_RIGHT
                }
                val rc = insets.getRoundedCorner(pos) ?: continue
                val rad = rc.radius.toFloat()
                if (rad <= 0f) continue
                val minSide = min(cornerShapeCacheW, cornerShapeCacheH).coerceAtLeast(1)
                val maxRadius = (minSide / 2.2f).coerceAtLeast(1f)
                val r = rad.coerceIn(0.5f, maxRadius)
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                val cx = loc[0] + (rc.center?.x ?: 0)
                val cy = loc[1] + (rc.center?.y ?: 0)
                cache[i] = CornerShape(r, cx.toFloat(), cy.toFloat(), true)
                changed = true
            } catch (t: Throwable) {
                Log.w(TAG, "corner radius refine failed", t)
            }
        }
        if (changed) {
            updateStripLayoutLocked()
        }
    }

    /**
     * v1.0.13: API 34+ 에서는 `WindowInsets.getDisplayShape()` 로 디스플레이의 실제 외곽 모양을 얻을 수 있다.
     * 창 좌표계로 옮겨진 경로가 "디스플레이 전체 크기의 외곽선"이고 이 모서리가 직각이 아닐 때만
     * (제조사가 정의한 사용자 정의 디스플레이 모양) 코너 뷰에 넘겨 그 곡선을 그대로 따라 그리게 한다.
     * 기본 사각형 모양이거나 검증에 실패하면 null 로 두어 원(quarter circle) 방식으로 그린다.
     */
    private fun refreshDisplayShapePathsLocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val (sw, sh) = ScreenMetrics.displaySize(appContext)
        if (sw <= 0 || sh <= 0) return
        for (i in cornerGlowViews.indices) {
            val v = cornerGlowViews.getOrNull(i) ?: continue
            try {
                val insets = v.rootWindowInsets
                if (insets == null) {
                    v.setDisplayShapePath(null)
                    continue
                }
                val shape = insets.displayShape
                if (shape == null) {
                    v.setDisplayShapePath(null)
                    continue
                }
                val path: Path? = try {
                    shape.path
                } catch (_: Throwable) {
                    // DisplayShape.NONE(빈 스펙)은 getPath() 가 IllegalArgumentException 을 던진다.
                    null
                }
                if (path == null || path.isEmpty) {
                    v.setDisplayShapePath(null)
                    continue
                }
                val bounds = RectF()
                path.computeBounds(bounds, true)
                // 창 좌표계로 옮겨진 "디스플레이 전체" 외곽선인지 확인 (폭·높이가 화면 크기와 같아야 함)
                if (abs(bounds.width() - sw) > 2f || abs(bounds.height() - sh) > 2f) {
                    v.setDisplayShapePath(null)
                    continue
                }
                val vw = v.width
                val vh = v.height
                if (vw <= 0 || vh <= 0) continue
                val region = Region(0, 0, vw, vh)
                val clip = Region(0, 0, vw, vh)
                val ok = try {
                    region.setPath(path, clip)
                } catch (_: Throwable) {
                    false
                }
                if (!ok) {
                    v.setDisplayShapePath(null)
                    continue
                }
                // 창의 "화면 안쪽" 모서리 점은 모양 안에 있어야 하고,
                // 창의 "화면 바깥" 모서리 점(0,0)은 모양 밖이어야 한다 (곡선이 있는 경우).
                // 바깥 모서리 점이 안에 있으면 이 모양은 직각(기본 사각형)이므로 원 방식에 맡긴다.
                val innerIn = region.contains(vw - 1, vh - 1)
                val outerIn = region.contains(0, 0)
                if (!innerIn || outerIn) {
                    v.setDisplayShapePath(null)
                    continue
                }
                v.setDisplayShapePath(path)
            } catch (t: Throwable) {
                Log.w(TAG, "display shape inspect failed", t)
                try {
                    v.setDisplayShapePath(null)
                } catch (_: Throwable) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- v1.2.9-test (code 67): 단일 Choreographer 연속 모션

    /**
     * 프레임 루프 상태 갱신(메인 전용): 표시 중 + 화면 켜짐 + 글로우/배지 창이 있을 때만 등록한다.
     * 화면이 꺼지거나 오버레이가 숨겨지면 즉시 콜백을 해제해 배터리 소모를 막는다.
     */
    private fun ensureFrameLoopStateOnMain() {
        val shouldRun = sessionShown && screenInteractive &&
            (edgeGlowViews.isNotEmpty() || cornerGlowViews.isNotEmpty() || badgeIndicator != null)
        if (shouldRun && !frameLoopRunning) {
            val ch = try {
                Choreographer.getInstance()
            } catch (_: Throwable) {
                null
            } ?: return
            choreographer = ch
            motionEngine.resetClock()
            lastRenderedMs = Long.MIN_VALUE
            frameLoopRunning = true
            try {
                ch.postFrameCallback(frameCallback)
            } catch (_: Throwable) {
                frameLoopRunning = false
            }
        } else if (!shouldRun && frameLoopRunning) {
            stopFrameLoopLocked()
        }
    }

    private fun stopFrameLoopLocked() {
        if (!frameLoopRunning) return
        frameLoopRunning = false
        try {
            choreographer?.removeFrameCallback(frameCallback)
        } catch (_: Throwable) {
        }
        choreographer = null
        lastRenderedMs = Long.MIN_VALUE
        motionEngine.resetClock()
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopRunning) return
            var scheduleIdle = false
            try {
                val nowMs = frameTimeNanos / 1_000_000L
                val active = targetActive
                val idle = !active && motionEngine.isFlashIdle() && motionEngine.activeBlendValue() < 0.02f
                scheduleIdle = idle
                val minInterval = if (idle) {
                    OverlayMotionPolicy.FRAME_MIN_INTERVAL_IDLE_MS
                } else {
                    OverlayMotionPolicy.FRAME_MIN_INTERVAL_ACTIVE_MS
                }
                if (lastRenderedMs == Long.MIN_VALUE || nowMs - lastRenderedMs >= minInterval) {
                    val dt = if (lastRenderedMs == Long.MIN_VALUE) 16f else (nowMs - lastRenderedMs).coerceIn(1L, 100L).toFloat()
                    lastRenderedMs = nowMs
                    val pulseBits = pendingPulseBits.getAndSet(0)
                    if (pulseBits != 0) {
                        try {
                            motionEngine.triggerPulse(Float.fromBits(pulseBits))
                        } catch (_: Throwable) {
                        }
                    }
                    val frame = motionEngine.step(nowMs, active, targetIndicatorPeriodMs)
                    val glowDim = if (captureHidePolicy.isHudHidden()) OverlayMotionPolicy.CAPTURE_GLOW_DIM_FACTOR else 1f
                    val alpha = (frame.alpha * glowDim).coerceIn(0f, 1f)
                    for (i in edgeGlowViews.indices) {
                        try {
                            edgeGlowViews[i].renderFrame(alpha, frame.flowPhase)
                        } catch (_: Throwable) {
                        }
                    }
                    for (i in cornerGlowViews.indices) {
                        try {
                            cornerGlowViews[i].renderFrame(alpha, frame.flowPhase)
                        } catch (_: Throwable) {
                        }
                    }
                    try {
                        badgeIndicator?.renderExternalFrame(frame.indicatorPhase, dt)
                    } catch (_: Throwable) {
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "overlay frame tick failed", t)
            }
            if (frameLoopRunning) {
                try {
                    // Round 3: 대기 중에는 24ms 지연 예약으로 120Hz VSync 상시 점유를 피한다.
                    if (scheduleIdle) {
                        choreographer?.postFrameCallbackDelayed(this, 24L)
                    } else {
                        choreographer?.postFrameCallback(this)
                    }
                } catch (_: Throwable) {
                    frameLoopRunning = false
                }
            }
        }
    }

    /**
     * v1.2.9-test (code 67): 화면 켜짐/꺼짐 상태를 반영한다(SkyForegroundService 의 SCREEN_ON/OFF 수신).
     */
    fun setScreenInteractive(interactive: Boolean) {
        val action = Runnable {
            try {
                screenInteractive = interactive
                ensureFrameLoopStateOnMain()
            } catch (_: Throwable) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else postSafe { action.run() }
    }

    /**
     * 툴 실행·클릭·스와이프 순간 8개 글로우 뷰가 함께 짧게 더 밝게 번쩍이게 한다.
     * v1.2.9-test (code 67): ValueAnimator 재시작 취소(reset) 없이 다음 VSync 프레임에 최댓값으로 합치고
     * 지수 감쇠(flashTauMs)로 사그라든다. 어느 스레드에서 불려도 안전하다.
     */
    private fun pulseGlowLocked(strength: Float) {
        if (edgeGlowViews.isEmpty() && cornerGlowViews.isEmpty()) return
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0f) return
        val bits = java.lang.Float.floatToRawIntBits(s)
        while (true) {
            val cur = pendingPulseBits.get()
            val curF = if (cur == 0) 0f else Float.fromBits(cur)
            if (curF >= s) return
            if (pendingPulseBits.compareAndSet(cur, bits)) return
        }
    }

    // ---------------------------------------------------------------- 화면 하이라이트 표시 (v1.0.10: 정밀 위치·크기)

    /**
     * "화면에 표시해 줘" 요청에 따라 화면의 특정 버튼·위치·항목을 빛나는 도형으로 표시한다.
     *  - shape: "circle"(동그라미/타원 링) · "box"(둥근 박스) · "underline"(밑줄 바) · "dot"(작은 포인터 점)
     *  - (xNorm, yNorm)은 항상 표시 도형의 중심(0~1000 정규화). tap 과 같은 식 `norm/1000*(화면px-1)` 로 픽셀 중심을 구한다.
     *  - width·height 는 0~1000 정규화 크기(가로는 화면 가로, 세로는 화면 세로 기준).
     *      · circle: width·height 둘 다 주면 그 박스에 맞는 타원, 하나만 주면 그 값으로 "정원", 생략 시 40dp 정원.
     *        (v1.0.10 — 예전에는 같은 정규화 값을 가로·세로에 각각 적용해 세로로 2배 이상 늘어난 타원이 됐다)
     *      · dot: 항상 정원(지름), 생략 시 12dp.   · box: 생략 시 88×40dp.
     *      · underline: width=밑줄 길이(생략 시 110dp), height=글로우 밴드 두께(생략 시 5dp, 3.5~10dp 로 제한).
     *  - v1.0.10 위치 수정: 창 위치를 "강조 영역"이 목표 픽셀에 정확히 오도록 맞추고(내부 패딩·라벨 높이·좌우 여백을
     *    regionOffset 으로 빼 줌), 화면 가장자리에서도 강조 영역을 밀지 않는다(FLAG_LAYOUT_NO_LIMITS 로 창은 화면 밖까지 갈 수 있음).
     *    대신 라벨은 위 공간이 없으면 아래로 뒤집고, 좌우로 넘치면 라벨 필만 화면 안쪽으로 민다.
     *    또 창이 실제로 배치된 뒤 getLocationOnScreen 으로 시스템 인셋(상태바·컷아웃)에 의한 밀림이 있으면
     *    차이만큼 lp.x/lp.y 를 보정해 강조 영역이 정확한 픽셀에 오게 한다.
     *  - clearPrevious=true 면 기존 하이라이트를 모두 지우고 새로 표시한다. false(기본)면 기존 표시를 유지한 채
     *    최대 [MAX_HIGHLIGHTS](6)개까지 동시에 쌓인다. 한도를 넘으면 가장 오래된 것부터 지운다.
     *  - 각 하이라이트는 [durationMs] (300ms~15000ms) 뒤 자동 페이드 아웃하며 제거된다.
     *  - 전체 화면 창이 아니라 [강조 영역 + 소량의 패딩 + 선택적 라벨] 크기만큼의 작은 오버레이 창을 띄운다.
     *    (터치 통과: baseLp → TYPE_ACCESSIBILITY_OVERLAY 우선 / TYPE_APPLICATION_OVERLAY + FLAG_NOT_TOUCHABLE 등 + alpha 0.75)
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
    ) {
        postSafe {
            if (!sessionShown) return@postSafe
            if (clearPrevious) clearHighlightsLocked()
            try {
                val (sw, sh) = ScreenMetrics.displaySize(appContext)
                if (sw <= 0 || sh <= 0) return@postSafe
                val shapeEnum = when (shape.trim().lowercase()) {
                    "box", "rect", "rectangle", "square" -> HighlightOverlayView.Shape.BOX
                    "underline", "line", "bar" -> HighlightOverlayView.Shape.UNDERLINE
                    "dot", "point", "pointer" -> HighlightOverlayView.Shape.DOT
                    else -> HighlightOverlayView.Shape.CIRCLE
                }
                val den = if (density > 0f) density else 1f
                fun dpPx(v: Float): Int = (v * den).roundToInt().coerceAtLeast(1)
                fun spanX(n: Float): Int = (n.coerceIn(0f, 1000f) / 1000f * sw).roundToInt().coerceAtLeast(1)
                fun spanY(n: Float): Int = (n.coerceIn(0f, 1000f) / 1000f * sh).roundToInt().coerceAtLeast(1)
                val minSizePx = dpPx(MIN_HIGHLIGHT_DP.toFloat())

                val regionW: Int
                val regionH: Int
                when (shapeEnum) {
                    HighlightOverlayView.Shape.CIRCLE -> {
                        when {
                            widthNorm != null && heightNorm != null -> {
                                // 둘 다 주면 그 박스에 꼭 맞는 타원
                                regionW = spanX(widthNorm)
                                regionH = spanY(heightNorm)
                            }
                            widthNorm != null -> {
                                // 하나만 주면 화면 픽셀 기준 정원 (세로로 늘어나지 않는다)
                                val d = spanX(widthNorm)
                                regionW = d
                                regionH = d
                            }
                            heightNorm != null -> {
                                val d = spanY(heightNorm)
                                regionW = d
                                regionH = d
                            }
                            else -> {
                                val d = dpPx(DEFAULT_CIRCLE_DIAMETER_DP)
                                regionW = d
                                regionH = d
                            }
                        }
                    }
                    HighlightOverlayView.Shape.DOT -> {
                        val d = when {
                            widthNorm != null -> spanX(widthNorm)
                            heightNorm != null -> spanY(heightNorm)
                            else -> dpPx(DEFAULT_DOT_DIAMETER_DP)
                        }
                        regionW = d
                        regionH = d
                    }
                    HighlightOverlayView.Shape.BOX -> {
                        regionW = widthNorm?.let { spanX(it) } ?: dpPx(DEFAULT_BOX_WIDTH_DP)
                        regionH = heightNorm?.let { spanY(it) } ?: dpPx(DEFAULT_BOX_HEIGHT_DP)
                    }
                    HighlightOverlayView.Shape.UNDERLINE -> {
                        regionW = widthNorm?.let { spanX(it) } ?: dpPx(DEFAULT_UNDERLINE_WIDTH_DP)
                        val thick = heightNorm?.let { spanY(it) } ?: dpPx(DEFAULT_UNDERLINE_THICKNESS_DP)
                        regionH = thick.coerceIn(
                            dpPx(MIN_UNDERLINE_THICKNESS_DP),
                            dpPx(MAX_UNDERLINE_THICKNESS_DP).coerceAtLeast(dpPx(MIN_UNDERLINE_THICKNESS_DP))
                        )
                    }
                }
                val wPx = regionW.coerceIn(minSizePx, sw)
                val hPx = if (shapeEnum == HighlightOverlayView.Shape.UNDERLINE) {
                    regionH.coerceIn(1, sh)
                } else {
                    regionH.coerceIn(minSizePx, sh)
                }
                // tap 과 같은 0~1000 정규화 → 픽셀 변환식 (size-1 기준)
                val cx = (xNorm.coerceIn(0f, 1000f) / 1000f * (sw - 1).coerceAtLeast(1)).roundToInt()
                val cy = (yNorm.coerceIn(0f, 1000f) / 1000f * (sh - 1).coerceAtLeast(1)).roundToInt()
                val regionLeftPx = (cx - wPx / 2).coerceIn(0, (sw - wPx).coerceAtLeast(0))
                val regionTopPx = (cy - hPx / 2).coerceIn(0, (sh - hPx).coerceAtLeast(0))

                // 최대 6개: 한도를 넘으면 가장 오래된 것부터 정리한다.
                while (highlights.size >= MAX_HIGHLIGHTS) {
                    removeHighlightImmediatelyLocked(highlights.first())
                }

                val view = HighlightOverlayView(hostContext)
                val labelText = label.trim().take(24)
                val labelBlockPx = if (labelText.isEmpty()) 0f else
                    dpf(HighlightOverlayView.LABEL_HEIGHT_DP + HighlightOverlayView.LABEL_GAP_DP)
                val padPx = dpf(HighlightOverlayView.PADDING_DP)
                // 위쪽에 라벨 공간이 없고 아래쪽에 공간이 있으면 라벨을 강조 영역 아래에 그린다.
                val labelBelow = labelText.isNotEmpty() &&
                    regionTopPx < labelBlockPx + padPx &&
                    (sh - (regionTopPx + hPx)) >= labelBlockPx + padPx

                val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                view.configure(shapeEnum, wPx, hPx, labelText, labelBelow)
                view.measure(unspec, unspec)
                var vw = view.measuredWidth.coerceAtLeast(1)
                var vh = view.measuredHeight.coerceAtLeast(1)
                // 창 좌표는 음수도 허용한다(FLAG_LAYOUT_NO_LIMITS). 강조 영역(region)이 정확히 regionLeftPx/TopPx 에 오도록
                // 패딩·라벨 높이만큼만 빼고, 창 자체를 화면 안으로 밀어 넣어 강조 영역이 어긋나게 하지 않는다.
                var winX = regionLeftPx - view.regionOffsetX
                val winY = regionTopPx - view.regionOffsetY

                // 라벨 필이 화면 좌우로 넘치면 라벨 필만 화면 안쪽으로 민다. (강조 영역 위치는 그대로 유지)
                val pillW = view.labelPillWidthPx
                if (pillW > 0f && pillW <= sw) {
                    val currentLeftScreen = winX + (vw - pillW) / 2f
                    val wantLeftScreen = (regionLeftPx + wPx / 2f - pillW / 2f).coerceIn(0f, sw - pillW)
                    val shift = wantLeftScreen - currentLeftScreen
                    if (abs(shift) > 0.5f) {
                        val exL = max(0f, -shift).roundToInt()
                        val exR = max(0f, shift).roundToInt()
                        if (exL > 0 || exR > 0) {
                            view.configure(shapeEnum, wPx, hPx, labelText, labelBelow, exL, exR, shift)
                            view.measure(unspec, unspec)
                            vw = view.measuredWidth.coerceAtLeast(1)
                            vh = view.measuredHeight.coerceAtLeast(1)
                            winX = regionLeftPx - view.regionOffsetX
                        }
                    }
                }

                val lp = baseLp(vw, vh, "SkyAgentHighlight").apply {
                    x = winX
                    y = winY
                }
                hostWm.addView(view, lp)
                val entry = HighlightEntry(view, lp)
                highlights.add(entry)
                attachHighlightPositionCorrection(view, lp, winX, winY)
                val runnable = Runnable {
                    try {
                        fadeOutHighlightLocked(entry)
                    } catch (t: Throwable) {
                        Log.w(TAG, "highlight fade out failed", t)
                    }
                }
                entry.timeout = runnable
                mainHandler.postDelayed(runnable, durationMs.coerceIn(300L, HIGHLIGHT_MAX_MS))
            } catch (t: Throwable) {
                Log.w(TAG, "highlight overlay add failed", t)
            }
        }
    }

    /**
     * v1.0.10: 창이 실제로 배치된 뒤 getLocationOnScreen 으로 실제 화면상 위치를 확인해, 시스템 인셋(상태바·컷아웃 등)이나
     * 벤더 정책으로 창이 목표(winX, winY)에서 밀려 배치됐다면 그 차이만큼 lp.x/lp.y 를 보정한다. (최대 2회)
     */
    private fun attachHighlightPositionCorrection(
        view: HighlightOverlayView,
        lp: WindowManager.LayoutParams,
        targetX: Int,
        targetY: Int
    ) {
        var attempts = 0
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                try {
                    val loc = IntArray(2)
                    v.getLocationOnScreen(loc)
                    val dx = targetX - loc[0]
                    val dy = targetY - loc[1]
                    if (dx != 0 || dy != 0) {
                        if (attempts >= 2) {
                            v.removeOnLayoutChangeListener(this)
                            return
                        }
                        attempts++
                        lp.x += dx
                        lp.y += dy
                        hostWm.updateViewLayout(v, lp)
                    } else {
                        v.removeOnLayoutChangeListener(this)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "highlight position correction failed", t)
                    v.removeOnLayoutChangeListener(this)
                }
            }
        }
        view.addOnLayoutChangeListener(listener)
    }

    /** 표시 중인 하이라이트를 모두 즉시 지운다. (clear_highlights 도구·세션 종료 시) — code 62: 그린 잉크도 함께 지운다. */
    fun clearHighlights() {
        postSafe {
            try {
                clearHighlightsLocked()
                clearInkLocked(immediate = false)
            } catch (t: Throwable) {
                Log.w(TAG, "clear highlight failed", t)
            }
        }
    }

    // ---------------------------------------------------------------- v1.2.8-test (code 62): 화면 위 잉크 드로잉

    /**
     * 잉크 드로잉 창(shrink 상태)을 만든다. addAllOverlaysLocked 맨 처음 — 다른 HUD 창들보다 아래에 깔린다.
     * flags 의 FLAG_NOT_TOUCHABLE 로 아래 앱 터치는 100% 통과한다.
     */
    private fun addInkOverlayLocked() {
        if (inkView != null) return
        try {
            val v = InkOverlayView(hostContext)
            v.visibility = View.GONE
            v.onEmpty = {
                postSafe {
                    try {
                        if (!sessionShown) return@postSafe
                        shrinkInkWindowLocked()
                    } catch (_: Throwable) {
                    }
                }
            }
            val lp = baseLp(1, 1, "SkyAgentInk")
            lp.alpha = if (hostType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) 1f else OVERLAY_WINDOW_ALPHA
            hostWm.addView(v, lp)
            inkView = v
            inkParams = lp
            inkWindowExpanded = false
        } catch (t: Throwable) {
            Log.w(TAG, "ink overlay add failed", t)
        }
    }

    private fun removeInkOverlayLocked() {
        val v = inkView
        inkView = null
        inkParams = null
        inkWindowExpanded = false
        if (v != null) {
            try {
                v.teardown()
                hostWm.removeView(v)
            } catch (_: Throwable) {
            }
        }
    }

    /** 잉크 창을 전체 화면으로 펼친다. 이후 첫 레이아웃이 끝나면 InkOverlayView 가 정규화 좌표를 픽셀로 빌드한다. */
    private fun expandInkWindowLocked(): InkOverlayView? {
        val v = inkView ?: run { addInkOverlayLocked(); inkView }
        val lp = inkParams
        if (v == null || lp == null) return null
        if (!inkWindowExpanded) {
            v.visibility = View.VISIBLE
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.height = WindowManager.LayoutParams.MATCH_PARENT
            lp.x = 0
            lp.y = 0
            try {
                hostWm.updateViewLayout(v, lp)
            } catch (t: Throwable) {
                Log.w(TAG, "ink window expand failed", t)
            }
            inkWindowExpanded = true
        }
        return v
    }

    /** 잉크가 모두 사라지면 창을 1×1(GONE) 로 접어 다른 앱 터치 차단을 피한다. */
    private fun shrinkInkWindowLocked() {
        val v = inkView ?: return
        val lp = inkParams ?: return
        try {
            v.visibility = View.GONE
        } catch (_: Throwable) {
        }
        if (inkWindowExpanded) {
            lp.width = 1
            lp.height = 1
            lp.x = 0
            lp.y = 0
            try {
                hostWm.updateViewLayout(v, lp)
            } catch (_: Throwable) {
            }
            inkWindowExpanded = false
        }
    }

    /**
     * v1.2.8-test (code 62): tool 결과용 잉크 그리기 — 정규화 좌표 스펙 목록 하나를 한 그룹으로 표시한다.
     * (draw-in → hold → fade 는 InkOverlayView 가 시간 기반으로 처리)
     */
    fun drawInk(specs: List<InkStrokeSpec>): Boolean {
        if (specs.isEmpty()) return false
        var ok = false
        val action = Runnable {
            try {
                if (!sessionShown) return@Runnable
                val v = expandInkWindowLocked() ?: return@Runnable
                v.addGroup(specs)
                ok = true
            } catch (t: Throwable) {
                Log.w(TAG, "drawInk failed", t)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
            return ok
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                action.run()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(150, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        return ok
    }

    /** 그린 잉크를 모두 지운다(180ms 페이드). */
    fun clearInk(immediate: Boolean = false) {
        postSafe {
            try {
                clearInkLocked(immediate)
            } catch (t: Throwable) {
                Log.w(TAG, "clearInk failed", t)
            }
        }
    }

    private fun clearInkLocked(immediate: Boolean) {
        val v = inkView ?: return
        v.clearAll(immediate)
        if (immediate) shrinkInkWindowLocked()
    }

    /** v1.2.8-test (code 62): 바지인·■ 정지 — draw-in 중인 획만 150ms 페이드(완성된 그림은 유지). */
    fun cancelInkDrawIn() {
        postSafe {
            try {
                inkView?.cancelAnimatingGroups()
            } catch (t: Throwable) {
                Log.w(TAG, "cancelInkDrawIn failed", t)
            }
        }
    }

    /** v1.2.8-test (code 62): 다른 앱으로 전환 — 잉크를 즉시 지우고 창을 접는다(터치 차단 방지). */
    fun clearInkOnAppSwitch() {
        postSafe {
            try {
                clearInkLocked(immediate = true)
            } catch (t: Throwable) {
                Log.w(TAG, "clearInkOnAppSwitch failed", t)
            }
        }
    }

    private fun clearHighlightsLocked() {
        if (highlights.isEmpty()) return
        val copy = ArrayList(highlights)
        for (e in copy) removeHighlightImmediatelyLocked(e)
        highlights.clear()
    }

    private fun removeHighlightImmediatelyLocked(entry: HighlightEntry) {
        entry.timeout?.let { mainHandler.removeCallbacks(it) }
        entry.timeout = null
        highlights.remove(entry)
        val v = entry.view
        try {
            v.stopPulse()
            v.animate().cancel()
            hostWm.removeView(v)
        } catch (_: Throwable) {
        }
    }

    private fun fadeOutHighlightLocked(entry: HighlightEntry) {
        entry.timeout = null
        if (!highlights.contains(entry)) return
        val v = entry.view
        try {
            v.stopPulse()
            v.animate().cancel()
            v.animate()
                .alpha(0f)
                .setDuration(HIGHLIGHT_FADE_OUT_MS)
                .setInterpolator(AccelerateInterpolator(1.2f))
                .withEndAction {
                    try {
                        if (highlights.contains(entry)) removeHighlightImmediatelyLocked(entry)
                    } catch (_: Throwable) {
                    }
                }
                .start()
        } catch (_: Throwable) {
            removeHighlightImmediatelyLocked(entry)
        }
    }

    // ---------------------------------------------------------------- 탭/스와이프 커서 (64dp 소형 창)

    private fun addCursorOverlayLocked() {
        if (cursorView != null) return
        try {
            val cv = ClickCursorView(hostContext)
            val size = dp(ClickCursorView.WINDOW_DP).coerceAtLeast(1)
            val cparams = baseLp(size, size, "SkyAgentCursor")
            cv.onMoveWindow = { winX, winY -> moveCursorWindowLocked(winX, winY) }
            hostWm.addView(cv, cparams)
            cursorView = cv
            cursorParams = cparams
            if (!cursorPlaced) {
                val (sw, sh) = ScreenMetrics.displaySize(appContext)
                cursorScreenX = sw / 2f
                cursorScreenY = sh / 2f
                cursorPlaced = true
            }
            cv.moveTo(cursorScreenX, cursorScreenY, 0L)
        } catch (t: Throwable) {
            Log.w(TAG, "cursor overlay add failed", t)
        }
    }

    /** 커서 창을 화면 픽셀 (winX, winY)로 옮긴다. (화면 밖으로 완전히 나가지 않게 clamp) */
    private fun moveCursorWindowLocked(winX: Int, winY: Int) {
        val cv = cursorView ?: return
        val lp = cursorParams ?: return
        val (sw, sh) = ScreenMetrics.displaySize(appContext)
        val size = dp(ClickCursorView.WINDOW_DP).coerceAtLeast(1)
        val nx = winX.coerceIn(0, (sw - size).coerceAtLeast(0))
        val ny = winY.coerceIn(0, (sh - size).coerceAtLeast(0))
        if (lp.x == nx && lp.y == ny) return
        lp.x = nx
        lp.y = ny
        try {
            hostWm.updateViewLayout(cv, lp)
        } catch (_: Throwable) {
        }
    }

    /**
     * 커서를 화면 픽셀 (x, y)까지 durationMs 동안 부드럽게 이동시킨다.
     * 도착하면 onArrived가 메인 스레드에서 호출된다. (오버레이가 없으면 즉시 호출)
     */
    fun moveCursorTo(x: Float, y: Float, durationMs: Long = 220L, onArrived: () -> Unit = {}) {
        postSafe {
            cursorPlaced = true
            cursorScreenX = x
            cursorScreenY = y
            pulseGlowLocked(0.85f)
            val cv = cursorView
            if (cv == null) {
                onArrived()
            } else {
                cv.moveTo(x, y, durationMs, onArrived)
            }
        }
    }

    /**
     * v1.2.8 (code 46): 탭용 커서 이동 — 애니메이션은 비동기로 띄우고 호출자는 기다리지 않는다.
     * 실제 탭 제스처는 이 호출 직후 병렬로 즉시 실행된다. 커서가 목표에 도착하면 그 자리에서
     * 톡 눌리는 바운스 + 원형 리플을 보여 준다.
     */
    fun moveCursorForTap(x: Float, y: Float, durationMs: Long = 220L) {
        postSafe {
            cursorPlaced = true
            cursorScreenX = x
            cursorScreenY = y
            pulseGlowLocked(0.85f)
            val cv = cursorView ?: return@postSafe
            cv.moveTo(x, y, durationMs) {
                postSafe {
                    pulseGlowLocked(1f)
                    cursorView?.pulseTap(x, y)
                }
            }
        }
    }

    /** 클릭 순간 커서가 톡 눌리는 바운스 + 원형 리플을 표시한다. (커서는 그 자리에 계속 남는다) */
    fun playTapPulse(x: Float, y: Float) {
        postSafe {
            cursorPlaced = true
            cursorScreenX = x
            cursorScreenY = y
            pulseGlowLocked(1f)
            cursorView?.pulseTap(x, y)
        }
    }

    /** swipe가 실행된 화면 픽셀 좌표 (x1,y1)→(x2,y2)를 따라 커서 창이 이동한다. */
    fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        postSafe {
            cursorPlaced = true
            cursorScreenX = x2
            cursorScreenY = y2
            pulseGlowLocked(0.9f)
            cursorView?.startSwipe(x1, y1, x2, y2, durationMs)
        }
    }

    /**
     * v1.2.2: draw_path / draw_shape 의 한 획(Path, 화면 픽셀 좌표)을 따라 커서 창이 durationMs 동안 이동한다.
     * 실패해도 무시되고 그리기 제스처에는 영향을 주지 않는다.
     */
    fun playPathTrace(path: Path, durationMs: Long) {
        val copy = Path(path)
        var endX = cursorScreenX
        var endY = cursorScreenY
        try {
            val pm = PathMeasure(copy, false)
            val pos = FloatArray(2)
            pm.getPosTan(pm.length, pos, null)
            endX = pos[0]
            endY = pos[1]
        } catch (_: Throwable) {
        }
        postSafe {
            cursorPlaced = true
            cursorScreenX = endX
            cursorScreenY = endY
            pulseGlowLocked(0.9f)
            cursorView?.startPathTrace(copy, durationMs)
        }
    }

    // ---------------------------------------------------------------- 상태/글루 갱신

    /**
     * 서비스 상태가 바뀔 때마다 호출: 엣지 글로우의 모드(IDLE/ACTIVE)를 갱신한다.
     * active 가 바뀌면 단일 ValueAnimator 의 주기를 바꾸고, 8개 글로우 뷰에 같은 알파를 다시 적용한다.
     */
    fun updateStatus(text: String, colorHex: String) {
        // v1.2.9-test (code 67): active 전환은 목표값만 갱신한다. 프레임 루프가 매 VSync 에 연속 보간하므로
        //  애니메이터 취소·위상 0 리셋·메인 큐 적체가 없다.
        val active = isActiveStatus(text)
        lastStatusActive = active
        targetActive = active
    }

    private fun isActiveStatus(text: String): Boolean = L.isActiveStatus(text)

    fun setGlowActive(active: Boolean) {
        lastStatusActive = active
        targetActive = active
    }

    fun setMuted(value: Boolean) {
        muted = value
    }

    /**
     * v1.1.7: SkyAccessibilityService 가 AI 제스처 전/후에 호출한다.
     * enabled=true 면 배지·채팅 입력창에 FLAG_NOT_TOUCHABLE 을 걸어 AI 터치를 뒤쪽 앱으로 통과시키고,
     * false 면 배지를 다시 사용자 터치 가능 상태로 복원한다.
     */
    fun setTouchThrough(enabled: Boolean) {
        setAiGesturePassThrough(enabled)
    }

    fun hide() {
        postSafe {
            try {
                beginHideLocked()
            } catch (t: Throwable) {
                Log.w(TAG, "overlay hide failed", t)
                finishHideCleanupLocked()
            }
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun dp(value: Float): Int = (value * density).roundToInt()

    private fun dpf(value: Float): Float = value * density

    companion object {
        private const val TAG = "SkyOverlay"

        /** 엣지 글로우 스트립 두께(dp) — 화면 끝 16dp 띠만 덮는다. (v1.0.8: 창 최소 크기도 이 두께 이상) */
        private const val GLOW_THICKNESS_DP = 16

        /**
         * v1.0.13: 글로우 바깥 경계를 화면 물리 경계(베젤·라운드 마스크) 안쪽으로 띄우는 여유(dp).
         * 코너 호의 바깥 경계 반지름 = max(0, 모서리 반지름 - 이 값). 직선 스트립도 같은 만큼 안쪽에서 시작한다.
         */
        private const val GLOW_EDGE_INSET_DP = 1.5f

        /** v1.0.13: 글로우 창 배치 검증 지연(ms)과 최대 보정 횟수 */
        private const val GLOW_VERIFY_DELAY_MS = 120L
        private const val GLOW_VERIFY_MAX_ATTEMPTS = 2

        /** API 30 이하(또는 반지름을 구하지 못한 경우) 폴백 코너 반지름(dp). API 31+ 는 실제 값을 그대로 쓴다. */
        private const val DEFAULT_CORNER_RADIUS_DP = 18f

        /** 화면 둘레를 나누는 색 주기 수 — 둘레 전체에 이만큼의 색 물결이 흐른다. */
        private const val FLOW_CYCLES = 2f

        /** highlight_screen 기본 크기(dp): 원 지름 / 점 지름 / 박스 가로·세로 / 밑줄 길이 (v1.0.10 — 작게 밀착) */
        private const val DEFAULT_CIRCLE_DIAMETER_DP = 40f
        private const val DEFAULT_DOT_DIAMETER_DP = 12f
        private const val DEFAULT_BOX_WIDTH_DP = 88f
        private const val DEFAULT_BOX_HEIGHT_DP = 40f
        private const val DEFAULT_UNDERLINE_WIDTH_DP = 110f

        /** highlight_screen 최소 크기(dp)와 밑줄 글로우 밴드 두께 한계(dp). */
        private const val MIN_HIGHLIGHT_DP = 8
        private const val MIN_UNDERLINE_THICKNESS_DP = 3.5f
        private const val DEFAULT_UNDERLINE_THICKNESS_DP = 5f
        private const val MAX_UNDERLINE_THICKNESS_DP = 10f

        /** 동시에 유지되는 하이라이트 최대 개수. */
        private const val MAX_HIGHLIGHTS = 6

        /** 하이라이트 표시 유지 최대 시간(ms)과 자동 페이드 아웃 시간 */
        private const val HIGHLIGHT_MAX_MS = 15000L
        private const val HIGHLIGHT_FADE_OUT_MS = 260L

        /** 마지막 자막/발화 종료 후 자막 버블이 사라지기까지의 유예 시간 */
        private const val SUBTITLE_LINGER_MS = 2000L
        private const val PLAYBACK_POLL_MS = 200L
        private const val SUBTITLE_FADE_IN_MS = 180L
        private const val SUBTITLE_FADE_OUT_MS = 300L

        /**
         * Android 12+ maximumObscuringOpacityForTouch(0.8f) 보다 낮은 값.
         * 모든 창에 적용하며, 창들이 서로 겹치지 않으므로 터치 지점의 합산 불투명도는 최대 0.75 <= 0.8 이다.
         * (접근성 서비스 연결 중에는 TYPE_ACCESSIBILITY_OVERLAY 신뢰 창이라 합산과 무관하게 통과)
         */
        private const val OVERLAY_WINDOW_ALPHA = 0.75f

        /** 자막 버블 bottomMargin(dp) — v1.1.10 이후로는 배지 배치 전 초기 좌표로만 쓰는 폴백. */
        private const val SUBTITLE_BOTTOM_MARGIN_DP = 80

        /** v1.1.10: 자막창과 하단 배지/입력창 사이 간격(dp), 상태바와 자막 상단 사이 최소 여백(dp). */
        private const val SUBTITLE_BADGE_GAP_DP = 10
        private const val SUBTITLE_TOP_MARGIN_DP = 8

        /** v1.1.10: 배지·키보드가 움직이는 동안 자막 위치를 따라 붙이는 시간(ms)과 간격(ms). */
        private const val SUBTITLE_FOLLOW_WINDOW_MS = 900L
        private const val SUBTITLE_FOLLOW_STEP_MS = 16L

        /** 하단 AI 배지 bottomMargin(dp) — 내비게이션 바 위. */
        private const val BADGE_BOTTOM_MARGIN_DP = 28

        /** v1.1.8: 인라인 채팅 입력 바 높이·모서리 반지름(dp)과 펼침/접힘 애니메이션 시간(ms). */
        private const val CHAT_BAR_HEIGHT_DP = 52
        private const val CHAT_BAR_CORNER_RADIUS_DP = 26f
        private const val CHAT_EXPAND_MS = 300L
        private const val CHAT_COLLAPSE_MS = 230L

        /** v1.1.9: 키보드 상단과 입력 바 사이 여유(dp), IME 폴백 판정 임계값(dp). */
        private const val CHAT_IME_GAP_DP = 12
        /** v1.2.5: 오버레이 채팅 전송 디바운스 창(ms). */
        private const val CHAT_SEND_DEBOUNCE_MS = 700L
        private const val IME_FALLBACK_THRESHOLD_DP = 72

        /** v1.1.9: IME 인셋/레이아웃 변경 뒤 실제 창 위치를 확인하는 지연(ms)과 최대 보정 횟수. */
        private const val BADGE_CHECK_DELAY_MS = 90L
        private const val BADGE_CHECK_MAX_ATTEMPTS = 12

        /** v1.1.9: 차분하고 단정한 미니멀 다크 UI 팔레트(그라디언트·발광 없음). */
        private val COLOR_SURFACE = 0xFF141820.toInt()
        private val COLOR_BORDER = 0xFF2A303C.toInt()
        private val COLOR_BORDER_FOCUS = 0xFF475569.toInt()
        private val COLOR_SEND_BG = 0xFFE4E4E7.toInt()
        private val COLOR_SEND_ICON = 0xFF141820.toInt()
        private val COLOR_TEXT_PRIMARY = 0xFFE4E4E7.toInt()
        /** v1.2.8-test (code 54): 연결 실패 배지 문구 색. */
        private val COLOR_BADGE_FAILED = 0xFFFCA5A5.toInt()

        /** v1.2.8-test (code 61): 잠정 사용자 자막 색(#A1A1AA, alpha 0.62)과 배지 중단 문구 유지 시간·정지 버튼 쿨다운. */
        private val COLOR_USER_INTERIM = 0x9EA1A1AA.toInt()
        private const val TRANSIENT_LABEL_MS = 800L
        private const val STOP_OPEN_COOLDOWN_MS = 400L
        private val COLOR_TEXT_SECONDARY = 0xFF9AA3B2.toInt()
        private val COLOR_TEXT_TERTIARY = 0xFF7A8291.toInt()

        /** v1.1.7: 자막 줄 수(나 4줄 · Sky 6줄)에 들어가는 최대 글자 수 — 뒤쪽(최신) 글자를 남긴다. */
        private const val SUBTITLE_USER_MAX_CHARS = 96
        private const val SUBTITLE_AGENT_MAX_CHARS = 132

        /**
         * 현재 사용 중인 모델명/프로바이더로 하단 배지 문구를 판별한다.
         */
        fun usageBadgeLabel(modelName: String): String {
            val name = modelName.trim().lowercase()
            return when {
                name.contains("gpt") || name.contains("openai") || name.contains("chatgpt") ->
                    L.t("ChatGPT가 사용 중", "ChatGPT is active")
                name.contains("claude") || name.contains("anthropic") ->
                    L.t("Claude가 사용 중", "Claude is active")
                else -> L.t("Gemini가 사용 중", "Gemini is active")
            }
        }
    }
}
