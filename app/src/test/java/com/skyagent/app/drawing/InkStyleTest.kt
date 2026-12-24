package com.skyagent.app.drawing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * v1.2.8-test (code 62): 오버레이 잉크 스타일·타이밍·화살표 기하 단위 테스트(순수 Kotlin).
 *  - 색 팔레트/한글·영문 별칭/기본값, 굵기·유지·draw-in 클램프
 *  - draw-in 진행률(easeOutCubic)·페이드아웃·만료·펜촉 알파
 *  - GPU 3-Pass 두께, 화살표 머리 비례·±28° 날개·회전·클램프
 */
class InkStyleTest {

    @Test
    fun paletteMapsKoreanAndEnglishAliasesToSixCanonicalKeys() {
        assertEquals(listOf("blue", "cyan", "amber", "red", "green", "white"), InkStyle.COLOR_KEYS)
        assertEquals("blue", InkStyle.canonicalColor(""))
        assertEquals("blue", InkStyle.canonicalColor("파란색"))
        assertEquals("cyan", InkStyle.canonicalColor("시안"))
        assertEquals("amber", InkStyle.canonicalColor("노랑"))
        assertEquals("red", InkStyle.canonicalColor("빨간"))
        assertEquals("green", InkStyle.canonicalColor("초록"))
        assertEquals("white", InkStyle.canonicalColor("흰색"))
        assertEquals("blue", InkStyle.canonicalColor("unknown-color"))
        assertEquals(0xFF3B82F6.toInt(), InkStyle.resolveColor("blue"))
        assertEquals(0xFF22D3EE.toInt(), InkStyle.resolveColor("cyan"))
        assertEquals(0xFFF59E0B.toInt(), InkStyle.resolveColor("amber"))
        assertEquals(0xFFF43F5E.toInt(), InkStyle.resolveColor("red"))
        assertEquals(0xFF10B981.toInt(), InkStyle.resolveColor("green"))
        assertEquals(0xFFF4F4F5.toInt(), InkStyle.resolveColor("white"))
        // 청록·흰색은 밝은 색, 림(#09090B)은 어두운 색 (파랑 #3B82F6 은 중간 톤)
        assertTrue(InkStyle.isLight(InkStyle.resolveColor("cyan")))
        assertTrue(InkStyle.isLight(InkStyle.resolveColor("white")))
        assertFalse(InkStyle.isLight(InkStyle.resolveColor("blue")))
        assertFalse(InkStyle.isLight(InkStyle.RIM_COLOR))
    }

    @Test
    fun widthHoldAndDrawDurationsAreClampedWithSaneDefaults() {
        assertEquals(InkStyle.DEFAULT_WIDTH_DP, InkStyle.clampWidthDp(Float.NaN))
        assertEquals(InkStyle.DEFAULT_WIDTH_DP, InkStyle.clampWidthDp(0f))
        assertEquals(InkStyle.MIN_WIDTH_DP, InkStyle.clampWidthDp(0.2f))
        assertEquals(InkStyle.MAX_WIDTH_DP, InkStyle.clampWidthDp(99f))
        assertEquals(6f, InkStyle.clampWidthDp(6f))

        assertEquals(InkStyle.DEFAULT_HOLD_MS, InkStyle.clampHoldMs(0L))
        assertEquals(InkStyle.MIN_HOLD_MS, InkStyle.clampHoldMs(10L))
        assertEquals(InkStyle.MAX_HOLD_MS, InkStyle.clampHoldMs(999_999L))
        assertEquals(10_000L, InkStyle.DEFAULT_HOLD_MS)

        assertEquals(InkStyle.DEFAULT_DRAW_MS, InkStyle.clampDrawMs(0L))
        assertEquals(InkStyle.MIN_DRAW_MS, InkStyle.clampDrawMs(1L))
        assertEquals(InkStyle.MAX_DRAW_MS, InkStyle.clampDrawMs(60_000L))
        assertEquals(650L, InkStyle.DEFAULT_DRAW_MS)
    }

    @Test
    fun drawProgressUsesEaseOutCubicAndEndsAtExactlyOne() {
        assertEquals(0f, InkStyle.drawProgress(0f), 1e-6f)
        assertEquals(1f, InkStyle.drawProgress(1f), 1e-6f)
        assertEquals(1f, InkStyle.drawProgress(2f), 1e-6f)
        assertEquals(1f - 0.5f * 0.5f * 0.5f, InkStyle.drawProgress(0.5f), 1e-6f)
        // 단조 증가
        var prev = -1f
        for (i in 0..20) {
            val p = InkStyle.drawProgress(i / 20f)
            assertTrue("monotonic at $i", p >= prev)
            prev = p
        }
    }

    @Test
    fun trimFractionAndTipAlphaFollowDrawInWindow() {
        assertEquals(0f, InkStyle.trimFraction(0L, 600L), 1e-6f)
        assertTrue(InkStyle.trimFraction(300L, 600L) > 0.85f) // 빠른 시작
        assertEquals(1f, InkStyle.trimFraction(600L, 600L), 1e-6f)
        assertEquals(1f, InkStyle.trimFraction(9_000L, 600L), 1e-6f)
        assertEquals(1f, InkStyle.trimFraction(0L, 0L), 1e-6f)

        assertEquals(1f, InkStyle.tipAlpha(0L, 600L), 1e-6f)
        assertEquals(1f, InkStyle.tipAlpha(600L, 600L), 1e-6f)
        assertTrue(InkStyle.tipAlpha(680L, 600L) in 0.4f..0.6f)
        assertEquals(0f, InkStyle.tipAlpha(600L + InkStyle.TIP_GLOW_MS, 600L), 1e-6f)
        assertEquals(0f, InkStyle.tipAlpha(-5L, 600L), 1e-6f)
    }

    @Test
    fun alphaHoldsThenFadesAndExpiresAfterFade() {
        assertEquals(1f, InkStyle.alphaAt(0L, 500L, 10_000L), 1e-6f)
        assertEquals(1f, InkStyle.alphaAt(10_500L, 500L, 10_000L), 1e-6f)
        val mid = InkStyle.alphaAt(10_500L + InkStyle.FADE_OUT_MS / 2, 500L, 10_000L)
        assertEquals(0.5f, mid, 0.02f)
        assertEquals(0f, InkStyle.alphaAt(10_500L + InkStyle.FADE_OUT_MS, 500L, 10_000L), 1e-6f)
        assertFalse(InkStyle.isExpired(10_000L, 500L, 10_000L))
        assertTrue(InkStyle.isExpired(10_500L + InkStyle.FADE_OUT_MS, 500L, 10_000L))
    }

    @Test
    fun threePassWidthsFollowGpuGlowRimAndCoreRules() {
        val d = 3f
        assertEquals(8f * 2.4f, InkStyle.glowWidthPx(8f), 1e-4f)
        assertEquals(8f + InkStyle.RIM_EXTRA_DP * d, InkStyle.rimWidthPx(8f, d), 1e-4f)
        assertTrue(InkStyle.rimWidthPx(8f, 0f) >= 8f) // 밀도 0 방어
        assertTrue(InkStyle.GLOW_ALPHA < InkStyle.RIM_ALPHA)
        assertEquals(0xFF09090B.toInt(), InkStyle.RIM_COLOR)
    }

    @Test
    fun arrowFromPointsPlacesProportionalHeadWingsAtTwentyEightDegrees() {
        val tail = DrawingEngine.Pt(100f, 500f)
        val tip = DrawingEngine.Pt(700f, 500f) // 오른쪽으로 600px
        val g = InkStyle.arrowFromPoints(tail, tip, 1000f, 1000f)
        assertEquals(tail, g.tail)
        assertEquals(tip, g.tip)
        val headLen = 600f * InkStyle.ARROW_HEAD_RATIO
        val d1 = hypot((g.wing1.x - tip.x).toDouble(), (g.wing1.y - tip.y).toDouble())
        val d2 = hypot((g.wing2.x - tip.x).toDouble(), (g.wing2.y - tip.y).toDouble())
        assertEquals(headLen, d1.toFloat(), 0.05f)
        assertEquals(headLen, d2.toFloat(), 0.05f)
        // 뒤쪽(-x)에서 ±28° → x = tip.x - headLen*cos28, y = tip.y ± headLen*sin28
        assertEquals(tip.x - headLen * kotlin.math.cos(Math.toRadians(28.0)).toFloat(), g.wing1.x, 0.1f)
        assertTrue(g.wing1.y != g.wing2.y)
        // 날개가 정확히 대칭(중점 y == tip y)
        assertEquals(tip.y, (g.wing1.y + g.wing2.y) / 2f, 0.01f)
    }

    @Test
    fun arrowHeadLengthIsClampedBetweenMinAndMaxPixels() {
        val d = 3f
        val minPx = InkStyle.ARROW_HEAD_MIN_DP * d // 42
        val maxPx = InkStyle.ARROW_HEAD_MAX_DP * d // 84
        // 가장자리 클램프를 피하려고 화면 중앙 부근에 배치
        // 아주 짧은 몸통(100px*0.22=22 < 42) → 최소 42
        val short = InkStyle.arrowFromPoints(DrawingEngine.Pt(100f, 250f), DrawingEngine.Pt(200f, 250f), 500f, 500f, minPx, maxPx)
        val shortLen = hypot((short.wing1.x - short.tip.x).toDouble(), (short.wing1.y - short.tip.y).toDouble())
        assertEquals(minPx, shortLen.toFloat(), 0.05f)
        // 긴 몸통(2000px*0.22=440 > 84) → 최대 84
        val long = InkStyle.arrowFromPoints(DrawingEngine.Pt(100f, 1500f), DrawingEngine.Pt(2100f, 1500f), 3000f, 3000f, minPx, maxPx)
        val longLen = hypot((long.wing1.x - long.tip.x).toDouble(), (long.wing1.y - long.tip.y).toDouble())
        assertEquals(maxPx, longLen.toFloat(), 0.05f)
    }

    @Test
    fun arrowBoxGeometryPointsUpRightAndRotationTurnsIt() {
        val box = InkStyle.arrowGeometry(100f, 100f, 500f, 500f, 0f, 1000f, 1000f)
        assertEquals(100f, box.tail.x, 0.01f)
        assertEquals(500f, box.tail.y, 0.01f)
        assertEquals(500f, box.tip.x, 0.01f)
        assertEquals(100f, box.tip.y, 0.01f) // ↘꼬리 → ↗촉
        // 45° 시계 회전 → 오른쪽(→)을 가리킨다
        val r45 = InkStyle.arrowGeometry(100f, 100f, 500f, 500f, 45f, 1000f, 1000f)
        val dx = r45.tip.x - r45.tail.x
        val dy = r45.tip.y - r45.tail.y
        assertTrue("dx=$dx dy=$dy", dx > 0f && kotlin.math.abs(dy) < 2f)
        // -45° → 위쪽(↑)
        val rn45 = InkStyle.arrowGeometry(100f, 100f, 500f, 500f, -45f, 1000f, 1000f)
        val ddx = rn45.tip.x - rn45.tail.x
        val ddy = rn45.tip.y - rn45.tail.y
        assertTrue("ddx=$ddx ddy=$ddy", ddy < 0f && kotlin.math.abs(ddx) < 2f)
        // 모든 점은 화면 범위로 클램프
        for (p in listOf(box.tail, box.tip, box.wing1, box.wing2, r45.tail, rn45.tip)) {
            assertTrue(p.x in 0f..1000f && p.y in 0f..1000f)
        }
    }

    @Test
    fun arrowHeadTimingFitsInsideTotalDrawIn() {
        // Round 6 P0: 시작(0.68) + 지속(0.32) = 1.00 — 머리가 덜 그려진 채 끝나지 않는다.
        assertTrue(InkStyle.ARROW_HEAD_START_FRAC + InkStyle.ARROW_HEAD_DRAW_FRAC <= 1.0001f)
        assertTrue(InkStyle.ARROW_HEAD_START_FRAC in 0.55f..0.85f)
        assertTrue(InkStyle.ARROW_HEAD_DRAW_FRAC >= 0.25f)
    }

    @Test
    fun canonicalShapeRecognizesArrowAliases() {
        assertEquals("arrow", DrawingEngine.canonicalShape("arrow"))
        assertEquals("arrow", DrawingEngine.canonicalShape("화살표"))
        assertEquals("arrow", DrawingEngine.canonicalShape("  Arrow "))
    }
}
