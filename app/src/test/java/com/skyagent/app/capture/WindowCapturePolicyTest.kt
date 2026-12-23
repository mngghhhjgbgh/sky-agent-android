package com.skyagent.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 53): HUD 제외 창 캡처(API 34+ takeScreenshotOfWindow) 선택/폴백 정책 테스트. */
class WindowCapturePolicyTest {

    private fun win(
        id: Int,
        pkg: String,
        l: Int = 0, t: Int = 0, r: Int = 1080, b: Int = 2400,
        layer: Int = 10,
        active: Boolean = true,
        focused: Boolean = true,
        app: Boolean = true,
        own: Boolean = false,
        overlay: Boolean = false
    ) = WindowCapturePolicy.WindowInfo(
        windowId = id, packageName = pkg, isApplication = app, ownPackage = own,
        left = l, top = t, right = r, bottom = b, active = active, focused = focused,
        layer = layer, overlay = overlay
    )

    @Test
    fun windowCaptureNeedsApi34() {
        assertFalse(WindowCapturePolicy.supportsWindowCapture(26))
        assertFalse(WindowCapturePolicy.supportsWindowCapture(33))
        assertTrue(WindowCapturePolicy.supportsWindowCapture(34))
        assertTrue(WindowCapturePolicy.supportsWindowCapture(35))
        assertEquals(34, WindowCapturePolicy.MIN_API)
    }

    @Test
    fun fullDisplayToleranceIsTwoPixels() {
        val w = win(1, "com.instagram.android", 0, 0, 1080, 2400)
        assertTrue(WindowCapturePolicy.isFullDisplay(w, 1080, 2400))
        val off2 = win(2, "com.instagram.android", 2, 0, 1082, 2402)
        assertTrue(WindowCapturePolicy.isFullDisplay(off2, 1080, 2400))
        val off3 = win(3, "com.instagram.android", 3, 0, 1083, 2403)
        assertFalse(WindowCapturePolicy.isFullDisplay(off3, 1080, 2400))
        val half = win(4, "com.instagram.android", 0, 0, 540, 2400)
        assertFalse(WindowCapturePolicy.isFullDisplay(half, 1080, 2400))
    }

    @Test
    fun topmostFullscreenOtherAppWindowIsSelected() {
        val windows = listOf(
            win(1, "com.android.launcher", active = false, focused = false, layer = 1),
            win(2, "com.instagram.android", layer = 5),
            // 상태바/내비바 같은 시스템 오버레이(앱 창이 아님)는 무시된다
            win(3, "com.android.systemui", app = false, overlay = true, layer = 99, active = true, focused = false)
        )
        val target = WindowCapturePolicy.selectTarget(windows, 1080, 2400, "com.skyagent.app")
        assertNotNull(target)
        assertEquals(2, target?.windowId)
    }

    @Test
    fun ownPackageAndOwnOverlayAreExcluded() {
        // 우리 앱 MainActivity(TYPE_APPLICATION, 같은 패키지)는 대상이 아니다
        val own = listOf(win(1, "com.skyagent.app", layer = 20))
        assertNull(WindowCapturePolicy.selectTarget(own, 1080, 2400, "com.skyagent.app"))

        // ownPackage 플래그가 붙은 창도 제외
        val ownFlag = listOf(win(2, "com.other.app", own = true, layer = 30))
        assertNull(WindowCapturePolicy.selectTarget(ownFlag, 1080, 2400, "com.skyagent.app"))

        // 우리 HUD 오버레이(비-애플리케이션)는 무시되고 뒤의 다른 앱 전체 화면 창이 선택된다
        val mixed = listOf(
            win(5, "com.skyagent.app", app = false, overlay = true, layer = 100, active = true, focused = false),
            win(6, "com.kakao.talk", layer = 8)
        )
        val target = WindowCapturePolicy.selectTarget(mixed, 1080, 2400, "com.skyagent.app")
        assertEquals(6, target?.windowId)
    }

    @Test
    fun dialogOrSplitScreenTopAppWindowFallsBackToMediaProjection() {
        // 최상단 앱 창이 다이얼로그(작은 범위) → 창 캡처 대상 없음 → MediaProjection 폴백
        val dialog = listOf(
            win(1, "com.instagram.android", layer = 5),
            win(2, "com.instagram.android", 90, 900, 990, 1500, layer = 50, active = true, focused = true)
        )
        assertNull(WindowCapturePolicy.selectTarget(dialog, 1080, 2400, "com.skyagent.app"))
        val choice = WindowCapturePolicy.chooseSource(
            34, true, dialog, 1080, 2400, "com.skyagent.app", 0L, 1000L
        )
        assertEquals(WindowCapturePolicy.SOURCE_MEDIA_PROJECTION, choice.source)
        assertEquals("no_fullscreen_app_window", choice.reason)

        // 분할 화면(절반 크기 앱 창) → 폴백
        val split = listOf(win(3, "com.android.chrome", 0, 0, 1080, 1200, layer = 20))
        assertNull(WindowCapturePolicy.selectTarget(split, 1080, 2400, "com.skyagent.app"))
    }

    @Test
    fun orderBreaksTiesByLayerThenActiveThenFocusedThenWindowId() {
        val a = win(9, "a", layer = 10, active = false, focused = false)
        val b = win(4, "b", layer = 10, active = true, focused = false)
        val c = win(7, "c", layer = 10, active = true, focused = true)
        val d = win(2, "d", layer = 10, active = true, focused = true)
        val e = win(1, "e", layer = 11, active = false, focused = false)
        val ordered = WindowCapturePolicy.order(listOf(a, b, c, d, e))
        assertEquals(listOf(1, 2, 7, 4, 9), ordered.map { it.windowId })
    }

    @Test
    fun chooseSourceReasonsAndFallbacks() {
        val full = listOf(win(1, "com.instagram.android"))
        assertEquals(
            "api<34",
            WindowCapturePolicy.chooseSource(33, true, full, 1080, 2400, "com.skyagent.app", 0L, 0L).reason
        )
        assertEquals(
            WindowCapturePolicy.SOURCE_MEDIA_PROJECTION,
            WindowCapturePolicy.chooseSource(33, true, full, 1080, 2400, "com.skyagent.app", 0L, 0L).source
        )
        assertEquals(
            "no_accessibility",
            WindowCapturePolicy.chooseSource(34, false, full, 1080, 2400, "com.skyagent.app", 0L, 0L).reason
        )
        // 쿨다운 중 → 폴백
        val cooling = WindowCapturePolicy.chooseSource(34, true, full, 1080, 2400, "com.skyagent.app", 5_000L, 4_999L)
        assertEquals(WindowCapturePolicy.SOURCE_MEDIA_PROJECTION, cooling.source)
        assertEquals("cooldown", cooling.reason)
        assertNull(cooling.target)
        // 쿨다운 종료 → 창 캡처
        val ready = WindowCapturePolicy.chooseSource(34, true, full, 1080, 2400, "com.skyagent.app", 5_000L, 5_000L)
        assertEquals(WindowCapturePolicy.SOURCE_WINDOW, ready.source)
        assertEquals("window", ready.reason)
        assertEquals(1, ready.target?.windowId)
    }

    @Test
    fun cooldownDependsOnErrorCode() {
        assertEquals(1_200L, WindowCapturePolicy.cooldownAfterFailure(WindowCapturePolicy.CODE_INTERVAL_TIME_SHORT))
        assertEquals(1_500L, WindowCapturePolicy.cooldownAfterFailure(WindowCapturePolicy.CODE_INVALID_WINDOW))
        assertEquals(1_500L, WindowCapturePolicy.cooldownAfterFailure(WindowCapturePolicy.CODE_INVALID_DISPLAY))
        assertEquals(60_000L, WindowCapturePolicy.cooldownAfterFailure(WindowCapturePolicy.CODE_SECURE_WINDOW))
        assertEquals(10_000L, WindowCapturePolicy.cooldownAfterFailure(WindowCapturePolicy.CODE_INTERNAL))
        assertEquals(10_000L, WindowCapturePolicy.cooldownAfterFailure(WindowCapturePolicy.CODE_NO_ACCESSIBILITY_ACCESS))
        // AccessibilityService ERROR_TAKE_SCREENSHOT_* 공식 상수 값
        assertEquals(1, WindowCapturePolicy.CODE_INTERNAL)
        assertEquals(2, WindowCapturePolicy.CODE_NO_ACCESSIBILITY_ACCESS)
        assertEquals(3, WindowCapturePolicy.CODE_INTERVAL_TIME_SHORT)
        assertEquals(4, WindowCapturePolicy.CODE_INVALID_DISPLAY)
        assertEquals(5, WindowCapturePolicy.CODE_INVALID_WINDOW)
        assertEquals(6, WindowCapturePolicy.CODE_SECURE_WINDOW)
    }

    @Test
    fun errorNamesAndCaptureLabels() {
        assertEquals("internal_error", WindowCapturePolicy.describeError(1))
        assertEquals("interval_too_short", WindowCapturePolicy.describeError(3))
        assertEquals("invalid_window", WindowCapturePolicy.describeError(5))
        assertEquals("secure_window", WindowCapturePolicy.describeError(6))
        assertEquals("error_99", WindowCapturePolicy.describeError(99))
        assertEquals("Capture: Window (API 34+, HUD excluded)", WindowCapturePolicy.captureLabel(true))
        assertEquals("Capture: MediaProjection (fallback)", WindowCapturePolicy.captureLabel(false))
    }
}
