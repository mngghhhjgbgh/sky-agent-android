package com.skyagent.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v1.0.8: "화면에 표시해 줘" 요청에 따라 화면의 특정 버튼·위치·항목을 빛나는 도형으로 강조하는 오버레이 뷰.
 *
 *  - 전체 화면을 덮지 않는다. [configure] 로 받은 강조 영역(region) 크기 + 글로우 여백 + 선택적 라벨 영역만큼의
 *    작은 오버레이 창으로 띄운다. ([OverlayController.showHighlight] 가 measuredWidth/Height 로 창 크기를 잡는다)
 *  - 지원 모양([Shape]):
 *      · CIRCLE  — 동그라미/타원 링 (작은 아이콘부터 큰 영역까지. width·height 로 타원 지정 가능)
 *      · BOX     — 둥근 네모 박스
 *      · UNDERLINE — 글자/항목 바로 아래 빛나는 밑줄 바 (region 가로 = 밑줄 길이, 세로 = 글로우 두께)
 *      · DOT     — 아주 작은 포인터 점(밝은 코어 + 부드러운 링)
 *  - 크기는 12dp 부터 아주 작게 잡을 수 있고, 작은 도형에서는 스트로크 두께가 영역 크기에 맞춰 자동으로 얇아진다.
 *  - 디자인: 앱 톤의 스카이블루~시안(#38BDF8~#3B82F6) 그라디언트, 화면 외곽에서 안쪽으로 부드럽게 번지는
 *    다단계 알파 감쇠, View.alpha 하드웨어 속성만 쓰는 은은한 펄스 애니메이션.
 *  - label 이 있으면 강조 영역 위쪽에 다크 옵시디언 필 라벨(자막 버블과 같은 톤)을 그린다.
 *  - 터치 이벤트는 받지 않는다. (창 LayoutParams 는 FLAG_NOT_TOUCHABLE 등 + alpha 0.75, 컨트롤러의 baseLp)
 */
class HighlightOverlayView(context: Context) : View(context) {

    enum class Shape { CIRCLE, BOX, UNDERLINE, DOT }

    private val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    private val scaledDensity = resources.displayMetrics.scaledDensity.takeIf { it > 0f } ?: density

    private var shape: Shape = Shape.CIRCLE
    private var regionW: Int = 0
    private var regionH: Int = 0
    private var label: String = ""

    /** 링/박스 바깥 글로우가 창 밖으로 잘리지 않게 두는 여백(px). */
    private val pad = dpf(PADDING_DP)

    /** 가장 선명한 안쪽 링 두께(px)의 기준값. 바깥 글로우는 이 값의 배수로 두껍게 그린다. */
    private val strokeW = dpf(STROKE_DP)
    private val labelHeight = dpf(LABEL_HEIGHT_DP)
    private val labelGap = dpf(LABEL_GAP_DP)
    private val labelHPad = dpf(LABEL_HPAD_DP)
    private val boxCorner = dpf(BOX_CORNER_DP)
    private val labelMinStroke = dpf(1f).coerceAtLeast(1f)

    /** 바깥(넓고 흐린) → 안쪽(좁고 선명한) 글로우 레이어. 값은 안쪽 스트로크 두께에 대한 배수. */
    private val layerFracs = floatArrayOf(3.0f, 1.9f, 1.0f)
    private val layerAlphas = floatArrayOf(0.16f, 0.30f, 0.95f)

    /** 밑줄 전용: region 높이에 대한 레이어 두께 비율(바깥 흐림 → 안쪽 밝은 코어). */
    private val underlineFracs = floatArrayOf(1.0f, 0.68f, 0.38f, 0.16f)
    private val underlineAlphas = floatArrayOf(0.14f, 0.24f, 0.46f, 0.98f)

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = labelMinStroke
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F4F5")
        textSize = 12.5f * scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val tmpRect = RectF()
    private var shader: Shader? = null
    private var regionLeft = 0f
    private var regionTop = 0f
    private var labelWidthPx = 0f
    private var drawBroken = false
    private var pulseAnimator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        alpha = PULSE_MAX_ALPHA
    }

    /**
     * 강조할 영역 크기(px)와 모양·라벨을 설정한다. 호출 후 measure() 하면 창 크기(measuredWidth/Height)와
     * 뷰 안에서 강조 영역의 위치([regionOffsetX]/[regionOffsetY])가 정해진다.
     */
    fun configure(shape: Shape, regionWPx: Int, regionHPx: Int, labelText: String) {
        this.shape = shape
        this.regionW = regionWPx.coerceAtLeast(1)
        this.regionH = regionHPx.coerceAtLeast(1)
        this.label = labelText.trim().take(MAX_LABEL_CHARS)
        labelWidthPx = if (this.label.isEmpty()) 0f else labelTextPaint.measureText(this.label)
        requestLayout()
        invalidate()
    }

    /** 이 뷰 안에서 강조 영역(링/박스 바깥 경계)의 왼쪽 오프셋(px). */
    val regionOffsetX: Int get() = regionLeft.roundToInt()

    /** 이 뷰 안에서 강조 영역(링/박스 바깥 경계)의 위쪽 오프셋(px). */
    val regionOffsetY: Int get() = regionTop.roundToInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val labelW = if (label.isEmpty()) 0f else (labelWidthPx + labelHPad * 2f)
        val w = max(regionW + pad * 2f, labelW + pad * 2f)
        val labelBlock = if (label.isEmpty()) 0f else (labelHeight + labelGap)
        val h = regionH + pad * 2f + labelBlock
        val wPx = w.roundToInt().coerceAtLeast(1)
        val hPx = h.roundToInt().coerceAtLeast(1)
        setMeasuredDimension(wPx, hPx)
        regionLeft = ((wPx - regionW) / 2f).coerceAtLeast(0f)
        regionTop = labelBlock + pad
        if (regionTop + regionH > hPx) {
            regionTop = (hPx - regionH).toFloat().coerceAtLeast(0f)
        }
        rebuildShader()
    }

    private fun rebuildShader() {
        val l = regionLeft
        val t = regionTop
        val r = l + regionW
        val b = t + regionH
        if (r <= l || b <= t) {
            shader = null
            return
        }
        try {
            shader = LinearGradient(
                l, t, r, b,
                intArrayOf(CYAN, BLUE, CYAN), floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        } catch (_: Throwable) {
            shader = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        drawBroken = false
        startPulse()
    }

    override fun onDetachedFromWindow() {
        stopPulse()
        super.onDetachedFromWindow()
    }

    /** 은은한 펄스: View.alpha 하드웨어 속성만 0.62~1.0 사이로 오간다. (onDraw 재호출 없음) */
    private fun startPulse() {
        pulseAnimator?.cancel()
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PULSE_PERIOD_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val v = it.animatedValue as Float
                alpha = (PULSE_MIN_ALPHA + (PULSE_MAX_ALPHA - PULSE_MIN_ALPHA) * v).coerceIn(0f, 1f)
            }
        }
        pulseAnimator = a
        a.start()
    }

    /** 펄스 애니메이션을 멈춘다. (자동 페이드 아웃 전에 호출) */
    fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (drawBroken) return
        try {
            drawHighlight(canvas)
        } catch (_: Throwable) {
            // onDraw 예외가 메인 스레드로 새어 나가면 프로세스가 죽으므로 글로우만 끈다.
            drawBroken = true
        }
    }

    private fun drawHighlight(canvas: Canvas) {
        val l = regionLeft
        val t = regionTop
        val r = l + regionW
        val b = t + regionH
        if (r <= l || b <= t) return
        val sh = shader ?: run {
            rebuildShader()
            shader
        } ?: return
        glowPaint.shader = sh
        fillPaint.shader = sh

        when (shape) {
            Shape.CIRCLE -> drawCircleOrOval(canvas, l, t, r, b)
            Shape.BOX -> drawBox(canvas, l, t, r, b)
            Shape.UNDERLINE -> drawUnderline(canvas, l, t, r, b)
            Shape.DOT -> drawDot(canvas, l, t, r, b)
        }

        // 선택적 다크 필 라벨 (강조 영역 위쪽)
        if (label.isNotEmpty()) {
            val pillW = (labelWidthPx + labelHPad * 2f).coerceAtMost(width.toFloat())
            val pillLeft = (width - pillW) / 2f
            val pillTop = 0f
            val pillRight = pillLeft + pillW
            val pillBottom = labelHeight
            val rad = labelHeight / 2f
            labelBgPaint.color = Color.parseColor("#E60D0D10")
            canvas.drawRoundRect(pillLeft, pillTop, pillRight, pillBottom, rad, rad, labelBgPaint)
            labelStrokePaint.color = Color.parseColor("#33FFFFFF")
            canvas.drawRoundRect(pillLeft, pillTop, pillRight, pillBottom, rad, rad, labelStrokePaint)
            val fm = labelTextPaint.fontMetrics
            val baseline = pillTop + (labelHeight - (fm.descent - fm.ascent)) / 2f - fm.ascent
            canvas.drawText(label, width / 2f, baseline, labelTextPaint)
        }
    }

    /** 작은 도형에서도 선이 영역을 넘지 않도록 안쪽 스트로크 두께를 영역 크기에 맞춰 조절한다. */
    private fun adaptiveCoreStroke(minRegionPx: Float): Float {
        return strokeW.coerceAtMost((minRegionPx * 0.22f).coerceAtLeast(1f)).coerceAtLeast(1f)
    }

    /** circle: 정원이면 원, width·height 가 다르면 타원 링. */
    private fun drawCircleOrOval(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val rw = r - l
        val rh = b - t
        val core = adaptiveCoreStroke(min(rw, rh))
        val fillInset = core * layerFracs[0]
        if (rw > fillInset * 2f && rh > fillInset * 2f) {
            tmpRect.set(l + fillInset, t + fillInset, r - fillInset, b - fillInset)
            fillPaint.alpha = (255f * FILL_ALPHA).toInt().coerceIn(0, 255)
            canvas.drawOval(tmpRect, fillPaint)
        }
        for (i in layerFracs.indices) {
            val stroke = (core * layerFracs[i]).coerceAtLeast(1f)
            val inset = stroke / 2f
            if (rw <= inset * 2f || rh <= inset * 2f) continue
            tmpRect.set(l + inset, t + inset, r - inset, b - inset)
            glowPaint.strokeWidth = stroke
            glowPaint.alpha = (255f * layerAlphas[i]).toInt().coerceIn(0, 255)
            canvas.drawOval(tmpRect, glowPaint)
        }
    }

    /** box: 둥근 네모 박스. */
    private fun drawBox(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val rw = r - l
        val rh = b - t
        val core = adaptiveCoreStroke(min(rw, rh))
        val corner = boxCorner.coerceAtMost(min(rw, rh) * 0.28f).coerceAtLeast(1f)
        val fillInset = core * layerFracs[0]
        if (rw > fillInset * 2f && rh > fillInset * 2f) {
            tmpRect.set(l + fillInset, t + fillInset, r - fillInset, b - fillInset)
            val fillCorner = (corner - fillInset).coerceAtLeast(1f)
            fillPaint.alpha = (255f * FILL_ALPHA).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(tmpRect, fillCorner, fillCorner, fillPaint)
        }
        for (i in layerFracs.indices) {
            val stroke = (core * layerFracs[i]).coerceAtLeast(1f)
            val inset = stroke / 2f
            if (rw <= inset * 2f || rh <= inset * 2f) continue
            tmpRect.set(l + inset, t + inset, r - inset, b - inset)
            val cr = (corner - inset).coerceAtLeast(1f)
            glowPaint.strokeWidth = stroke
            glowPaint.alpha = (255f * layerAlphas[i]).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(tmpRect, cr, cr, glowPaint)
        }
    }

    /**
     * underline: 영역 가로 전체 길이의 빛나는 밑줄 바.
     * regionH 가 글로우 밴드 두께, 그 안쪽 좁은 코어 레이어가 밝은 밑줄 선이 된다. 양 끝은 둥근 캡.
     */
    private fun drawUnderline(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val rw = r - l
        val rh = b - t
        if (rw <= 1f || rh <= 1f) return
        val cy = (t + b) / 2f
        glowPaint.style = Paint.Style.STROKE
        glowPaint.strokeCap = Paint.Cap.ROUND
        for (i in underlineFracs.indices) {
            val stroke = (rh * underlineFracs[i]).coerceAtLeast(1.2f).coerceAtMost(rh * 2f)
            val half = stroke / 2f
            val x0 = l + half
            val x1 = r - half
            glowPaint.strokeWidth = stroke
            glowPaint.alpha = (255f * underlineAlphas[i]).toInt().coerceIn(0, 255)
            if (x1 > x0 + 0.5f) {
                canvas.drawLine(x0, cy, x1, cy, glowPaint)
            } else {
                // 아주 짧은 밑줄은 중앙 점으로
                fillPaint.alpha = (255f * underlineAlphas[i]).toInt().coerceIn(0, 255)
                canvas.drawCircle((l + r) / 2f, cy, half.coerceAtMost(rw / 2f), fillPaint)
            }
        }
        glowPaint.strokeCap = Paint.Cap.BUTT
    }

    /** dot: 아주 작은 포인터 점 — 부드러운 외곽 광 + 밝은 코어. */
    private fun drawDot(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val cx = (l + r) / 2f
        val cy = (t + b) / 2f
        val radius = min(r - l, b - t) / 2f
        if (radius <= 0.5f) return
        // 1) 넓고 흐린 외곽 광
        fillPaint.alpha = (255f * 0.16f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, radius, fillPaint)
        // 2) 중간 링
        glowPaint.style = Paint.Style.STROKE
        glowPaint.strokeWidth = (radius * 0.26f).coerceAtLeast(1f)
        glowPaint.alpha = (255f * 0.55f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, (radius * 0.62f).coerceAtLeast(0.5f), glowPaint)
        // 3) 밝은 코어 점
        fillPaint.shader = null
        fillPaint.color = Color.parseColor("#E0F2FE")
        fillPaint.alpha = (255f * 0.98f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, (radius * 0.30f).coerceAtLeast(1f), fillPaint)
        fillPaint.shader = shader
    }

    private fun dpf(value: Float): Float = value * density

    companion object {
        private const val PADDING_DP = 11f
        private const val STROKE_DP = 3.2f
        private const val LABEL_HEIGHT_DP = 24f
        private const val LABEL_GAP_DP = 5f
        private const val LABEL_HPAD_DP = 10f
        private const val BOX_CORNER_DP = 16f
        private const val FILL_ALPHA = 0.14f
        private const val PULSE_PERIOD_MS = 1150L
        private const val PULSE_MIN_ALPHA = 0.62f
        private const val PULSE_MAX_ALPHA = 1.0f
        private const val MAX_LABEL_CHARS = 24

        private val CYAN = Color.parseColor("#38BDF8")
        private val BLUE = Color.parseColor("#3B82F6")
    }
}
