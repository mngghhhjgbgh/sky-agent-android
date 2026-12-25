package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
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
 * v1.2.9-test (code 67): **매 프레임 셰이더 재할당 제거 + Edge 와 동일한 주기 팔레트 연속성**.
 *  - code 66 까지는 [setFlowPhase] 마다 코너마다 새 3색 LinearGradient 를 할당(4개 코너 × ~22fps ≈ 88 alloc/s)
 *    하고 CLAMP 그라디언트라 양 끝 색이 가장 가까운 앵커로 고정돼 인접 스트립과 색이 튀었다.
 *  - 지금은 [rebuildGeometry] 에서 EdgeGlowView 와 **완전히 같은** 주기 팔레트
 *    LinearGradient(0..cycleLenPx, REPEAT) 를 한 번만 캐시하고, [renderFrame] 에서는 미리 할당한 Matrix 만
 *    갱신한다(setLocalMatrix). 셰이더 공간 x = 테두리 둘레 좌표(px) 가 되도록 선형 사상하므로
 *    경로 시작·끝의 색이 인접 스트립의 colorAt(pStart/pEnd) 와 정확히 같다(이음매 색 오차 0, 할당 0).
 *  - v1.0.13 의 기하(모서리 원 중심·반지름·인셋·L자 폴백·API 34 DisplayShape 경로)는 그대로 유지한다.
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
    private val shaderMatrix = Matrix()
    private val shaderValues = FloatArray(9)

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
    /** 시작 → 끝 둘레 좌표 변화량(px, 부호 있음 · TOP_LEFT 는 둘레 0 랩을 지나므로 음수). */
    private var pDeltaPx = 0f
    /** 유체 흐름 위상(0..1). */
    private var phase = 0f

    /** 캐시된 주기 그라디언트(색 공간 x = 테두리 둘레 px). 기하가 바뀔 때만 다시 만든다. */
    private var shader: LinearGradient? = null
    /** 시작·끝 접점(레이어 중심선 기준)과 현 벡터. */
    private var startX = 0f
    private var startY = 0f
    private var endX = 0f
    private var endY = 0f
    private var chordX = 0f
    private var chordY = 0f
    private var chordLen = 0f
    private var cachedW = -1
    private var cachedH = -1
    private var cachedRadius = -1f
    private var cachedThickness = -1f
    private var cachedInset = -1f
    private var cachedCenterX = Float.NaN
    private var cachedCenterY = Float.NaN
    private var cachedCycle = -1f
    private var cachedPStart = Float.NaN
    private var cachedPMid = Float.NaN
    private var cachedPEnd = Float.NaN
    private var cachedPDelta = Float.NaN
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
     *  - pDeltaPx: 시작→끝 둘레 좌표 변화량(px, 부호 있음). 생략 시 pEndPx - pStartPx.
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
        pEndPx: Float,
        pDeltaPx: Float = pEndPx - pStartPx
    ) {
        val r = radiusPx.coerceAtLeast(0f)
        val t = thicknessPx.coerceAtLeast(1f)
        val inset = insetPx.coerceAtLeast(0f)
        val cycle = cycleLenPx.coerceAtLeast(1f)
        if (this.radiusPx == r && this.centerXPx == centerXPx && this.centerYPx == centerYPx &&
            this.thicknessPx == t && this.insetPx == inset && this.cycleLenPx == cycle &&
            this.pStartPx == pStartPx && this.pMidPx == pMidPx && this.pEndPx == pEndPx &&
            this.pDeltaPx == pDeltaPx && shader != null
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
        this.pDeltaPx = if (abs(pDeltaPx) < 0.5f) 0.5f else pDeltaPx
        rebuildGeometry()
        rebuildShader()
        updateShaderMatrix()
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

    /** 구 API 호환 — 위상만 반영한다. */
    fun setFlowPhase(value: Float) {
        renderFrame(alpha, value)
    }

    /** 구 API 호환 — 알파만 반영한다. */
    fun setGlowAlpha(value: Float) {
        alpha = value.coerceIn(0f, 1f)
    }

    /**
     * v1.2.9-test (code 67): 한 프레임에 알파와 유체 위상을 함께 반영한다(할당 0).
     * 셰이더는 캐시된 주기 그라디언트 그대로 두고 로컬 Matrix 의 이동값만 갱신한다.
     */
    fun renderFrame(alphaValue: Float, flowPhase: Float) {
        val a = alphaValue.coerceIn(0f, 1f)
        if (alpha != a) alpha = a
        val p = ((flowPhase % 1f) + 1f) % 1f
        if (p == phase) return
        phase = p
        updateShaderMatrix()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        drawBroken = false
        rebuildGeometry()
        rebuildShader()
        updateShaderMatrix()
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
        updateShaderMatrix()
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

    /**
     * v1.2.9-test (code 67): 주기 팔레트 LinearGradient 를 한 번만 생성해 캐시한다(색 공간 x = 둘레 px).
     * 시작·끝 접점(레이어 중심선)도 여기서 계산한다.
     */
    private fun rebuildShader() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val c = min(w, h).toFloat()
        // 가장 바깥 레이어(두께 전체)의 중심선 깊이
        val d0 = insetPx + thicknessPx * 0.5f
        val r = radiusPx
        val R0 = r - d0
        if (R0 > 0.5f) {
            // 호의 시작 접점(둘레 pStart) → 호의 끝 접점(둘레 pEnd)
            when (corner) {
                Corner.TOP_LEFT -> {
                    startX = centerXPx; startY = centerYPx - R0
                    endX = centerXPx - R0; endY = centerYPx
                }
                Corner.TOP_RIGHT -> {
                    startX = centerXPx; startY = centerYPx - R0
                    endX = centerXPx + R0; endY = centerYPx
                }
                Corner.BOTTOM_RIGHT -> {
                    startX = centerXPx + R0; startY = centerYPx
                    endX = centerXPx; endY = centerYPx + R0
                }
                Corner.BOTTOM_LEFT -> {
                    startX = centerXPx; startY = centerYPx + R0
                    endX = centerXPx - R0; endY = centerYPx
                }
            }
        } else {
            // 각진 모서리(L자): 경로 시작 → 끝을 잇는 대각선
            when (corner) {
                Corner.TOP_LEFT -> {
                    startX = c; startY = d0
                    endX = d0; endY = c
                }
                Corner.TOP_RIGHT -> {
                    startX = 0f; startY = d0
                    endX = c - d0; endY = c
                }
                Corner.BOTTOM_RIGHT -> {
                    startX = c - d0; startY = 0f
                    endX = 0f; endY = c - d0
                }
                Corner.BOTTOM_LEFT -> {
                    startX = c; startY = c - d0
                    endX = d0; endY = 0f
                }
            }
        }
        chordX = endX - startX
        chordY = endY - startY
        chordLen = kotlin.math.hypot(chordX.toDouble(), chordY.toDouble()).toFloat()
        try {
            shader = if (chordLen < 1.5f) {
                null
            } else {
                LinearGradient(
                    0f, 0f, cycleLenPx.coerceAtLeast(1f), 0f,
                    GlowPalette.PERIOD_COLORS,
                    GlowPalette.PERIOD_POSITIONS,
                    Shader.TileMode.REPEAT
                )
            }
        } catch (_: Throwable) {
            shader = null
        }
        cachedW = w
        cachedH = h
        cachedCycle = cycleLenPx
        cachedPStart = pStartPx
        cachedPMid = pMidPx
        cachedPEnd = pEndPx
        cachedPDelta = pDeltaPx
    }

    /**
     * 셰이더 로컬 행렬: 셰이더 좌표 u(둘레 px) → 뷰 좌표 P.
     *  u(f) = pStart + pDelta·f - phase·cycleLen (f = 0..1),  P(f) = start + chord·f
     *  ⇒ P(u) = start + chord·(u - pStart + phase·cycleLen) / pDelta
     * 경로 시작(f=0)은 colorAt(pStart), 끝(f=1)은 colorAt(pStart+pDelta=pEnd) 색이 되어
     * 인접 스트립(EdgeGlowView)과 이음매 없이 이어진다.
     */
    private fun updateShaderMatrix() {
        val sh = shader ?: return
        if (chordLen < 1.5f || abs(pDeltaPx) < 0.0001f) return
        val inv = 1f / pDeltaPx
        val offset = phase * cycleLenPx - pStartPx
        shaderValues[0] = chordX * inv
        shaderValues[1] = 0f
        shaderValues[2] = startX + chordX * offset * inv
        shaderValues[3] = chordY * inv
        shaderValues[4] = 0f
        shaderValues[5] = startY + chordY * offset * inv
        shaderValues[6] = 0f
        shaderValues[7] = 0f
        shaderValues[8] = 1f
        shaderMatrix.setValues(shaderValues)
        sh.setLocalMatrix(shaderMatrix)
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
        if (cachedCycle != cycleLenPx || cachedPStart != pStartPx || cachedPMid != pMidPx ||
            cachedPEnd != pEndPx || cachedPDelta != pDeltaPx || shader == null
        ) {
            rebuildShader()
            updateShaderMatrix()
        }
        val sh = shader
        if (sh != null) {
            paint.shader = sh
        } else {
            paint.shader = null
            paint.color = GlowPalette.colorAt(
                pStartPx + (pEndPx - pStartPx) * 0.5f, cycleLenPx, phase
            )
        }
        val sp = shapePath
        if (sp != null && !sp.isEmpty) {
            drawAlongDisplayShape(canvas, sp)
            return
        }
        for (i in GlowPalette.LAYER_FRACS.indices) {
            // v1.0.13: 레이어 두께를 실제로 스트로크에 반영한다.
            paint.strokeWidth = (thicknessPx * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
            paint.alpha = (255f * GlowPalette.LAYER_ALPHAS[i]).toInt().coerceIn(0, 255)
            canvas.drawPath(paths[i], paint)
        }
    }

    /**
     * v1.0.13: 실제 디스플레이 모양 경로(DisplayShape)를 따라 글로우를 그린다.
     * 모양 안쪽으로만 자르고(clipPath), 모양 경계를 중심으로 스트로크를 그려 안쪽 절반만 보이게 한다.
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
