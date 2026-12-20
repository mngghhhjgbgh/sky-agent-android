package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.skyagent.app.DialogTurn
import kotlin.math.roundToInt

/**
 * SYSTEM_ALERT_WINDOW 오버레이 (v1.0.5).
 *
 *  - 상시 플로팅 헤더 바(상태 점·자막 토글·음소거·중지 버튼)는 완전히 제거했다.
 *    음소거·중지는 포그라운드 알림(RemoteViews 액션 칩)과 메인 앱 화면에서 제어한다.
 *  - 화면 전체에 터치 불가 엣지 글로우(EdgeGlowView)를 깔아, 세션 활성 중 화면 네 변 끝부분이
 *    스카이블루~시안으로 숨 쉬듯 빛난다. 대기/듣는 중엔 은은하게, AI가 말하거나 툴/클릭을
 *    실행 중일 때는 더 선명하고 빠르게 펄스한다.
 *  - 순수 자막 전용 버블(버튼·헤더 없는 옵시디언 반투명 캡슐, FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE)은
 *    평상시 완전히 숨겨져 있다가 발화 자막이 들어올 때만 페이드 인되고,
 *    말이 끝나면(turnComplete + 재생 완료 후 또는 마지막 자막 수신 후 약 2.0초) 자동으로 페이드 아웃된다.
 *  - 별도 터치 불가 커서 오버레이(ClickCursorView)가 화면에 상시 떠 있고 tap/swipe 모션을 보여 준다.
 *
 * v1.0.5 터치 통과 보장:
 *  - Android 12+(API 31+)는 "untrusted touch blocking" 으로, 다른 앱 위에 뜬 TYPE_APPLICATION_OVERLAY 창의
 *    alpha가 시스템 임계값(InputDispatcher.maxObscuringOpacityForTouch = 0.8f) 이상이면 FLAG_NOT_TOUCHABLE
 *    이어도 그 창 아래로의 터치를 막는다. 그래서 모든 오버레이 창(엣지 글로우·커서·자막 버블·하단 AI 배지)의
 *    WindowManager.LayoutParams.alpha를 0.75f(임계값 미만)로 명시하고,
 *    FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL 을 항상 함께 적용한다.
 *    → AI가 화면을 보고 말하거나 조작하는 중에도 사용자의 실제 터치는 항상 아래 앱으로 그대로 전달된다.
 *
 * v1.0.5 하단 AI 배지:
 *  - 세션이 활성화된 동안(엣지 글로우가 떠 있는 동안) 화면 하단 중앙(내비게이션 바 위, bottomMargin 28dp)에
 *    현재 사용 중인 AI를 알려 주는 작은 옵시디언 캡슐 배지(Gemini가 사용 중 / ChatGPT가 사용 중 / Claude가 사용 중)를
 *    터치 불가로 상시 표시한다. 자막 버블은 이 배지와 겹치지 않게 bottomMargin 80dp에 배치한다.
 */
class OverlayController(
    private val context: Context,
    private val isPlaybackActive: () -> Boolean = { false },
    /** 현재 세션의 모델 ID/프로바이더 이름(예: gemini-live-1, gpt-4o, claude-...). 하단 AI 배지 문구 판별에 쓴다. */
    private val modelNameProvider: () -> String = { "" }
) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var sessionShown: Boolean = false

    // ---- 순수 자막 버블
    private var subtitleRoot: LinearLayout? = null
    private var subtitleParams: WindowManager.LayoutParams? = null
    private var userLine: TextView? = null
    private var agentLine: TextView? = null
    private var subtitleVisible: Boolean = false
    private var lastSpeechActivityAt: Long = 0L

    // ---- 엣지 글로우
    private var edgeGlow: EdgeGlowView? = null
    private var edgeGlowParams: WindowManager.LayoutParams? = null

    // ---- 커서
    private var cursorView: ClickCursorView? = null

    // ---- 하단 AI 사용 중 배지
    private var badgeRoot: LinearLayout? = null
    private var badgeLabel: TextView? = null

    private var muted: Boolean = false

    private val hideCheckRunnable = Runnable {
        try {
            checkAndHideSubtitle()
        } catch (t: Throwable) {
            Log.w(TAG, "hide check failed", t)
        }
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
        Settings.canDrawOverlays(context)
    } catch (_: Throwable) {
        false
    }

    fun show() {
        postSafe {
            if (sessionShown) return@postSafe
            if (!canDraw()) {
                Log.w(TAG, "Overlay permission not granted")
                return@postSafe
            }
            sessionShown = true
            addEdgeGlowLocked()
            addCursorOverlayLocked()
            addSubtitleWindowLocked()
            addAiBadgeLocked()
        }
    }

    // ---------------------------------------------------------------- 자막 전용 버블

    private fun addSubtitleWindowLocked() {
        if (subtitleRoot != null) return
        try {
            val maxTextWidth = (context.resources.displayMetrics.widthPixels - dp(64)).coerceAtLeast(dp(180))

            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(11))
                background = subtitleBackground()
                visibility = View.GONE
                alpha = 0f
                isClickable = false
                isFocusable = false
            }

            val user = makeSubtitleLine(
                color = 0xFFA1A1AA.toInt(),
                sizeSp = 12f,
                maxLines = 2,
                maxWidthPx = maxTextWidth,
                lineSpacingMult = 1.33f
            )
            val agent = makeSubtitleLine(
                color = 0xFFF4F4F5.toInt(),
                sizeSp = 13f,
                maxLines = 3,
                maxWidthPx = maxTextWidth,
                lineSpacingMult = 1.38f
            )
            container.addView(user)
            container.addView(agent)

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                // 화면 하단(내비게이션 바 위) 안전 구역.
                // v1.0.5: 하단 AI 배지(bottomMargin 28dp, 높이 약 27dp)와 겹치지 않도록 80dp 위에 띄운다.
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(SUBTITLE_BOTTOM_MARGIN_DP)
                alpha = OVERLAY_WINDOW_ALPHA
                title = "SkyAgentSubtitle"
            }

            wm.addView(container, lp)
            subtitleRoot = container
            subtitleParams = lp
            userLine = user
            agentLine = agent
            subtitleVisible = false
        } catch (t: Throwable) {
            Log.w(TAG, "subtitle overlay add failed", t)
        }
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
        maxWidthPx: Int,
        lineSpacingMult: Float = 1f
    ): TextView = TextView(context).apply {
        setTextColor(color)
        textSize = sizeSp
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = maxWidthPx
        setLineSpacing(0f, lineSpacingMult)
        visibility = View.GONE
    }

    /**
     * 자막 조각이 들어올 때마다 호출: 현재 턴의 발화 내용을 버블에 반영하고
     * 부드럽게 페이드 인한 뒤, 2.0초 무음/완료 타이머를 다시 시작한다.
     */
    fun updateTranscript(turns: List<DialogTurn>) {
        postSafe {
            if (!sessionShown) return@postSafe
            if (turns.isEmpty()) {
                hideSubtitleImmediatelyLocked()
                return@postSafe
            }
            val current = turns.lastOrNull()
            val curUser = current?.userText?.trim().orEmpty()
            val curAgent = current?.agentText?.trim().orEmpty()
            if (curUser.isEmpty() && curAgent.isEmpty()) {
                hideSubtitleImmediatelyLocked()
                return@postSafe
            }

            userLine?.apply {
                text = if (curUser.isNotEmpty()) "나 · ${tailTrim(curUser, 140)}" else ""
                visibility = if (curUser.isNotEmpty()) View.VISIBLE else View.GONE
            }
            agentLine?.apply {
                text = if (curAgent.isNotEmpty()) "Sky · ${tailTrim(curAgent, 260)}" else ""
                visibility = if (curAgent.isNotEmpty()) View.VISIBLE else View.GONE
            }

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
            // AI가 아직 말하는 중(오디오 재생/툴 실행) → 계속 표시하고 재생 종료 시점부터 다시 유예를 센다.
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

    /** 자막이 길어지면 최신 부분이 보이도록 뒤쪽 maxChars만 남긴다. */
    private fun tailTrim(text: String, maxChars: Int): String {
        return if (text.length <= maxChars) text else "…" + text.takeLast(maxChars)
    }

    // ---------------------------------------------------------------- 하단 AI 사용 중 배지

    /**
     * 화면 하단 중앙(내비게이션 바 위, bottomMargin 28dp)에 현재 사용 중인 AI 배지를 띄운다.
     * 터치 불가(FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL) + alpha 0.75f 이므로
     * 배지 위를 눌러도 아래 앱으로 터치가 그대로 전달된다.
     */
    private fun addAiBadgeLocked() {
        if (badgeRoot != null) return
        try {
            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(13), dp(6))
                background = badgeBackground()
                isClickable = false
                isFocusable = false
            }
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#3B82F6"))
                }
                isClickable = false
                isFocusable = false
            }
            pill.addView(
                dot,
                LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(6) }
            )
            val label = TextView(context).apply {
                text = usageBadgeLabel(modelNameProvider())
                setTextColor(Color.parseColor("#E4E4E7"))
                textSize = 11.5f
                maxLines = 1
                includeFontPadding = false
                isClickable = false
                isFocusable = false
            }
            pill.addView(label)

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(BADGE_BOTTOM_MARGIN_DP)
                alpha = OVERLAY_WINDOW_ALPHA
                title = "SkyAgentAiBadge"
            }
            wm.addView(pill, lp)
            badgeRoot = pill
            badgeLabel = label
        } catch (t: Throwable) {
            Log.w(TAG, "AI badge overlay add failed", t)
        }
    }

    private fun removeAiBadgeLocked() {
        val v = badgeRoot ?: return
        badgeRoot = null
        badgeLabel = null
        try {
            wm.removeView(v)
        } catch (_: Throwable) {
        }
    }

    private fun badgeBackground(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpf(999f)
        setColor(Color.parseColor("#CC0D0D10"))
        setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#1FFFFFFF"))
    }

    /** 모델이 바뀌었을 때 배지 문구를 즉시 갱신한다. */
    fun updateAiBadge(modelName: String) {
        postSafe {
            if (!sessionShown) return@postSafe
            badgeLabel?.text = usageBadgeLabel(modelName)
        }
    }

    // ---------------------------------------------------------------- 엣지 글로우

    private fun addEdgeGlowLocked() {
        if (edgeGlow != null) return
        try {
            val gv = EdgeGlowView(context)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                // Android 12+ untrusted touch blocking(임계값 0.8) 회피: 창 alpha를 0.75로 낮춰
                // 화면 전체를 덮어도 아래 앱으로의 터치가 절대 막히지 않게 한다.
                alpha = OVERLAY_WINDOW_ALPHA
                title = "SkyAgentEdgeGlow"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            wm.addView(gv, lp)
            edgeGlow = gv
            edgeGlowParams = lp
        } catch (t: Throwable) {
            Log.w(TAG, "edge glow overlay add failed", t)
        }
    }

    private fun removeEdgeGlowLocked() {
        val gv = edgeGlow ?: return
        edgeGlow = null
        edgeGlowParams = null
        try {
            wm.removeView(gv)
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 탭/스와이프 커서 오버레이

    /**
     * 커서 오버레이(상시 표시)를 추가한다.
     * FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS 이므로
     * 화면에는 계속 떠 있지만 터치는 가로채지 않는다.
     */
    private fun addCursorOverlayLocked() {
        if (cursorView != null) return
        try {
            val cv = ClickCursorView(context)
            val cparams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                // 엣지 글로우와 같은 이유로 창 alpha 0.75 (터치 통과 보장).
                alpha = OVERLAY_WINDOW_ALPHA
                title = "SkyAgentCursor"
            }
            wm.addView(cv, cparams)
            cursorView = cv
        } catch (t: Throwable) {
            Log.w(TAG, "cursor overlay add failed", t)
        }
    }

    private fun removeCursorOverlayLocked() {
        val cv = cursorView ?: return
        cursorView = null
        try {
            cv.clear()
            wm.removeView(cv)
        } catch (_: Throwable) {
        }
    }

    /**
     * 커서를 화면 픽셀 (x, y)까지 durationMs 동안 부드럽게 이동시킨다.
     * 도착하면 onArrived가 메인 스레드에서 호출된다. (오버레이가 없으면 즉시 호출)
     */
    fun moveCursorTo(x: Float, y: Float, durationMs: Long = 220L, onArrived: () -> Unit = {}) {
        postSafe {
            edgeGlow?.pulse(0.85f)
            val cv = cursorView
            if (cv == null) {
                onArrived()
            } else {
                cv.moveTo(x, y, durationMs, onArrived)
            }
        }
    }

    /** 클릭 순간 커서가 톡 눌리는 바운스 + 원형 리플을 표시한다. (커서는 그 자리에 계속 남는다) */
    fun playTapPulse(x: Float, y: Float) {
        postSafe {
            edgeGlow?.pulse(1f)
            cursorView?.pulseTap(x, y)
        }
    }

    /** swipe가 실행된 화면 픽셀 좌표 (x1,y1)→(x2,y2)에 드래그하는 커서 궤적을 표시한다. */
    fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        postSafe {
            edgeGlow?.pulse(0.9f)
            cursorView?.startSwipe(x1, y1, x2, y2, durationMs)
        }
    }

    // ---------------------------------------------------------------- 상태/글루 갱신

    /**
     * 서비스 상태가 바뀔 때마다 호출: 엣지 글로우의 모드(IDLE/ACTIVE)를 갱신한다.
     *  - AI가 말하거나(말하는 중) 툴/클릭을 실행 중(실행 중: …) → ACTIVE (선명하고 빠른 펄스)
     *  - 그 외(대기/듣는 중/연결 중/음소거) → IDLE (부드럽고 은은한 호흡)
     */
    fun updateStatus(text: String, colorHex: String) {
        val active = isActiveStatus(text)
        postSafe { edgeGlow?.setActive(active) }
    }

    private fun isActiveStatus(text: String): Boolean =
        text.contains("말하는") || text.startsWith("실행 중")

    fun setGlowActive(active: Boolean) {
        postSafe { edgeGlow?.setActive(active) }
    }

    fun setMuted(value: Boolean) {
        muted = value
    }

    /**
     * v1.0.5: 모든 오버레이 창(글로우·커서·자막·하단 AI 배지)이 항상 FLAG_NOT_TOUCHABLE + alpha 0.75f 이므로
     * 터치가 항상 통과한다. SkyAccessibilityService의 제스처 전/후 호출과의 호환을 위해 남겨 둔다.
     */
    fun setTouchThrough(enabled: Boolean) {
        // no-op
    }

    fun hide() {
        postSafe {
            sessionShown = false
            mainHandler.removeCallbacks(hideCheckRunnable)
            subtitleVisible = false
            lastSpeechActivityAt = 0L
            removeAiBadgeLocked()
            removeCursorOverlayLocked()
            removeEdgeGlowLocked()
            val view = subtitleRoot
            subtitleRoot = null
            subtitleParams = null
            userLine = null
            agentLine = null
            if (view != null) {
                try {
                    view.animate().cancel()
                    wm.removeView(view)
                } catch (_: Throwable) {
                }
            }
            muted = false
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun dp(value: Float): Int = (value * density).roundToInt()

    private fun dpf(value: Float): Float = value * density

    companion object {
        private const val TAG = "SkyOverlay"

        /** 마지막 자막/발화 종료 후 자막 버블이 사라지기까지의 유예 시간 */
        private const val SUBTITLE_LINGER_MS = 2000L
        private const val PLAYBACK_POLL_MS = 200L
        private const val SUBTITLE_FADE_IN_MS = 180L
        private const val SUBTITLE_FADE_OUT_MS = 300L

        /**
         * Android 12+ 의 maxObscuringOpacityForTouch(0.8f) 보다 낮은 값.
         * TYPE_APPLICATION_OVERLAY 창의 WindowManager.LayoutParams.alpha를 이 값 이하로 두면
         * FLAG_NOT_TOUCHABLE 이 아니어도/이어도 시스템이 아래 앱 터치를 막지 않는다.
         */
        private const val OVERLAY_WINDOW_ALPHA = 0.75f

        /** 자막 버블 bottomMargin(dp) — 하단 AI 배지(28dp, 높이 약 27dp)와 겹치지 않게 그 위에 배치. */
        private const val SUBTITLE_BOTTOM_MARGIN_DP = 80

        /** 하단 AI 배지 bottomMargin(dp) — 내비게이션 바 위. */
        private const val BADGE_BOTTOM_MARGIN_DP = 28

        /**
         * 현재 사용 중인 모델명/프로바이더로 하단 배지 문구를 판별한다.
         *  - gpt / openai / chatgpt 포함 → "ChatGPT가 사용 중"
         *  - claude / anthropic 포함 → "Claude가 사용 중"
         *  - 그 외(기본 gemini-live-1 등 Gemini 모델) → "Gemini가 사용 중"
         */
        fun usageBadgeLabel(modelName: String): String {
            val name = modelName.trim().lowercase()
            return when {
                name.contains("gpt") || name.contains("openai") || name.contains("chatgpt") -> "ChatGPT가 사용 중"
                name.contains("claude") || name.contains("anthropic") -> "Claude가 사용 중"
                else -> "Gemini가 사용 중"
            }
        }
    }
}
