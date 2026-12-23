package com.skyagent.app.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 57): "다른 앱 위에 표시" 설정 UI 삭제 후 권한 정책 단위 테스트.
 *  - 세션 시작 조건은 런타임 권한(마이크·알림) + 접근성 서비스뿐이다.
 *  - 첫 실행 자동 유도는 런타임 권한이 허용되고 접근성 서비스가 꺼져 있을 때만 접근성 설정 화면을 연다.
 */
class OverlayPermissionPolicyTest {

    @Test
    fun startAllowedOnlyWhenRuntimeAndAccessibilityAreBothGranted() {
        assertTrue(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = true, accessibilityOn = true))
    }

    @Test
    fun startBlockedWhenEitherRequirementIsMissing() {
        assertFalse(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = true, accessibilityOn = false))
        assertFalse(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = false, accessibilityOn = true))
        assertFalse(OverlayPermissionPolicy.allPermissionsGranted(runtimeGranted = false, accessibilityOn = false))
    }

    @Test
    fun autoGuideOpensAccessibilitySettingsOnlyAfterRuntimePermissionsAndWhenAccessibilityIsOff() {
        assertTrue(OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimeGranted = true, accessibilityOn = false))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimeGranted = false, accessibilityOn = false))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimeGranted = true, accessibilityOn = true))
        assertFalse(OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimeGranted = false, accessibilityOn = true))
    }
}
