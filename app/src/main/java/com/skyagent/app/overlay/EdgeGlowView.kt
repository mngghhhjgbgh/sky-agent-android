package com.skyagent.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import kotlin.math.max

/**
 * 얇은 테두리 스트립(두께 14dp) 하나만 담당하는 엣지 글로우 뷰 (v1.0.6).
 *
 * v1.0.5의 "화면 전체(MATCH_PARENT × MATCH_PARENT) 오버레이 창"을 상·하·좌·우 4개의 얇은 테두리 창으로 분리했다.
 *  - Android 12+ InputDispatcher 의 untrusted touch 차단은 같은 UID 의 터치 경로 위에 겹친
 *    TYPE_APPLICATION_OVERLAY 창들의 "합산 불투명도" (1 - ∏(1 - alpha)) 가 0.8 을 넘으면 터치를 버린다.
 *    v1.0.5는 화면 전체를 덮는 창 두 개(엣지 글로우 0.75 + 커서 0.75)가 모든 터치 지점에서 겹쳐
 *    1 - 0.25*0.25 = 0.9375 > 0.8 이었기 때문에 초록색 코드(alpha 0.75)와 무관하게 화면 전체 클릭이 먹통이 됐고,
 *    삼성 One UI 는 이때 "최신 버전의 안드로이드에 최적화되어 있지 않습니다 / 화면 터치가 지연되거나 인식되지
 *    않을 수 있습니다" 시스템 경고를 띄운다.
 *  - 이제 이 뷰는 화면 가장자리 14dp 띠 안에서만 존재한다. 화면 중앙 95% 이상에는 오버레이 창 자체가 없다.
 *  - CPU/GPU 점유를 없애기 위해 onDraw 는 크기/상태가 바뀔 때만 한 번 그려서 디스플레이 리스트에 캐시하고,
 *    숨쉬기/번쩍임 애니메이션은 onDraw 를 매 프레임 다시 부르지 않고 하드웨어 가속 속성인 View.alpha 만
 *    ValueAnimator 로 바꾼다. (매 프레임 SweepGradient 5겹 스트로크 전체 화면 재드로우 → 완전 제거)
 */
class EdgeGlowView(context: Context, private val edge: Edge) : View(context) {

    enum class Edge { TOP, BOTTOM, LEFT, RIGHT }

    private val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
    }

    private var shader: LinearGradient? = null
    private var cachedW = 0
    private var cachedH = 0
    private var drawBroken = false

    /** 바깥(넓고 흐린) → 안쪽(좁고 선명한) 글로우 레이어. 두께는 스트립 두께에 대한 비율. */
    private val layerFracs = floatArrayOf(1.0f, 0.72f, 0.44f, 0.20f)
    private val layerAlphas = floatArrayOf(0.10f, 0.20f, 0.42f, 0.95f)

    private var active = false
    private var breath = 0.5f
    private var flash = 0f
    private var breathAnimator: ValueAnimator? = null
    private var flashAnimator: ValueAnimator? = null

    init {
        // 터치 불가 오버레이 내부 뷰. 터치 이벤트를 받지 않는다.
        isClickable = false
        isFocusable = false
        // 화면 갱신은 onDraw 재호출 없이 View.alpha(하드웨어 속성)로만 한다.
        alpha = if (active) 1f else 0.62f
    }

    fun setActive(active: Boolean) {
        if (this.active == active && breathAnimator != null) return
        this.active = active
        if (isAttachedToWindow) startBreathing() else applyAlpha()
    }

    /** 툴 실행·클릭·스와이프 순간 짧게 더 밝게 번쩍인다. (View.alpha 속성만 갱신) */
    fun pulse(strength: Float = 1f) {
        flashAnimator?.cancel()
        val start = max(flash, strength.coerceIn(0f, 1f))
        val a = ValueAnimator.ofFloat(start, 0f).apply {
            duration = PULSE_MS
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener {
                flash = it.animatedValue as Float
                applyAlpha()
            }
        }
        flashAnimator = a
        a.start()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        drawBroken = false
        startBreathing()
        applyAlpha()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        breathAnimator?.cancel()
        breathAnimator = null
        flashAnimator?.cancel()
        flashAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) {
            shader = null
            cachedW = 0
            cachedH = 0
            return
        }
        try {
            val colors = intArrayOf(BLUE, CYAN, BLUE, CYAN, BLUE)
            val positions = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
            shader = when (edge) {
                Edge.TOP, Edge.BOTTOM -> LinearGradient(
                    0f, 0f, w.toFloat(), 0f, colors, positions, Shader.TileMode.CLAMP
                )
                Edge.LEFT, Edge.RIGHT -> LinearGradient(
                    0f, 0f, 0f, h.toFloat(), colors, positions, Shader.TileMode.CLAMP
                )
            }
            cachedW = w
            cachedH = h
        } catch (t: Throwable) {
            shader = null
            cachedW = 0
            cachedH = 0
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (drawBroken) return
        try {
            drawStaticGlow(canvas)
        } catch (t: Throwable) {
            // onDraw 예외가 메인 스레드로 새어 나가면 프로세스가 죽으므로 글로우만 끈다.
            drawBroken = true
            shader = null
        }
        // postInvalidateOnAnimation() 없음 — 애니메이션은 View.alpha 로만 처리한다.
    }

    /** 정적 글로우 1회 렌더링. (View.alpha 애니메이션은 이 디스플레이 리스트를 그대로 재합성만 한다) */
    private fun drawStaticGlow(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0 || w != cachedW || h != cachedH) return
        val sh = shader ?: return
        paint.shader = sh
        val thickness = if (edge == Edge.TOP || edge == Edge.BOTTOM) h.toFloat() else w.toFloat()
        for (i in layerFracs.indices) {
            val stroke = (thickness * layerFracs[i]).coerceAtLeast(1f)
            paint.strokeWidth = stroke
            paint.alpha = (255f * layerAlphas[i]).toInt().coerceIn(0, 255)
            when (edge) {
                Edge.TOP -> canvas.drawLine(0f, stroke / 2f, w.toFloat(), stroke / 2f, paint)
                Edge.BOTTOM -> canvas.drawLine(0f, h - stroke / 2f, w.toFloat(), h - stroke / 2f, paint)
                Edge.LEFT -> canvas.drawLine(stroke / 2f, 0f, stroke / 2f, h.toFloat(), paint)
                Edge.RIGHT -> canvas.drawLine(w - stroke / 2f, 0f, w - stroke / 2f, h.toFloat(), paint)
            }
        }
    }

    /** 숨쉬기: IDLE 3.6초 / ACTIVE 1.05초 주기. ValueAnimator 는 View.alpha 속성만 바꾼다. */
    private fun startBreathing() {
        breathAnimator?.cancel()
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (active) ACTIVE_PERIOD_MS else IDLE_PERIOD_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                breath = it.animatedValue as Float
                applyAlpha()
            }
        }
        breathAnimator = a
        a.start()
    }

    private fun applyAlpha() {
        val lo = if (active) 0.66f else 0.46f
        val hi = if (active) 1.0f else 0.80f
        alpha = (lo + (hi - lo) * breath + flash * 0.22f).coerceIn(0f, 1f)
    }

    companion object {
        private const val IDLE_PERIOD_MS = 3600L
        private const val ACTIVE_PERIOD_MS = 1050L
        private const val PULSE_MS = 680L
        private val BLUE = Color.parseColor("#3B82F6")
        private val CYAN = Color.parseColor("#38BDF8")
    }
}
