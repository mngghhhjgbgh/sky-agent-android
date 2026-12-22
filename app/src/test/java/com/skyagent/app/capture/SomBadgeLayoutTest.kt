package com.skyagent.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6 (code 47): SomBadgeLayout 단위 테스트 — 비폐색 SoM 배지 기하.
 *  - 반지름은 해상도 비례(8..15px → 지름 16..30px)
 *  - 요소 박스 바깥쪽(왼쪽 위) 모서리에 놓고 화면 경계 안으로 clamp
 */
class SomBadgeLayoutTest {

    @Test
    fun radiusIsSmallAndClampedByResolution() {
        assertEquals(8f, SomBadgeLayout.radiusPx(576f, 1280f), 0.01f) // 576*0.012=6.9 → clamp 8
        assertEquals(15f, SomBadgeLayout.radiusPx(1280f, 2560f), 0.01f) // 15.36 → clamp 15
        val mid = SomBadgeLayout.radiusPx(1080f, 2400f) // 12.96
        assertTrue(mid in 8f..15f)
        assertEquals(mid * 2f, SomBadgeLayout.radiusPx(1080f, 2400f) * 2f, 0.01f)
        // 지름은 약 24~30px 범위
        assertTrue(SomBadgeLayout.radiusPx(1280f, 2560f) * 2f in 16f..30f)
    }

    @Test
    fun anchorSitsOutsideTopLeftCornerOfElement() {
        val (ax, ay) = SomBadgeLayout.anchorPx(
            rectLeft = 400, rectTop = 400, centerX = 500, centerY = 500,
            hasRect = true, width = 1000f, height = 1000f, radius = 12f
        )
        assertTrue("badge should sit outside (left of) the rect: $ax", ax < 400f)
        assertTrue("badge should sit outside (above) the rect: $ay", ay < 400f)
        assertEquals(400f - 12f * SomBadgeLayout.OUTER_OFFSET_FACTOR, ax, 0.01f)
        assertEquals(400f - 12f * SomBadgeLayout.OUTER_OFFSET_FACTOR, ay, 0.01f)
    }

    @Test
    fun anchorClampsInsideScreenBounds() {
        val r = 10f
        // 화면 왼쪽 위 모서리 요소 → 배지가 화면 밖으로 나가지 않게 clamp
        val (x1, y1) = SomBadgeLayout.anchorPx(0, 0, 0, 0, true, 600f, 1000f, r)
        assertEquals(r, x1, 0.01f)
        assertEquals(r, y1, 0.01f)
        // 화면 오른쪽 아래 모서리 요소 → 오른쪽/아래 경계 안으로 clamp
        val (x2, y2) = SomBadgeLayout.anchorPx(990, 990, 990, 990, true, 600f, 1000f, r)
        assertTrue(x2 <= 600f - r + 0.01f)
        assertTrue(y2 <= 1000f - r + 0.01f)
        assertTrue(x2 >= r && y2 >= r)
    }

    @Test
    fun anchorWithoutRectUsesCenter() {
        val (x, y) = SomBadgeLayout.anchorPx(0, 0, 500, 500, hasRect = false, width = 800f, height = 400f, radius = 8f)
        assertEquals(400f, x, 0.01f)
        assertEquals(200f, y, 0.01f)
    }
}
