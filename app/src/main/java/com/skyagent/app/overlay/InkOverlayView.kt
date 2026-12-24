package com.skyagent.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.skyagent.app.drawing.DrawingEngine
import com.skyagent.app.drawing.InkStyle
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v1.2.8-test (code 62): 화면 위 잉크 드로잉 레이어 — TYPE_ACCESSIBILITY_OVERLAY 전체 화면 1창(온디맨드).
 *
 * 배경(사용자 피드백): code 61 까지 draw_path/draw_shape 는 dispatchGesture 로 실제 터치를 보내는 방식이라
 * 그리기 캔버스가 없는 일반 앱에서는 스크롤/무반응으로 소비되고 아무 그림도 남지 않았다.
 * code 62 는 "어느 앱 위에서든 즉시 보이는" 잉크 레이어(제미나이 Round 5 벤치마크: Epic Pen·ScreenBrush·
 * Zoom 주석·Skydive 오버레이 캔버스)를 기본으로 한다.
 *
 *  - 좌표는 정규화 0~1000 으로 저장 → 화면 회전/리사이즈 시 새 크기로 Path 재빌드.
 *  - GPU 3-Pass 스트로크: ① 글로우(2.4배, alpha 0.22) ② 대비 림(#09090B, alpha 0.55, 본선+2.5dp) ③ 코어.
 *    소프트웨어 레이어·BlurMaskFilter 없음(하드웨어 가속 100%, onDraw 에서 객체 할당 0).
 *  - draw-in(PathMeasure.getSegment 점진 + 펜촉 발광) → 유지(hold) → 페이드아웃 → 자동 제거.
 *  - 유휴(정적 유지) 구간에는 프레임 콜백을 멈추고 페이드 시작 시각에만 Handler 로 깨운다(배터리 0%).
 *  - 획이 모두 사라지면 onEmpty 를 호출해 OverlayController 가 창 자체를 내린다(금융 앱 터치 차단 방지).
 */
data class InkStrokeSpec(
    /** 평평한 정규화 좌표 [x0,y0,x1,y1,...] 0~1000. */
    val pointsNorm: FloatArray,
    val closed: Boolean = false,
    val smooth: Boolean = false,
    val colorKey: String = InkStyle.DEFAULT_COLOR,
    val widthDp: Float = InkStyle.DEFAULT_WIDTH_DP,
    val drawMs: Long = InkStyle.DEFAULT_DRAW_MS,
    val holdMs: Long = InkStyle.DEFAULT_HOLD_MS,
    val startDelayMs: Long = 0L
)

class InkOverlayView(context: Context) : View(context) {

    /** 획이 모두 사라졌을 때 호출 — 컨트롤러가 오버레이 창을 제거한다. */
    var onEmpty: (() -> Unit)? = null

    private val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    private val handler = Handler(Looper.getMainLooper())

    private class Stroke(
        val norm: FloatArray,
        val closed: Boolean,
        val smooth: Boolean,
        val color: Int,
        val widthPx: Float,
        val drawMs: Long,
        val holdMs: Long,
        val startDelayMs: Long,
        val groupId: Int
    ) {
        val path = Path()
        var length: Float = 0f
        var built: Boolean = false
        var startAt: Long = 0L
        var forcedFadeAt: Long = Long.MAX_VALUE
        var fadeMs: Long = InkStyle.FADE_OUT_MS
    }

    private val strokes = ArrayList<Stroke>()
    private val groups = ArrayDeque<Int>()
    private var nextGroupId = 1

    private val measure = PathMeasure()
    private val trimmed = Path()
    private val pos = FloatArray(2)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tipHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var attached = false
    private var frameScheduled = false
    private var wakeScheduled = false
    private var emptyNotified = false

    private val frameRunnable = Runnable {
        frameScheduled = false
        if (!attached) return@Runnable
        invalidate()
        scheduleNextLocked(SystemClock.uptimeMillis())
    }

    private val wakeRunnable = Runnable {
        wakeScheduled = false
        if (!attached) return@Runnable
        invalidate()
        scheduleNextLocked(SystemClock.uptimeMillis())
    }

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    private fun animationsEnabled(): Boolean = try {
        ValueAnimator.areAnimatorsEnabled()
    } catch (_: Throwable) {
        true
    }

    /** 한 번의 도구 호출 = 하나의 드로잉 그룹. 새 그룹을 추가하고 groupId 를 돌려준다. */
    fun addGroup(specs: List<InkStrokeSpec>): Int {
        if (specs.isEmpty() || width <= 0 || height <= 0) {
            // 크기가 아직 없으면 다음 레이아웃 패스에서 빌드되도록 그대로 보관한다.
        }
        val now = SystemClock.uptimeMillis()
        val gid = nextGroupId++
        groups.addLast(gid)
        // 최대 그룹 수를 넘으면 가장 오래된 그룹부터 빠른 페이드로 밀어낸다.
        while (groups.size > InkStyle.MAX_GROUPS) {
            val old = groups.removeFirst()
            for (s in strokes) {
                if (s.groupId == old) {
                    s.forcedFadeAt = min(s.forcedFadeAt, now)
                    s.fadeMs = min(s.fadeMs, InkStyle.EVICT_FADE_MS)
                }
            }
        }
        for (spec in specs) {
            val s = Stroke(
                norm = spec.pointsNorm,
                closed = spec.closed,
                smooth = spec.smooth,
                color = InkStyle.resolveColor(InkStyle.canonicalColor(spec.colorKey)),
                widthPx = InkStyle.clampWidthDp(spec.widthDp) * density,
                // 화살표 머리처럼 늦게 시작하는 보조 획은 전체 draw-in 안에 들어오도록 짧은 지속도 허용한다.
                drawMs = if (spec.startDelayMs > 0L) spec.drawMs.coerceIn(40L, InkStyle.MAX_DRAW_MS)
                else InkStyle.clampDrawMs(spec.drawMs),
                holdMs = InkStyle.clampHoldMs(spec.holdMs),
                startDelayMs = spec.startDelayMs.coerceAtLeast(0L),
                groupId = gid
            )
            s.startAt = now + s.startDelayMs
            buildIfNeeded(s)
            while (strokes.size >= InkStyle.MAX_STROKES) strokes.removeAt(0)
            strokes.add(s)
        }
        emptyNotified = false
        if (attached) {
            invalidate()
            scheduleNextLocked(now)
        }
        return gid
    }

    fun strokeCount(): Int = strokes.size

    /**
     * 바지인·■ 정지 시: 아직 draw-in 중이던 획만 150ms 페이드로 정리하고,
     * 이미 완성(Hold)된 획은 유지한다(완성된 동그라미를 보며 설명만 끊은 경우 맥락 유지).
     */
    fun cancelAnimatingGroups(fadeMs: Long = 150L) {
        val now = SystemClock.uptimeMillis()
        var touched = false
        for (s in strokes) {
            if (now < s.startAt + s.drawMs) {
                s.forcedFadeAt = min(s.forcedFadeAt, now)
                s.fadeMs = min(s.fadeMs, fadeMs.coerceAtLeast(40L))
                touched = true
            }
        }
        if (touched && attached) {
            invalidate()
            scheduleNextLocked(now)
        }
    }

    /** clear/바지인 페이드 중인 잔상이 있는가 — 이 동안에만 캡처에서 잉크를 가린다. */
    fun hasFadingOrClearingStroke(): Boolean {
        val now = SystemClock.uptimeMillis()
        val anim = animationsEnabled()
        for (s in strokes) {
            val drawEnd = s.startAt + (if (anim) s.drawMs else 0L)
            val holdEnd = min(drawEnd + s.holdMs, s.forcedFadeAt)
            if (s.forcedFadeAt <= now || now >= holdEnd) return true
        }
        return false
    }

    /** 모든 잉크를 지운다. immediate=false 면 180ms 페이드 후 창이 내려간다. */
    fun clearAll(immediate: Boolean = false) {
        if (strokes.isEmpty()) {
            notifyEmpty()
            return
        }
        if (immediate || !animationsEnabled()) {
            strokes.clear()
            groups.clear()
            handler.removeCallbacks(wakeRunnable)
            wakeScheduled = false
            invalidate()
            notifyEmpty()
            return
        }
        val now = SystemClock.uptimeMillis()
        for (s in strokes) {
            s.forcedFadeAt = min(s.forcedFadeAt, now)
            s.fadeMs = min(s.fadeMs, InkStyle.CLEAR_FADE_MS)
        }
        groups.clear()
        invalidate()
        scheduleNextLocked(now)
    }

    /** 뷰 제거 직전: 콜백·프레임 예약을 모두 멈추고 내용을 비운다. */
    fun teardown() {
        handler.removeCallbacks(wakeRunnable)
        wakeScheduled = false
        frameScheduled = false
        strokes.clear()
        groups.clear()
        onEmpty = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if (strokes.isNotEmpty()) scheduleNextLocked(SystemClock.uptimeMillis())
    }

    override fun onDetachedFromWindow() {
        attached = false
        handler.removeCallbacks(wakeRunnable)
        wakeScheduled = false
        frameScheduled = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 1 && h > 1 && (w != oldw || h != oldh)) {
            // 회전·리사이즈: 정규화 좌표로 Path 를 새 크기에 맞춰 다시 만든다.
            for (s in strokes) {
                s.built = false
                buildIfNeeded(s)
            }
            invalidate()
        }
    }

    private fun notifyEmpty() {
        if (emptyNotified) return
        emptyNotified = true
        val cb = onEmpty
        post { try { cb?.invoke() } catch (_: Throwable) { } }
    }

    private fun scheduleNextLocked(now: Long) {
        if (!attached) return
        val anim = animationsEnabled()
        var needsFrame = false
        var nextWake = Long.MAX_VALUE
        for (s in strokes) {
            val drawEnd = s.startAt + (if (anim) s.drawMs else 0L)
            val holdEnd = min(drawEnd + s.holdMs, s.forcedFadeAt)
            val fade = if (anim) s.fadeMs else 0L
            val exp = holdEnd + fade
            if (now < drawEnd) {
                needsFrame = true // draw-in 진행 중
            } else if (now < holdEnd) {
                // 정적 유지: 페이드 시작 시각에만 깨운다.
                if (holdEnd < nextWake) nextWake = holdEnd
            } else if (now < exp) {
                needsFrame = true // 페이드아웃 중
            }
        }
        if (needsFrame) {
            if (!frameScheduled) {
                frameScheduled = true
                postOnAnimation(frameRunnable)
            }
            return
        }
        if (nextWake != Long.MAX_VALUE) {
            if (!wakeScheduled) {
                wakeScheduled = true
                handler.postDelayed(wakeRunnable, (nextWake - now).coerceAtLeast(16L))
            }
        } else if (strokes.isEmpty()) {
            notifyEmpty()
        }
    }

    private fun buildIfNeeded(s: Stroke) {
        if (s.built) return
        val w = width
        val h = height
        // 창을 막 펼친 직후 아직 1×1 로 레이아웃됐을 수 있다 — 실제 크기가 잡힌 뒤 빌드한다.
        if (w <= 1 || h <= 1) return
        val maxX = (w - 1).toFloat().coerceAtLeast(0f)
        val maxY = (h - 1).toFloat().coerceAtLeast(0f)
        val n = s.norm.size / 2
        if (n < 2) {
            s.length = 0f
            s.built = true
            return
        }
        val px = ArrayList<DrawingEngine.Pt>(n)
        for (i in 0 until n) {
            px.add(
                DrawingEngine.Pt(
                    (s.norm[i * 2] / 1000f * maxX).coerceIn(0f, maxX),
                    (s.norm[i * 2 + 1] / 1000f * maxY).coerceIn(0f, maxY)
                )
            )
        }
        val clean = DrawingEngine.cleanPoints(px)
        val pts = if (clean.size >= 2) clean else listOf(px[0], px[px.lastIndex])
        val p = s.path
        p.reset()
        p.moveTo(pts[0].x, pts[0].y)
        if (s.smooth && pts.size >= 3) {
            val segs = DrawingEngine.catmullRomSegments(pts, s.closed, maxX, maxY)
            if (segs.isNotEmpty()) {
                for (seg in segs) p.cubicTo(seg.c1.x, seg.c1.y, seg.c2.x, seg.c2.y, seg.end.x, seg.end.y)
                if (s.closed) addClosedOverlap(p, pts, maxX, maxY)
            } else {
                for (i in 1 until pts.size) p.lineTo(pts[i].x, pts[i].y)
                if (s.closed) {
                    p.lineTo(pts[0].x, pts[0].y)
                    addClosedOverlap(p, pts, maxX, maxY)
                }
            }
        } else {
            for (i in 1 until pts.size) p.lineTo(pts[i].x, pts[i].y)
            if (s.closed) {
                p.lineTo(pts[0].x, pts[0].y)
                addClosedOverlap(p, pts, maxX, maxY)
            }
        }
        measure.setPath(p, false)
        s.length = measure.length
        s.built = true
    }

    private fun addClosedOverlap(path: Path, pts: List<DrawingEngine.Pt>, maxX: Float, maxY: Float) {
        if (pts.size < 2) return
        val dx = pts[1].x - pts[0].x
        val dy = pts[1].y - pts[0].y
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 0.5f) return
        val ratio = (DrawingEngine.CLOSED_OVERLAP_PX / len).coerceAtMost(0.5f)
        path.lineTo(
            (pts[0].x + dx * ratio).coerceIn(0f, maxX),
            (pts[0].y + dy * ratio).coerceIn(0f, maxY)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (strokes.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val anim = animationsEnabled()
        var tipDrawn = false
        var i = strokes.size - 1
        // 뒤에서부터(최신 획) 그려 펜촉은 가장 최근 획에만 붙인다.
        while (i >= 0) {
            val s = strokes[i]
            i--
            buildIfNeeded(s)
            val elapsed = now - s.startAt
            if (elapsed < 0L) continue
            val drawEnd = s.startAt + (if (anim) s.drawMs else 0L)
            val holdEnd = min(drawEnd + s.holdMs, s.forcedFadeAt)
            val fade = if (anim) s.fadeMs else 0L
            val exp = holdEnd + fade
            if (now >= exp || s.length < 0.5f) {
                strokes.remove(s)
                continue
            }
            val fadeStart = holdEnd
            val alpha = if (now <= fadeStart || fade <= 0L) 1f
            else (1f - (now - fadeStart).toFloat() / fade.toFloat()).coerceIn(0f, 1f)
            if (alpha <= 0.001f) continue
            val trim = if (!anim) 1f else InkStyle.trimFraction(elapsed, s.drawMs)
            if (trim <= 0.001f) continue

            val drawn: Path
            if (trim < 0.999f) {
                measure.setPath(s.path, false)
                trimmed.reset()
                measure.getSegment(0f, s.length * trim, trimmed, true)
                drawn = trimmed
            } else {
                drawn = s.path
            }

            // ① 글로우
            paint.strokeWidth = InkStyle.glowWidthPx(s.widthPx)
            paint.color = s.color
            paint.alpha = (InkStyle.GLOW_ALPHA * alpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawPath(drawn, paint)
            // ② 대비 림(#09090B 55%)
            paint.strokeWidth = InkStyle.rimWidthPx(s.widthPx, density)
            paint.color = InkStyle.RIM_COLOR
            paint.alpha = (InkStyle.RIM_ALPHA * alpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawPath(drawn, paint)
            // ③ 코어 잉크
            paint.strokeWidth = s.widthPx
            paint.color = s.color
            paint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawPath(drawn, paint)

            // 펜촉 발광 점 — 가장 최근에 그려지는 획에만.
            if (!tipDrawn && anim) {
                val tipA = InkStyle.tipAlpha(elapsed, s.drawMs)
                if (tipA > 0.01f) {
                    tipDrawn = true
                    measure.setPath(s.path, false)
                    measure.getPosTan(s.length * trim, pos, null)
                    val r = InkStyle.TIP_GLOW_DP * density / 2f
                    tipHaloPaint.color = s.color
                    tipHaloPaint.alpha = (0.30f * tipA * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawCircle(pos[0], pos[1], r * 2.2f, tipHaloPaint)
                    tipPaint.color = s.color
                    tipPaint.alpha = (0.95f * tipA * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawCircle(pos[0], pos[1], r, tipPaint)
                    paint.color = InkStyle.RIM_COLOR
                    paint.alpha = (0.75f * tipA * 255f).roundToInt().coerceIn(0, 255)
                    paint.strokeWidth = 1.5f * density
                    canvas.drawCircle(pos[0], pos[1], r, paint)
                }
            }
        }
        if (strokes.isEmpty()) notifyEmpty()
    }
}
