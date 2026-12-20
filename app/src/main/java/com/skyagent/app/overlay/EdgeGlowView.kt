package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View

/**
 * 엣지 글로우 공통 팔레트·레이어 정의 (v1.0.7).
 * 직선 스트립([EdgeGlowView])과 모서리 호([CornerGlowView])가 같은 색·같은 4겹 스트로크를 써서
 * 한 바퀴가 균일하게 이어지도록 한다.
 */
internal object GlowPalette {
    val BLUE = Color.parseColor("#3B82F6")
    val CYAN = Color.parseColor("#38BDF8")
    val COLORS = intArrayOf(BLUE, CYAN, BLUE, CYAN, BLUE)
    val POSITIONS = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)

    /** 스트립 두께에 대한 글로우 레이어 비율: 바깥(넓고 흐린) → 안쪽(좁고 선명). */
    val LAYER_FRACS = floatArrayOf(1.0f, 0.72f, 0.44f, 0.20f)
    val LAYER_ALPHAS = floatArrayOf(0.10f, 0.20f, 0.42f, 0.95f)

    /**
     * 화면 한 변 전체 기준 그라디언트의 t(0..1) 위치 색을 보간해 돌려준다.
     * 코너 호의 양 끝 접점 색을 직선 스트립의 그라디언트와 정확히 맞추는 데 쓴다.
     */
    fun colorAt(t: Float): Int {
        val p = t.coerceIn(0f, 1f)
        var i = 0
        while (i < POSITIONS.size - 2 && p > POSITIONS[i + 1]) i++
        val t0 = POSITIONS[i]
        val t1 = POSITIONS[i + 1]
        val f = if (t1 > t0) ((p - t0) / (t1 - t0)).coerceIn(0f, 1f) else 0f
        return blend(COLORS[i], COLORS[i + 1], f)
    }

    private fun blend(c0: Int, c1: Int, f: Float): Int {
        val a = (Color.alpha(c0) + (Color.alpha(c1) - Color.alpha(c0)) * f).toInt()
        val r = (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * f).toInt()
        val g = (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * f).toInt()
        val b = (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * f).toInt()
        return Color.argb(a, r, g, b)
    }
}

/**
 * 얇은 테두리 스트립(두께 14dp) 하나만 담당하는 엣지 글로우 뷰 (v1.0.7).
 *
 * v1.0.6의 "화면 전체 오버레이 창 → 상·하·좌·우 4개의 얇은 테두리 창" 구조를 그대로 유지하되,
 * v1.0.7에서는 스트립 양 끝을 코너 크기만큼 줄여 [CornerGlowView] 4개와 1px도 겹치지 않게 이었다.
 *  - Android 12+ InputDispatcher 의 untrusted touch 차단은 같은 UID 의 터치 경로 위에 겹친
 *    TYPE_APPLICATION_OVERLAY 창들의 "합산 불투명도" (1 - ∏(1 - alpha)) 가 0.8 을 넘으면 터치를 버린다.
 *    이 뷰는 화면 가장자리 14dp 띠 안에서만 존재하고 다른 오버레이 창과 겹치지 않으며,
 *    (접근성 서비스 연결 시에는 TYPE_ACCESSIBILITY_OVERLAY 신뢰 창) 모든 창 alpha 는 0.75 다.
 *  - CPU/GPU 점유를 줄이기 위해 onDraw 는 크기/상태가 바뀔 때만 한 번 그려 디스플레이 리스트에 캐시하고,
 *    숨쉬기/번쩍임 애니메이션은 onDraw 재호출 없이 하드웨어 속성인 View.alpha 만 바꾼다.
 *    (알파 값은 [OverlayController] 의 단일 ValueAnimator 가 8개 글로우 뷰에 동시에 적용한다)
 *  - 그라디언트는 이 스트립 폭이 아니라 "화면 한 변 전체 길이"를 기준으로 계산한다.
 *    그래서 줄어든 스트립 끝의 색이 코너 호의 양 끝 색과 정확히 같아 이음매가 보이지 않는다.
 */
class EdgeGlowView(context: Context, val edge: Edge) : View(context) {

    enum class Edge { TOP, BOTTOM, LEFT, RIGHT }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
    }

    private var shader: LinearGradient? = null
    private var cachedW = -1
    private var cachedSpan = -1
    private var cachedOffset = -1
    private var drawBroken = false

    /** 화면 한 변 전체 길이(px)와, 이 스트립 창이 화면 시작점에서 떨어진 거리(px = 코너 크기). */
    private var spanFullPx = 0
    private var spanOffsetPx = 0

    init {
        // 터치 불가 오버레이 내부 뷰. 터치 이벤트를 받지 않는다.
        isClickable = false
        isFocusable = false
        alpha = 0.62f
    }

    /**
     * 그라디언트 기준을 화면 한 변 전체로 맞춘다.
     * 이 뷰의 로컬 0 이 화면 좌표 [offsetPx] 이므로 전체 길이 [fullSpanPx] 를
     * 로컬 좌표 [-offsetPx, fullSpanPx - offsetPx] 구간에서 평가한다.
     */
    fun setGradientSpan(fullSpanPx: Int, offsetPx: Int) {
        if (spanFullPx == fullSpanPx && spanOffsetPx == offsetPx && shader != null) return
        spanFullPx = fullSpanPx
        spanOffsetPx = offsetPx
        rebuildShader()
        invalidate()
    }

    /** 컨트롤러가 계산한 알파를 그대로 반영한다. (하드웨어 View.alpha 속성만 갱신) */
    fun setGlowAlpha(value: Float) {
        alpha = value.coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        drawBroken = false
        rebuildShader()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) {
            shader = null
            cachedW = -1
            return
        }
        rebuildShader()
        invalidate()
    }

    private fun rebuildShader() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        try {
            val horizontal = edge == Edge.TOP || edge == Edge.BOTTOM
            val full = if (spanFullPx > 0) spanFullPx else if (horizontal) w else h
            val offset = spanOffsetPx.coerceAtLeast(0)
            shader = if (horizontal) {
                LinearGradient(
                    -offset.toFloat(), 0f, (full - offset).toFloat(), 0f,
                    GlowPalette.COLORS, GlowPalette.POSITIONS, Shader.TileMode.CLAMP
                )
            } else {
                LinearGradient(
                    0f, -offset.toFloat(), 0f, (full - offset).toFloat(),
                    GlowPalette.COLORS, GlowPalette.POSITIONS, Shader.TileMode.CLAMP
                )
            }
            cachedW = w
            cachedSpan = full
            cachedOffset = offset
        } catch (t: Throwable) {
            shader = null
            cachedW = -1
        }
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
        if (w <= 0 || h <= 0) return
        if (shader == null || w != cachedW || cachedSpan != spanFullPx || cachedOffset != spanOffsetPx) {
            rebuildShader()
        }
        val sh = shader ?: return
        paint.shader = sh
        val thickness = if (edge == Edge.TOP || edge == Edge.BOTTOM) h.toFloat() else w.toFloat()
        for (i in GlowPalette.LAYER_FRACS.indices) {
            val stroke = (thickness * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
            paint.strokeWidth = stroke
            paint.alpha = (255f * GlowPalette.LAYER_ALPHAS[i]).toInt().coerceIn(0, 255)
            when (edge) {
                Edge.TOP -> canvas.drawLine(0f, stroke / 2f, w.toFloat(), stroke / 2f, paint)
                Edge.BOTTOM -> canvas.drawLine(0f, h - stroke / 2f, w.toFloat(), h - stroke / 2f, paint)
                Edge.LEFT -> canvas.drawLine(stroke / 2f, 0f, stroke / 2f, h.toFloat(), paint)
                Edge.RIGHT -> canvas.drawLine(w - stroke / 2f, 0f, w - stroke / 2f, h.toFloat(), paint)
            }
        }
    }
}
