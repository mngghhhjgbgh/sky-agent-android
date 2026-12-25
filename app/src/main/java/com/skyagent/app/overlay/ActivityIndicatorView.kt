package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.roundToInt

/**
 * v1.2.8-test (code 61): 하단 배지 좌측의 작은 활동 인디케이터(16dp).
 *
 *  - 장식이 아니라 "지금 무엇을 하고 있는지"만 말하는 최소한의 표시(옵시디언 다크 · 단색 · 저대비).
 *  - CONNECTING  : 앰버 점 호흡(1000ms)
 *  - FAILED      : 레드 점 정적
 *  - LISTENING   : 블루 점 호흡(1600ms, alpha 0.5↔1.0)
 *  - THINKING    : 미니 3-dot 순차 alpha(120ms 시차, 900ms 주기)
 *  - EXECUTING   : 블루 점 + 바깥 링이 옅어지며 퍼짐(950ms)
 *  - SPEAKING    : 미니 3-bar 높이 엇박자(550ms)
 *
 * v1.2.9-test (code 67): **내부 ValueAnimator 제거 + 외부 위상 주입**.
 *  - code 66 까지는 setMode() 마다 animator 를 cancel() 하고 phase=0 부터 다시 시작해 점이 순간 꺼졌다 켜졌다.
 *  - 이제 [OverlayController] 의 단일 Choreographer 프레임 루프가 [renderExternalFrame] 으로 연속 위상을 주입하고,
 *    모드 전환은 phase 리셋 없이 150ms 크로스페이드로 그린다(어느 모드든 위상이 이어진다).
 */
class ActivityIndicatorView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringRect = RectF()

    private var mode: IndicatorMode = IndicatorMode.LISTENING
    private var prevMode: IndicatorMode = IndicatorMode.LISTENING
    /** 0..1 — 모드 전환 크로스페이드 진행도(1 = 전환 완료). */
    private var crossfade: Float = 1f
    private var phase: Float = 0f

    /**
     * 표시 모드 변경. 같은 모드면 아무 일도 하지 않는다 — phase 는 절대 리셋하지 않는다.
     * v1.2.9-test (code 70): 150ms 크로스페이드 도중 다시 모드가 바뀌면 가중치가 튀지 않게
     *  - 직전 모드로 되돌아가면 현재 가중치를 이어받아 역방향으로 전환(점프 0),
     *  - 제3의 모드면 현재 더 지배적인 모드를 prev 로 승계한다.
     */
    fun setMode(newMode: IndicatorMode) {
        if (mode == newMode) return
        if (crossfade < 1f) {
            if (newMode == prevMode) {
                val keep = crossfade
                prevMode = mode
                mode = newMode
                crossfade = 1f - keep
                invalidate()
                return
            }
            prevMode = if (crossfade >= 0.5f) mode else prevMode
            mode = newMode
            crossfade = 0f
            invalidate()
            return
        }
        prevMode = mode
        mode = newMode
        crossfade = 0f
        invalidate()
    }

    /**
     * v1.2.9-test (code 67): 컨트롤러 프레임 루프가 주입하는 외부 위상(0..1)과 프레임 간격(ms).
     * 값이 없으면 그리지 않고, FAILED(정적)면 invalidate 하지 않는다.
     */
    fun renderExternalFrame(externalPhase: Float, dtMs: Float) {
        val p = ((externalPhase % 1f) + 1f) % 1f
        val wasFading = crossfade < 1f
        if (wasFading) {
            crossfade = (crossfade + dtMs.coerceAtLeast(0f) / OverlayMotionPolicy.INDICATOR_MODE_CROSSFADE_MS).coerceAtMost(1f)
            if (crossfade >= 1f) prevMode = mode
        }
        // FAILED 정적 아이콘 — 크로스페이드가 끝난 뒤에는 매 틱 다시 그리지 않는다.
        if (mode == IndicatorMode.FAILED && !wasFading) return
        phase = p
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = dp(16f).roundToInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        if (crossfade < 1f && prevMode != mode) {
            drawMode(canvas, prevMode, cx, cy, 1f - crossfade)
            drawMode(canvas, mode, cx, cy, crossfade)
        } else {
            drawMode(canvas, mode, cx, cy, 1f)
        }
    }

    private fun drawMode(canvas: Canvas, m: IndicatorMode, cx: Float, cy: Float, factor: Float) {
        val f = factor.coerceIn(0f, 1f)
        if (f <= 0f) return
        when (m) {
            IndicatorMode.CONNECTING -> drawDot(canvas, cx, cy, COLOR_AMBER, (0.40f + 0.60f * breath(phase)) * f)
            IndicatorMode.FAILED -> drawDot(canvas, cx, cy, COLOR_RED, f)
            IndicatorMode.LISTENING -> drawDot(canvas, cx, cy, COLOR_BLUE, (0.50f + 0.50f * breath(phase)) * f)
            IndicatorMode.THINKING -> drawThreeDots(canvas, cx, cy, f)
            IndicatorMode.EXECUTING -> drawExecuting(canvas, cx, cy, f)
            IndicatorMode.SPEAKING -> drawThreeBars(canvas, cx, cy, f)
        }
    }

    /** 0..1 -> 0..1..0 부드러운 호흡 곡선. */
    private fun breath(p: Float): Float = 0.5f - 0.5f * kotlin.math.cos(2.0 * Math.PI * p).toFloat()

    private fun drawDot(canvas: Canvas, cx: Float, cy: Float, color: Int, alpha: Float) {
        paint.color = Color.argb((alpha.coerceIn(0f, 1f) * 255f).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawCircle(cx, cy, dp(3f), paint)
    }

    private fun drawThreeDots(canvas: Canvas, cx: Float, cy: Float, factor: Float) {
        val dotR = dp(1.5f)
        val gap = dp(5.5f)
        for (i in 0..2) {
            val x = cx + (i - 1) * gap
            // 각 점이 120ms(주기의 약 0.133)씩 늦게 호흡한다.
            val shifted = (phase - i * 0.133f + 1f) % 1f
            val a = (0.30f + 0.65f * breath(shifted)) * factor
            paint.color = Color.argb((a.coerceIn(0f, 1f) * 255f).roundToInt(), Color.red(COLOR_GRAY), Color.green(COLOR_GRAY), Color.blue(COLOR_GRAY))
            canvas.drawCircle(x, cy, dotR, paint)
        }
    }

    private fun drawExecuting(canvas: Canvas, cx: Float, cy: Float, factor: Float) {
        // 바깥 링: 0.35 → 0 으로 옅어지며 퍼진다.
        val ringAlpha = 0.35f * (1f - phase) * factor
        val ringR = dp(5f + 4f * phase)
        paint.color = Color.argb((ringAlpha.coerceIn(0f, 1f) * 255f).roundToInt(), Color.red(COLOR_BLUE_LIGHT), Color.green(COLOR_BLUE_LIGHT), Color.blue(COLOR_BLUE_LIGHT))
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.2f)
        ringRect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
        canvas.drawOval(ringRect, paint)
        paint.style = Paint.Style.FILL
        drawDot(canvas, cx, cy, COLOR_BLUE_LIGHT, factor)
    }

    private fun drawThreeBars(canvas: Canvas, cx: Float, cy: Float, factor: Float) {
        val barW = dp(2.5f)
        val gap = dp(2f)
        val totalW = barW * 3 + gap * 2
        val startX = cx - totalW / 2f
        val minH = dp(4f)
        val maxH = dp(11f)
        val baseAlpha = Color.alpha(COLOR_TEXT)
        val a = (baseAlpha * factor).roundToInt().coerceIn(0, 255)
        paint.color = Color.argb(a, Color.red(COLOR_TEXT), Color.green(COLOR_TEXT), Color.blue(COLOR_TEXT))
        for (i in 0..2) {
            val shifted = (phase + i * 0.22f) % 1f
            val wave = 0.5f - 0.5f * kotlin.math.cos(2.0 * Math.PI * shifted).toFloat()
            val h = minH + (maxH - minH) * wave
            val x = startX + i * (barW + gap)
            ringRect.set(x, cy - h / 2f, x + barW, cy + h / 2f)
            canvas.drawRoundRect(ringRect, barW / 2f, barW / 2f, paint)
        }
    }

    companion object {
        private val COLOR_BLUE = Color.parseColor("#3B82F6")
        private val COLOR_BLUE_LIGHT = Color.parseColor("#60A5FA")
        private val COLOR_GRAY = Color.parseColor("#A1A1AA")
        private val COLOR_AMBER = Color.parseColor("#F59E0B")
        private val COLOR_RED = Color.parseColor("#EF4444")
        private val COLOR_TEXT = Color.parseColor("#F4F4F5")

        /** v1.2.9-test (code 67): 모드별 호흡 주기(ms) — 컨트롤러 indicatorPhase 적분에 쓴다. */
        fun periodMsOf(m: IndicatorMode): Float = when (m) {
            IndicatorMode.CONNECTING -> 1000f
            IndicatorMode.LISTENING -> 1600f
            IndicatorMode.THINKING -> 900f
            IndicatorMode.EXECUTING -> 950f
            IndicatorMode.SPEAKING -> 550f
            IndicatorMode.FAILED -> 1600f
        }
    }
}
