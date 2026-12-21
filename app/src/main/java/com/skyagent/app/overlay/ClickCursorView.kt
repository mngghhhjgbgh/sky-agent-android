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
import android.graphics.PathMeasure
import android.os.SystemClock
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 커서 크기의 작은 창(64dp × 64dp) 안에서만 그리는 마우스 커서 (v1.0.6).
 *
 * v1.0.5의 "화면 전체(MATCH_PARENT × MATCH_PARENT) 커서 오버레이 창"을 커서 크기 창으로 바꿨다.
 *  - 화면 좌표 이동은 View 를 다시 그리는 대신 WindowManager.updateViewLayout(lp.x, lp.y) 으로 창 자체를 옮긴다.
 *    (onMoveWindow 콜백 → OverlayController 가 처리)
 *  - 화면 중앙 95% 이상 영역에는 오버레이 창이 전혀 없으므로 Android 12+ untrusted touch 차단
 *    (합산 불투명도 0.8 초과 시 터치 폐기)과 삼성 One UI 의 "최적화되어 있지 않습니다 / 터치 지연" 경고가
 *    원천적으로 발생하지 않는다.
 *  - 대기 중 숨쉬기는 onDraw 재호출 없이 View.alpha(하드웨어 속성)만 ValueAnimator 로 바꾼다.
 *  - 탭/스와이프 리플·바운스·꼬리는 64dp 창 안에 들어오도록 크기를 맞췄다. (창 밖으로 그리지 않는다)
 *
 * 이 창은 FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL,
 * alpha 0.75f (또는 TYPE_ACCESSIBILITY_OVERLAY 신뢰 창)이라 터치를 가로채지 않는다.
 */
class ClickCursorView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    /** 창 왼쪽·위 모서리 기준 커서 핫스팟(화살표 끝)의 고정 위치. */
    private val tipX: Float = dp(TIP_X_DP)
    private val tipY: Float = dp(TIP_Y_DP)

    /** 창을 화면 픽셀 (winX, winY)로 옮기라는 콜백. OverlayController 가 updateViewLayout 으로 처리한다. */
    var onMoveWindow: ((Int, Int) -> Unit)? = null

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

    // --- 커서 위치/상태 (화면 픽셀) ------------------------------------------------
    private var curScreenX: Float = 0f
    private var curScreenY: Float = 0f
    private var positioned: Boolean = false

    private var moveAnimator: ValueAnimator? = null

    private var pulseAnimator: ValueAnimator? = null
    private var pulseT: Float = 1f // 1f = 펄스 없음

    private var breathAnimator: ValueAnimator? = null

    private var swipeAnimator: ValueAnimator? = null
    private var swiping: Boolean = false
    private var swipeDirX: Float = 0f
    private var swipeDirY: Float = 0f

    /** v1.2.2: 자유 곡선(Path) 추적 애니메이터 */
    private var pathAnimator: ValueAnimator? = null

    private class Ripple(
        val startMs: Long,
        val durationMs: Long,
        val startRadiusDp: Float
    )

    private val ripples = ArrayList<Ripple>()
    private var rippleAnimator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
    }

    // ---------------------------------------------------------------- 공개 API

    /**
     * 커서를 화면 픽셀 (targetX, targetY)까지 durationMs 동안 부드럽게 이동한다.
     * 도착(또는 이동 취소)하면 onArrived 가 메인 스레드에서 한 번 호출된다.
     * 이동은 창 위치(lp.x / lp.y)만 바꾼다.
     */
    fun moveTo(targetX: Float, targetY: Float, durationMs: Long, onArrived: (() -> Unit)? = null) {
        cancelPathTrace()
        cancelMove()
        if (!positioned) {
            positioned = true
            placeTip(targetX, targetY)
            onArrived?.invoke()
            return
        }
        val fromX = curScreenX
        val fromY = curScreenY
        val dx = targetX - fromX
        val dy = targetY - fromY
        if (durationMs <= 0L || hypot(dx.toDouble(), dy.toDouble()) < 1.0) {
            placeTip(targetX, targetY)
            onArrived?.invoke()
            return
        }

        var arrivalNotified = false
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = durationMs
        a.interpolator = fastOutSlowIn
        a.addUpdateListener {
            val t = it.animatedValue as Float
            // 이동 중에는 창만 옮긴다. (onDraw 재호출 없음)
            placeTip(fromX + dx * t, fromY + dy * t)
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (moveAnimator === animation) {
                    moveAnimator = null
                    placeTip(targetX, targetY)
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

    /** 클릭 순간의 이펙트: 커서가 톡 눌리는 바운스 + 원형 리플 2겹. */
    fun pulseTap(x: Float, y: Float) {
        cancelPathTrace()
        cancelMove()
        positioned = true
        placeTip(x, y)

        addRipple(RIPPLE_TAP_MS, startRadiusDp = 5f)
        addRipple(RIPPLE_TAP_MS, startRadiusDp = 3.5f, delayMs = 85L)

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
     * 스와이프: 시작점 리플 → durationMs 동안 커서 창이 끝점까지 이동(꼬리 점 표시) → 끝점에서 리플 + 바운스.
     * 전체 화면 궤적선은 그리지 않는다. (전체 화면 오버레이 창을 만들지 않기 위해서 — 커서 이동 자체가 궤적이다)
     */
    fun startSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        onFinished: (() -> Unit)? = null
    ) {
        cancelPathTrace()
        cancelSwipe()
        cancelMove()
        positioned = true
        placeTip(x1, y1)
        val dx = x2 - x1
        val dy = y2 - y1
        val len = hypot(dx, dy)
        if (len > 0.5f) {
            swipeDirX = dx / len
            swipeDirY = dy / len
        } else {
            swipeDirX = 0f
            swipeDirY = 0f
        }
        swiping = true

        addRipple(RIPPLE_SWIPE_MS, startRadiusDp = 4.5f)

        val dur = durationMs.coerceIn(80L, 5000L)
        var finished = false
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = dur
        a.interpolator = swipeInterpolator
        a.addUpdateListener {
            val t = it.animatedValue as Float
            placeTip(x1 + dx * t, y1 + dy * t)
            invalidate() // 꼬리 점 (64dp 창 안 소형 다시 그리기)
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (swipeAnimator === animation) {
                    swipeAnimator = null
                    swiping = false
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

    /**
     * v1.2.2: 자유 곡선(Path, 화면 픽셀 좌표)을 따라 커서 창이 durationMs 동안 이동한다.
     * draw_path / draw_shape 의 각 획에 사용한다. 획 진행 방향으로 꼬리 점을 그리고 도착점에서 리플+바운스.
     */
    fun startPathTrace(path: Path, durationMs: Long, onFinished: (() -> Unit)? = null) {
        cancelPathTrace()
        cancelSwipe()
        cancelMove()
        val measure = PathMeasure(path, false)
        val len = measure.length
        positioned = true
        val pos = FloatArray(2)
        val tan = FloatArray(2)
        var finished = false
        fun finish() {
            if (!finished) {
                finished = true
                onFinished?.invoke()
            }
        }
        if (len < 0.5f) {
            measure.getPosTan(0f, pos, tan)
            placeTip(pos[0], pos[1])
            pulseTap(pos[0], pos[1])
            finish()
            return
        }
        measure.getPosTan(0f, pos, tan)
        placeTip(pos[0], pos[1])
        val mag0 = hypot(tan[0].toDouble(), tan[1].toDouble()).toFloat()
        if (mag0 > 1e-3f) {
            swipeDirX = tan[0] / mag0
            swipeDirY = tan[1] / mag0
        }
        swiping = true
        addRipple(RIPPLE_SWIPE_MS, startRadiusDp = 4.5f)
        val dur = durationMs.coerceIn(80L, 30_000L)
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = dur
        a.interpolator = swipeInterpolator
        a.addUpdateListener {
            val t = (it.animatedValue as Float).coerceIn(0f, 1f)
            measure.getPosTan(len * t, pos, tan)
            val mag = hypot(tan[0].toDouble(), tan[1].toDouble()).toFloat()
            if (mag > 1e-3f) {
                swipeDirX = tan[0] / mag
                swipeDirY = tan[1] / mag
            }
            placeTip(pos[0], pos[1])
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (pathAnimator === animation) {
                    pathAnimator = null
                    swiping = false
                    measure.getPosTan(len, pos, null)
                    pulseTap(pos[0], pos[1])
                    finish()
                }
            }

            override fun onAnimationCancel(animation: Animator) {
                finish()
            }
        })
        pathAnimator = a
        a.start()
        invalidate()
    }

    private fun cancelPathTrace() {
        val a = pathAnimator
        pathAnimator = null
        try {
            a?.cancel()
        } catch (_: Throwable) {
        }
    }

    /** 세션 종료/뷰 제거 시 모든 애니메이션과 이펙트를 정리한다. */
    fun clear() {
        cancelPathTrace()
        cancelMove()
        cancelPulse()
        cancelSwipe()
        stopRipples()
        ripples.clear()
        swiping = false
        pulseT = 1f
        invalidate()
    }

    // ---------------------------------------------------------------- 생명주기

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startBreathing()
    }

    override fun onDetachedFromWindow() {
        cancelPathTrace()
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

    // ---------------------------------------------------------------- 애니메이션 제어

    /** 대기 중 숨쉬기: View.alpha 속성만 바꾼다. (onDraw 재호출 없음 → 하드웨어 합성만) */
    private fun startBreathing() {
        if (breathAnimator != null) return
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = BREATH_MS
        a.repeatCount = ValueAnimator.INFINITE
        a.repeatMode = ValueAnimator.REVERSE
        a.interpolator = AccelerateDecelerateInterpolator()
        a.addUpdateListener {
            val b = it.animatedValue as Float
            alpha = 0.82f + 0.18f * b
        }
        breathAnimator = a
        a.start()
    }

    private fun placeTip(screenX: Float, screenY: Float) {
        curScreenX = screenX
        curScreenY = screenY
        onMoveWindow?.invoke(
            (screenX - tipX).roundToInt(),
            (screenY - tipY).roundToInt()
        )
    }

    private fun cancelMove() {
        val a = moveAnimator
        moveAnimator = null
        try {
            a?.cancel()
        } catch (_: Throwable) {
        }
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

    private fun addRipple(durationMs: Long, startRadiusDp: Float, delayMs: Long = 0L) {
        ripples.add(
            Ripple(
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

    // ---------------------------------------------------------------- 그리기 (64dp 창 로컬 좌표)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!positioned) return
        val now = SystemClock.uptimeMillis()

        if (swiping && (swipeDirX != 0f || swipeDirY != 0f)) {
            drawSwipeTail(canvas)
        }

        drawRipples(canvas, now)

        val scale = pulseScale()
        drawHalo(canvas, tipX, tipY, scale)
        drawPointer(canvas, tipX, tipY, scale)
    }

    private fun pulseScale(): Float {
        val t = pulseT
        if (t >= 1f) return 1f
        val press = (t / 0.22f).coerceIn(0f, 1f)
        val release = ((t - 0.22f) / 0.78f).coerceIn(0f, 1f)
        return if (release <= 0f) {
            1f - 0.24f * press
        } else {
            0.76f + 0.24f * overshoot.getInterpolation(release)
        }
    }

    private fun drawHalo(canvas: Canvas, x: Float, y: Float, scale: Float) {
        val pulseBoost = if (pulseT < 1f) (1f - pulseT) * 26f else 0f
        val radius = dp(14f) * scale
        glowPaint.color = SKY
        glowPaint.alpha = (48f + pulseBoost).toInt().coerceIn(0, 255)
        canvas.drawCircle(x, y, radius, glowPaint)
    }

    private fun drawRipples(canvas: Canvas, now: Long) {
        for (r in ripples) {
            val t = (now - r.startMs).toFloat() / r.durationMs.toFloat()
            if (t <= 0f || t >= 1f) continue
            val fastOut = 1f - (1f - t) * (1f - t)
            // 64dp 창 안에 들어오도록 최대 반경을 약 24dp 로 제한한다.
            val radius = dp(r.startRadiusDp) + dp(RIPPLE_MAX_GROW_DP) * fastOut
            val alpha = ((1f - t) * 0.80f * 255f).toInt().coerceIn(0, 255)

            fillPaint.style = Paint.Style.FILL
            fillPaint.color = SKY
            fillPaint.alpha = (alpha * 0.24f).toInt().coerceIn(0, 255)
            canvas.drawCircle(tipX, tipY, radius, fillPaint)

            strokePaint.color = SKY
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = dp(2.2f)
            canvas.drawCircle(tipX, tipY, radius, strokePaint)
        }
    }

    /** 스와이프 중 커서 뒤쪽으로 짧게 남는 꼬리 점 (창 안쪽에만 그린다). */
    private fun drawSwipeTail(canvas: Canvas) {
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = SKY
        val count = 4
        for (i in 1..count) {
            val f = i.toFloat()
            val x = tipX - swipeDirX * dp(4.2f) * f
            val y = tipY - swipeDirY * dp(4.2f) * f
            if (x < dp(2f) || x > width - dp(2f) || y < dp(2f) || y > height - dp(2f)) continue
            fillPaint.alpha = (130f * (1f - f / (count + 1.5f))).toInt().coerceIn(0, 255)
            canvas.drawCircle(x, y, dp(2.2f) * (1f - f / (count + 2f)), fillPaint)
        }
    }

    private fun drawPointer(canvas: Canvas, x: Float, y: Float, scale: Float) {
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
        shadowPaint.alpha = 70
        canvas.drawPath(pointerPath, shadowPaint)
        canvas.restore()

        // 화이트 본체 + 얇은 다크 스트로크
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = Color.WHITE
        fillPaint.alpha = 255
        canvas.drawPath(pointerPath, fillPaint)

        strokePaint.color = POINTER_STROKE
        strokePaint.alpha = 204
        strokePaint.strokeWidth = dp(1.4f) * scale
        canvas.drawPath(pointerPath, strokePaint)
    }

    companion object {
        const val WINDOW_DP = 64f
        /** 창 안에서 커서 핫스팟(화살표 끝)의 위치. 화살표(오른쪽 22dp·아래 33dp)와 리플(반경 24dp)이 모두 창 안에 들어온다. */
        const val TIP_X_DP = 24f
        const val TIP_Y_DP = 26f
        private const val RIPPLE_MAX_GROW_DP = 17f
        private const val BREATH_MS = 1900L
        private const val PULSE_MS = 360L
        private const val RIPPLE_TAP_MS = 460L
        private const val RIPPLE_SWIPE_MS = 360L
        private val SKY = Color.parseColor("#3B82F6")
        private val POINTER_STROKE = Color.parseColor("#CC09090B")
    }
}
