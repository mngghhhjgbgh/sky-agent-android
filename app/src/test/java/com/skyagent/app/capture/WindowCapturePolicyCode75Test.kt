package com.skyagent.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 75): WindowScreenshotCapturer 안정화 정책 회귀 테스트.
 *  - 333ms 시스템 최소 간격 가드: fresh 스크린샷 ↔ 정기 틱 충돌로 ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
 *    → 쿨다운·폴백이 반복되던 문제.
 *  - inFlight 워치독: 콜백 1회 유실로 inFlight 가 굳어 영구 0 FPS 가 되던 문제.
 */
class WindowCapturePolicyCode75Test {

    @Test
    fun minGapGuardValues() {
        assertEquals(350L, WindowCapturePolicy.SCREENSHOT_MIN_GAP_MS)
        // 마지막 요청 800ms, 지금 1000ms → 200 경과, 350까지 150ms 남음
        assertEquals(150L, WindowCapturePolicy.minGapRemainingMs(1_000L, 800L))
        // 400 경과 → 0(요청 가능)
        assertEquals(0L, WindowCapturePolicy.minGapRemainingMs(1_000L, 600L))
        // 정확히 350 경과 → 0
        assertEquals(0L, WindowCapturePolicy.minGapRemainingMs(1_000L, 650L))
        // 요청 이력 없음 → 0
        assertEquals(0L, WindowCapturePolicy.minGapRemainingMs(1_000L, 0L))
        assertEquals(0L, WindowCapturePolicy.minGapRemainingMs(1_000L, -1L))
        // 같은 시각에 재요청 시도 → 최소 간격 전체만큼 대기
        assertEquals(350L, WindowCapturePolicy.minGapRemainingMs(1_000L, 1_000L))
    }

    @Test
    fun inFlightWatchdogTimesOutAtThreshold() {
        val timeout = 3_000L
        assertFalse(WindowCapturePolicy.inFlightTimedOut(1_000L, 0L, timeout))
        assertFalse(WindowCapturePolicy.inFlightTimedOut(1_000L + 1L, 1_000L, timeout))
        assertFalse(WindowCapturePolicy.inFlightTimedOut(1_000L + 2_999L, 1_000L, timeout))
        assertTrue(WindowCapturePolicy.inFlightTimedOut(1_000L + 3_000L, 1_000L, timeout))
        assertTrue(WindowCapturePolicy.inFlightTimedOut(1_000L + 5_000L, 1_000L, timeout))
    }
}
