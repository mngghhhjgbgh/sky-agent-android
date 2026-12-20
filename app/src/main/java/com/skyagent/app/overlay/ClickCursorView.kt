package com.skyagent.app.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 화면에 상시 떠 있는 마우스 커서 오버레이 뷰 (v1.0.2).
 *
 *  - 세션이 시작되면 커서가 화면 중앙 부근에 계속 표시된다. 평상시에는 은은하게 숨 쉬는(브리딩) 대기 모션.
 *  - moveTo(x, y, ms): 현재 위치에서 목표 지점까지 FastOutSlowIn 이징(약 220ms)으로 미끄러져 이동한다.
 *  - pulseTap(x, y): 커서가 톡 눌리는 바운스 + 원형 리플 2겹. 커서는 그 자리에서 사라지지 않고 계속 남는다.
 *  - startSwipe(x1,y1,x2,y2,ms): 시작점 터치 다운 이펙트 → 끝점까지 실제 드래그하며 궤적 선/꼬리 표시 →
 *    끝점에서 놓기 리플 + 바운스.
 *
 * 이 뷰가 들어 있는 창은 FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL 이고
 * 창 alpha 0.75f(Android 12+ untrusted touch blocking 임계값 0.8 미만)이므로 터치를 가로채지 않는다.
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
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#66000000")
    }

    private val overshoot = OvershootInterpolator(2.4f)
    private val fastOutSlowIn: TimeInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private val swipeInterpolator: TimeInterpolator = LinearInterpolator()

    // --- 커서 위치/상태 -------------------------------------------------------------
    private var curX: Float = 0f
    private var curY: Float = 0f
    private var positioned: Boolean = false

    private var moveAnimator: ValueAnimator? = null
    private var moveLift: Float = 0f

    private var pulseAnimator: ValueAnimator? = null
    private var pulseT: Float = 1f // 1f = 펄스 없음(대기)

    private var breathing: Float = 0f
    private var breathAnimator: ValueAnimator? = null

    private var swipeAnimator: ValueAnimator? = null
    private var swiping: Boolean = false
    private var swipeStartX: Float = 0f
    private var swipeStartY: Float = 0f
    private var swipeEndX: Float = 0f
    private var swipeEndY: Float = 0f
    private var swipeProgress: Float = 0f

    private class Ripple(
        val x: Float,
        val y: Float,
        val startMs: Long,
        val durationMs: Long,
        val startRadiusDp: Float
    )

    private val ripples = ArrayList<Ripple>()
    private var rippleAnimator: ValueAnimator? = null

    init {
        // 터치 불가 오버레이 내부 뷰라 자체 터치 이벤트는 받지 않는다.
        isClickable = false
        isFocusable = false
    }

    // ---------------------------------------------------------------- 공개 API

    /**
     * 커서를 (targetX, targetY)까지 durationMs 동안 FastOutSlowIn 이징으로 부드럽게 이동한다.
     * 도착(또는 이동 취소)하면 onArrived가 메인 스레드에서 한 번 호출된다.
     */
    fun moveTo(targetX: Float, targetY: Float, durationMs: Long, onArrived: (() -> Unit)? = null) {
        cancelMove()
        if (!positioned) {
            curX = targetX
            curY = targetY
            positioned = true
            invalidate()
            onArrived?.invoke()
            return
        }
        val fromX = curX
        val fromY = curY
        val dx = targetX - fromX
        val dy = targetY - fromY
        if (durationMs <= 0L || hypot(dx.toDouble(), dy.toDouble()) < 1.0) {
            curX = targetX
            curY = targetY
            invalidate()
            onArrived?.invoke()
            return
        }

        var arrivalNotified = false
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = durationMs
        a.interpolator = fastOutSlowIn
        a.addUpdateListener {
            val t = it.animatedValue as Float
            curX = fromX + dx * t
            curY = fromY + dy * t
            // 이동 중에는 커서가 살짝 떠오른 느낌
            moveLift = sin((Math.PI * t).toFloat()) * 0.08f
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (moveAnimator === animation) {
                    curX = targetX
                    curY = targetY
                    moveLift = 0f
                    moveAnimator = null
                    invalidate()
                    if (!arrivalNotified) {
                        arrivalNotified = true
                        onArrived?.invoke()
                    }
                }
            }

            override fun onAnimationCancel(animation: Animator) {
                if (!arrivalNotified) {
                    arrivalNotified = true
                    onArrived?.invoke()
                }
            }
        })
        moveAnimator = a
        a.start()
    }

    /**
     * 클릭 순간의 이펙트: 커서가 톡 눌리는 바운스 + 원형 리플 2겹.
     * 커서는 사라지지 않고 그 자리에 계속 남는다.
     */
    fun pulseTap(x: Float, y: Float) {
        cancelMove()
        curX = x
        curY = y
        positioned = true
        moveLift = 0f

        addRipple(x, y, RIPPLE_TAP_MS, startRadiusDp = 6f)
        addRipple(x, y, RIPPLE_TAP_MS, startRadiusDp = 4f, delayMs = 85L)

        cancelPulse()
        pulseT = 0f
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = PULSE_MS
        a.addUpdateListener {
            pulseT = it.animatedValue as Float
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (pulseAnimator === animation) {
                    pulseAnimator = null
                    pulseT = 1f
                    invalidate()
                }
            }
        })
        pulseAnimator = a
        a.start()
        invalidate()
    }

    /**
     * 스와이프: 시작점 터치 다운 이펙트 → durationMs 동안 끝점까지 커서가 실제로 드래그하며
     * 궤적 선/꼬리를 남긴다 → 끝점에서 리플 + 바운스.
     */
    fun startSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        onFinished: (() -> Unit)? = null
    ) {
        cancelSwipe()
        cancelMove()
        curX = x1
        curY = y1
        positioned = true
        moveLift = 0f
        swipeStartX = x1
        swipeStartY = y1
        swipeEndX = x2
        swipeEndY = y2
        swipeProgress = 0f
        swiping = true

        // 시작점 터치 다운 이펙트
        addRipple(x1, y1, RIPPLE_SWIPE_MS, startRadiusDp = 5f)

        val dur = durationMs.coerceIn(80L, 5000L)
        var finished = false
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = dur
        a.interpolator = swipeInterpolator
        a.addUpdateListener {
            val t = it.animatedValue as Float
            swipeProgress = t
            curX = x1 + (x2 - x1) * t
            curY = y1 + (y2 - y1) * t
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (swipeAnimator === animation) {
                    swipeAnimator = null
                    swipeProgress = 1f
                    swiping = false
                    curX = x2
                    curY = y2
                    // 끝점에서 놓기: 리플 + 톡 눌리는 바운스 (커서는 그 자리에 남는다)
                    pulseTap(x2, y2)
                    if (!finished) {
                        finished = true
                        onFinished?.invoke()
                    }
                }
            }

            override fun onAnimationCancel(animation: Animator) {
                if (!finished) {
                    finished = true
                    onFinished?.invoke()
                }
            }
        })
        swipeAnimator = a
        a.start()
        invalidate()
    }

    /** 세션 종료/뷰 제거 시 모든 애니메이션과 이펙트를 정리한다. */
    fun clear() {
        cancelMove()
        cancelPulse()
        cancelSwipe()
        stopRipples()
        ripples.clear()
        swiping = false
        pulseT = 1f
        moveLift = 0f
        invalidate()
    }

    // ---------------------------------------------------------------- 생명주기

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startBreathing()
    }

    override fun onDetachedFromWindow() {
        cancelMove()
        cancelPulse()
        cancelSwipe()
        stopRipples()
        ripples.clear()
        try {
            breathAnimator?.cancel()
        } catch (_: Throwable) {
        }
        breathAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (!positioned) {
            // 초기 위치: 화면 중앙 부근
            curX = w / 2f
            curY = h / 2f
            positioned = true
        } else {
            // 회전 등으로 크기가 바뀌면 화면 안으로 보정
            curX = curX.coerceIn(0f, w.toFloat())
            curY = curY.coerceIn(0f, h.toFloat())
        }
        invalidate()
    }

    // ---------------------------------------------------------------- 애니메이션 제어

    private fun startBreathing() {
        if (breathAnimator != null) return
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = BREATH_MS
        a.repeatCount = ValueAnimator.INFINITE
        a.repeatMode = ValueAnimator.REVERSE
        a.interpolator = AccelerateDecelerateInterpolator()
        a.addUpdateListener {
            breathing = it.animatedValue as Float
            invalidate()
        }
        breathAnimator = a
        a.start()
    }

    private fun cancelMove() {
        val a = moveAnimator
        moveAnimator = null
        // cancel()은 onAnimationCancel → onAnimationEnd 순으로 리스너를 부르므로
        // 이동 완료를 기다리던 쪽(onArrived)이 취소 시에도 한 번 깨어난다.
        try {
            a?.cancel()
        } catch (_: Throwable) {
        }
        moveLift = 0f
    }

    private fun cancelPulse() {
        val a = pulseAnimator
        pulseAnimator = null
        try {
            a?.cancel()
        } catch (_: Throwable) {
        }
    }

    private fun cancelSwipe() {
        val a = swipeAnimator
        swipeAnimator = null
        try {
            a?.cancel()
        } catch (_: Throwable) {
        }
        swiping = false
    }

    private fun addRipple(x: Float, y: Float, durationMs: Long, startRadiusDp: Float, delayMs: Long = 0L) {
        ripples.add(
            Ripple(
                x = x,
                y = y,
                startMs = SystemClock.uptimeMillis() + delayMs,
                durationMs = durationMs,
                startRadiusDp = startRadiusDp
            )
        )
        startRippleTicker()
    }

    private fun startRippleTicker() {
        if (rippleAnimator != null) return
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 50L
        a.repeatCount = ValueAnimator.INFINITE
        a.addUpdateListener {
            val now = SystemClock.uptimeMillis()
            ripples.removeAll { now > it.startMs + it.durationMs }
            if (ripples.isEmpty()) {
                stopRipples()
            }
            invalidate()
        }
        rippleAnimator = a
        a.start()
    }

    private fun stopRipples() {
        val a = rippleAnimator
        rippleAnimator = null
        try {
            a?.cancel()
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 그리기

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!positioned) return
        val now = SystemClock.uptimeMillis()

        if (swiping && swipeProgress > 0f) {
            drawSwipeTrail(canvas)
        }

        drawRipples(canvas, now)

        val scale = (1f + moveLift) * pulseScale() * idleScale()
        val alpha = idleAlpha()
        drawHalo(canvas, curX, curY, scale)
        drawPointer(canvas, curX, curY, scale, alpha)
    }

    /** 대기 중 아주 천천히 숨 쉬는 크기 변화 (0.96 ~ 1.02). */
    private fun idleScale(): Float = 0.96f + 0.06f * breathing

    /** 대기 중 은은한 투명도 (약 0.80 ~ 0.98). */
    private fun idleAlpha(): Float = 0.80f + 0.18f * breathing

    private fun pulseScale(): Float {
        val t = pulseT
        if (t >= 1f) return 1f
        val press = (t / 0.22f).coerceIn(0f, 1f)
        val release = ((t - 0.22f) / 0.78f).coerceIn(0f, 1f)
        return if (release <= 0f) {
            // 톡 눌림 (1.0 → 0.76)
            1f - 0.24f * press
        } else {
            // 통통 튀며 복귀 (0.76 → 오버슈트 → 1.0)
            0.76f + 0.24f * overshoot.getInterpolation(release)
        }
    }

    private fun drawHalo(canvas: Canvas, x: Float, y: Float, scale: Float) {
        val pulseBoost = if (pulseT < 1f) (1f - pulseT) * 26f else 0f
        val radius = dp(15f) * scale * (0.82f + 0.30f * breathing)
        glowPaint.color = SKY
        glowPaint.alpha = (22f + 38f * breathing + pulseBoost).toInt().coerceIn(0, 255)
        canvas.drawCircle(x, y, radius, glowPaint)
    }

    private fun drawRipples(canvas: Canvas, now: Long) {
        for (r in ripples) {
            val t = (now - r.startMs).toFloat() / r.durationMs.toFloat()
            if (t <= 0f || t >= 1f) continue
            val fastOut = 1f - (1f - t) * (1f - t)
            val radius = dp(r.startRadiusDp) + dp(34f) * fastOut
            val alpha = ((1f - t) * 0.80f * 255f).toInt().coerceIn(0, 255)

            fillPaint.style = Paint.Style.FILL
            fillPaint.color = SKY
            fillPaint.alpha = (alpha * 0.24f).toInt().coerceIn(0, 255)
            canvas.drawCircle(r.x, r.y, radius, fillPaint)

            strokePaint.color = SKY
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = dp(2.4f)
            canvas.drawCircle(r.x, r.y, radius, strokePaint)
        }
    }

    private fun drawSwipeTrail(canvas: Canvas) {
        // 이동한 궤적 선
        strokePaint.color = SKY
        strokePaint.alpha = 165
        strokePaint.strokeWidth = dp(2.6f)
        canvas.drawLine(swipeStartX, swipeStartY, curX, curY, strokePaint)

        // 꼬리 점(시작점 쪽으로 갈수록 흐리게)
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = SKY
        val count = 6
        for (i in 1..count) {
            val f = swipeProgress * (1f - i / (count + 1f))
            if (f <= 0.01f) continue
            val x = swipeStartX + (swipeEndX - swipeStartX) * f
            val y = swipeStartY + (swipeEndY - swipeStartY) * f
            fillPaint.alpha = ((120f * (1f - i / (count + 1f)))).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(2.4f), fillPaint)
        }
    }

    private fun drawPointer(canvas: Canvas, x: Float, y: Float, scale: Float, alpha: Float) {
        val unit = dp(1.62f) * scale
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
        shadowPaint.alpha = (70f * alpha).toInt().coerceIn(0, 255)
        canvas.drawPath(pointerPath, shadowPaint)
        canvas.restore()

        // 화이트 본체 + 얇은 다크 스트로크 (어떤 배경 위에서도 또렷하게)
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = Color.WHITE
        fillPaint.alpha = (255f * alpha).toInt().coerceIn(0, 255)
        canvas.drawPath(pointerPath, fillPaint)

        strokePaint.color = POINTER_STROKE
        strokePaint.alpha = ((255f * alpha) * 0.8f).toInt().coerceIn(0, 255)
        strokePaint.strokeWidth = dp(1.4f) * scale
        canvas.drawPath(pointerPath, strokePaint)
    }

    companion object {
        private const val BREATH_MS = 1900L
        private const val PULSE_MS = 360L
        private const val RIPPLE_TAP_MS = 460L
        private const val RIPPLE_SWIPE_MS = 360L
        private val SKY = Color.parseColor("#3B82F6")
        private val POINTER_STROKE = Color.parseColor("#CC09090B")
    }
}
