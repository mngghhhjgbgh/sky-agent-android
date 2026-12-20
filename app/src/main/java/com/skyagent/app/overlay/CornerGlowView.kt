package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/**
 * 화면 모서리의 둥근 곡률을 따라 90도 호로 빛나는 코너 글로우 뷰 (v1.0.7).
 *
 * v1.0.6까지는 상·하·좌·우 직선 스트립 4개만 있어 폰 화면의 둥근 모서리에서 글로우 끝이
 * 화면 밖으로 잘려 보였다. v1.0.7은 각 모서리에 [cornerSize]×[cornerSize] 정사각 창을 하나씩 두고
 * (화면 모서리의 둥근 반지름과 같은 크기) 반지름 [cornerSize] 의 90도 호를 그려 스트립과 잇는다.
 *  - 호의 중심은 항상 코너 창에서 화면 중앙 쪽 꼭짓점이고, 글로우 띠의 바깥 경계가 반지름 c 인
 *    원호가 되도록 스트로크를 안쪽(중심 방향)으로 그린다. → 화면 밖(둥근 모서리 바깥)으로 잘리지 않는다.
 *  - 호의 양 끝(12시/3시/6시/9시 접점)은 직선 스트립의 끝과 같은 폭·같은 위치에서 만난다.
 *    (코너 창과 스트립 창 사각형은 1px도 겹치지 않는다)
 *  - 색은 직선 스트립과 같은 화면 전체 기준 그라디언트를 양 끝 접점에서 평가한 2색을 현(chord) 방향으로
 *    잇는다. 직선 스트립과 동일한 4겹 스트로크(바깥 흐림 → 안쪽 선명)를 쓰며, 알파는
 *    [OverlayController] 의 단일 ValueAnimator 가 스트립 4개와 코너 4개에 동시에 적용한다.
 */
class CornerGlowView(context: Context, val corner: Corner) : View(context) {

    enum class Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    private val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
    }
    private val arcRect = RectF()

    /** 호의 첫 접점(시계 방향 시작 쪽)과 둘째 접점 색 — 각각 직선 스트립 끝의 그라디언트 색이다. */
    private var colorStart = GlowPalette.BLUE
    private var colorEnd = GlowPalette.CYAN

    /** 글로우 띠 두께(px) — 직선 스트립 두께와 같다. */
    private var thicknessPx = 14f * density
    private var shader: LinearGradient? = null
    private var cachedW = -1
    private var cachedH = -1
    private var cachedColorStart = 0
    private var cachedColorEnd = 0
    private var drawBroken = false

    init {
        isClickable = false
        isFocusable = false
        alpha = 0.62f
    }

    fun setBandThickness(px: Float) {
        val v = px.coerceAtLeast(1f)
        if (thicknessPx == v) return
        thicknessPx = v
        invalidate()
    }

    fun setCornerColors(startColor: Int, endColor: Int) {
        if (colorStart == startColor && colorEnd == endColor && shader != null) return
        colorStart = startColor
        colorEnd = endColor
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
            cachedH = -1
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
            val c = min(w, h).toFloat()
            // 호를 가로지르는 현(chord) 방향 2색 그라디언트.
            // 시작점(현의 첫 끝) 색 = colorStart, 끝점 색 = colorEnd.
            shader = when (corner) {
                // (0, C)=왼쪽(세로) 접점 colorStart → (C, 0)=위(가로) 접점 colorEnd
                Corner.TOP_LEFT ->
                    LinearGradient(0f, c, c, 0f, colorStart, colorEnd, Shader.TileMode.CLAMP)
                // (0, 0)=위(가로) 접점 colorStart → (C, C)=오른쪽(세로) 접점 colorEnd
                Corner.TOP_RIGHT ->
                    LinearGradient(0f, 0f, c, c, colorStart, colorEnd, Shader.TileMode.CLAMP)
                // (C, C)=아래(가로) 접점 colorStart → (0, 0)=왼쪽(세로) 접점 colorEnd
                Corner.BOTTOM_LEFT ->
                    LinearGradient(c, c, 0f, 0f, colorStart, colorEnd, Shader.TileMode.CLAMP)
                // (C, 0)=오른쪽(세로) 접점 colorStart → (0, C)=아래(가로) 접점 colorEnd
                Corner.BOTTOM_RIGHT ->
                    LinearGradient(c, 0f, 0f, c, colorStart, colorEnd, Shader.TileMode.CLAMP)
            }
            cachedW = w
            cachedH = h
            cachedColorStart = colorStart
            cachedColorEnd = colorEnd
        } catch (t: Throwable) {
            shader = null
            cachedW = -1
            cachedH = -1
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (drawBroken) return
        try {
            drawCornerGlow(canvas)
        } catch (t: Throwable) {
            // onDraw 예외가 메인 스레드로 새어 나가면 프로세스가 죽으므로 글로우만 끈다.
            drawBroken = true
            shader = null
        }
    }

    private fun drawCornerGlow(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (shader == null || w != cachedW || h != cachedH ||
            cachedColorStart != colorStart || cachedColorEnd != colorEnd
        ) {
            rebuildShader()
        }
        val sh = shader ?: return
        val c = min(w, h).toFloat()
        // 호의 중심 = 코너 창에서 화면 중앙 쪽 꼭짓점. 각도는 시계 방향, 3시 = 0°.
        val cx: Float
        val cy: Float
        val startAngle: Float
        when (corner) {
            Corner.TOP_LEFT -> { cx = c; cy = c; startAngle = 180f }      // 9시 → 12시
            Corner.TOP_RIGHT -> { cx = 0f; cy = c; startAngle = 270f }     // 12시 → 3시
            Corner.BOTTOM_RIGHT -> { cx = 0f; cy = 0f; startAngle = 0f }   // 3시 → 6시
            Corner.BOTTOM_LEFT -> { cx = c; cy = 0f; startAngle = 90f }    // 6시 → 9시
        }
        paint.shader = sh
        for (i in GlowPalette.LAYER_FRACS.indices) {
            val stroke = (thicknessPx * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
            // 글로우 띠 바깥 경계가 반지름 c 인 원호가 되도록 호 중심선 반지름 = c - stroke/2.
            val r = (c - stroke / 2f).coerceAtLeast(stroke / 2f)
            arcRect.set(cx - r, cy - r, cx + r, cy + r)
            paint.strokeWidth = stroke
            paint.alpha = (255f * GlowPalette.LAYER_ALPHAS[i]).toInt().coerceIn(0, 255)
            canvas.drawArc(arcRect, startAngle, 90f, false, paint)
        }
    }
}
