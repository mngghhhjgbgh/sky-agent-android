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
 * 화면 모서리의 실제 곡률을 따라 물 흐르듯 이어지는 코너 유체 글로우 뷰 (v1.0.13).
 *
 * v1.0.8 은 API 31+ `Display.getRoundedCorner(position)` 의 반지름만 받아 코너 원의 중심을 항상
 * (radius, radius) 로 가정하고, 글로우의 바깥 경계를 화면 물리 경계에 그대로 붙여 그렸다.
 * 그래서 기기에 따라
 *  - 코너 원의 실제 중심(API 의 `RoundedCorner.getCenter()`)이 다르거나,
 *  - 베젤·디스플레이 라운드 마스크가 글로우 바깥 선을 먹어 모서리가 잘리거나,
 *  - 반지름이 아주 작거나 0 인 각진 모서리에서 90° 호와 직각 꺾임이 어긋났다.
 *
 * v1.0.13 은
 *  - **각 레이어 스트로크 두께를 실제로 지정한다.** v1.0.8~v1.0.12 는 `paint.strokeWidth` 를 한 번도
 *    지정하지 않아 기본값 0(1px 헤어라인)으로 그려졌다. 그래서 모서리만 두께 없이 가느다란 선으로 보이고
 *    스트립의 두꺼운 글로우 띠와 이어지지 않아 "모서리가 잘려 있다"처럼 보였다.
 *  - 모서리 원의 중심을 [setGeometry] 로 함께 받아 그 중심·반지름 그대로 호를 그린다.
 *  - 글로우 바깥 경계를 화면 물리 경계에서 [insetPx] 만큼 안쪽으로 인셋한다. (호의 바깥 경계 반지름 =
 *    `max(0, cornerRadius - insetPx)`) → 물리 라운드 경계 안쪽에 딱 붙어 돌아가며 잘리지 않는다.
 *    직선 스트립([EdgeGlowView])도 같은 [insetPx] 만큼 안쪽에서 시작하므로 두께·깊이가 1px 도 어긋나지 않는다.
 *  - 반지름이 인셋 두께보다 작아 호가 성립하지 않으면 인셋한 위치의 깔끔한 직각(L자) 꺾임으로 잇는다.
 *    (반지름 0 인 각진 모서리도 동일)
 *  - API 34+ 에서 시스템이 실제 디스플레이 모양 경로(`WindowInsets.getDisplayShape()`)를 제공하면
 *    [setDisplayShapePath] 로 받아, 원 근사 대신 그 곡선을 그대로 따라 안쪽으로만 그린다.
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
    /** 모서리 원의 중심(뷰 로컬 좌표, px). radiusPx > 0 일 때 사용. */
    private var centerXPx = 0f
    private var centerYPx = 0f
    /** 글로우 띠 두께(px) — 직선 스트립 두께와 같다. */
    private var thicknessPx = 16f * density
    /** 글로우 바깥 경계를 화면 물리 경계에서 안쪽으로 띄우는 여유(px). */
    private var insetPx = 0f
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
    private var cachedInset = -1f
    private var cachedCenterX = Float.NaN
    private var cachedCenterY = Float.NaN
    private var cachedPhase = Float.NaN
    private var cachedCycle = -1f
    private var cachedPStart = Float.NaN
    private var cachedPMid = Float.NaN
    private var cachedPEnd = Float.NaN
    private var drawBroken = false

    /** API 34+ DisplayShape 경로(뷰 로컬 좌표). 검증된 경우에만 설정된다. */
    private var shapePath: Path? = null

    init {
        isClickable = false
        isFocusable = false
        alpha = 0.62f
    }

    /**
     * 모서리 기하를 지정한다.
     *  - radiusPx: 이 모서리의 실제 화면 반지름(px, 0 가능)
     *  - centerXPx / centerYPx: 모서리 원 중심의 뷰 로컬 좌표(px)
     *  - thicknessPx: 글로우 띠 두께(px)
     *  - insetPx: 글로우 바깥 경계를 화면 물리 경계에서 안쪽으로 띄우는 여유(px)
     *  - cycleLenPx: 색 한 주기 길이(px)
     *  - pStartPx / pMidPx / pEndPx: 이 모서리 경로의 시작·중앙·끝 접점의 테두리 둘레 좌표(px)
     */
    fun setGeometry(
        radiusPx: Float,
        centerXPx: Float,
        centerYPx: Float,
        thicknessPx: Float,
        insetPx: Float,
        cycleLenPx: Float,
        pStartPx: Float,
        pMidPx: Float,
        pEndPx: Float
    ) {
        val r = radiusPx.coerceAtLeast(0f)
        val t = thicknessPx.coerceAtLeast(1f)
        val inset = insetPx.coerceAtLeast(0f)
        val cycle = cycleLenPx.coerceAtLeast(1f)
        if (this.radiusPx == r && this.centerXPx == centerXPx && this.centerYPx == centerYPx &&
            this.thicknessPx == t && this.insetPx == inset && this.cycleLenPx == cycle &&
            this.pStartPx == pStartPx && this.pMidPx == pMidPx && this.pEndPx == pEndPx
        ) return
        this.radiusPx = r
        this.centerXPx = centerXPx
        this.centerYPx = centerYPx
        this.thicknessPx = t
        this.insetPx = inset
        this.cycleLenPx = cycle
        this.pStartPx = pStartPx
        this.pMidPx = pMidPx
        this.pEndPx = pEndPx
        rebuildGeometry()
        rebuildShader()
        invalidate()
    }

    /**
     * API 34+ 디스플레이 모양 경로(뷰 로컬 좌표)를 지정한다. null 이면 원 근사 방식으로 그린다.
     * 경로는 호출자가 "디스플레이 전체 외곽선이고 이 모서리가 직각이 아님"을 검증한 것만 넘긴다.
     */
    fun setDisplayShapePath(path: Path?) {
        if (path == null) {
            if (shapePath != null) {
                shapePath = null
                invalidate()
            }
            return
        }
        val copy = try {
            Path(path)
        } catch (_: Throwable) {
            null
        } ?: return
        shapePath = copy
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

    /** 레이어별 인셋 Path 를 다시 만든다. (창 크기·반지름·두께·여유가 바뀔 때만) */
    private fun rebuildGeometry() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val c = min(w, h).toFloat()
        for (i in GlowPalette.LAYER_FRACS.indices) {
            val stroke = (thicknessPx * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
            // 각 레이어의 중심선 깊이 = 안쪽 여유 + 스트로크 반폭
            // → 모든 레이어의 바깥 경계가 화면 경계에서 insetPx 만큼 안쪽에 놓인다.
            val depth = insetPx + stroke / 2f
            buildLayerPath(paths[i], c, radiusPx, centerXPx, centerYPx, depth)
        }
        cachedW = w
        cachedH = h
        cachedRadius = radiusPx
        cachedThickness = thicknessPx
        cachedInset = insetPx
        cachedCenterX = centerXPx
        cachedCenterY = centerYPx
    }

    /**
     * 화면 모서리 경계를 [d] 만큼 안쪽으로 인셋한 경로를 만든다.
     * c = 창 크기(px), r = 실제 모서리 반지름(px, 0 가능), (cx, cy) = 모서리 원 중심(창 로컬 좌표),
     * d = 이 레이어 중심선의 깊이(인셋 + 스트로크 반폭).
     *  - r > d 이면 반지름 (r - d) 의 동심 호로 둥글게,
     *  - r <= d 이면(각진 모서리 또는 아주 작은 곡률) 인셋한 위치의 90° 꺾임으로 이어진다.
     */
    private fun buildLayerPath(out: Path, c: Float, r: Float, cx: Float, cy: Float, d: Float) {
        out.reset()
        val R = r - d
        if (R > 0.5f) {
            pathRect.set(cx - R, cy - R, cx + R, cy + R)
            when (corner) {
                Corner.TOP_LEFT -> {
                    out.moveTo(c, cy - R)
                    out.lineTo(cx, cy - R)
                    out.arcTo(pathRect, 270f, -90f, false)
                    out.lineTo(cx - R, c)
                }
                Corner.TOP_RIGHT -> {
                    out.moveTo(0f, cy - R)
                    out.lineTo(cx, cy - R)
                    out.arcTo(pathRect, 270f, 90f, false)
                    out.lineTo(cx + R, c)
                }
                Corner.BOTTOM_RIGHT -> {
                    out.moveTo(cx + R, 0f)
                    out.lineTo(cx + R, cy)
                    out.arcTo(pathRect, 0f, 90f, false)
                    out.lineTo(0f, cy + R)
                }
                Corner.BOTTOM_LEFT -> {
                    out.moveTo(c, cy + R)
                    out.lineTo(cx, cy + R)
                    out.arcTo(pathRect, 90f, 90f, false)
                    out.lineTo(cx - R, 0f)
                }
            }
        } else {
            when (corner) {
                Corner.TOP_LEFT -> {
                    out.moveTo(c, d)
                    out.lineTo(d, d)
                    out.lineTo(d, c)
                }
                Corner.TOP_RIGHT -> {
                    out.moveTo(0f, d)
                    out.lineTo(c - d, d)
                    out.lineTo(c - d, c)
                }
                Corner.BOTTOM_RIGHT -> {
                    out.moveTo(c - d, 0f)
                    out.lineTo(c - d, c - d)
                    out.lineTo(0f, c - d)
                }
                Corner.BOTTOM_LEFT -> {
                    out.moveTo(c, c - d)
                    out.lineTo(d, c - d)
                    out.lineTo(d, 0f)
                }
            }
        }
    }

    /** 경로 시작·중앙·끝 접점의 둘레 색으로 3색 그라디언트를 다시 만든다. */
    private fun rebuildShader() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val c = min(w, h).toFloat()
        // 가장 바깥 레이어(두께 전체)의 중심선 깊이
        val d0 = insetPx + thicknessPx * 0.5f
        val cStart = GlowPalette.colorAt(pStartPx, cycleLenPx, phase)
        val cMid = GlowPalette.colorAt(pMidPx, cycleLenPx, phase)
        val cEnd = GlowPalette.colorAt(pEndPx, cycleLenPx, phase)
        solidColor = cMid

        val r = radiusPx
        val R0 = r - d0
        var x0 = 0f
        var y0 = 0f
        var x1 = 0f
        var y1 = 0f
        if (R0 > 0.5f) {
            // 호의 시작 접점(둘레 pStart) → 호의 끝 접점(둘레 pEnd) 을 잇는 현(chord)
            when (corner) {
                Corner.TOP_LEFT -> {
                    x0 = centerXPx; y0 = centerYPx - R0
                    x1 = centerXPx - R0; y1 = centerYPx
                }
                Corner.TOP_RIGHT -> {
                    x0 = centerXPx; y0 = centerYPx - R0
                    x1 = centerXPx + R0; y1 = centerYPx
                }
                Corner.BOTTOM_RIGHT -> {
                    x0 = centerXPx + R0; y0 = centerYPx
                    x1 = centerXPx; y1 = centerYPx + R0
                }
                Corner.BOTTOM_LEFT -> {
                    x0 = centerXPx; y0 = centerYPx + R0
                    x1 = centerXPx - R0; y1 = centerYPx
                }
            }
        } else {
            // 각진 모서리(L자): 경로 시작 → 끝을 잇는 대각선
            when (corner) {
                Corner.TOP_LEFT -> {
                    x0 = c; y0 = d0
                    x1 = d0; y1 = c
                }
                Corner.TOP_RIGHT -> {
                    x0 = 0f; y0 = d0
                    x1 = c - d0; y1 = c
                }
                Corner.BOTTOM_RIGHT -> {
                    x0 = c - d0; y0 = 0f
                    x1 = 0f; y1 = c - d0
                }
                Corner.BOTTOM_LEFT -> {
                    x0 = c; y0 = c - d0
                    x1 = d0; y1 = 0f
                }
            }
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
        if (w != cachedW || h != cachedH || radiusPx != cachedRadius || thicknessPx != cachedThickness ||
            insetPx != cachedInset || centerXPx != cachedCenterX || centerYPx != cachedCenterY
        ) {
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
        val sp = shapePath
        if (sp != null && !sp.isEmpty) {
            drawAlongDisplayShape(canvas, sp)
            return
        }
        for (i in GlowPalette.LAYER_FRACS.indices) {
            // v1.0.13: 레이어 두께를 실제로 스트로크에 반영한다.
            // (v1.0.8~v1.0.12 는 strokeWidth 를 지정하지 않아 기본값 0 = 1px 헤어라인으로 그려져,
            //  모서리만 두께 없이 가느다란 선으로 보이고 스트립과 이어지지 않았다)
            paint.strokeWidth = (thicknessPx * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
            paint.alpha = (255f * GlowPalette.LAYER_ALPHAS[i]).toInt().coerceIn(0, 255)
            canvas.drawPath(paths[i], paint)
        }
    }

    /**
     * v1.0.13: 실제 디스플레이 모양 경로(DisplayShape)를 따라 글로우를 그린다.
     * 모양 안쪽으로만 자르고(clipPath), 모양 경계를 중심으로 스트로크를 그려 안쪽 절반만 보이게 한다.
     * 스트로크 폭 2 * (inset + 레이어 두께) → 안쪽 깊이 [0, inset + 레이어 두께] 가 칠해져
     * 직선 스트립의 안쪽 경계(깊이 inset + 레이어 두께)와 정확히 맞물린다.
     */
    private fun drawAlongDisplayShape(canvas: Canvas, sp: Path) {
        canvas.save()
        try {
            if (!canvas.clipPath(sp)) return
            for (i in GlowPalette.LAYER_FRACS.indices) {
                val stroke = (thicknessPx * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
                paint.strokeWidth = 2f * (insetPx + stroke)
                paint.alpha = (255f * GlowPalette.LAYER_ALPHAS[i]).toInt().coerceIn(0, 255)
                canvas.drawPath(sp, paint)
            }
        } finally {
            canvas.restore()
        }
    }
}
