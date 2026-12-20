package com.skyagent.app.overlay

import android.annotation.TargetApi
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.os.SystemClock
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import kotlin.math.cos
import kotlin.math.max

/**
 * DroidPod 스타일 엣지 글로우 오버레이 (v1.0.3).
 *
 *  - 화면 전체를 덮는 터치 불가 오버레이(FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE |
 *    FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS, 창 alpha 0.75f)로, 화면 네 변의 끝부분(둥근 코너 포함)이
 *    스카이블루(#3B82F6) ~ 시안(#38BDF8) 그라디언트로 은은하게 숨 쉬듯 빛난다.
 *  - IDLE(대기/듣는 중): 느린 호흡(약 3.6초 주기)으로 부드럽고 은은하게.
 *  - ACTIVE(AI가 말하거나 툴/클릭을 실행 중): 더 선명하고 빠른 펄스(약 1.05초 주기).
 *  - pulse(): 클릭·스와이프·커서 이동 순간 짧게 더 밝게 번쩍인다.
 */
class EdgeGlowView(context: Context) : View(context) {

    enum class Mode { IDLE, ACTIVE }

    private val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    private fun dp(v: Float): Float = v * density

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val bloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val matrix = Matrix()

    // 화면 네 변을 따라 흐르는 스카이블루 ↔ 시안 그라디언트 색상
    private val colors = intArrayOf(BLUE, CYAN, BLUE, CYAN, BLUE)
    private val positions = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)

    // 바깥(넓고 흐린) → 안쪽(얇고 선명한) 글로우 레이어
    private val layerWidthsDp = floatArrayOf(38f, 26f, 15f, 7.5f, 3f)
    private val layerAlphas = floatArrayOf(0.07f, 0.13f, 0.24f, 0.50f, 0.92f)

    private var sweepShader: SweepGradient? = null
    private val cornerShaders = arrayOfNulls<RadialGradient>(4)
    private val cornerCenters = Array(4) { floatArrayOf(0f, 0f) }
    private var cachedW = 0
    private var cachedH = 0
    private var cornerRadiusPx = 0f
    private var bloomRadiusPx = 0f
    private var shaderCx = 0f
    private var shaderCy = 0f

    private var targetActive = false
    private var activeLevel = 0f
    private var phase = 0f
    private var flash = 0f
    private var lastFrameMs = 0L
    private var drawBroken = false

    init {
        // 터치 불가 오버레이 내부 뷰라 자체 터치 이벤트는 받지 않는다.
        isClickable = false
        isFocusable = false
    }

    fun setMode(mode: Mode) {
        targetActive = mode == Mode.ACTIVE
        postInvalidateOnAnimation()
    }

    fun setActive(active: Boolean) {
        if (targetActive == active) return
        targetActive = active
        postInvalidateOnAnimation()
    }

    /** 툴 실행·클릭·스와이프 순간 짧게 더 밝게 번쩍인다. */
    fun pulse(strength: Float = 1f) {
        flash = max(flash, strength.coerceIn(0f, 1f))
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        sweepShader = null
        for (i in cornerShaders.indices) cornerShaders[i] = null
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        drawBroken = false
        lastFrameMs = SystemClock.uptimeMillis()
        phase = 0f
        postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) {
            cachedW = 0
            cachedH = 0
            return
        }
        // 그라디언트/셰이더 생성이 실패해도 앱이 죽지 않게 전부 감싼다. 실패하면 글로우를 그리지 않는다.
        try {
            val cx = w / 2f
            val cy = h / 2f
            val bloom = dp(74f).coerceAtLeast(1f)
            val sweep = SweepGradient(cx, cy, colors, positions)

            val bloomColors = intArrayOf(CYAN, BLUE, Color.TRANSPARENT)
            val bloomPositions = floatArrayOf(0f, 0.42f, 1f)
            val centers = Array(4) {
                when (it) {
                    0 -> floatArrayOf(0f, 0f)
                    1 -> floatArrayOf(w.toFloat(), 0f)
                    2 -> floatArrayOf(0f, h.toFloat())
                    else -> floatArrayOf(w.toFloat(), h.toFloat())
                }
            }
            val shaders = arrayOfNulls<RadialGradient>(4)
            for (i in 0 until 4) {
                shaders[i] = RadialGradient(
                    centers[i][0],
                    centers[i][1],
                    bloom,
                    bloomColors,
                    bloomPositions,
                    Shader.TileMode.CLAMP
                )
            }
            shaderCx = cx
            shaderCy = cy
            cornerRadiusPx = resolveCornerRadius()
            bloomRadiusPx = bloom
            sweepShader = sweep
            for (i in 0 until 4) {
                cornerCenters[i] = centers[i]
                cornerShaders[i] = shaders[i]
            }
            cachedW = w
            cachedH = h
        } catch (t: Throwable) {
            sweepShader = null
            for (i in cornerShaders.indices) cornerShaders[i] = null
            cachedW = 0
            cachedH = 0
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (drawBroken) return
        try {
            drawGlow(canvas)
        } catch (t: Throwable) {
            // onDraw에서 예외가 새어 나가면 앱 메인 스레드가 죽으므로 글로우를 끈다.
            drawBroken = true
            sweepShader = null
            for (i in cornerShaders.indices) cornerShaders[i] = null
        }
        if (isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun drawGlow(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0 || w != cachedW || h != cachedH) return

        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 16f else (now - lastFrameMs).coerceIn(0L, 64L).toFloat()
        lastFrameMs = now

        // 상태 전환은 부드럽게 보간한다. (듣는 중 ↔ 말하는 중/실행 중)
        val target = if (targetActive) 1f else 0f
        activeLevel += (target - activeLevel) * minOf(1f, dt / 170f)
        if (flash > 0f) flash = (flash - dt / 680f).coerceAtLeast(0f)

        // 호흡 주기: IDLE 3.6초(느리고 은은) → ACTIVE 1.05초(빠른 펄스)
        val periodMs = 3600f + (1050f - 3600f) * activeLevel
        phase += dt / periodMs
        if (!phase.isFinite() || phase >= 1f) phase = 0f

        val wave = 0.5f - 0.5f * cos((phase * 2.0 * Math.PI).toFloat()) // 0..1..0
        val idleBreath = 0.40f + 0.26f * wave
        val activePulse = 0.50f + 0.50f * (wave * wave) // 더 또렷한 펄스
        var brightness = idleBreath + (activePulse - idleBreath) * activeLevel
        brightness += flash * 0.30f
        brightness = brightness.coerceIn(0.04f, 1.15f)
        if (!brightness.isFinite()) brightness = 0.4f

        // 그라디언트를 화면 가장자리를 따라 천천히 회전시킨다.
        val sweep = sweepShader ?: return
        matrix.setRotate(phase * 360f, shaderCx, shaderCy)
        sweep.setLocalMatrix(matrix)

        framePaint.shader = sweep
        for (i in layerWidthsDp.indices) {
            val stroke = dp(layerWidthsDp[i]).coerceAtLeast(1f)
            val inset = stroke / 2f + dp(0.5f)
            if (inset * 2f >= w || inset * 2f >= h) continue
            rect.set(inset, inset, w - inset, h - inset)
            val radius = (cornerRadiusPx - inset).coerceAtLeast(dp(4f))
            framePaint.strokeWidth = stroke
            framePaint.alpha = (255f * brightness * layerAlphas[i]).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, radius, radius, framePaint)
        }

        // 네 모서리에 은은한 시안/블루 블룸 (ACTIVE일수록 더 밝다)
        val bloomAlpha = (brightness * (0.16f + 0.30f * activeLevel)).coerceIn(0f, 0.85f)
        for (i in 0 until 4) {
            val shader = cornerShaders[i] ?: continue
            bloomPaint.shader = shader
            bloomPaint.alpha = (255f * bloomAlpha).toInt().coerceIn(0, 255)
            canvas.drawCircle(cornerCenters[i][0], cornerCenters[i][1], bloomRadiusPx, bloomPaint)
        }
    }

    private fun resolveCornerRadius(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val r = try {
                roundedCornerRadiusApi31()
            } catch (_: Throwable) {
                0f
            }
            if (r.isFinite() && r > 0f) return r
        }
        return dp(30f).coerceAtLeast(1f)
    }

    @TargetApi(Build.VERSION_CODES.S)
    private fun roundedCornerRadiusApi31(): Float {
        return try {
            val wm = context.getSystemService(WindowManager::class.java)
            val insets = wm?.currentWindowMetrics?.windowInsets
            val radius = insets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
            radius.toFloat()
        } catch (_: Throwable) {
            0f
        }
    }

    companion object {
        private val BLUE = Color.parseColor("#3B82F6")
        private val CYAN = Color.parseColor("#38BDF8")
    }
}
