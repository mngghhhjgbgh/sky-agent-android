package com.skyagent.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.skyagent.app.DialogTurn
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * SYSTEM_ALERT_WINDOW 플로팅 오버레이 (v1.0.2 리디자인: Neutral Obsidian 다크 글래스).
 *
 *  - 다른 앱 위에서도 상태(연결/듣는 중/실행 중)와 실시간 자막(내 말 · AI 답변)을 보여 준다.
 *  - 90% 불투명 옵시디언(#E60D0D10) + 1dp 12% 화이트 헤어라인 보더, 완전 캡슐(24dp) ↔ 자막 펼침 시 20dp.
 *  - 상태 점 16dp(점 3.5dp, 1.8초 은은한 펄스 링), 상태 글씨 13sp Medium #F4F4F5.
 *  - 칩 버튼: 이모지 대신 미니멀 벡터 글리프(자막 셰브론 / 마이크 / 중지)를 그린 40dp 원형 버튼.
 *  - 자막 박스: 별도 테두리 없이 헤어라인 구분선 + 타이포 위계(직전 11sp #71717A / 나 12sp #A1A1AA / Sky 13sp #F4F4F5).
 *  - 별도 터치 불가 커서 오버레이(ClickCursorView)가 화면에 상시 떠 있고 tap/swipe 모션을 보여 준다.
 */
class OverlayController(
    private val context: Context,
    private val onToggleMute: () -> Unit,
    private val onStop: () -> Unit
) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var root: LinearLayout? = null
    private var statusDot: StatusDotView? = null
    private var statusText: TextView? = null
    private var muteButton: OverlayChipButton? = null
    private var subtitleToggle: OverlayChipButton? = null
    private var subtitleDivider: View? = null
    private var subtitleContainer: LinearLayout? = null
    private var prevUserLine: TextView? = null
    private var prevAgentLine: TextView? = null
    private var userLine: TextView? = null
    private var agentLine: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var muted: Boolean = false

    private var cursorView: ClickCursorView? = null
    private var containerExpanded: Boolean = false

    @Volatile
    private var touchThrough: Boolean = false
    private var subtitlesCollapsed: Boolean = false
    private var subtitleVisible: Boolean = false
    private var turnsSnapshot: List<DialogTurn> = emptyList()

    fun canDraw(): Boolean = Settings.canDrawOverlays(context)

    fun show() {
        mainHandler.post {
            if (root != null) return@post
            if (!canDraw()) {
                Log.w(TAG, "Overlay permission not granted")
                return@post
            }
            val maxTextWidth = (context.resources.displayMetrics.widthPixels - dp(52)).coerceAtLeast(dp(170))

            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(6), dp(6), dp(6))
                background = containerBackground(expanded = false)
            }

            // ---- 헤더: 상태 점 + 상태 텍스트 + 자막 토글 + 음소거 + 중지
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val d = StatusDotView(context).apply {
                setStatusColor(Color.parseColor(COLOR_GRAY), pulsing = false)
            }
            header.addView(d, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })

            val label = TextView(context).apply {
                text = "연결 중…"
                setTextColor(Color.parseColor("#F4F4F5"))
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(148)
                letterSpacing = 0.01f
            }
            header.addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(2) }
            )

            val toggle = OverlayChipButton(context).apply {
                update(glyph = GLYPH_CHEVRON, tint = Color.parseColor("#A1A1AA"), circleBg = 0, rotated = false)
                setOnClickListener {
                    subtitlesCollapsed = !subtitlesCollapsed
                    renderSubtitles()
                }
            }
            header.addView(toggle, LinearLayout.LayoutParams(dp(40), dp(40)))

            val mute = OverlayChipButton(context).apply {
                update(glyph = GLYPH_MIC, tint = Color.parseColor("#F4F4F5"), circleBg = 0, rotated = false)
                setOnClickListener {
                    muted = !muted
                    updateMuteIcon()
                    onToggleMute()
                }
            }
            header.addView(mute, LinearLayout.LayoutParams(dp(40), dp(40)))

            val stop = OverlayChipButton(context).apply {
                update(
                    glyph = GLYPH_STOP,
                    tint = Color.parseColor("#F87171"),
                    circleBg = Color.parseColor("#26EF4444"),
                    rotated = false
                )
                setOnClickListener { onStop() }
            }
            header.addView(stop, LinearLayout.LayoutParams(dp(40), dp(40)))

            container.addView(header)

            // ---- 헤더/자막 사이 헤어라인 구분선 (자막이 보일 때만)
            val divider = View(context).apply {
                setBackgroundColor(Color.parseColor("#14FFFFFF"))
                visibility = View.GONE
            }
            container.addView(
                divider,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(0.5f).coerceAtLeast(1)
                ).apply {
                    topMargin = dp(4)
                    marginEnd = dp(6)
                }
            )

            // ---- 자막 박스: 직전 턴(흐리게) + 현재 턴(나 / Sky)
            val subtitle = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(7), dp(6), dp(6))
                visibility = View.GONE
            }

            val prevUser = makeSubtitleLine(
                color = 0xFF71717A.toInt(),
                sizeSp = 11f,
                maxLines = 1,
                maxWidthPx = maxTextWidth
            )
            val prevAgent = makeSubtitleLine(
                color = 0xFF71717A.toInt(),
                sizeSp = 11f,
                maxLines = 1,
                maxWidthPx = maxTextWidth
            )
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
            subtitle.addView(prevUser)
            subtitle.addView(prevAgent)
            subtitle.addView(user)
            subtitle.addView(agent)
            container.addView(
                subtitle,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    (if (touchThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
                PixelFormat.TRANSLUCENT
            ).apply {
                // 초기 위치: 화면 하단(내비게이션 바 위) 안전 구역 → 상단/중앙 버튼을 가리지 않는다.
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(72)
            }

            container.setOnTouchListener(object : View.OnTouchListener {
                private var initialX = 0
                private var initialY = 0
                private var initialTouchX = 0f
                private var initialTouchY = 0f
                private var moved = false

                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    if (touchThrough) return false
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            initialX = lp.x
                            initialY = lp.y
                            initialTouchX = event.rawX
                            initialTouchY = event.rawY
                            moved = false
                            v.animate().cancel()
                            v.animate().scaleX(0.985f).scaleY(0.985f).setDuration(90).start()
                            return true
                        }

                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - initialTouchX).toInt()
                            val dy = (event.rawY - initialTouchY).toInt()
                            if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                            if (moved) {
                                lp.x = initialX + dx
                                lp.y = initialY + dy
                                try {
                                    wm.updateViewLayout(container, lp)
                                } catch (_: Throwable) {
                                }
                            }
                            return true
                        }

                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.animate().scaleX(1f).scaleY(1f).setDuration(160)
                                .setInterpolator(DecelerateInterpolator(1.6f)).start()
                            if (event.action == MotionEvent.ACTION_UP && !moved) v.performClick()
                            return true
                        }
                    }
                    return false
                }
            })

            try {
                // 절제된 등장 (튀지 않는 페이드 + 살짝 상승)
                container.alpha = 0f
                container.translationY = dpf(8f)
                wm.addView(container, lp)
                root = container
                statusDot = d
                statusText = label
                muteButton = mute
                subtitleToggle = toggle
                subtitleDivider = divider
                subtitleContainer = subtitle
                prevUserLine = prevUser
                prevAgentLine = prevAgent
                userLine = user
                agentLine = agent
                params = lp
                containerExpanded = false
                updateMuteIcon()
                subtitleVisible = false
                renderSubtitles()
                container.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(220)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .start()
            } catch (t: Throwable) {
                Log.e(TAG, "addView failed", t)
            }

            addCursorOverlayLocked()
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
        mainHandler.post {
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
        mainHandler.post {
            cursorView?.pulseTap(x, y)
        }
    }

    /** swipe가 실행된 화면 픽셀 좌표 (x1,y1)→(x2,y2)에 드래그하는 커서 궤적을 표시한다. */
    fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        mainHandler.post {
            cursorView?.startSwipe(x1, y1, x2, y2, durationMs)
        }
    }

    // ---------------------------------------------------------------- 스타일 헬퍼

    private fun containerBackground(expanded: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpf(if (expanded) 20f else 24f)
        setColor(Color.parseColor("#E60D0D10"))
        setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#1FFFFFFF"))
    }

    private fun applyContainerShape(expanded: Boolean) {
        if (containerExpanded == expanded) return
        containerExpanded = expanded
        val view = root ?: return
        view.background = containerBackground(expanded)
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

    // ---------------------------------------------------------------- 상태/자막 갱신

    fun updateStatus(text: String, colorHex: String) {
        mainHandler.post {
            statusText?.text = text
            val color = try {
                Color.parseColor(colorHex)
            } catch (_: Throwable) {
                Color.parseColor(COLOR_GRAY)
            }
            val pulsing = colorHex != COLOR_GRAY && colorHex != COLOR_RED
            statusDot?.setStatusColor(color, pulsing)
        }
    }

    /** 대화 턴 목록이 바뀔 때마다 호출: 최신 턴(+직전 턴)을 자막 박스에 반영한다. */
    fun updateTranscript(turns: List<DialogTurn>) {
        turnsSnapshot = turns
        mainHandler.post { renderSubtitles() }
    }

    private fun renderSubtitles() {
        val box = subtitleContainer ?: return
        val toggle = subtitleToggle
        toggle?.update(
            glyph = GLYPH_CHEVRON,
            tint = if (subtitlesCollapsed) Color.parseColor("#A1A1AA") else Color.parseColor("#F4F4F5"),
            circleBg = if (subtitlesCollapsed) 0 else Color.parseColor("#26FFFFFF"),
            rotated = !subtitlesCollapsed
        )

        val current = turnsSnapshot.lastOrNull()
        val previous = turnsSnapshot.dropLast(1).lastOrNull()

        val curUser = current?.userText?.trim().orEmpty()
        val curAgent = current?.agentText?.trim().orEmpty()
        val prevUser = previous?.userText?.trim().orEmpty()
        val prevAgent = previous?.agentText?.trim().orEmpty()

        val showPrev = !subtitlesCollapsed && (prevUser.isNotEmpty() || prevAgent.isNotEmpty())
        val showCur = !subtitlesCollapsed && (curUser.isNotEmpty() || curAgent.isNotEmpty())

        prevUserLine?.apply {
            text = if (showPrev && prevUser.isNotEmpty()) "나 · ${tailTrim(prevUser, 80)}" else ""
            visibility = if (showPrev && prevUser.isNotEmpty()) View.VISIBLE else View.GONE
        }
        prevAgentLine?.apply {
            text = if (showPrev && prevAgent.isNotEmpty()) "Sky · ${tailTrim(prevAgent, 80)}" else ""
            visibility = if (showPrev && prevAgent.isNotEmpty()) View.VISIBLE else View.GONE
        }
        userLine?.apply {
            text = if (showCur && curUser.isNotEmpty()) "나 · ${tailTrim(curUser, 140)}" else ""
            visibility = if (showCur && curUser.isNotEmpty()) View.VISIBLE else View.GONE
        }
        agentLine?.apply {
            text = if (showCur && curAgent.isNotEmpty()) "Sky · ${tailTrim(curAgent, 260)}" else ""
            visibility = if (showCur && curAgent.isNotEmpty()) View.VISIBLE else View.GONE
        }

        val anyVisible = showPrev || showCur
        subtitleDivider?.visibility = if (anyVisible) View.VISIBLE else View.GONE
        applyContainerShape(expanded = anyVisible)
        if (anyVisible) {
            if (!subtitleVisible) {
                subtitleVisible = true
                box.visibility = View.VISIBLE
                box.alpha = 0f
                box.translationY = dpf(4f)
                box.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .start()
            } else {
                box.visibility = View.VISIBLE
            }
        } else {
            subtitleVisible = false
            box.animate().cancel()
            box.alpha = 1f
            box.translationY = 0f
            box.visibility = View.GONE
        }
    }

    /** 자막이 길어지면 최신 부분이 보이도록 뒤쪽 maxChars만 남긴다. */
    private fun tailTrim(text: String, maxChars: Int): String {
        return if (text.length <= maxChars) text else "…" + text.takeLast(maxChars)
    }

    fun setMuted(value: Boolean) {
        muted = value
        mainHandler.post { updateMuteIcon() }
    }

    private fun updateMuteIcon() {
        val btn = muteButton ?: return
        btn.update(
            glyph = if (muted) GLYPH_MIC_OFF else GLYPH_MIC,
            tint = Color.parseColor(if (muted) "#EF4444" else "#F4F4F5"),
            circleBg = if (muted) Color.parseColor("#26FFFFFF") else 0,
            rotated = false
        )
    }

    /**
     * 제스처 직전/중에 오버레이가 터치를 가로채지 않도록 FLAG_NOT_TOUCHABLE을 토글한다.
     * 화면에는 그대로 보이면서 터치만 아래 앱으로 통과된다.
     */
    fun setTouchThrough(enabled: Boolean) {
        touchThrough = enabled
        mainHandler.post {
            val view = root ?: return@post
            val lp = params ?: return@post
            val newFlags = if (enabled) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            if (newFlags != lp.flags) {
                lp.flags = newFlags
                try {
                    wm.updateViewLayout(view, lp)
                } catch (t: Throwable) {
                    Log.w(TAG, "updateViewLayout(touchThrough=$enabled) failed", t)
                }
            }
        }
    }

    fun hide() {
        mainHandler.post {
            removeCursorOverlayLocked()
            val view = root ?: return@post
            root = null
            statusDot = null
            statusText = null
            muteButton = null
            subtitleToggle = null
            subtitleDivider = null
            subtitleContainer = null
            prevUserLine = null
            prevAgentLine = null
            userLine = null
            agentLine = null
            params = null
            turnsSnapshot = emptyList()
            containerExpanded = false
            touchThrough = false
            subtitlesCollapsed = false
            subtitleVisible = false
            try {
                view.animate().cancel()
                wm.removeView(view)
            } catch (_: Throwable) {
            }
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun dp(value: Float): Int = (value * density).roundToInt()

    private fun dpf(value: Float): Float = value * density

    // ---------------------------------------------------------------- 상태 점 (16dp 컨테이너 + 3.5dp 점 + 은은한 펄스 링)

    private inner class StatusDotView(context: Context) : View(context) {

        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private var color: Int = Color.parseColor("#71717A")
        private var pulsing: Boolean = false
        private var pulse: Float = 0f
        private var ringAnimator: ValueAnimator? = null

        fun setStatusColor(newColor: Int, pulsing: Boolean) {
            color = newColor
            this.pulsing = pulsing
            updateRing()
            invalidate()
        }

        private fun updateRing() {
            if (pulsing) {
                if (ringAnimator == null) {
                    ringAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 1800L
                        repeatCount = ValueAnimator.INFINITE
                        repeatMode = ValueAnimator.RESTART
                        interpolator = PathInterpolator(0f, 0f, 0.2f, 1f) // LinearOutSlowIn
                        addUpdateListener {
                            pulse = it.animatedValue as Float
                            invalidate()
                        }
                        start()
                    }
                }
            } else {
                try {
                    ringAnimator?.cancel()
                } catch (_: Throwable) {
                }
                ringAnimator = null
                pulse = 0f
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = 3.5f * density
            if (pulsing) {
                val grow = 1f + pulse * 1.2f
                val ringRadius = r * grow
                ringPaint.color = color
                ringPaint.alpha = ((1f - pulse) * 0.45f * 255f).toInt().coerceIn(0, 255)
                ringPaint.strokeWidth = 1.2f * density
                canvas.drawCircle(cx, cy, ringRadius, ringPaint)
            }
            dotPaint.color = color
            dotPaint.alpha = 255
            canvas.drawCircle(cx, cy, r, dotPaint)
        }

        override fun onDetachedFromWindow() {
            try {
                ringAnimator?.cancel()
            } catch (_: Throwable) {
            }
            ringAnimator = null
            super.onDetachedFromWindow()
        }
    }

    // ---------------------------------------------------------------- 원형 칩 버튼 (미니멀 벡터 글리프)

    /**
     * 40dp 터치 영역의 원형 아이콘 버튼. 시각 원은 지름 32dp(반지름 16dp)이고,
     * 가운데에 18dp 크기의 미니멀 글리프(셰브론/마이크/마이크 끔/중지)를 그린다.
     */
    private inner class OverlayChipButton(context: Context) : View(context) {

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        private var glyph: Int = GLYPH_MIC
        private var tint: Int = Color.parseColor("#F4F4F5")
        private var circleBg: Int = 0
        private var rotated: Boolean = false

        init {
            isClickable = true
            isFocusable = true
            setWillNotDraw(false)
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().cancel()
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().cancel()
                        v.animate().scaleX(1f).scaleY(1f).setDuration(160)
                            .setInterpolator(DecelerateInterpolator(1.6f)).start()
                    }
                }
                false
            }
        }

        fun update(glyph: Int, tint: Int, circleBg: Int, rotated: Boolean = false) {
            this.glyph = glyph
            this.tint = tint
            this.circleBg = circleBg
            this.rotated = rotated
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val circleR = 16f * density

            if (circleBg != 0) {
                fillPaint.color = circleBg
                canvas.drawCircle(cx, cy, circleR, fillPaint)
            }

            val u = 18f * density
            val left = cx - u / 2f
            val top = cy - u / 2f
            val sw = u * 0.10f
            strokePaint.color = tint
            strokePaint.strokeWidth = sw

            canvas.save()
            if (rotated) canvas.rotate(180f, cx, cy)

            when (glyph) {
                GLYPH_CHEVRON -> {
                    path.reset()
                    path.moveTo(left + u * 0.28f, top + u * 0.40f)
                    path.lineTo(left + u * 0.50f, top + u * 0.62f)
                    path.lineTo(left + u * 0.72f, top + u * 0.40f)
                    canvas.drawPath(path, strokePaint)
                }
                GLYPH_STOP -> {
                    fillPaint.color = tint
                    canvas.drawRoundRect(
                        left + u * 0.27f,
                        top + u * 0.27f,
                        left + u * 0.73f,
                        top + u * 0.73f,
                        u * 0.10f,
                        u * 0.10f,
                        fillPaint
                    )
                }
                GLYPH_MIC, GLYPH_MIC_OFF -> {
                    fillPaint.color = tint
                    // 캡슐 (마이크 몸통)
                    canvas.drawRoundRect(
                        left + u * 0.36f,
                        top + u * 0.12f,
                        left + u * 0.64f,
                        top + u * 0.56f,
                        u * 0.14f,
                        u * 0.14f,
                        fillPaint
                    )
                    // 수음 아치
                    canvas.drawArc(
                        left + u * 0.26f,
                        top + u * 0.28f,
                        left + u * 0.74f,
                        top + u * 0.64f,
                        0f,
                        180f,
                        false,
                        strokePaint
                    )
                    // 줄기 + 받침
                    canvas.drawLine(
                        left + u * 0.50f, top + u * 0.64f,
                        left + u * 0.50f, top + u * 0.84f,
                        strokePaint
                    )
                    canvas.drawLine(
                        left + u * 0.36f, top + u * 0.86f,
                        left + u * 0.64f, top + u * 0.86f,
                        strokePaint
                    )
                    if (glyph == GLYPH_MIC_OFF) {
                        strokePaint.strokeWidth = sw * 1.15f
                        canvas.drawLine(
                            left + u * 0.18f, top + u * 0.18f,
                            left + u * 0.82f, top + u * 0.82f,
                            strokePaint
                        )
                    }
                }
            }
            canvas.restore()
        }
    }

    companion object {
        private const val TAG = "SkyOverlay"
        private const val COLOR_GRAY = "#71717A"
        private const val COLOR_RED = "#EF4444"

        private const val GLYPH_CHEVRON = 1
        private const val GLYPH_MIC = 2
        private const val GLYPH_MIC_OFF = 3
        private const val GLYPH_STOP = 4
    }
}
