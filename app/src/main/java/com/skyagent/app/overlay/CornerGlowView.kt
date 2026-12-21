package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.abs
import kotlin.math.min

/**
 * 화면 모서리의 실제 곡률을 따라 물 흐르듯 이어지는 코너 유체 글로우 뷰 (v1.0.8).
 *
 * v1.0.7 은 모든 모서리를 최소 28dp 로 강제해 각진 모서리나 다른 곡률의 폰에서 실제 화면 베젤과
 * 따로 놀았다. v1.0.8 은
 *  - API 31+ `Display.getRoundedCorner(position)` 의 실제 반지름(px)을 모서리별로 그대로 받아
 *    (각진 폰의 0~6dp 곡률은 그 작은 곡률 그대로, 강제 확대 없음) 창 크기는 글로우 두께(16dp) 이상만 유지한다.
 *  - 모서리 창 안에서 "화면 외곽 경계 → 둥근 호 → 다음 변" 을 잇는 [Path] 를 글로우 두께만큼 안쪽으로
 *    인셋해 여러 겹(다단계 알파 감쇠)으로 그린다. → 어떤 모서리 생김새에서도 글로우 띠가 화면 경계를
 *    따라 자연스럽게 감긴다.
 *  - 색은 [GlowPalette.colorAt] 으로 경로 시작·모서리 중앙·끝 접점의 둘레 좌표에서 뽑아 현(chord) 방향
 *    3색 그라디언트로 잇는다. 직선 스트립([EdgeGlowView])과 같은 위상(phase)·같은 팔레트를 써서
 *    테두리를 따라 색이 물결처럼 천천히 흐르고 이음매가 보이지 않는다.
 */
class CornerGlowView(context: Context, val corner: Corner) : View(context) {

    enum class Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    private val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
    }
    private val pathRect = RectF()
    private val paths = Array(GlowPalette.LAYER_FRACS.size) { Path() }

    /** 실제 화면 모서리 반지름(px). 0 이면 각진 모서리. */
    private var radiusPx = 0f
    /** 글로우 띠 두께(px) — 직선 스트립 두께와 같다. */
    private var thicknessPx = 16f * density
    /** 한 색 주기의 길이(px). */
    private var cycleLenPx = 1f
    /** 이 모서리 경로의 시작·중앙·끝 접점의 테두리 둘레 좌표(px). */
    private var pStartPx = 0f
    private var pMidPx = 0f
    private var pEndPx = 0f
    /** 유체 흐름 위상(0..1). */
    private var phase = 0f

    private var shader: Shader? = null
    private var solidColor = GlowPalette.BLUE
    private var cachedW = -1
    private var cachedH = -1
    private var cachedRadius = -1f
    private var cachedThickness = -1f
    private var cachedPhase = Float.NaN
    private var cachedCycle = -1f
    private var cachedPStart = Float.NaN
    private var cachedPMid = Float.NaN
    private var cachedPEnd = Float.NaN
    private var drawBroken = false

    init {
        isClickable = false
        isFocusable = false
        alpha = 0.62f
    }

    /**
     * 모서리 기하를 지정한다.
     *  - radiusPx: 이 모서리의 실제 화면 반지름(px, 0 가능)
     *  - thicknessPx: 글로우 띠 두께(px)
     *  - cycleLenPx: 색 한 주기 길이(px)
     *  - pStartPx / pMidPx / pEndPx: 이 모서리 경로의 시작·중앙·끝 접점의 테두리 둘레 좌표(px)
     */
    fun setGeometry(
        radiusPx: Float,
        thicknessPx: Float,
        cycleLenPx: Float,
        pStartPx: Float,
        pMidPx: Float,
        pEndPx: Float
    ) {
        val r = radiusPx.coerceAtLeast(0f)
        val t = thicknessPx.coerceAtLeast(1f)
        val cycle = cycleLenPx.coerceAtLeast(1f)
        if (this.radiusPx == r && this.thicknessPx == t && this.cycleLenPx == cycle &&
            this.pStartPx == pStartPx && this.pMidPx == pMidPx && this.pEndPx == pEndPx
        ) return
        this.radiusPx = r
        this.thicknessPx = t
        this.cycleLenPx = cycle
        this.pStartPx = pStartPx
        this.pMidPx = pMidPx
        this.pEndPx = pEndPx
        rebuildGeometry()
        rebuildShader()
        invalidate()
    }

    /** 유체 흐름 위상(0..1)을 반영한다. */
    fun setFlowPhase(value: Float) {
        val p = ((value % 1f) + 1f) % 1f
        if (p == phase) return
        phase = p
        rebuildShader()
        invalidate()
    }

    /** 컨트롤러가 계산한 숨쉬기 알파를 그대로 반영한다. (하드웨어 View.alpha 속성만 갱신) */
    fun setGlowAlpha(value: Float) {
        alpha = value.coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        drawBroken = false
        rebuildGeometry()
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
        rebuildGeometry()
        rebuildShader()
        invalidate()
    }

    /** 레이어별 인셋 Path 를 다시 만든다. (창 크기·반지름·두께가 바뀔 때만) */
    private fun rebuildGeometry() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val c = min(w, h).toFloat()
        for (i in GlowPalette.LAYER_FRACS.indices) {
            val stroke = (thicknessPx * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
            buildLayerPath(paths[i], c, radiusPx, stroke / 2f)
        }
        cachedW = w
        cachedH = h
        cachedRadius = radiusPx
        cachedThickness = thicknessPx
    }

    /**
     * 화면 외곽 경계를 [d] 만큼 안쪽으로 인셋한 경로를 만든다.
     * c = 창 크기(px), r = 실제 모서리 반지름(px, 0 가능), d = 스트로크 반폭.
     *  - r > d 면 반지름 (r-d) 의 호로 둥글게,
     *  - r <= d 면(각진 모서리 또는 아주 작은 곡률) 인셋한 위치의 90° 꺾임으로 이어진다.
     */
    private fun buildLayerPath(out: Path, c: Float, r: Float, d: Float) {
        out.reset()
        val R = r - d
        when (corner) {
            Corner.TOP_LEFT -> {
                out.moveTo(c, d)
                if (R > 0.5f) {
                    out.lineTo(r, d)
                    pathRect.set(d, d, 2f * r - d, 2f * r - d)
                    out.arcTo(pathRect, 270f, -90f, false)
                } else {
                    out.lineTo(d, d)
                }
                out.lineTo(d, c)
            }
            Corner.TOP_RIGHT -> {
                out.moveTo(0f, d)
                if (R > 0.5f) {
                    out.lineTo(c - r, d)
                    pathRect.set(c - 2f * r + d, d, c - d, 2f * r - d)
                    out.arcTo(pathRect, 270f, 90f, false)
                } else {
                    out.lineTo(c - d, d)
                }
                out.lineTo(c - d, c)
            }
            Corner.BOTTOM_RIGHT -> {
                out.moveTo(c - d, 0f)
                if (R > 0.5f) {
                    out.lineTo(c - d, c - r)
                    pathRect.set(c - 2f * r + d, c - 2f * r + d, c - d, c - d)
                    out.arcTo(pathRect, 0f, 90f, false)
                } else {
                    out.lineTo(c - d, c - d)
                }
                out.lineTo(0f, c - d)
            }
            Corner.BOTTOM_LEFT -> {
                out.moveTo(c, c - d)
                if (R > 0.5f) {
                    out.lineTo(r, c - d)
                    pathRect.set(d, c - 2f * r + d, 2f * r - d, c - d)
                    out.arcTo(pathRect, 90f, 90f, false)
                } else {
                    out.lineTo(d, c - d)
                }
                out.lineTo(d, 0f)
            }
        }
    }

    /** 경로 시작·중앙·끝 접점의 둘레 색으로 3색 그라디언트를 다시 만든다. */
    private fun rebuildShader() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val c = min(w, h).toFloat()
        val d = (thicknessPx * 0.5f).coerceAtLeast(0.5f)
        val cStart = GlowPalette.colorAt(pStartPx, cycleLenPx, phase)
        val cMid = GlowPalette.colorAt(pMidPx, cycleLenPx, phase)
        val cEnd = GlowPalette.colorAt(pEndPx, cycleLenPx, phase)
        solidColor = cMid

        val r = radiusPx
        var x0 = 0f
        var y0 = 0f
        var x1 = 0f
        var y1 = 0f
        when (corner) {
            Corner.TOP_LEFT -> { x0 = r; y0 = d; x1 = d; y1 = r }
            Corner.TOP_RIGHT -> { x0 = c - r; y0 = d; x1 = c - d; y1 = r }
            Corner.BOTTOM_RIGHT -> { x0 = c - d; y0 = c - r; x1 = c - r; y1 = c - d }
            Corner.BOTTOM_LEFT -> { x0 = r; y0 = c - d; x1 = d; y1 = c - r }
        }
        try {
            shader = if (abs(x1 - x0) + abs(y1 - y0) < 1.5f) {
                null
            } else {
                LinearGradient(
                    x0, y0, x1, y1,
                    intArrayOf(cStart, cMid, cEnd),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        } catch (t: Throwable) {
            shader = null
        }
        cachedPhase = phase
        cachedCycle = cycleLenPx
        cachedPStart = pStartPx
        cachedPMid = pMidPx
        cachedPEnd = pEndPx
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
        if (w != cachedW || h != cachedH || radiusPx != cachedRadius || thicknessPx != cachedThickness) {
            rebuildGeometry()
        }
        if (cachedPhase != phase || cachedCycle != cycleLenPx ||
            cachedPStart != pStartPx || cachedPMid != pMidPx || cachedPEnd != pEndPx
        ) {
            rebuildShader()
        }
        val sh = shader
        if (sh != null) {
            paint.shader = sh
        } else {
            paint.shader = null
            paint.color = solidColor
        }
        for (i in GlowPalette.LAYER_FRACS.indices) {
            paint.alpha = (255f * GlowPalette.LAYER_ALPHAS[i]).toInt().coerceIn(0, 255)
            canvas.drawPath(paths[i], paint)
        }
    }
}
