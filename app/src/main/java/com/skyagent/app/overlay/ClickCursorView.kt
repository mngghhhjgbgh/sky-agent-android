package com.skyagent.app.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * 에이전트가 tap / tap_text / swipe 를 실행할 때 실제 화면 좌표 위에
 * 마우스 포인터(화이트 + 스카이블루 테두리)와 통통 튀는 원형 리플 이펙트를 그리는 투명 오버레이 뷰.
 *
 *  - tap: (x, y)에서 약 550ms 동안 리플 2겹 + 포인터 팝(오버슈트) 후 페이드아웃
 *  - swipe: 시작점에서 끝점까지 손가락 이동 속도에 맞춰 포인터가 부드럽게 이동하고
 *           시작·끝 지점에 리플, 이동 경로에 작은 꼬리 점을 표시
 *
 * 이 뷰가 들어 있는 창은 FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE 이므로 터치를 가로채지 않는다.
 */
class ClickCursorView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val pointerPath = Path()
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#66000000")
    }

    private val overshoot = OvershootInterpolator(2.2f)
    private val moveInterpolator = AccelerateDecelerateInterpolator()

    private var mode: Int = MODE_NONE
    private var progress: Float = 0f
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var endX: Float = 0f
    private var endY: Float = 0f
    private var totalMs: Long = TAP_TOTAL_MS
    private var moveMs: Long = 300L
    private var animator: ValueAnimator? = null

    /** (x, y) 화면 픽셀 좌표를 약 550ms 동안 탭 이펙트로 표시한다. */
    fun playTap(x: Float, y: Float) {
        cancelAnimator()
        mode = MODE_TAP
        startX = x
        startY = y
        endX = x
        endY = y
        totalMs = TAP_TOTAL_MS
        progress = 0f
        invalidate()
        startAnimator()
    }

    /** (x1,y1) → (x2,y2) 스와이프를 durationMs 동안 포인터 이동 + 리플로 표시한다. */
    fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        cancelAnimator()
        mode = MODE_SWIPE
        startX = x1
        startY = y1
        endX = x2
        endY = y2
        moveMs = durationMs.coerceIn(120L, 4000L)
        totalMs = maxOf(SWIPE_MIN_TOTAL_MS, moveMs + SWIPE_TAIL_MS)
        progress = 0f
        invalidate()
        startAnimator()
    }

    fun clear() {
        cancelAnimator()
        mode = MODE_NONE
        progress = 0f
        invalidate()
    }

    private fun startAnimator() {
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = totalMs
        a.addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator === animation) {
                    mode = MODE_NONE
                    progress = 0f
                    animator = null
                    invalidate()
                }
            }
        })
        animator = a
        a.start()
    }

    private fun cancelAnimator() {
        try {
            animator?.cancel()
        } catch (_: Throwable) {
        }
        animator = null
    }

    override fun onDetachedFromWindow() {
        cancelAnimator()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        when (mode) {
            MODE_TAP -> drawTap(canvas)
            MODE_SWIPE -> drawSwipe(canvas)
        }
    }

    private fun drawTap(canvas: Canvas) {
        val p = progress.coerceIn(0f, 1f)
        val elapsed = p * totalMs

        // 2겹 리플 (살짝 시간차를 두고 퍼져 나간다)
        drawRipple(canvas, startX, startY, elapsed, RIPPLE_MS, 8f, 0f)
        drawRipple(canvas, startX, startY, elapsed - 90f, RIPPLE_MS, 5f, 0f)

        // 포인터 팝(오버슈트) + 끝부분 페이드아웃
        val appear = (elapsed / 170f).coerceIn(0f, 1f)
        val bounce = 0.55f + 0.45f * overshoot.getInterpolation(appear)
        val fadeStart = totalMs - 150f
        val alpha = if (elapsed > fadeStart) ((totalMs - elapsed) / 150f).coerceIn(0f, 1f) else 1f
        drawPointer(canvas, startX, startY, bounce, alpha)
    }

    private fun drawSwipe(canvas: Canvas) {
        val p = progress.coerceIn(0f, 1f)
        val elapsed = p * totalMs
        val moveT = (elapsed / moveMs.toFloat()).coerceIn(0f, 1f)
        val eased = moveInterpolator.getInterpolation(moveT)
        val cx = startX + (endX - startX) * eased
        val cy = startY + (endY - startY) * eased

        drawRipple(canvas, startX, startY, elapsed, RIPPLE_MS, 6f, 0f)
        drawTrail(canvas, eased, elapsed)

        val afterMove = elapsed - moveMs
        if (afterMove > 0f) {
            drawRipple(canvas, endX, endY, afterMove, RIPPLE_MS, 8f, 0f)
        }

        val appear = (elapsed / 140f).coerceIn(0f, 1f)
        val bounce = 0.60f + 0.40f * overshoot.getInterpolation(appear)
        val fadeStart = totalMs - 160f
        val alpha = if (elapsed > fadeStart) ((totalMs - elapsed) / 160f).coerceIn(0f, 1f) else 1f
        drawPointer(canvas, cx, cy, bounce, alpha)
    }

    private fun drawTrail(canvas: Canvas, eased: Float, elapsed: Float) {
        val remaining = (1f - (elapsed / (moveMs + 1f)).coerceIn(0f, 1f))
        val count = 5
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = SKY
        for (i in 1..count) {
            val f = (eased * i / (count + 1)).coerceIn(0f, 1f)
            if (f <= 0.001f) continue
            val x = startX + (endX - startX) * f
            val y = startY + (endY - startY) * f
            fillPaint.alpha = ((30f + 120f * remaining) * (i.toFloat() / count)).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(2.4f), fillPaint)
        }
    }

    private fun drawRipple(
        canvas: Canvas,
        x: Float,
        y: Float,
        elapsed: Float,
        durationMs: Float,
        startRadiusDp: Float,
        delayMs: Float
    ) {
        val t = (elapsed - delayMs) / durationMs
        if (t <= 0f || t >= 1f) return
        val fastOut = 1f - (1f - t) * (1f - t)
        val radius = dp(startRadiusDp) + dp(36f) * fastOut
        val alpha = ((1f - t) * 0.78f * 255f).toInt().coerceIn(0, 255)

        fillPaint.style = Paint.Style.FILL
        fillPaint.color = SKY
        fillPaint.alpha = (alpha * 0.26f).toInt().coerceIn(0, 255)
        canvas.drawCircle(x, y, radius, fillPaint)

        strokePaint.color = SKY
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.4f)
        canvas.drawCircle(x, y, radius, strokePaint)
    }

    private fun drawPointer(canvas: Canvas, x: Float, y: Float, scale: Float, alpha: Float) {
        val unit = dp(1.55f) * scale
        pointerPath.reset()
        pointerPath.moveTo(x, y)
        pointerPath.lineTo(x, y + 17.2f * unit)
        pointerPath.lineTo(x + 4.5f * unit, y + 13.4f * unit)
        pointerPath.lineTo(x + 7.4f * unit, y + 20.0f * unit)
        pointerPath.lineTo(x + 10.4f * unit, y + 18.7f * unit)
        pointerPath.lineTo(x + 7.5f * unit, y + 12.2f * unit)
        pointerPath.lineTo(x + 13.4f * unit, y + 12.2f * unit)
        pointerPath.close()

        // 그림자
        canvas.save()
        canvas.translate(dp(1.6f) * scale, dp(2.4f) * scale)
        shadowPaint.alpha = (95f * alpha).toInt().coerceIn(0, 255)
        canvas.drawPath(pointerPath, shadowPaint)
        canvas.restore()

        // 화이트 본체 + 스카이블루 테두리
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = Color.WHITE
        fillPaint.alpha = (255f * alpha).toInt().coerceIn(0, 255)
        canvas.drawPath(pointerPath, fillPaint)

        strokePaint.color = SKY
        strokePaint.alpha = (255f * alpha).toInt().coerceIn(0, 255)
        strokePaint.strokeWidth = dp(1.7f) * scale
        canvas.drawPath(pointerPath, strokePaint)
    }

    companion object {
        private const val MODE_NONE = 0
        private const val MODE_TAP = 1
        private const val MODE_SWIPE = 2
        private const val TAP_TOTAL_MS = 550L
        private const val RIPPLE_MS = 420f
        private const val SWIPE_TAIL_MS = 260L
        private const val SWIPE_MIN_TOTAL_MS = 550L
        private val SKY = Color.parseColor("#38BDF8")
    }
}
