package com.skyagent.app.overlay

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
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
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.capture.ScreenMetrics
import kotlin.math.roundToInt

/**
 * SYSTEM_ALERT_WINDOW / 접근성 오버레이 관리 (v1.0.6).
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
    private val modelNameProvider: () -> String = { "" }
) {

    private val appContext: Context = context
    private var hostContext: Context = context
    private var hostWm: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var hostType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private var density: Float = context.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f

    private val mainHandler = Handler(Looper.getMainLooper())

    private var sessionShown: Boolean = false
    private var lastStatusActive: Boolean = false
    private var configRegistered: Boolean = false

    // ---- 순수 자막 버블
    private var subtitleRoot: LinearLayout? = null
    private var subtitleParams: WindowManager.LayoutParams? = null
    private var userLine: TextView? = null
    private var agentLine: TextView? = null
    private var subtitleVisible: Boolean = false
    private var lastSpeechActivityAt: Long = 0L

    // ---- 엣지 글로우: 상·하·좌·우 4개의 얇은 스트립 창
    private val edgeGlowViews = ArrayList<EdgeGlowView>(4)
    private val edgeGlowParams = ArrayList<WindowManager.LayoutParams>(4)

    // ---- 커서: 64dp × 64dp 소형 창
    private var cursorView: ClickCursorView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var cursorPlaced: Boolean = false
    private var cursorScreenX: Float = 0f
    private var cursorScreenY: Float = 0f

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

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            postSafe {
                if (!sessionShown) return@postSafe
                updateStripLayoutLocked()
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

    fun show() {
        postSafe {
            if (sessionShown) return@postSafe
            resolveHostLocked()
            val trusted = hostType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            if (!trusted && !canDraw()) {
                Log.w(TAG, "Overlay permission not granted")
                return@postSafe
            }
            sessionShown = true
            registerConfigCallback()
            addAllOverlaysLocked()
        }
    }

    /**
     * 접근성 서비스 연결/해제 등으로 오버레이 호스트(접근성 신뢰 창 ↔ 일반 오버레이 창)가 바뀌면
     * 기존 창을 정리하고 새 호스트로 다시 만든다. 세션 중이 아니면 아무 일도 하지 않는다.
     */
    fun onHostChanged() {
        postSafe {
            if (!sessionShown) return@postSafe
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
            if (newType == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY && !canDraw()) {
                // 오버레이 권한도 없고 접근성 창도 못 쓰는 상태 — 남은 창만 정리한다.
                removeAllOverlaysLocked()
                return@postSafe
            }
            removeAllOverlaysLocked()
            resolveHostLocked()
            addAllOverlaysLocked()
        }
    }

    private fun addAllOverlaysLocked() {
        addEdgeGlowLocked()
        addCursorOverlayLocked()
        addSubtitleWindowLocked()
        addAiBadgeLocked()
        for (v in edgeGlowViews) v.setActive(lastStatusActive)
    }

    private fun removeAllOverlaysLocked() {
        mainHandler.removeCallbacks(hideCheckRunnable)
        subtitleVisible = false
        for (v in edgeGlowViews) {
            try {
                hostWm.removeView(v)
            } catch (_: Throwable) {
            }
        }
        edgeGlowViews.clear()
        edgeGlowParams.clear()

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

        val badge = badgeRoot
        badgeRoot = null
        badgeLabel = null
        if (badge != null) {
            try {
                hostWm.removeView(badge)
            } catch (_: Throwable) {
            }
        }
    }

    /** 모든 오버레이 창의 공통 LayoutParams: 터치 불가·포커스 불가·alpha 0.75. */
    private fun baseLp(w: Int, h: Int, winTitle: String): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w,
            h,
            hostType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = OVERLAY_WINDOW_ALPHA
            title = winTitle
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

    // ---------------------------------------------------------------- 자막 전용 버블

    private fun addSubtitleWindowLocked() {
        if (subtitleRoot != null) return
        try {
            val maxTextWidth = (context.resources.displayMetrics.widthPixels - dp(64)).coerceAtLeast(dp(180))

            val container = LinearLayout(hostContext).apply {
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

            val lp = baseLp(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                "SkyAgentSubtitle"
            ).apply {
                // 화면 하단(내비게이션 바 위) 안전 구역. 하단 AI 배지(bottomMargin 28dp)와 겹치지 않게 80dp 위.
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(SUBTITLE_BOTTOM_MARGIN_DP)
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
    ): TextView = TextView(hostContext).apply {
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

    private fun addAiBadgeLocked() {
        if (badgeRoot != null) return
        try {
            val pill = LinearLayout(hostContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(13), dp(6))
                background = badgeBackground()
                isClickable = false
                isFocusable = false
            }
            val dot = View(hostContext).apply {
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
            val label = TextView(hostContext).apply {
                text = usageBadgeLabel(modelNameProvider())
                setTextColor(Color.parseColor("#E4E4E7"))
                textSize = 11.5f
                maxLines = 1
                includeFontPadding = false
                isClickable = false
                isFocusable = false
            }
            pill.addView(label)

            val lp = baseLp(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                "SkyAgentAiBadge"
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(BADGE_BOTTOM_MARGIN_DP)
            }
            hostWm.addView(pill, lp)
            badgeRoot = pill
            badgeLabel = label
        } catch (t: Throwable) {
            Log.w(TAG, "AI badge overlay add failed", t)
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

    // ---------------------------------------------------------------- 엣지 글로우 (4개 얇은 스트립 창)

    private fun addEdgeGlowLocked() {
        if (edgeGlowViews.isNotEmpty()) return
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
                    if (horizontal) WindowManager.LayoutParams.MATCH_PARENT else t,
                    if (horizontal) t else WindowManager.LayoutParams.MATCH_PARENT,
                    "SkyAgentEdgeGlow_${edge.name}"
                )
                hostWm.addView(v, lp)
                edgeGlowViews.add(v)
                edgeGlowParams.add(lp)
            } catch (th: Throwable) {
                Log.w(TAG, "edge glow($edge) add failed", th)
            }
        }
        updateStripLayoutLocked()
    }

    /**
     * 4개 스트립 창을 현재 화면 크기(회전 반영)에 맞춰 배치한다.
     * 서로 겹치지 않게: 상·하는 전체 폭(두께 t), 좌·우는 위아래 t 를 뺀 높이로 배치한다.
     */
    private fun updateStripLayoutLocked() {
        if (edgeGlowViews.isEmpty()) return
        val (w, h) = ScreenMetrics.displaySize(appContext)
        if (w <= 0 || h <= 0) return
        val t = dp(GLOW_THICKNESS_DP).coerceAtLeast(1)
        val sideH = (h - t * 2).coerceAtLeast(1)
        for (i in edgeGlowViews.indices) {
            val v = edgeGlowViews[i]
            val lp = edgeGlowParams.getOrNull(i) ?: continue
            when (i) {
                0 -> { // TOP
                    lp.x = 0; lp.y = 0; lp.width = w; lp.height = t
                }
                1 -> { // BOTTOM
                    lp.x = 0; lp.y = (h - t).coerceAtLeast(0); lp.width = w; lp.height = t
                }
                2 -> { // LEFT
                    lp.x = 0; lp.y = t; lp.width = t; lp.height = sideH
                }
                else -> { // RIGHT
                    lp.x = (w - t).coerceAtLeast(0); lp.y = t; lp.width = t; lp.height = sideH
                }
            }
            try {
                hostWm.updateViewLayout(v, lp)
            } catch (_: Throwable) {
            }
        }
    }

    private fun pulseGlowLocked(strength: Float) {
        for (v in edgeGlowViews) {
            try {
                v.pulse(strength)
            } catch (_: Throwable) {
            }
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

    // ---------------------------------------------------------------- 상태/글루 갱신

    /**
     * 서비스 상태가 바뀔 때마다 호출: 엣지 글로우의 모드(IDLE/ACTIVE)를 갱신한다.
     */
    fun updateStatus(text: String, colorHex: String) {
        val active = isActiveStatus(text)
        lastStatusActive = active
        postSafe {
            for (v in edgeGlowViews) {
                try {
                    v.setActive(active)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun isActiveStatus(text: String): Boolean =
        text.contains("말하는") || text.startsWith("실행 중")

    fun setGlowActive(active: Boolean) {
        lastStatusActive = active
        postSafe {
            for (v in edgeGlowViews) {
                try {
                    v.setActive(active)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun setMuted(value: Boolean) {
        muted = value
    }

    /**
     * v1.0.6: 모든 오버레이 창이 항상 FLAG_NOT_TOUCHABLE 이고, 접근성 신뢰 창(TYPE_ACCESSIBILITY_OVERLAY) 또는
     * 서로 겹치지 않는 alpha 0.75 소형 창이므로 터치가 항상 통과한다.
     * SkyAccessibilityService의 제스처 전/후 호출과의 호환을 위해 남겨 둔다.
     */
    fun setTouchThrough(enabled: Boolean) {
        // no-op
    }

    fun hide() {
        postSafe {
            sessionShown = false
            unregisterConfigCallback()
            removeAllOverlaysLocked()
            cursorPlaced = false
            lastSpeechActivityAt = 0L
            muted = false
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun dp(value: Float): Int = (value * density).roundToInt()

    private fun dpf(value: Float): Float = value * density

    companion object {
        private const val TAG = "SkyOverlay"

        /** 엣지 글로우 스트립 두께(dp) — 화면 끝 12~16dp 띠만 덮는다. */
        private const val GLOW_THICKNESS_DP = 14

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

        /** 자막 버블 bottomMargin(dp) — 하단 AI 배지(28dp, 높이 약 27dp)와 겹치지 않게 그 위에 배치. */
        private const val SUBTITLE_BOTTOM_MARGIN_DP = 80

        /** 하단 AI 배지 bottomMargin(dp) — 내비게이션 바 위. */
        private const val BADGE_BOTTOM_MARGIN_DP = 28

        /**
         * 현재 사용 중인 모델명/프로바이더로 하단 배지 문구를 판별한다.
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
