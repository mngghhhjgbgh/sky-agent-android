package com.skyagent.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.4: GestureSafeArea 단위 테스트 — 스와이프·스크롤이 시스템 제스처 영역(하단 홈/최근앱,
 * 좌우 뒤로가기, 상단 상태바, 소프트 키보드)을 절대 건드리지 않도록 좌표를 보정하는지 검증한다.
 * (순수 Kotlin 계산만 호출하므로 JVM 단위 테스트로 실행된다: ./gradlew testDebugUnitTest)
 */
class GestureSafeAreaTest {

    // S20 5G급: 1440×3200, 560dpi(density 3.5)
    private val s20 = GestureSafeArea.compute(1440, 3200, 3.5f, GestureSafeArea.Insets(0, 0, 0, 0))

    // 1080×2400, 440dpi(density 2.75)
    private val fhd = GestureSafeArea.compute(1080, 2400, 2.75f, GestureSafeArea.Insets(0, 0, 0, 0))

    // 720×1600, 320dpi(density 2.0) 저해상도
    private val hd = GestureSafeArea.compute(720, 1600, 2.0f, GestureSafeArea.Insets(0, 0, 0, 0))

    // 가로 회전 S20: 3200×1440
    private val landscape = GestureSafeArea.compute(3200, 1440, 3.5f, GestureSafeArea.Insets(0, 0, 0, 0))

    // 3버튼 내비게이션 바가 큰 기기: 1080×2400, 하단 인셋 168px
    private val threeButton = GestureSafeArea.compute(1080, 2400, 2.75f, GestureSafeArea.Insets(0, 72, 0, 168))

    @Test
    fun fallbackMarginsAreAtLeastRequestedFractionsAndDp() {
        for (a in listOf(s20, fhd, hd, landscape)) {
            // 하단: 화면 높이의 15% 이상
            assertTrue("bottom margin ${a.bottomPx}", a.bottomPx >= (a.heightPx * 0.15f).toInt())
            // 상단: 화면 높이의 10% 이상
            assertTrue("top margin ${a.topPx}", a.topPx >= (a.heightPx * 0.10f).toInt())
            // 좌우: 화면 폭의 8% 이상
            assertTrue("left margin ${a.leftPx}", a.leftPx >= (a.widthPx * 0.08f).toInt())
            assertTrue("right margin ${a.rightPx}", a.rightPx >= (a.widthPx * 0.08f).toInt())
        }
        // 세로 폰 좌우는 최소 40dp 이상
        assertTrue(s20.leftPx >= (40 * 3.5f).toInt())
        assertTrue(fhd.leftPx >= (40 * 2.75f).toInt())
        assertTrue(hd.leftPx >= (40 * 2.0f).toInt())
    }

    @Test
    fun s20PortraitSafeAreaMatchesExpectedBounds() {
        // 1440×3200, density 3.5 → 좌우 140px(98), 상단 320px(100), 하단 480px(850)
        assertEquals(98f, s20.leftNorm, 0.5f)
        assertEquals(902f, s20.rightNorm, 0.5f)
        assertEquals(100f, s20.topNorm, 0.5f)
        assertEquals(850f, s20.bottomNorm, 0.5f)
        assertEquals(140, s20.leftPx)
        assertEquals(320, s20.topPx)
        assertEquals(480, s20.bottomPx)
    }

    @Test
    fun swipeFromBottomIsClampedIntoBottomSafeArea() {
        // 문제가 됐던 좌표: (500, 950) → (500, 150) 아래로 스크롤
        val p = GestureSafeArea.clampSwipe(500f, 950f, 500f, 150f, s20)
        assertTrue(p.adjusted)
        assertEquals(500f, p.x1, 0.01f)
        assertTrue("start y must stay above bottom safe bound", p.y1 <= s20.bottomNorm)
        assertEquals(s20.bottomNorm, p.y1, 0.01f)
        assertTrue("end y must stay below top safe bound", p.y2 >= s20.topNorm)
        // 끝 y=150 은 이미 안전 영역(100~850) 안이므로 그대로 둔다(clampSwipe 는 범위 밖만 보정한다).
        assertEquals(150f, p.y2, 0.01f)
        // 픽셀로 환산하면 하단 여백(480px)보다 충분히 위
        val startPxY = (p.y1 / 1000f) * s20.heightPx
        assertTrue("start px y=$startPxY should be <= ${s20.heightPx - s20.bottomPx}",
            startPxY <= s20.heightPx - s20.bottomPx + 1f)
    }

    @Test
    fun swipeStartingAtVeryBottomOnEveryResolutionIsClamped() {
        for (a in listOf(s20, fhd, hd, landscape, threeButton)) {
            val p = GestureSafeArea.clampSwipe(500f, 1000f, 500f, 0f, a)
            assertTrue(p.adjusted)
            assertTrue(p.y1 <= a.bottomNorm)
            assertTrue(p.y2 >= a.topNorm)
        }
    }

    @Test
    fun swipeNearSideEdgesIsClampedAwayFromBackGestureZone() {
        val p1 = GestureSafeArea.clampSwipe(0f, 500f, 1000f, 500f, s20)
        assertTrue(p1.adjusted)
        assertEquals(s20.leftNorm, p1.x1, 0.01f)
        assertEquals(s20.rightNorm, p1.x2, 0.01f)
        val p2 = GestureSafeArea.clampSwipe(1000f, 500f, 0f, 500f, s20)
        assertEquals(s20.rightNorm, p2.x1, 0.01f)
        assertEquals(s20.leftNorm, p2.x2, 0.01f)
    }

    @Test
    fun inBoundsSwipeIsNotAdjusted() {
        val p = GestureSafeArea.clampSwipe(500f, 700f, 500f, 300f, s20)
        assertFalse(p.adjusted)
        assertEquals(500f, p.x1, 0.01f)
        assertEquals(700f, p.y1, 0.01f)
        assertEquals(300f, p.y2, 0.01f)
    }

    @Test
    fun largeRealInsetsExpandSafeAreaWithBufferButAreCapped() {
        // 하단 인셋 900px(매우 큼) → 상한 30% 적용해도 안전 영역이 뒤집히지 않는다
        val huge = GestureSafeArea.compute(1080, 2400, 2.75f, GestureSafeArea.Insets(0, 0, 0, 900))
        assertEquals(720, huge.bottomPx)
        assertTrue(huge.topNorm < huge.bottomNorm)
        assertTrue(huge.leftNorm < huge.rightNorm)
        // 3버튼 내비 바 168px+버퍼 22px은 fallback 360px보다 작으므로 fallback이 우선
        assertEquals(360, threeButton.bottomPx)
        // 실제 인셋이 더 크면 인셋 + 8dp 버퍼를 쓴다
        val tall = GestureSafeArea.compute(1080, 2400, 2.75f, GestureSafeArea.Insets(0, 300, 0, 500))
        assertEquals(300 + 22, tall.topPx)
        assertEquals(500 + 22, tall.bottomPx)
        assertTrue(tall.fromWindowInsets)
    }

    @Test
    fun landscapeUsesLowerBottomDpFloorButKeepsFifteenPercent() {
        // 3200×1440@3.5: 하단 15% = 216px (≈62dp), dp 하한 56dp=196px보다 크므로 216px
        assertEquals(216, landscape.bottomPx)
        assertEquals(850f, landscape.bottomNorm, 0.5f)
        assertEquals(80f, landscape.leftNorm, 0.5f)
    }

    @Test
    fun scrollDownUsesSafeBand() {
        val pts = GestureSafeArea.scrollPoints("down", s20)
        assertNotNull(pts)
        // 세로 밴드 76% → 24%
        assertEquals(760f, pts!!.y1, 0.01f)
        assertEquals(240f, pts.y2, 0.01f)
        assertEquals(500f, pts.x1, 0.01f)
        assertEquals(pts.x1, pts.x2, 0.01f)
        assertTrue(pts.y1 <= s20.bottomNorm)
        assertTrue(pts.y2 >= s20.topNorm)
        assertTrue(pts.x1 in s20.leftNorm..s20.rightNorm)
    }

    @Test
    fun scrollUpIsReverseOfDown() {
        val down = GestureSafeArea.scrollPoints("down", s20)!!
        val up = GestureSafeArea.scrollPoints("up", s20)!!
        assertEquals(down.y2, up.y1, 0.01f)
        assertEquals(down.y1, up.y2, 0.01f)
    }

    @Test
    fun scrollLeftAndRightStayInsideHorizontalBand() {
        val left = GestureSafeArea.scrollPoints("left", s20)!!
        assertEquals(860f, left.x1, 0.01f)
        assertEquals(140f, left.x2, 0.01f)
        val right = GestureSafeArea.scrollPoints("right", s20)!!
        assertEquals(140f, right.x1, 0.01f)
        assertEquals(860f, right.x2, 0.01f)
        // 좌우 안전 영역(98~902) 안쪽
        assertTrue(left.x1 <= s20.rightNorm && left.x2 >= s20.leftNorm)
    }

    @Test
    fun scrollDirectionsAcceptKoreanAliasesAndRejectUnknown() {
        assertEquals("down", GestureSafeArea.canonicalDirection("아래로"))
        assertEquals("up", GestureSafeArea.canonicalDirection("위로"))
        assertEquals("left", GestureSafeArea.canonicalDirection("왼쪽"))
        assertEquals("right", GestureSafeArea.canonicalDirection("RIGHT"))
        assertNull(GestureSafeArea.canonicalDirection("diagonal"))
        assertNotNull(GestureSafeArea.scrollPoints("아래로", s20))
    }

    @Test
    fun scrollBandAlwaysValidEvenWithExtremeInsets() {
        for (a in listOf(s20, fhd, hd, landscape, threeButton,
            GestureSafeArea.compute(1080, 2400, 2.75f, GestureSafeArea.Insets(400, 500, 400, 900)))) {
            val b = GestureSafeArea.scrollBand(a)
            assertTrue("band left<right: ${b[0]}..${b[2]}", b[0] < b[2])
            assertTrue("band top<bottom: ${b[1]}..${b[3]}", b[1] < b[3])
            for (dir in listOf("down", "up", "left", "right")) {
                val pts = GestureSafeArea.scrollPoints(dir, a)!!
                assertTrue(pts.x1 in a.leftNorm..a.rightNorm)
                assertTrue(pts.x2 in a.leftNorm..a.rightNorm)
                assertTrue(pts.y1 in a.topNorm..a.bottomNorm)
                assertTrue(pts.y2 in a.topNorm..a.bottomNorm)
            }
        }
    }

    @Test
    fun openKeyboardLowersBottomBoundaryAboveKeyboard() {
        // 1440×3200, 키보드 상단 y=1900px(59%) → 1900-56(16dp)=1844px → 정규화 576
        val kb = GestureSafeArea.compute(1440, 3200, 3.5f, GestureSafeArea.Insets(0, 0, 0, 0), imeTopPx = 1900)
        assertTrue(kb.imeOpen)
        assertEquals(576f, kb.bottomNorm, 0.5f)
        assertEquals(576f, kb.imeTopNorm, 0.5f)
        // 키보드 위에서만 스와이프하도록 clamp
        val p = GestureSafeArea.clampSwipe(500f, 700f, 500f, 200f, kb)
        assertTrue(p.adjusted)
        assertEquals(576f, p.y1, 0.01f)
        // scroll(down)도 키보드 위에서 시작한다
        val down = GestureSafeArea.scrollPoints("down", kb)!!
        assertEquals(576f, down.y1, 0.01f)
        assertEquals(240f, down.y2, 0.01f)
        // 가로 스크롤 y는 남은 영역 중앙(안전 영역 밴드 240~576의 중앙 408)
        val left = GestureSafeArea.scrollPoints("left", kb)!!
        assertEquals(408f, left.y1, 0.5f)
    }

    @Test
    fun tinyKeyboardLikeWindowIsIgnored() {
        // 화면 높이 15% 미만(예: 300px)은 키보드로 보지 않는다
        val a = GestureSafeArea.compute(1440, 3200, 3.5f, GestureSafeArea.Insets(0, 0, 0, 0), imeTopPx = 300)
        assertFalse(a.imeOpen)
        assertEquals(850f, a.bottomNorm, 0.5f)
        val none = GestureSafeArea.compute(1440, 3200, 3.5f, GestureSafeArea.Insets(0, 0, 0, 0), imeTopPx = -1)
        assertFalse(none.imeOpen)
    }
}
