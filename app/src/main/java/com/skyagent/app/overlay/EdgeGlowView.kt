package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.view.View

/**
 * 유체(Fluid) 엣지 글로우 공통 팔레트 (v1.0.8).
 *
 * 스카이블루(#3B82F6) → 시안(#38BDF8) → 라벤더 블루(#60A5FA) → 다시 스카이블루로 이어지는
 * 주기(periodic) 팔레트다. 화면 테두리 둘레 좌표(px, 왼쪽 위=0, 시계 방향)와 시간 위상(phase)
 * 두 값만 알면 어느 위치의 색이든 같은 함수([colorAt])로 계산되므로, 직선 스트립([EdgeGlowView])과
 * 모서리([CornerGlowView])가 어떤 모서리 곡률에서도 이음매 없이 한 줄기 물결처럼 이어진다.
 *
 *  - 색은 테두리를 따라 천천히 흐른다. (OverlayController 의 단일 위상 애니메이터가 ~22fps 로 phase 를 올린다)
 *  - 안쪽으로는 [LAYER_FRACS]·[LAYER_ALPHAS] 의 다단계 알파 감쇠 레이어로 부드럽게 번지며 사라진다.
 */
internal object GlowPalette {
    val BLUE = Color.parseColor("#3B82F6")
    val CYAN = Color.parseColor("#38BDF8")
    val LAVENDER = Color.parseColor("#60A5FA")

    /** 한 주기(0..1) 안의 색 앵커: 0=스카이블루, 1/3=시안, 2/3=라벤더 블루, 1=스카이블루. */
    private val ANCHORS = floatArrayOf(0f, 1f / 3f, 2f / 3f, 1f)
    private val ANCHOR_COLORS = intArrayOf(BLUE, CYAN, LAVENDER, BLUE)

    /** 주기 그라디언트의 보간 구간 수(스톱 25개 → 부드러운 주기 그라디언트). */
    private const val STOPS = 24

    val PERIOD_COLORS: IntArray = IntArray(STOPS + 1) { i -> colorAtUnit(i.toFloat() / STOPS) }
    val PERIOD_POSITIONS: FloatArray = FloatArray(STOPS + 1) { i -> i.toFloat() / STOPS }

    /** 0..1 단위 위상의 주기 팔레트 색(범위 밖은 자동으로 감쌈). */
    fun colorAtUnit(u: Float): Int {
        val p = ((u % 1f) + 1f) % 1f
        var i = 0
        while (i < ANCHORS.size - 2 && p > ANCHORS[i + 1]) i++
        val t0 = ANCHORS[i]
        val t1 = ANCHORS[i + 1]
        val f = if (t1 > t0) ((p - t0) / (t1 - t0)).coerceIn(0f, 1f) else 0f
        return blend(ANCHOR_COLORS[i], ANCHOR_COLORS[i + 1], f)
    }

    /**
     * 테두리 둘레 좌표 [perimeterPx](px) · 한 주기 길이 [cycleLenPx](px) · 시간 위상 [phase] 에 대한 색.
     * phase 가 커지면 색 무늬가 시계 방향(둘레 좌표 증가 방향)으로 흐른다.
     */
    fun colorAt(perimeterPx: Float, cycleLenPx: Float, phase: Float): Int {
        if (cycleLenPx <= 0f) return BLUE
        return colorAtUnit(perimeterPx / cycleLenPx - phase)
    }

    private fun blend(c0: Int, c1: Int, f: Float): Int {
        val a = (Color.alpha(c0) + (Color.alpha(c1) - Color.alpha(c0)) * f).toInt()
        val r = (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * f).toInt()
        val g = (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * f).toInt()
        val b = (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * f).toInt()
        return Color.argb(a, r, g, b)
    }

    /**
     * 화면 외곽에서 안쪽으로 부드럽게 번지며 사라지는 다단계 알파 감쇠 레이어.
     *  - frac: 글로우 두께에 대한 스트로크 폭 비율 (바깥일수록 넓음 → 화면 가장자리에서 시작)
     *  - alpha: 해당 레이어의 불투명도 (좁고 안쪽일수록 진함)
     * 합성하면 가장자리(깊이 0)는 약 0.96, 안쪽 바깥 경계(깊이 = 두께)는 약 0.05 로
     * 부드럽게 감쇠하는 소프트 글로우가 된다.
     */
    val LAYER_FRACS = floatArrayOf(1.0f, 0.84f, 0.68f, 0.52f, 0.36f, 0.22f, 0.10f)
    val LAYER_ALPHAS = floatArrayOf(0.055f, 0.075f, 0.10f, 0.15f, 0.24f, 0.42f, 0.80f)
}

/**
 * 화면 한 변의 직선 스트립(두께 16dp)을 담당하는 유체 엣지 글로우 뷰 (v1.0.13).
 *
 * v1.0.7의 "상·하·좌·우 4개 얇은 스트립 창 + 모서리 4개 창" 구조를 유지하되,
 *  - 색은 화면 전체 둘레를 기준으로 한 주기 팔레트(#3B82F6 → #38BDF8 → #60A5FA)를
 *    [LinearGradient] + [Shader.TileMode.REPEAT] 로 타일링하고, 로컬 행렬 이동만으로
 *    시간 위상(phase)에 따라 물결처럼 천천히 흐르게 한다. (셰이더 재생성 없음)
 *  - 화면 외곽에서 안쪽으로 7겹 알파 감쇠 레이어를 그려 부드럽게 번지는 글로우를 만든다.
 *  - [setFlowGeometry] 로 이 스트립의 로컬 0 이 놓인 둘레 좌표(pBasePx)·주기 길이·방향과
 *    글로우 두께·안쪽 여유(insetPx)를 받는다.
 *    → 모서리 창([CornerGlowView])과 색·위상·두께·깊이가 정확히 이어져 이음매가 보이지 않는다.
 *  - v1.0.13: 글로우 바깥 경계를 화면 물리 경계에서 [insetPx] 만큼 안쪽으로 띄운다(코너와 동일).
 *    또 둘레 좌표가 감소하는 변(아래·왼쪽)의 그라디언트 방향·위상을 뒤집어, 아래·왼쪽 스트립의 색이
 *    코너 호의 둘레 색과 같은 함수(`colorAt(pBase ± local)`)를 따르도록 바로잡았다.
 *  - 터치 불가 오버레이 내부 뷰. 모든 창 alpha 는 [OverlayController] 가 0.75 로 유지한다.
 */
class EdgeGlowView(context: Context, val edge: Edge) : View(context) {

    enum class Edge { TOP, BOTTOM, LEFT, RIGHT }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
    }
    private val matrix = Matrix()

    private var shader: LinearGradient? = null
    private var cachedW = -1
    private var cachedH = -1
    private var cachedCycle = -1f
    private var cachedDir = 0
    private var drawBroken = false

    /** 이 스트립의 로컬 0 이 놓인 테두리 둘레 좌표(px). */
    private var pBasePx = 0f
    /** 한 색 주기의 길이(px). */
    private var cycleLenPx = 0f
    /** 둘레 좌표가 로컬 좌표와 같은 방향(+1)인지 반대 방향(-1)인지. */
    private var flowDir = 1
    /** 글로우 띠 두께(px). 0 이면 뷰 두께로 폴백. */
    private var thicknessPx = 0f
    /** 화면 물리 경계에서 글로우 바깥 경계까지의 안쪽 여유(px). */
    private var insetPx = 0f
    /** 유체 흐름 위상(0..1). */
    private var phase = 0f

    init {
        // 터치 불가 오버레이 내부 뷰. 터치 이벤트를 받지 않는다.
        isClickable = false
        isFocusable = false
        alpha = 0.62f
    }

    /**
     * 이 스트립의 유체 흐름 좌표와 두께·여유를 지정한다.
     *  - pBasePx: 둘레 좌표(왼쪽 위=0, 시계 방향). 로컬 좌표가 +1 방향일 때 로컬 0 의 둘레 값.
     *  - cycleLenPx: 색 한 주기의 길이(px).
     *  - flowDir: +1 이면 로컬 좌표 증가 방향으로 둘레 좌표가 증가, -1 이면 감소.
     *  - thicknessPx: 글로우 띠 두께(px) — 코너 창과 같은 값.
     *  - insetPx: 화면 경계에서 글로우 바깥 경계까지의 안쪽 여유(px) — 코너 창과 같은 값.
     */
    fun setFlowGeometry(
        pBasePx: Float,
        cycleLenPx: Float,
        flowDir: Int,
        thicknessPx: Float,
        insetPx: Float
    ) {
        val dir = if (flowDir < 0) -1 else 1
        val cycle = cycleLenPx.coerceAtLeast(1f)
        val th = thicknessPx.coerceAtLeast(1f)
        val inset = insetPx.coerceAtLeast(0f)
        if (this.pBasePx == pBasePx && this.cycleLenPx == cycle && this.flowDir == dir &&
            this.thicknessPx == th && this.insetPx == inset && shader != null
        ) return
        this.pBasePx = pBasePx
        this.cycleLenPx = cycle
        this.flowDir = dir
        this.thicknessPx = th
        this.insetPx = inset
        rebuildShader()
        invalidate()
    }

    /** 유체 흐름 위상(0..1)을 반영한다. 셰이더 로컬 행렬만 갱신하고 다시 그린다. */
    fun setFlowPhase(value: Float) {
        val p = ((value % 1f) + 1f) % 1f
        if (p == phase) return
        phase = p
        invalidate()
    }

    /** 컨트롤러가 계산한 숨쉬기 알파를 그대로 반영한다. (하드웨어 View.alpha 속성만 갱신) */
    fun setGlowAlpha(value: Float) {
        alpha = value.coerceIn(0f, 1f)
    }

    /**
     * v1.2.9-test (code 67): 한 프레임에 알파·유체 위상을 함께 반영한다(단일 지연 호출, 할당 0).
     * 셰이더는 그대로 두고 onDraw 에서 로컬 행렬만 이동한다.
     */
    fun renderFrame(alphaValue: Float, flowPhase: Float) {
        val a = alphaValue.coerceIn(0f, 1f)
        if (alpha != a) alpha = a
        val p = ((flowPhase % 1f) + 1f) % 1f
        if (phase != p) phase = p
        invalidate()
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
            val horizontal = edge == Edge.TOP || edge == Edge.BOTTOM
            val cycle = cycleLenPx.coerceAtLeast(1f)
            val colors = GlowPalette.PERIOD_COLORS
            val positions = GlowPalette.PERIOD_POSITIONS
            // 그라디언트 진행 방향: flowDir >= 0 이면 로컬 0→+cycle, flowDir < 0 이면 로컬 0→-cycle.
            // 로컬 행렬 이동(shift)과 합쳐지면 로컬 좌표 q 의 색이
            //   flowDir >= 0: colorAt(pBase + q)
            //   flowDir <  0: colorAt(pBase - q)
            // 가 되어 모서리 호(둘레 좌표 기반 colorAt)와 이음매 없이 이어진다.
            shader = when {
                horizontal && flowDir >= 0 ->
                    LinearGradient(0f, 0f, cycle, 0f, colors, positions, Shader.TileMode.REPEAT)
                horizontal ->
                    LinearGradient(0f, 0f, -cycle, 0f, colors, positions, Shader.TileMode.REPEAT)
                flowDir >= 0 ->
                    LinearGradient(0f, 0f, 0f, cycle, colors, positions, Shader.TileMode.REPEAT)
                else ->
                    LinearGradient(0f, 0f, 0f, -cycle, colors, positions, Shader.TileMode.REPEAT)
            }
            cachedW = w
            cachedH = h
            cachedCycle = cycle
            cachedDir = flowDir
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
            drawFluidGlow(canvas)
        } catch (t: Throwable) {
            // onDraw 예외가 메인 스레드로 새어 나가면 프로세스가 죽으므로 글로우만 끈다.
            drawBroken = true
            shader = null
        }
    }

    /** 유체 글로우 렌더링: 둘레 방향 그라디언트 + 안쪽으로 번지는 다단계 알파 감쇠. */
    private fun drawFluidGlow(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (shader == null || w != cachedW || h != cachedH ||
            cachedCycle != cycleLenPx || cachedDir != flowDir
        ) {
            rebuildShader()
        }
        val sh = shader ?: return
        val horizontal = edge == Edge.TOP || edge == Edge.BOTTOM
        // 유체 흐름: 색 주기 패턴을 둘레 좌표 증가 방향으로 phase * cycleLen 만큼 흘린다.
        // (로컬 행렬 이동 — 셰이더는 한 번 만들고 재사용)
        val shift = if (flowDir >= 0) {
            phase * cycleLenPx - pBasePx
        } else {
            pBasePx - phase * cycleLenPx
        }
        if (horizontal) matrix.setTranslate(shift, 0f) else matrix.setTranslate(0f, shift)
        sh.setLocalMatrix(matrix)
        paint.shader = sh

        val thickness = if (thicknessPx > 0f) thicknessPx else if (horizontal) h.toFloat() else w.toFloat()
        val inset = insetPx
        for (i in GlowPalette.LAYER_FRACS.indices) {
            val stroke = (thickness * GlowPalette.LAYER_FRACS[i]).coerceAtLeast(1f)
            paint.strokeWidth = stroke
            paint.alpha = (255f * GlowPalette.LAYER_ALPHAS[i]).toInt().coerceIn(0, 255)
            when (edge) {
                Edge.TOP -> {
                    val y = inset + stroke / 2f
                    canvas.drawLine(0f, y, w.toFloat(), y, paint)
                }
                Edge.BOTTOM -> {
                    val y = h - inset - stroke / 2f
                    canvas.drawLine(0f, y, w.toFloat(), y, paint)
                }
                Edge.LEFT -> {
                    val x = inset + stroke / 2f
                    canvas.drawLine(x, 0f, x, h.toFloat(), paint)
                }
                Edge.RIGHT -> {
                    val x = w - inset - stroke / 2f
                    canvas.drawLine(x, 0f, x, h.toFloat(), paint)
                }
            }
        }
    }
}
