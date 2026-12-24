package com.skyagent.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.roundToInt

/**
 * v1.2.8-test (code 61): 하단 배지 좌측의 작은 활동 인디케이터(16dp).
 *
 *  - 장식이 아니라 "지금 무엇을 하고 있는지"만 말하는 최소한의 표시(옵시디언 다크 · 단색 · 저대비).
 *  - CONNECTING  : 앰버 점 호흡(1000ms)
 *  - FAILED      : 레드 점 정적
 *  - LISTENING   : 블루 점 호흡(1600ms, alpha 0.5↔1.0)
 *  - THINKING    : 미니 3-dot 순차 alpha(120ms 시차, 900ms 주기)
 *  - EXECUTING   : 블루 점 + 바깥 링이 옅어지며 퍼짐(950ms)
 *  - SPEAKING    : 미니 3-bar 높이 엇박자(550ms)
 */
class ActivityIndicatorView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringRect = RectF()

    private var mode: IndicatorMode = IndicatorMode.LISTENING
    private var animator: ValueAnimator? = null
    private var phase: Float = 0f
    private var attached = false

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    /** 표시 모드 변경. 같은 모드면 아무 일도 하지 않는다. */
    fun setMode(newMode: IndicatorMode) {
        if (mode == newMode) return
        mode = newMode
        updateAnimator()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        updateAnimator()
    }

    override fun onDetachedFromWindow() {
        attached = false
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    private fun isAnimated(m: IndicatorMode): Boolean = m != IndicatorMode.FAILED

    private fun periodMs(): Long = when (mode) {
        IndicatorMode.CONNECTING -> 1000L
        IndicatorMode.LISTENING -> 1600L
        IndicatorMode.THINKING -> 900L
        IndicatorMode.EXECUTING -> 950L
        IndicatorMode.SPEAKING -> 550L
        IndicatorMode.FAILED -> 0L
    }

    private fun updateAnimator() {
        animator?.cancel()
        animator = null
        if (!attached || !isAnimated(mode)) {
            phase = 0f
            return
        }
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = periodMs()
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
        }
        animator = a
        a.start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = dp(16f).roundToInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        when (mode) {
            IndicatorMode.CONNECTING -> drawDot(canvas, cx, cy, COLOR_AMBER, 0.40f + 0.60f * breath(phase))
            IndicatorMode.FAILED -> drawDot(canvas, cx, cy, COLOR_RED, 1f)
            IndicatorMode.LISTENING -> drawDot(canvas, cx, cy, COLOR_BLUE, 0.50f + 0.50f * breath(phase))
            IndicatorMode.THINKING -> drawThreeDots(canvas, cx, cy)
            IndicatorMode.EXECUTING -> drawExecuting(canvas, cx, cy)
            IndicatorMode.SPEAKING -> drawThreeBars(canvas, cx, cy)
        }
    }

    /** 0..1 -> 0..1..0 부드러운 호흡 곡선. */
    private fun breath(p: Float): Float = 0.5f - 0.5f * kotlin.math.cos(2.0 * Math.PI * p).toFloat()

    private fun drawDot(canvas: Canvas, cx: Float, cy: Float, color: Int, alpha: Float) {
        paint.color = Color.argb((alpha.coerceIn(0f, 1f) * 255f).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawCircle(cx, cy, dp(3f), paint)
    }

    private fun drawThreeDots(canvas: Canvas, cx: Float, cy: Float) {
        val dotR = dp(1.5f)
        val gap = dp(5.5f)
        for (i in 0..2) {
            val x = cx + (i - 1) * gap
            // 각 점이 120ms(주기의 약 0.133)씩 늦게 호흡한다.
            val shifted = (phase - i * 0.133f + 1f) % 1f
            val a = 0.30f + 0.65f * breath(shifted)
            paint.color = Color.argb((a * 255f).roundToInt(), Color.red(COLOR_GRAY), Color.green(COLOR_GRAY), Color.blue(COLOR_GRAY))
            canvas.drawCircle(x, cy, dotR, paint)
        }
    }

    private fun drawExecuting(canvas: Canvas, cx: Float, cy: Float) {
        // 바깥 링: 0.35 → 0 으로 옅어지며 퍼진다.
        val ringAlpha = 0.35f * (1f - phase)
        val ringR = dp(5f + 4f * phase)
        paint.color = Color.argb((ringAlpha.coerceIn(0f, 1f) * 255f).roundToInt(), Color.red(COLOR_BLUE_LIGHT), Color.green(COLOR_BLUE_LIGHT), Color.blue(COLOR_BLUE_LIGHT))
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.2f)
        ringRect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
        canvas.drawOval(ringRect, paint)
        paint.style = Paint.Style.FILL
        drawDot(canvas, cx, cy, COLOR_BLUE_LIGHT, 1f)
    }

    private fun drawThreeBars(canvas: Canvas, cx: Float, cy: Float) {
        val barW = dp(2.5f)
        val gap = dp(2f)
        val totalW = barW * 3 + gap * 2
        val startX = cx - totalW / 2f
        val minH = dp(4f)
        val maxH = dp(11f)
        for (i in 0..2) {
            val shifted = (phase + i * 0.22f) % 1f
            val wave = 0.5f - 0.5f * kotlin.math.cos(2.0 * Math.PI * shifted).toFloat()
            val h = minH + (maxH - minH) * wave
            val x = startX + i * (barW + gap)
            paint.color = COLOR_TEXT
            ringRect.set(x, cy - h / 2f, x + barW, cy + h / 2f)
            canvas.drawRoundRect(ringRect, barW / 2f, barW / 2f, paint)
        }
    }

    companion object {
        private val COLOR_BLUE = Color.parseColor("#3B82F6")
        private val COLOR_BLUE_LIGHT = Color.parseColor("#60A5FA")
        private val COLOR_GRAY = Color.parseColor("#A1A1AA")
        private val COLOR_AMBER = Color.parseColor("#F59E0B")
        private val COLOR_RED = Color.parseColor("#EF4444")
        private val COLOR_TEXT = Color.parseColor("#F4F4F5")
    }
}
