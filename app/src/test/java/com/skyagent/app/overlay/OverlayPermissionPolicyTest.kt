package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 56): "다른 앱 위에 표시" 권한 의존 제거 단위 테스트.
 *  - 접근성 서비스가 켜져 있으면 TYPE_ACCESSIBILITY_OVERLAY 로 그리므로 SYSTEM_ALERT_WINDOW 없이도 충분하다.
 *  - 접근성 서비스가 꺼져 있으면 시작을 막고, 자동 유도는 접근성 서비스 설정을 먼저 연다.
 */
class OverlayPermissionPolicyTest {

    @Test
    fun accessibilityOverlaySatisfiesOverlayWithoutSystemAlertWindow() {
        // 접근성 ON + overlay OFF → 접근성 오버레이로 그릴 수 있다.
        assertTrue(OverlayPermissionPolicy.overlaySatisfied(overlayGranted = false, accessibilityOn = true))
        assertTrue(OverlayPermissionPolicy.overlaySatisfied(overlayGranted = true, accessibilityOn = true))
        assertTrue(OverlayPermissionPolicy.overlaySatisfied(overlayGranted = true, accessibilityOn = false))
        assertFalse(OverlayPermissionPolicy.overlaySatisfied(overlayGranted = false, accessibilityOn = false))
    }

    @Test
    fun startAllowedWithRuntimeAndAccessibilityEvenWhenOverlayIsOff() {
        // 접근성 ON + overlay OFF + 런타임 허용 → 시작 가능(allPermissionsGranted).
        assertTrue(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = true, accessibilityOn = true))
        // 접근성 OFF → overlay 가 있어도 시작 차단.
        assertFalse(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = true, accessibilityOn = false))
        // 런타임 권한 OFF → 시작 차단.
        assertFalse(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = false, accessibilityOn = true))
        assertFalse(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = false, accessibilityOn = false))
    }

    @Test
    fun overlaySettingsNeverAutoOpenedWhenAccessibilityIsOn() {
        // 접근성 ON + overlay OFF → 자동 오픈 금지.
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenOverlaySettings(true, false, true))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenOverlaySettings(false, false, true))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenOverlaySettings(true, true, true))
        // 접근성 OFF + overlay OFF + 런타임 허용일 때만 폴백으로 고려한다.
        assertTrue(OverlayPermissionPolicy.shouldAutoOpenOverlaySettings(true, false, false))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenOverlaySettings(false, false, false))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenOverlaySettings(true, true, false))
    }

    @Test
    fun accessibilitySettingsAreOpenedFirstAfterRuntimePermissions() {
        assertTrue(OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimeGranted = true, accessibilityOn = false))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimeGranted = false, accessibilityOn = false))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimeGranted = true, accessibilityOn = true))
    }

    @Test
    fun optionalOverlayRowShowsNeutralLabelInsteadOfError() {
        assertEquals(OverlayPermissionStatus.GRANTED, OverlayPermissionPolicy.status(true, false))
        assertEquals(OverlayPermissionStatus.GRANTED, OverlayPermissionPolicy.status(true, true))
        assertEquals(OverlayPermissionStatus.OPTIONAL_ACCESSIBILITY_OVERLAY, OverlayPermissionPolicy.status(false, true))
        assertEquals(OverlayPermissionStatus.NEEDED, OverlayPermissionPolicy.status(false, false))
        assertTrue(OverlayPermissionPolicy.isOptionalUsingAccessibility(false, true))
        assertFalse(OverlayPermissionPolicy.isOptionalUsingAccessibility(true, true))
        assertFalse(OverlayPermissionPolicy.isOptionalUsingAccessibility(false, false))

        assertEquals("선택 · 접근성 오버레이 사용 중", OverlayPermissionPolicy.permissionLabel(false, true, korean = true))
        assertEquals("Optional · Using accessibility overlay", OverlayPermissionPolicy.permissionLabel(false, true, korean = false))
        assertEquals("허용됨", OverlayPermissionPolicy.permissionLabel(true, true, korean = true))
        assertEquals("Allowed", OverlayPermissionPolicy.permissionLabel(true, true, korean = false))
        assertEquals("설정 필요", OverlayPermissionPolicy.permissionLabel(false, false, korean = true))
        assertEquals("Setup needed", OverlayPermissionPolicy.permissionLabel(false, false, korean = false))
    }

    @Test
    fun englishLabelsContainNoHangul() {
        val hangul = Regex("[\\uAC00-\\uD7A3\\u1100-\\u11FF\\u3130-\\u318F]")
        for (overlay in listOf(true, false)) {
            for (accessibility in listOf(true, false)) {
                val label = OverlayPermissionPolicy.permissionLabel(overlay, accessibility, korean = false)
                assertFalse("EN label has Hangul: $label", hangul.containsMatchIn(label))
            }
        }
    }
}
