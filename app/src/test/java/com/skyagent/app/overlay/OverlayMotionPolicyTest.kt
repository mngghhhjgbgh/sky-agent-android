package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 62): 하단 바 모션 정책 단위 테스트.
 *  - 지속시간 상수·시스템 애니메이션 OFF 존중(durationFor → 0)
 *  - 숫자 스텝만 바뀔 때(2/4 → 3/4) 슬라이드 없는 짧은 크로스페이드 판정
 */
class OverlayMotionPolicyTest {

    @Test
    fun durationsAndScalesStaySubtleAndOrdered() {
        assertTrue(OverlayMotionPolicy.SHOW_MS in 180L..300L)
        assertTrue(OverlayMotionPolicy.HIDE_MS in 120L..220L)
        assertTrue(OverlayMotionPolicy.HIDE_MS < OverlayMotionPolicy.SHOW_MS)
        assertTrue(OverlayMotionPolicy.LABEL_OUT_MS < OverlayMotionPolicy.LABEL_IN_MS)
        assertTrue(OverlayMotionPolicy.STOP_IN_MS in 150L..220L)
        assertTrue(OverlayMotionPolicy.STOP_OUT_MS < OverlayMotionPolicy.STOP_IN_MS)
        assertTrue(OverlayMotionPolicy.PRESS_SCALE in 0.9f..0.99f)
        assertEquals(0.94f, OverlayMotionPolicy.SHOW_START_SCALE, 1e-6f)
        assertEquals(0.80f, OverlayMotionPolicy.STOP_START_SCALE, 1e-6f)
        assertTrue(OverlayMotionPolicy.SHOW_SLIDE_DP in 6f..16f)
        assertTrue(OverlayMotionPolicy.LABEL_SLIDE_DP in 2f..8f)
    }

    @Test
    fun durationForRespectsDisabledAnimators() {
        assertEquals(260L, OverlayMotionPolicy.durationFor(OverlayMotionPolicy.SHOW_MS, true))
        assertEquals(0L, OverlayMotionPolicy.durationFor(OverlayMotionPolicy.SHOW_MS, false))
        assertEquals(0L, OverlayMotionPolicy.durationFor(-5L, true))
    }

    @Test
    fun differsOnlyInDigitsDetectsStepCounterChanges() {
        assertTrue(OverlayMotionPolicy.differsOnlyInDigits("누르는 중 · 2/4", "누르는 중 · 3/4"))
        assertTrue(OverlayMotionPolicy.differsOnlyInDigits("Tapping · 2/4", "Tapping · 3/4"))
        assertFalse(OverlayMotionPolicy.differsOnlyInDigits("연결 중", "제미나이가 사용 중"))
        assertFalse(OverlayMotionPolicy.differsOnlyInDigits("누르는 중 · 2/4", "누르는 중 · 2/4"))
        assertFalse(OverlayMotionPolicy.differsOnlyInDigits("", "2/4"))
    }

    @Test
    fun easingCurvesAreSharedBetweenBottomBarAndInk() {
        // 등장·확장·잉크 draw-in 이 같은 감속 곡선을 쓴다(cubic-bezier(0.22, 1, 0.36, 1))
        assertEquals(0.22f, OverlayMotionPolicy.EXPAND_X1, 1e-6f)
        assertEquals(1.0f, OverlayMotionPolicy.EXPAND_Y1, 1e-6f)
        assertEquals(0.36f, OverlayMotionPolicy.EXPAND_X2, 1e-6f)
        assertEquals(1.0f, OverlayMotionPolicy.EXPAND_Y2, 1e-6f)
        // 라벨·표준 전환 곡선(cubic-bezier(0.4, 0, 0.2, 1))
        assertEquals(0.4f, OverlayMotionPolicy.EASE_X1, 1e-6f)
        assertEquals(0.2f, OverlayMotionPolicy.EASE_X2, 1e-6f)
    }
}
