package com.skyagent.app.drawing

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v1.2.2: 자유 그리기·윤곽선 엔진 (순수 Kotlin — Android 의존성 없음).
 *
 * 제미나이(Neon 높음) 협업 + AOSP GestureDescription/MotionEventGenerator 소스 대조로 검증한 설계:
 *  - AOSP StrokeDescription 은 Path 를 호 길이(arc-length) 기준 등속으로만 이동한다.
 *      (mTimeToLengthConversion = length / duration, PathMeasure.getPosTan 로 샘플)
 *  - API 30+ dispatchGesture 샘플 간격 = 1000 / display.refreshRate (60Hz=16ms, 120Hz=8ms),
 *    API 26~29 는 100ms 고정. → 샘플 간 이동 거리가 3~8px 을 넘지 않도록 속도를 정한다.
 *  - 샘플이 꼭짓점을 건너뛰면 모서리가 깎이므로:
 *      · 곡선: 모든 점을 정확히 지나는 Centripetal Catmull-Rom → Cubic Bézier(cubicTo) (중점 quadTo 는 안쪽으로 수축해 크기가 작아짐)
 *      · 각진 도형(별·사각형 등): 직선 연결 + 느린 속도(CORNER)
 *      · 닫힌 윤곽선: 시작점 방향으로 4px 정도 겹쳐 이어 그려 1~2px 틈새 제거
 *  - Bézier 제어점까지 [0, maxX]×[0, maxY] 로 클램프 (AOSP 는 Path bounds 음수를 금지 → IllegalArgumentException)
 *  - 여러 획은 1획=1 StrokeDescription(단일 contour)로 만들어 획 사이 60ms 간격으로 순차 dispatchGesture.
 *    (continueStroke 체이닝은 일부 기기에서 onCancelled/잉크 뭉침이 보고되어 쓰지 않는다.)
 */
object DrawingEngine {

    const val MAX_POINTS_PER_STROKE = 2000
    const val MAX_STROKES = 48
    const val MIN_STROKE_MS = 120L
    /** API 30+ 단일 획 최대 시간(ms). 60초 상한은 GestureDescription.getMaxGestureDuration(), 실전은 더 짧게. */
    const val MAX_STROKE_MS = 6000L
    /** API 26~29(100ms 고정 샘플링) 단일 획 최대 시간(ms). */
    const val MAX_STROKE_MS_LEGACY = 12000L
    /** 한 gesture 안에서 획 하나만 쓰므로 AOSP 최대 stroke 수(≥10)와 무관하지만, 안전 상한으로 참고. */
    const val CLOSED_OVERLAP_PX = 4f

    data class Pt(val x: Float, val y: Float)

    data class CubicSeg(val c1: Pt, val c2: Pt, val end: Pt)

    data class ShapeResult(
        val points: List<Pt>,
        val closed: Boolean,
        val smooth: Boolean,
        val mode: DrawMode
    )

    enum class DrawMode { STRAIGHT, CURVE, CORNER }

    // ---------------------------------------------------------------- 점 파싱 · 정규화 유틸

    private val NUMBER_REGEX = Regex("[-+]?(?:\\d+\\.?\\d*|\\.\\d+)")
    private val SEPARATOR_REGEX = Regex("[\\s,;]+")

    /**
     * 문자열에서 숫자 쌍을 읽어 점 목록으로 만든다.
     *  "100,200 300,400" · "100,200; 300,400" · "100 200 300 400" · "[100,200],[300,400]" 모두 허용.
     */
    fun parsePointString(text: String): List<Pt> {
        val tokens = text.split(SEPARATOR_REGEX)
            .mapNotNull { tok -> NUMBER_REGEX.find(tok)?.value?.toFloatOrNull() }
        if (tokens.size < 4) return emptyList()
        val pts = ArrayList<Pt>(tokens.size / 2)
        var i = 0
        while (i + 1 < tokens.size) {
            pts.add(Pt(tokens[i], tokens[i + 1]))
            i += 2
        }
        return pts
    }

    /** 연속으로 같은(0.2px 미만) 점을 제거하고, 너무 많으면 균등하게 솎아낸다. */
    fun cleanPoints(points: List<Pt>, maxPoints: Int = MAX_POINTS_PER_STROKE): List<Pt> {
        val out = ArrayList<Pt>(min(points.size, maxPoints))
        for (p in points) {
            if (!p.x.isFinite() || !p.y.isFinite()) continue
            val last = out.lastOrNull()
            if (last == null || hypot((p.x - last.x).toDouble(), (p.y - last.y).toDouble()) > 0.2) {
                out.add(p)
            }
        }
        if (out.size <= maxPoints) return out
        val step = (out.size - 1).toFloat() / (maxPoints - 1).toFloat()
        val dec = ArrayList<Pt>(maxPoints)
        for (i in 0 until maxPoints) {
            dec.add(out[(i * step).toInt().coerceIn(0, out.size - 1)])
        }
        dec[dec.lastIndex] = out.last()
        return dec
    }

    /**
     * 중심 (cx, cy), 반지름 (rx, ry) 타원 위의 점 n 개 (화면 픽셀 좌표).
     * 시작 각도 -90°(위쪽)에서 시계 방향.
     */
    fun ellipsePoints(cx: Float, cy: Float, rx: Float, ry: Float, n: Int): List<Pt> {
        val count = n.coerceIn(8, 512)
        val out = ArrayList<Pt>(count)
        for (i in 0 until count) {
            val th = -PI / 2.0 + 2.0 * PI * i / count
            out.add(Pt(cx + (rx * cos(th)).toFloat(), cy + (ry * sin(th)).toFloat()))
        }
        return out
    }

    private fun ellipseSampleCount(rx: Float, ry: Float): Int {
        val a = abs(rx).toDouble()
        val b = abs(ry).toDouble()
        // 라마누잔 근사 둘레
        val perim = PI * (3.0 * (a + b) - sqrt((3.0 * a + b) * (a + 3.0 * b)))
        // 10px 간격 목표, 32~160개
        return (perim / 10.0).toInt().coerceIn(32, 160)
    }

    // ---------------------------------------------------------------- Catmull-Rom → Cubic Bézier

    private fun knotDelta(a: Pt, b: Pt): Float =
        hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble()).toFloat().coerceAtLeast(1e-3f).pow(0.5f)

    /**
     * Centripetal Catmull-Rom(α=0.5) 스플라인을 Cubic Bézier 세그먼트 목록으로 변환.
     * Path 는 points[0] 에서 moveTo 한 뒤, 반환된 각 세그먼트를 cubicTo(c1, c2, end) 로 이으면 된다.
     * 모든 원본 점을 정확히 지나며(안쪽 수축 없음) 급격한 오버슈트를 줄인다.
     * 제어점은 [0,maxX]×[0,maxY] 로 클램프한다(AOSP 음수 bounds 금지 대응).
     */
    fun catmullRomSegments(
        rawPoints: List<Pt>,
        closed: Boolean,
        maxX: Float,
        maxY: Float
    ): List<CubicSeg> {
        val pts = cleanPoints(rawPoints)
        val n = pts.size
        if (n < 3) return emptyList()

        fun clampX(v: Float) = v.coerceIn(0f, maxX.coerceAtLeast(0f))
        fun clampY(v: Float) = v.coerceIn(0f, maxY.coerceAtLeast(0f))

        fun tangentAt(i: Int): Pt {
            val cur = pts[i]
            if (!closed && i == 0) {
                val next = pts[1]
                val dNext = knotDelta(cur, next)
                return Pt((next.x - cur.x) / dNext, (next.y - cur.y) / dNext)
            }
            if (!closed && i == n - 1) {
                val prev = pts[n - 2]
                val dPrev = knotDelta(prev, cur)
                return Pt((cur.x - prev.x) / dPrev, (cur.y - prev.y) / dPrev)
            }
            val prev = pts[(i - 1 + n) % n]
            val next = pts[(i + 1) % n]
            val dPrev = knotDelta(prev, cur)
            val dNext = knotDelta(cur, next)
            val vPrevX = (cur.x - prev.x) / dPrev
            val vPrevY = (cur.y - prev.y) / dPrev
            val vNextX = (next.x - cur.x) / dNext
            val vNextY = (next.y - cur.y) / dNext
            // non-uniform Catmull-Rom tangent: (vNext*dPrev + vPrev*dNext) / (dPrev + dNext)
            val mx = (vNextX * dPrev + vPrevX * dNext) / (dPrev + dNext)
            val my = (vNextY * dPrev + vPrevY * dNext) / (dPrev + dNext)
            return Pt(mx, my)
        }

        val segCount = if (closed) n else n - 1
        val out = ArrayList<CubicSeg>(segCount)
        for (i in 0 until segCount) {
            val j = (i + 1) % n
            val p1 = pts[i]
            val p2 = pts[j]
            val dt = knotDelta(p1, p2)
            val m1 = tangentAt(i)
            val m2 = tangentAt(j)
            val c1 = Pt(clampX(p1.x + m1.x * dt / 3f), clampY(p1.y + m1.y * dt / 3f))
            val c2 = Pt(clampX(p2.x - m2.x * dt / 3f), clampY(p2.y - m2.y * dt / 3f))
            val end = Pt(clampX(p2.x), clampY(p2.y))
            out.add(CubicSeg(c1, c2, end))
        }
        return out
    }

    // ---------------------------------------------------------------- 도형 윤곽선 (화면 픽셀 박스 기준)

    /**
     * 도형 이름을 정규화한다.
     *  circle·ellipse·square·rectangle/rect·triangle·diamond·pentagon·hexagon·polygon·star·heart
     */
    fun canonicalShape(raw: String): String {
        return when (raw.trim().lowercase()) {
            "circle", "round", "ring", "oval", "원", "동그라미", "원형" -> "circle"
            "ellipse", "타원" -> "ellipse"
            "square", "정사각형", "네모" -> "square"
            "rectangle", "rect", "직사각형", "사각형", "박스" -> "rectangle"
            "triangle", "trisngle", "삼각형" -> "triangle"
            "diamond", "rhombus", "마름모" -> "diamond"
            "pentagon", "오각형" -> "pentagon"
            "hexagon", "육각형" -> "hexagon"
            "polygon", "다각형" -> "polygon"
            "star", "별", "별모양" -> "star"
            "heart", "하트", "심장" -> "heart"
            "arrow", "화살표", "화살", "arrow_pointer" -> "arrow"
            else -> "circle"
        }
    }

    /**
     * 지정한 화면 픽셀 박스 [left, top, right, bottom] 에 '딱 맞게' 도형 윤곽선 점들을 만든다.
     *  - circle: 항상 픽셀 기준 진원(min(박스 가로, 세로) 지름) — 정규화 좌표의 종횡비 왜곡을 피한다.
     *  - ellipse: 박스에 꽉 차는 타원
     *  - square: 박스 안 최대 정사각형, rectangle: 박스 그대로
     *  - triangle/pentagon/hexagon/polygon: sides 각형을 박스에 꽉 차게(꼭대기 꼭짓점)
     *  - diamond: 마름모(꼭대기 꼭짓점)
     *  - star: spikes 개 별(innerRatio 안쪽 반지름 비율), box 에 꽉 차게
     *  - heart: 하트 곡선을 box 에 꽉 차게
     * rotationDeg 는 박스 중심 기준 시계 방향 회전.
     */
    fun shapeOutline(
        shapeRaw: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        rotationDeg: Float = 0f,
        sides: Int = 6,
        spikes: Int = 5,
        innerRatio: Float = 0.4f,
        maxX: Float,
        maxY: Float
    ): ShapeResult {
        val shape = canonicalShape(shapeRaw)
        var l = min(left, right)
        var r = max(left, right)
        var t = min(top, bottom)
        var b = max(top, bottom)
        if (r - l < 2f) { val c = (l + r) / 2f; l = c - 1f; r = c + 1f }
        if (b - t < 2f) { val c = (t + b) / 2f; t = c - 1f; b = c + 1f }
        val cx = (l + r) / 2f
        val cy = (t + b) / 2f
        val w = r - l
        val h = b - t
        val rx = w / 2f
        val ry = h / 2f

        val pts: List<Pt>
        val closed = true
        val smooth: Boolean
        val mode: DrawMode

        when (shape) {
            "circle" -> {
                val rr = min(rx, ry)
                pts = ellipsePoints(cx, cy, rr, rr, ellipseSampleCount(rr, rr))
                smooth = false
                mode = DrawMode.CURVE
            }
            "ellipse" -> {
                pts = ellipsePoints(cx, cy, rx, ry, ellipseSampleCount(rx, ry))
                smooth = false
                mode = DrawMode.CURVE
            }
            "square" -> {
                val half = min(rx, ry)
                pts = listOf(
                    Pt(cx - half, cy - half),
                    Pt(cx + half, cy - half),
                    Pt(cx + half, cy + half),
                    Pt(cx - half, cy + half)
                )
                smooth = false
                mode = DrawMode.CORNER
            }
            "rectangle" -> {
                pts = listOf(
                    Pt(l, t), Pt(r, t), Pt(r, b), Pt(l, b)
                )
                smooth = false
                mode = DrawMode.CORNER
            }
            "diamond" -> {
                pts = fitToBox(regularPolygon(0f, 0f, 1f, 1f, 4), l, t, r, b)
                smooth = false
                mode = DrawMode.CORNER
            }
            "triangle" -> {
                pts = fitToBox(regularPolygon(0f, 0f, 1f, 1f, 3), l, t, r, b)
                smooth = false
                mode = DrawMode.CORNER
            }
            "pentagon" -> {
                pts = fitToBox(regularPolygon(0f, 0f, 1f, 1f, 5), l, t, r, b)
                smooth = false
                mode = DrawMode.CORNER
            }
            "hexagon" -> {
                pts = fitToBox(regularPolygon(0f, 0f, 1f, 1f, 6), l, t, r, b)
                smooth = false
                mode = DrawMode.CORNER
            }
            "polygon" -> {
                pts = fitToBox(regularPolygon(0f, 0f, 1f, 1f, sides.coerceIn(3, 12)), l, t, r, b)
                smooth = false
                mode = DrawMode.CORNER
            }
            "star" -> {
                pts = fitToBox(
                    starPoints(0f, 0f, 1f, 1f, spikes.coerceIn(3, 12), innerRatio.coerceIn(0.15f, 0.95f)),
                    l, t, r, b
                )
                smooth = false
                mode = DrawMode.CORNER
            }
            "heart" -> {
                pts = heartPoints(l, t, r, b, 96)
                smooth = false
                mode = DrawMode.CURVE
            }
            else -> {
                val rr = min(rx, ry)
                pts = ellipsePoints(cx, cy, rr, rr, ellipseSampleCount(rr, rr))
                smooth = false
                mode = DrawMode.CURVE
            }
        }

        var result = pts
        if (rotationDeg != 0f) {
            val rad = Math.toRadians(rotationDeg.toDouble())
            val cs = cos(rad).toFloat()
            val sn = sin(rad).toFloat()
            result = pts.map { p ->
                val dx = p.x - cx
                val dy = p.y - cy
                Pt(cx + dx * cs - dy * sn, cy + dx * sn + dy * cs)
            }
        }
        result = result.map { p ->
            Pt(p.x.coerceIn(0f, maxX.coerceAtLeast(0f)), p.y.coerceIn(0f, maxY.coerceAtLeast(0f)))
        }
        return ShapeResult(points = cleanPoints(result), closed = closed, smooth = smooth, mode = mode)
    }

    private fun regularPolygon(cx: Float, cy: Float, rx: Float, ry: Float, n: Int): List<Pt> {
        val out = ArrayList<Pt>(n)
        for (i in 0 until n) {
            val th = -PI / 2.0 + 2.0 * PI * i / n
            out.add(Pt(cx + (rx * cos(th)).toFloat(), cy + (ry * sin(th)).toFloat()))
        }
        return out
    }

    /**
     * 점들의 실제 바운딩 박스를 [l,t,r,b] 에 정확히 맞춘다(가로·세로 각각 선형 매핑).
     * 육각형·오각형·별처럼 꼭대기 꼭짓점 기준으로는 좌우/아래가 박스에 닿지 않는 도형을
     * 요청한 박스에 '딱 맞게' 만든다.
     */
    private fun fitToBox(points: List<Pt>, l: Float, t: Float, r: Float, b: Float): List<Pt> {
        if (points.isEmpty()) return points
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (p in points) {
            if (p.x < minX) minX = p.x
            if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y
            if (p.y > maxY) maxY = p.y
        }
        val spanX = (maxX - minX).coerceAtLeast(1e-4f)
        val spanY = (maxY - minY).coerceAtLeast(1e-4f)
        val w = r - l
        val h = b - t
        return points.map { p ->
            Pt(l + (p.x - minX) / spanX * w, t + (p.y - minY) / spanY * h)
        }
    }

    private fun starPoints(cx: Float, cy: Float, rx: Float, ry: Float, spikes: Int, innerRatio: Float): List<Pt> {
        val out = ArrayList<Pt>(spikes * 2)
        for (i in 0 until spikes * 2) {
            val outer = i % 2 == 0
            val k = if (outer) 1f else innerRatio
            val th = -PI / 2.0 + PI * i / spikes
            out.add(Pt(cx + (rx * k * cos(th)).toFloat(), cy + (ry * k * sin(th)).toFloat()))
        }
        return out
    }

    private fun heartPoints(l: Float, t: Float, r: Float, b: Float, samples: Int): List<Pt> {
        val raw = ArrayList<Pt>(samples)
        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        for (i in 0 until samples) {
            val th = 2.0 * PI * i / samples
            val x = 16.0 * sin(th) * sin(th) * sin(th)
            // 화면 y 는 아래로 증가하므로 수학적 y 를 그대로 사용(위쪽이 작은 y)
            val y = -(13.0 * cos(th) - 5.0 * cos(2.0 * th) - 2.0 * cos(3.0 * th) - cos(4.0 * th))
            val px = x.toFloat()
            val py = y.toFloat()
            raw.add(Pt(px, py))
            if (px < minU) minU = px
            if (px > maxU) maxU = px
            if (py < minV) minV = py
            if (py > maxV) maxV = py
        }
        val spanU = (maxU - minU).coerceAtLeast(1e-3f)
        val spanV = (maxV - minV).coerceAtLeast(1e-3f)
        val w = r - l
        val h = b - t
        return raw.map { p ->
            Pt(l + (p.x - minU) / spanU * w, t + (p.y - minV) / spanV * h)
        }
    }

    // ---------------------------------------------------------------- 속도 · duration

    /**
     * 경로 길이(px)에 비례한 자동 duration(ms).
     *  - 속도(px/ms) = dpPerMs × density × API계수
     *      · STRAIGHT(직선 2점): 0.60 dp/ms — 꺾임이 없어 빠르게
     *      · CURVE(곡선·진원):   0.30 dp/ms — 샘플 간 2~5px
     *      · CORNER(각진 도형):  0.18 dp/ms — 꼭짓점 깎임 방지
     *  - API 26~29(100ms 고정 샘플링)는 속도를 절반으로 낮추고 최대 시간을 2배로 늘린다.
     */
    fun autoDurationMs(
        lengthPx: Float,
        density: Float,
        mode: DrawMode,
        api30OrNewer: Boolean
    ): Long {
        val baseDpPerMs = when (mode) {
            DrawMode.STRAIGHT -> 0.60f
            DrawMode.CURVE -> 0.30f
            DrawMode.CORNER -> 0.18f
        }
        val apiFactor = if (api30OrNewer) 1f else 0.5f
        val pxPerMs = (baseDpPerMs * density.coerceAtLeast(1f) * apiFactor).coerceAtLeast(0.08f)
        val maxMs = if (api30OrNewer) MAX_STROKE_MS else MAX_STROKE_MS_LEGACY
        return (lengthPx / pxPerMs).roundToLong().coerceIn(MIN_STROKE_MS, maxMs)
    }

    /** AI가 지정한 duration_ms 를 API 상한 안으로 보정한다. */
    fun clampDurationMs(requestedMs: Long, api30OrNewer: Boolean): Long {
        val maxMs = if (api30OrNewer) MAX_STROKE_MS else MAX_STROKE_MS_LEGACY
        return requestedMs.coerceIn(MIN_STROKE_MS, maxMs)
    }

    /** 직선 2점일 때의 모드. */
    fun modeForStroke(pointCount: Int, smooth: Boolean): DrawMode {
        return when {
            pointCount <= 2 -> DrawMode.STRAIGHT
            smooth -> DrawMode.CURVE
            else -> DrawMode.CORNER
        }
    }
}
