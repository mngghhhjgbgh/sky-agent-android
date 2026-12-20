package com.skyagent.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.skyagent.app.DialogTurn
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * SYSTEM_ALERT_WINDOW 오버레이 (SkyDive 스타일).
 *  - 다른 앱 위에서도 상태(연결/듣는 중/실행 중)와 실시간 자막(내 말 · AI 답변)을 보여 준다.
 *  - 둥근 알약/글래스모피즘 스타일: 짙은 네이비 반투명 + 스카이블루/민트 포인트, 24dp 라운드.
 *  - 상태가 바뀌면 상태 점(펄스 링 + 팝), 상태 글씨, 자막 박스가 오버슈트 스프링처럼 통통 튄다.
 *  - 마이크 음소거(🎤/🔇), 자막 접기/펼치기(자막▾), 즉시 중지(⏹).
 *  - 별도 터치 불가 커서 오버레이(ClickCursorView)로 tap/tap_text/swipe 위치에
 *    마우스 포인터 + 리플 이펙트를 ~550ms 표시한다.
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
    private var muteButton: TextView? = null
    private var subtitleToggle: TextView? = null
    private var subtitleContainer: LinearLayout? = null
    private var prevUserLine: TextView? = null
    private var prevAgentLine: TextView? = null
    private var userLine: TextView? = null
    private var agentLine: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var muted: Boolean = false

    private var cursorView: ClickCursorView? = null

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
            val maxTextWidth = (context.resources.displayMetrics.widthPixels - dp(44)).coerceAtLeast(dp(170))

            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(7), dp(10), dp(8))
                background = glassBackground(
                    radiusDp = 24f,
                    fillHex = "#D90B1B33",
                    strokeHex = "#5538BDF8",
                    strokeDp = 1.3f
                )
            }

            // ---- 헤더: 상태 점 + 상태 텍스트 + 자막 접기 + 음소거 + 중지
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val d = StatusDotView(context).apply {
                setStatusColor(Color.parseColor("#9CA3AF"), pulsing = false)
            }
            header.addView(d, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(6) })

            val label = TextView(context).apply {
                text = "연결 중…"
                setTextColor(Color.parseColor("#EAF6FF"))
                textSize = 13f
                // bold
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(150)
                letterSpacing = 0.02f
            }
            header.addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4) }
            )

            val toggle = makeChipButton("자막▾", "#BFE9FF", 11f).apply {
                setOnClickListener {
                    subtitlesCollapsed = !subtitlesCollapsed
                    renderSubtitles()
                    bounceSmall(this, 1.15f)
                }
            }
            attachPressBounce(toggle)
            header.addView(toggle)

            val mute = makeChipButton("🎤", "#EAF6FF", 15f).apply {
                setOnClickListener {
                    muted = !muted
                    updateMuteIcon()
                    onToggleMute()
                }
            }
            attachPressBounce(mute)
            header.addView(mute)

            val stop = makeChipButton("⏹", "#FFFFFF", 15f).apply {
                background = pillBackground("#33FB7185", "#66FB7185", 13f)
                setOnClickListener { onStop() }
            }
            attachPressBounce(stop)
            header.addView(stop)

            container.addView(header)

            // ---- 자막 박스: 직전 턴(흐리게) + 현재 턴(내 말 / AI 답변)
            val subtitle = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = glassBackground(
                    radiusDp = 16f,
                    fillHex = "#66061020",
                    strokeHex = "#2238BDF8",
                    strokeDp = 0.8f
                )
                visibility = View.GONE
            }

            val prevUser = makeSubtitleLine(
                color = 0xFF8FA5C4.toInt(),
                sizeSp = 11f,
                maxLines = 1,
                maxWidthPx = maxTextWidth
            )
            val prevAgent = makeSubtitleLine(
                color = 0xFF8FA5C4.toInt(),
                sizeSp = 11f,
                maxLines = 1,
                maxWidthPx = maxTextWidth
            )
            val user = makeSubtitleLine(
                color = 0xFF7DD3FC.toInt(),
                sizeSp = 12f,
                maxLines = 2,
                maxWidthPx = maxTextWidth
            )
            val agent = makeSubtitleLine(
                color = 0xFFE6F1FF.toInt(),
                sizeSp = 13f,
                maxLines = 3,
                maxWidthPx = maxTextWidth
            )
            subtitle.addView(prevUser)
            subtitle.addView(prevAgent)
            subtitle.addView(user)
            subtitle.addView(agent)
            (subtitle.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(6)
            container.addView(
                subtitle,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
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
                            v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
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
                            v.animate().scaleX(1f).scaleY(1f).setDuration(180)
                                .setInterpolator(OvershootInterpolator(1.6f)).start()
                            if (event.action == MotionEvent.ACTION_UP && !moved) v.performClick()
                            return true
                        }
                    }
                    return false
                }
            })

            try {
                // 통통 튀며 등장
                container.alpha = 0f
                container.scaleX = 0.86f
                container.scaleY = 0.86f
                container.translationY = dpf(18f)
                wm.addView(container, lp)
                root = container
                statusDot = d
                statusText = label
                muteButton = mute
                subtitleToggle = toggle
                subtitleContainer = subtitle
                prevUserLine = prevUser
                prevAgentLine = prevAgent
                userLine = user
                agentLine = agent
                params = lp
                updateMuteIcon(silent = true)
                subtitleVisible = false
                renderSubtitles()
                container.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(440)
                    .setInterpolator(OvershootInterpolator(1.5f))
                    .start()
            } catch (t: Throwable) {
                Log.e(TAG, "addView failed", t)
            }

            addCursorOverlayLocked()
        }
    }

    // ---------------------------------------------------------------- 탭/스와이프 커서 이펙트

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

    private fun glassBackground(
        radiusDp: Float,
        fillHex: String,
        strokeHex: String,
        strokeDp: Float
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dpf(radiusDp)
        setColor(Color.parseColor(fillHex))
        setStroke(dp(strokeDp).coerceAtLeast(1), Color.parseColor(strokeHex))
    }

    private fun pillBackground(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable =
        glassBackground(radiusDp, fillHex, strokeHex, 1.0f)

    private fun makeChipButton(text: String, textColorHex: String, sizeSp: Float): TextView {
        val tv = TextView(context)
        tv.text = text
        tv.setTextColor(Color.parseColor(textColorHex))
        tv.textSize = sizeSp
        tv.gravity = Gravity.CENTER
        tv.setPadding(dp(9), dp(4), dp(9), dp(4))
        tv.background = pillBackground("#1F38BDF8", "#3338BDF8", 14f)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.marginStart = dp(4)
        tv.layoutParams = lp
        return tv
    }

    private fun attachPressBounce(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(80).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).setDuration(240)
                        .setInterpolator(OvershootInterpolator(2.4f)).start()
                }
            }
            false
        }
    }

    private fun bounceSmall(view: View?, scale: Float = 1.16f) {
        val v = view ?: return
        v.animate().cancel()
        v.animate().scaleX(scale).scaleY(scale).setDuration(120)
            .setInterpolator(OvershootInterpolator(2.4f))
            .withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(240)
                    .setInterpolator(OvershootInterpolator(2.0f)).start()
            }.start()
    }

    private fun makeSubtitleLine(
        color: Int,
        sizeSp: Float,
        maxLines: Int,
        maxWidthPx: Int
    ): TextView = TextView(context).apply {
        setTextColor(color)
        textSize = sizeSp
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = maxWidthPx
        setLineSpacing(0f, 1.06f)
        visibility = View.GONE
    }

    // ---------------------------------------------------------------- 상태/자막 갱신

    fun updateStatus(text: String, colorHex: String) {
        mainHandler.post {
            val changed = statusText?.text?.toString() != text
            statusText?.text = text
            val color = try {
                Color.parseColor(colorHex)
            } catch (_: Throwable) {
                Color.parseColor("#9CA3AF")
            }
            val pulsing = colorHex != COLOR_GRAY && colorHex != COLOR_RED
            statusDot?.setStatusColor(color, pulsing)
            if (changed && statusText != null) bounceSmall(statusText, 1.09f)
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
        toggle?.text = if (subtitlesCollapsed) "자막▸" else "자막▾"

        val current = turnsSnapshot.lastOrNull()
        val previous = turnsSnapshot.dropLast(1).lastOrNull()

        val curUser = current?.userText?.trim().orEmpty()
        val curAgent = current?.agentText?.trim().orEmpty()
        val prevUser = previous?.userText?.trim().orEmpty()
        val prevAgent = previous?.agentText?.trim().orEmpty()

        val showPrev = !subtitlesCollapsed && (prevUser.isNotEmpty() || prevAgent.isNotEmpty())
        val showCur = !subtitlesCollapsed && (curUser.isNotEmpty() || curAgent.isNotEmpty())

        prevUserLine?.apply {
            text = if (showPrev && prevUser.isNotEmpty()) "나: ${tailTrim(prevUser, 80)}" else ""
            visibility = if (showPrev && prevUser.isNotEmpty()) View.VISIBLE else View.GONE
        }
        prevAgentLine?.apply {
            text = if (showPrev && prevAgent.isNotEmpty()) "AI: ${tailTrim(prevAgent, 80)}" else ""
            visibility = if (showPrev && prevAgent.isNotEmpty()) View.VISIBLE else View.GONE
        }
        userLine?.apply {
            text = if (showCur && curUser.isNotEmpty()) "나: ${tailTrim(curUser, 140)}" else ""
            visibility = if (showCur && curUser.isNotEmpty()) View.VISIBLE else View.GONE
        }
        agentLine?.apply {
            text = if (showCur && curAgent.isNotEmpty()) "AI: ${tailTrim(curAgent, 260)}" else ""
            visibility = if (showCur && curAgent.isNotEmpty()) View.VISIBLE else View.GONE
        }

        val anyVisible = showPrev || showCur
        if (anyVisible) {
            if (!subtitleVisible) {
                subtitleVisible = true
                box.visibility = View.VISIBLE
                box.alpha = 0f
                box.scaleY = 0.8f
                box.pivotY = 0f
                box.animate().alpha(1f).scaleY(1f).setDuration(320)
                    .setInterpolator(OvershootInterpolator(1.8f)).start()
            } else {
                box.visibility = View.VISIBLE
            }
        } else {
            subtitleVisible = false
            box.animate().cancel()
            box.alpha = 1f
            box.scaleY = 1f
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

    private fun updateMuteIcon(silent: Boolean = false) {
        val btn = muteButton ?: return
        val newText = if (muted) "🔇" else "🎤"
        val changed = btn.text?.toString() != newText
        btn.text = newText
        if (!silent && changed) bounceSmall(btn, 1.25f)
        btn.background = if (muted) {
            pillBackground("#33FB923C", "#66FB923C", 14f)
        } else {
            pillBackground("#1F38BDF8", "#3338BDF8", 14f)
        }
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
            subtitleContainer = null
            prevUserLine = null
            prevAgentLine = null
            userLine = null
            agentLine = null
            params = null
            turnsSnapshot = emptyList()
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

    // ---------------------------------------------------------------- 상태 점 (펄스 링 + 팝)

    private inner class StatusDotView(context: Context) : View(context) {

        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private var color: Int = Color.parseColor("#9CA3AF")
        private var pulsing: Boolean = false
        private var pulse: Float = 0f
        private var ringAnimator: ValueAnimator? = null

        fun setStatusColor(newColor: Int, pulsing: Boolean) {
            val changed = color != newColor
            color = newColor
            this.pulsing = pulsing
            if (changed) pop()
            updateRing()
            invalidate()
        }

        private fun pop() {
            animate().cancel()
            scaleX = 1f
            scaleY = 1f
            animate()
                .scaleX(1.45f)
                .scaleY(1.45f)
                .setDuration(130)
                .setInterpolator(OvershootInterpolator(2.6f))
                .withEndAction {
                    animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(300)
                        .setInterpolator(OvershootInterpolator(1.9f))
                        .start()
                }
                .start()
        }

        private fun updateRing() {
            if (pulsing) {
                if (ringAnimator == null) {
                    ringAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 1350L
                        repeatCount = ValueAnimator.INFINITE
                        repeatMode = ValueAnimator.RESTART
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
            val r = 4.4f * density
            if (pulsing) {
                val grow = 1f - (1f - pulse) * (1f - pulse)
                val ringRadius = r + r * 1.7f * grow
                ringPaint.color = color
                ringPaint.alpha = ((1f - pulse) * 150f).toInt().coerceIn(0, 255)
                ringPaint.strokeWidth = 1.5f * density
                canvas.drawCircle(cx, cy, ringRadius, ringPaint)

                glowPaint.color = color
                glowPaint.alpha = ((1f - pulse) * 55f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r * 1.5f, glowPaint)
            }
            dotPaint.color = color
            dotPaint.alpha = 255
            canvas.drawCircle(cx, cy, r, dotPaint)
            // 하이라이트
            dotPaint.color = Color.WHITE
            dotPaint.alpha = 90
            canvas.drawCircle(cx - r * 0.32f, cy - r * 0.32f, r * 0.30f, dotPaint)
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

    companion object {
        private const val TAG = "SkyOverlay"
        private const val COLOR_GRAY = "#9CA3AF"
        private const val COLOR_RED = "#EF4444"
    }
}
