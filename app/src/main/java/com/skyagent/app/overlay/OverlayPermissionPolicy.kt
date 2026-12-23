package com.skyagent.app.overlay

/**
 * v1.2.8-test (code 57): "다른 앱 위에 표시"(SYSTEM_ALERT_WINDOW) 설정 UI 삭제에 맞춘 권한 정책 — 순수 Kotlin.
 *
 * OverlayController 는 접근성 서비스(SkyAccessibilityService)가 연결돼 있으면 TYPE_ACCESSIBILITY_OVERLAY
 * (신뢰 창)로 엣지 글로우·커서·자막·AI 배지를 그린다. 이 방식에는 SYSTEM_ALERT_WINDOW 권한이 전혀 필요 없다.
 * 그래서 앱의 권한 카드·안내 문구에서 '다른 앱 위에 표시' 행을 완전히 삭제했고, 세션 시작 조건과 첫 실행
 * 자동 권한 유도 판단만 이 파일 한곳에 모은다.
 */
object OverlayPermissionPolicy {

    /**
     * 세션 시작에 필요한 필수 조건: 런타임 권한(마이크·알림) + 접근성 서비스.
     * '다른 앱 위에 표시' 권한은 필요하지 않으므로 여기에 넣지 않는다.
     */
    fun allPermissionsGranted(runtimeGranted: Boolean, accessibilityOn: Boolean): Boolean =
        runtimeGranted && accessibilityOn

    /**
     * 첫 실행 자동 권한 유도에서 접근성 서비스 설정 화면을 열어야 하는가.
     *  - 런타임 권한이 모두 허용됐고 접근성 서비스가 꺼져 있을 때만 연다.
     */
    fun shouldAutoOpenAccessibilitySettings(runtimeGranted: Boolean, accessibilityOn: Boolean): Boolean =
        runtimeGranted && !accessibilityOn
}
