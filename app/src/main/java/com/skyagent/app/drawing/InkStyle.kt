package com.skyagent.app.drawing

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * v1.2.8-test (code 62): 화면 위 잉크 드로잉 레이어(InkOverlayView)의 스타일·타이밍 순수 정책.
 *
 * v1.2.2 의 `draw_path`/`draw_shape` 는 접근성 `dispatchGesture` 로 실제 손가락 드래그를 보내는 방식이라
 * 그리기 캔버스가 없는 앱에서는 스크롤/무반응으로 소비되고 아무 선도 남지 않았다(사용자: "그림 그리기 기능이 없어졌다").
 * code 62 부터는 어느 앱 위에서든 보이는 TYPE_ACCESSIBILITY_OVERLAY 잉크 레이어(1080p급 GPU 3-Pass 스트로크)에
 * 곡선·도형·화살표를 그리고, 실제 드로잉 캔버스 앱에서만(자동 감지 또는 mode="touch") dispatchGesture 를 쓴다.
 *
 * Android 의존성 없는 순수 Kotlin — 색 팔레트·굵기·유지 시간·등장(draw-in)·페이드 계산·화살표 기하를
 * JVM 단위 테스트(InkStyleTest)에서 검증한다. (제미나이 Round 5 협업 설계)
 */
object InkStyle {

    const val DEFAULT_COLOR = "blue"
    const val DEFAULT_WIDTH_DP = 4.0f
    const val MIN_WIDTH_DP = 2.0f
    const val MAX_WIDTH_DP = 10.0f

    /** hold(ttl) 기본 10초, 2~30초. 0/음수는 기본값. */
    const val DEFAULT_HOLD_MS = 10_000L
    const val MIN_HOLD_MS = 2_000L
    const val MAX_HOLD_MS = 30_000L

    /** 유지가 끝나고 사라질 때의 페이드아웃. */
    const val FADE_OUT_MS = 450L
    /** 새 드로잉이 들어올 때 오래된 그룹을 밀어낼 때의 빠른 페이드. */
    const val EVICT_FADE_MS = 250L
    /** clear_highlights 등 일괄 삭제 페이드. */
    const val CLEAR_FADE_MS = 180L

    /** draw-in 기본 650ms, 250~1800ms — 실제 펜이 긋는 듯한 속도. */
    const val DEFAULT_DRAW_MS = 650L
    const val MIN_DRAW_MS = 250L
    const val MAX_DRAW_MS = 1_800L

    /** 여러 획(화살표 머리·다중 strokes) 사이 시작 간격과 전체 자동 길이 상한. */
    const val STROKE_GAP_MS = 50L
    const val MAX_TOTAL_DRAW_MS = 2_400L

    /** 동시에 유지하는 드로잉 그룹/획 상한 — 넘치면 가장 오래된 그룹부터 빠른 페이드로 축출. */
    const val MAX_GROUPS = 8
    const val MAX_STROKES = 48

    /** GPU 3-Pass 스트로크 비율 — ① 글로우 2.4배(알파 0.22) ② 대비 림(본선+2.5dp, #09090B 55%) ③ 코어. */
    const val GLOW_WIDTH_FACTOR = 2.4f
    const val GLOW_ALPHA = 0.22f
    const val RIM_EXTRA_DP = 2.5f
    const val RIM_ALPHA = 0.55f
    const val RIM_COLOR = 0xFF09090B.toInt()

    /** 화살표 머리 — 몸통 길이의 22% 를 14~28dp 범위로 제한, 날개 ±28°. */
    const val ARROW_HEAD_RATIO = 0.22f
    const val ARROW_HEAD_MIN_DP = 14f
    const val ARROW_HEAD_MAX_DP = 28f
    const val ARROW_WING_DEG = 28f
    /**
     * 샤프트가 68% 그려지면 머리 날개가 펼쳐지기 시작해 32% 동안 완성된다.
     * (시작 + 지속 = 1.00 — Round 6 리뷰: 0.80+0.35=1.15 로 머리가 덜 그려진 채 끝나던 P0 수정)
     */
    const val ARROW_HEAD_START_FRAC = 0.68f
    const val ARROW_HEAD_DRAW_FRAC = 0.32f

    /** 펜촉 발광 점 지름(dp)과 완료 후 페이드. */
    const val TIP_GLOW_DP = 6f
    const val TIP_GLOW_MS = 160L

    /** 옵시디언 다크 톤(#09090B·#1A1A1F)과 밝은 앱 화면 모두에서 읽히는 고대비 팔레트. */
    private val PALETTE: Map<String, Int> = linkedMapOf(
        "blue" to 0xFF3B82F6.toInt(),
        "cyan" to 0xFF22D3EE.toInt(),
        "amber" to 0xFFF59E0B.toInt(),
        "red" to 0xFFF43F5E.toInt(),
        "green" to 0xFF10B981.toInt(),
        "white" to 0xFFF4F4F5.toInt()
    )

    val COLOR_KEYS: List<String> get() = PALETTE.keys.toList()

    /** 색 이름(한/영)을 팔레트 키로 정규화한다. 모르는 이름·빈 값은 기본 blue. */
    fun canonicalColor(raw: String): String {
        val n = raw.trim().lowercase()
        if (n.isEmpty()) return DEFAULT_COLOR
        return when (n) {
            "blue", "sky", "파랑", "파란", "파란색", "하늘", "하늘색", "블루" -> "blue"
            "cyan", "aqua", "teal", "청록", "시안", "하늘빛" -> "cyan"
            "amber", "yellow", "orange", "노랑", "노란", "노란색", "주황", "주황색", "옐로" -> "amber"
            "red", "coral", "rose", "빨강", "빨간", "빨간색", "레드" -> "red"
            "green", "mint", "초록", "초록색", "녹색", "그린" -> "green"
            "white", "하양", "흰색", "화이트" -> "white"
            else -> if (n in PALETTE) n else DEFAULT_COLOR
        }
    }

    fun resolveColor(canonical: String): Int = PALETTE[canonical] ?: PALETTE.getValue(DEFAULT_COLOR)

    /** 24비트 RGB 밝기(Luma) — 밝은 색 여부(대비 검증용). */
    fun isLight(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (0.299 * r + 0.587 * g + 0.114 * b) >= 150.0
    }

    fun clampWidthDp(dp: Float): Float =
        if (dp.isNaN() || dp <= 0f) DEFAULT_WIDTH_DP else dp.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP)

    fun clampHoldMs(ms: Long): Long = if (ms <= 0L) DEFAULT_HOLD_MS else ms.coerceIn(MIN_HOLD_MS, MAX_HOLD_MS)

    fun clampDrawMs(ms: Long): Long = if (ms <= 0L) DEFAULT_DRAW_MS else ms.coerceIn(MIN_DRAW_MS, MAX_DRAW_MS)

    /** 대비 림 두께(px) = 본선 + RIM_EXTRA_DP. */
    fun rimWidthPx(strokeWidthPx: Float, density: Float): Float =
        strokeWidthPx + RIM_EXTRA_DP * density.coerceAtLeast(0.1f)

    /** 글로우 두께(px) = 본선 × 2.4. */
    fun glowWidthPx(strokeWidthPx: Float): Float = strokeWidthPx * GLOW_WIDTH_FACTOR

    /** 0..1 구간 t 를 easeOutCubic 으로 완화한 draw-in 진행률(시작은 빠르고 끝에서 부드럽게 안착). */
    fun drawProgress(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        val inv = 1f - x
        return 1f - inv * inv * inv
    }

    /**
     * 경과 시간(ms) 기준 불투명도.
     * drawMs 동안 그려지고, holdMs 유지 후 fadeMs 동안 1 → 0 으로 사라진다.
     */
    fun alphaAt(elapsedMs: Long, drawMs: Long, holdMs: Long, fadeMs: Long = FADE_OUT_MS): Float {
        val e = elapsedMs.coerceAtLeast(0L)
        val drawEnd = drawMs.coerceAtLeast(0L)
        val holdEnd = drawEnd + holdMs.coerceAtLeast(0L)
        if (e <= holdEnd) return 1f
        if (fadeMs <= 0L) return 0f
        val fadeT = ((e - holdEnd).toFloat() / fadeMs.toFloat()).coerceIn(0f, 1f)
        return 1f - fadeT
    }

    fun isExpired(elapsedMs: Long, drawMs: Long, holdMs: Long, fadeMs: Long = FADE_OUT_MS): Boolean =
        elapsedMs >= drawMs.coerceAtLeast(0L) + holdMs.coerceAtLeast(0L) + fadeMs.coerceAtLeast(0L)

    /** draw-in 중이면 보여 줄 경로 길이 비율, 완료면 1. */
    fun trimFraction(elapsedMs: Long, drawMs: Long): Float {
        if (drawMs <= 0L) return 1f
        return drawProgress(elapsedMs.toFloat() / drawMs.toFloat())
    }

    /** 펜촉 발광 점 알파 — 마지막 획이 그려지는 동안만 보이고 완료 후 TIP_GLOW_MS 동안 사라진다. */
    fun tipAlpha(elapsedMs: Long, drawMs: Long): Float {
        if (drawMs <= 0L) return 0f
        if (elapsedMs < 0L) return 0f
        if (elapsedMs <= drawMs) return 1f
        val over = elapsedMs - drawMs
        if (over >= TIP_GLOW_MS) return 0f
        return 1f - over.toFloat() / TIP_GLOW_MS.toFloat()
    }

    data class ArrowGeometry(
        val tail: DrawingEngine.Pt,
        val tip: DrawingEngine.Pt,
        val wing1: DrawingEngine.Pt,
        val wing2: DrawingEngine.Pt
    )

    /**
     * 두 점(꼬리 → 촉)으로 화살표 기하를 만든다. 날개 길이는 몸통의 22% 를
     * [minHeadPx]~[maxHeadPx] 로 제한하고, 뒤쪽 방향에서 ±28° 벌린다. 모든 점은 [0,maxX]×[0,maxY] 클램프.
     */
    fun arrowFromPoints(
        tail: DrawingEngine.Pt,
        tip: DrawingEngine.Pt,
        maxX: Float,
        maxY: Float,
        minHeadPx: Float = 0f,
        maxHeadPx: Float = Float.MAX_VALUE
    ): ArrowGeometry {
        val dx = tip.x - tail.x
        val dy = tip.y - tail.y
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1e-3f)
        val lo = minHeadPx.coerceAtLeast(0f)
        val hi = max(maxHeadPx, lo)
        val headLen = (len * ARROW_HEAD_RATIO).coerceIn(lo, hi)
        val backAng = atan2((-dy).toDouble(), (-dx).toDouble())
        val wingRad = Math.toRadians(ARROW_WING_DEG.toDouble())
        fun cl(x: Float, y: Float) = DrawingEngine.Pt(
            x.coerceIn(0f, maxX.coerceAtLeast(0f)),
            y.coerceIn(0f, maxY.coerceAtLeast(0f))
        )
        return ArrowGeometry(
            tail = cl(tail.x, tail.y),
            tip = cl(tip.x, tip.y),
            wing1 = cl(tip.x + (headLen * cos(backAng + wingRad)).toFloat(), tip.y + (headLen * sin(backAng + wingRad)).toFloat()),
            wing2 = cl(tip.x + (headLen * cos(backAng - wingRad)).toFloat(), tip.y + (headLen * sin(backAng - wingRad)).toFloat())
        )
    }

    /**
     * 박스 [l,t,r,b] 에 맞춘 화살표 기하 — 꼬리는 왼쪽 아래, 촉은 오른쪽 위(↗).
     * rotationDeg 는 박스 중심 기준 시계 방향 회전(0=↗, 45=→, 90=↘, -45=↑).
     */
    fun arrowGeometry(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        rotationDeg: Float = 0f,
        maxX: Float,
        maxY: Float,
        minHeadPx: Float = 0f,
        maxHeadPx: Float = Float.MAX_VALUE
    ): ArrowGeometry {
        val left = min(l, r)
        val right = max(l, r)
        val top = min(t, b)
        val bottom = max(t, b)
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val rad = Math.toRadians(rotationDeg.toDouble())
        val cs = cos(rad).toFloat()
        val sn = sin(rad).toFloat()
        fun rot(p: DrawingEngine.Pt): DrawingEngine.Pt {
            val ox = p.x - cx
            val oy = p.y - cy
            return DrawingEngine.Pt(cx + ox * cs - oy * sn, cy + ox * sn + oy * cs)
        }
        val base = arrowFromPoints(
            DrawingEngine.Pt(left, bottom), DrawingEngine.Pt(right, top),
            Float.MAX_VALUE, Float.MAX_VALUE, minHeadPx, maxHeadPx
        )
        return ArrowGeometry(
            tail = clampPt(rot(base.tail), maxX, maxY),
            tip = clampPt(rot(base.tip), maxX, maxY),
            wing1 = clampPt(rot(base.wing1), maxX, maxY),
            wing2 = clampPt(rot(base.wing2), maxX, maxY)
        )
    }

    private fun clampPt(p: DrawingEngine.Pt, maxX: Float, maxY: Float): DrawingEngine.Pt =
        DrawingEngine.Pt(p.x.coerceIn(0f, maxX.coerceAtLeast(0f)), p.y.coerceIn(0f, maxY.coerceAtLeast(0f)))
}
