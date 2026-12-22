package com.skyagent.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 48): SomBadgeLayout 단위 테스트 — 비폐색 SoM 배지 기하.
 *  - 반지름은 해상도 비례(10..13px → 지름 20..26px)
 *  - 배지는 요소 박스 **안쪽 왼쪽 위 모서리**에 놓여 옆 요소 위로 넘어가지 않는다
 *  - 박스가 배지 지름보다 작으면 박스 중심(그래도 박스 밖으로는 나가지 않는다)
 *  - 테두리는 화면 25% 초과 대형 컨테이너에서 생략
 *  - 화면 경계 안으로 clamp
 */
class SomBadgeLayoutTest {

    @Test
    fun radiusIsSmallAndClampedByResolution() {
        assertEquals(10f, SomBadgeLayout.radiusPx(576f, 1280f), 0.01f) // 576*0.012=6.9 → clamp 10
        assertEquals(13f, SomBadgeLayout.radiusPx(1280f, 2560f), 0.01f) // 15.36 → clamp 13
        val mid = SomBadgeLayout.radiusPx(1080f, 2400f) // 12.96
        assertTrue(mid in 10f..13f)
        // 지름은 약 20~26px 범위
        val d = SomBadgeLayout.radiusPx(1280f, 2560f) * 2f
        assertTrue(d in 20f..26f)
    }

    @Test
    fun anchorSitsInsideTopLeftCornerOfElement() {
        val p = SomBadgeLayout.place(
            rectLeft = 400, rectTop = 400, rectRight = 600, rectBottom = 500,
            centerX = 500, centerY = 450,
            hasRect = true, width = 1000f, height = 1000f, radius = 12f
        )
        // 박스 안쪽 왼쪽 위 모서리: (l+r, t+r) = (412, 412) — 박스 밖(왼쪽·위)으로 나가지 않는다.
        assertEquals(400f + 12f, p.x, 0.01f)
        assertEquals(400f + 12f, p.y, 0.01f)
        assertTrue("badge must stay inside the element box: ${p.x}", p.x >= p.boxLeft && p.x <= p.boxRight)
        assertTrue("badge must stay inside the element box: ${p.y}", p.y >= p.boxTop && p.y <= p.boxBottom)
        assertTrue(p.hasBox)
        assertTrue("mid-size element draws a thin outline", p.drawBorder)
    }

    @Test
    fun smallElementUsesCenterButStaysInsideItsBox() {
        // 20x20px 박스(지름 24px보다 작음) → 박스 중심, 그래도 박스 밖으로 나가지 않는다.
        val p = SomBadgeLayout.place(
            rectLeft = 500, rectTop = 500, rectRight = 520, rectBottom = 520,
            centerX = 510, centerY = 510,
            hasRect = true, width = 1000f, height = 1000f, radius = 12f
        )
        assertEquals(510f, p.x, 3f)
        assertEquals(510f, p.y, 3f)
        assertTrue(p.x in p.boxLeft - 0.01f..p.boxRight + 0.01f)
        assertTrue(p.y in p.boxTop - 0.01f..p.boxBottom + 0.01f)
    }

    @Test
    fun hugeContainerSkipsBorder() {
        // 화면의 60%를 덮는 큰 컨테이너 → 테두리 생략
        val p = SomBadgeLayout.place(
            rectLeft = 0, rectTop = 0, rectRight = 800, rectBottom = 750,
            centerX = 400, centerY = 375,
            hasRect = true, width = 1000f, height = 1000f, radius = 12f
        )
        assertTrue(p.hasBox)
        assertFalse(p.drawBorder)
    }

    @Test
    fun anchorClampsInsideScreenBounds() {
        val r = 10f
        // 화면 왼쪽 위 모서리 요소 → 배지가 화면 밖으로 나가지 않게 clamp
        val p1 = SomBadgeLayout.place(0, 0, 100, 100, 50, 50, true, 600f, 1000f, r)
        assertEquals(r, p1.x, 0.01f)
        assertEquals(r, p1.y, 0.01f)
        // 화면 오른쪽 아래 모서리 요소 → 오른쪽/아래 경계 안으로 clamp
        val p2 = SomBadgeLayout.place(940, 940, 1000, 1000, 990, 990, true, 600f, 1000f, r)
        assertTrue(p2.x <= 600f - r + 0.01f)
        assertTrue(p2.y <= 1000f - r + 0.01f)
        assertTrue(p2.x >= r && p2.y >= r)
    }

    @Test
    fun anchorWithoutRectUsesCenter() {
        val (x, y) = SomBadgeLayout.anchorPx(0, 0, 0, 0, 500, 500, hasRect = false, width = 800f, height = 400f, radius = 8f)
        assertEquals(400f, x, 0.01f)
        assertEquals(200f, y, 0.01f)
    }
}
