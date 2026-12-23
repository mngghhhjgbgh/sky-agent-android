package com.skyagent.app.overlay

/**
 * v1.2.8-test (code 56): "다른 앱 위에 표시"(SYSTEM_ALERT_WINDOW) 의존 제거 — 순수 Kotlin 정책.
 *
 * OverlayController 는 접근성 서비스(SkyAccessibilityService)가 연결돼 있으면 TYPE_ACCESSIBILITY_OVERLAY
 * (신뢰 창)로 엣지 글로우·커서·자막·AI 배지를 그린다. 이 방식에는 SYSTEM_ALERT_WINDOW 권한이 전혀 필요 없다.
 * 그런데도 MainActivity 가 '다른 앱 위에 표시' 권한을 필수로 보고 자동으로 설정 화면을 열고 시작을 막아,
 * Android / One UI 가 앱 업데이트·사이드로드 때마다 이 권한을 꺼 버리면 실제로는 정상 동작할 수 있는데도
 * 계속 막히는 것처럼 보였다.
 *
 * 그래서 접근성 서비스가 켜져 있으면 '다른 앱 위에 표시' 권한은 선택 사항으로만 다루고, 세션 시작·자동 설정
 * 유도·권한 카드 문구 판단을 이 파일 한곳에 모은다.
 */
enum class OverlayPermissionStatus {
    /** SYSTEM_ALERT_WINDOW 허용됨. */
    GRANTED,

    /** 접근성 서비스가 켜져 있어 접근성 오버레이(TYPE_ACCESSIBILITY_OVERLAY)로 그리는 중 — '다른 앱 위에 표시'는 선택 사항. */
    OPTIONAL_ACCESSIBILITY_OVERLAY,

    /** 접근성 서비스도 꺼져 있고 SYSTEM_ALERT_WINDOW 도 없음 — 오버레이를 그릴 수 없다. */
    NEEDED
}

object OverlayPermissionPolicy {

    const val KO_OPTIONAL_LABEL = "선택 · 접근성 오버레이 사용 중"
    const val EN_OPTIONAL_LABEL = "Optional · Using accessibility overlay"
    const val KO_GRANTED_LABEL = "허용됨"
    const val EN_GRANTED_LABEL = "Allowed"
    const val KO_NEEDED_LABEL = "설정 필요"
    const val EN_NEEDED_LABEL = "Setup needed"

    /**
     * 오버레이를 그릴 수 있는 상태인가.
     *  - SYSTEM_ALERT_WINDOW 가 있으면 TYPE_APPLICATION_OVERLAY 폴백으로 그릴 수 있고,
     *  - 접근성 서비스가 켜져 있으면(→ TYPE_ACCESSIBILITY_OVERLAY 신뢰 창) 권한 없이도 그릴 수 있다.
     */
    fun overlaySatisfied(overlayGranted: Boolean, accessibilityOn: Boolean): Boolean =
        overlayGranted || accessibilityOn

    /**
     * 세션 시작에 필요한 필수 조건: 런타임 권한(마이크·알림) + 접근성 서비스.
     * '다른 앱 위에 표시' 권한은 접근성 서비스가 켜져 있으면 필요 없으므로 여기에 넣지 않는다.
     */
    fun allPermissionsGranted(runtimeGranted: Boolean, accessibilityOn: Boolean): Boolean =
        runtimeGranted && accessibilityOn

    /**
     * '다른 앱 위에 표시' 설정 화면을 자동으로 열어야 하는가.
     *  - 접근성 서비스가 켜져 있으면 절대 열지 않는다(접근성 오버레이로 충분).
     *  - 접근성 서비스가 꺼져 있고 overlayGranted 도 없을 때만 폴백으로 고려한다.
     *    MainActivity 의 자동 유도는 런타임 권한 → 접근성 서비스 설정을 먼저 열고, 접근성 서비스가 켜지면
     *    이 값과 무관하게 오버레이 설정 화면을 자동으로 열지 않는다.
     */
    fun shouldAutoOpenOverlaySettings(runtimeGranted: Boolean, overlayGranted: Boolean, accessibilityOn: Boolean): Boolean =
        runtimeGranted && !overlayGranted && !accessibilityOn

    /** 자동 권한 유도에서 접근성 서비스 설정 화면을 먼저 열어야 하는가. */
    fun shouldAutoOpenAccessibilitySettings(runtimeGranted: Boolean, accessibilityOn: Boolean): Boolean =
        runtimeGranted && !accessibilityOn

    /** '다른 앱 위에 표시' 권한 행의 상태. */
    fun status(overlayGranted: Boolean, accessibilityOn: Boolean): OverlayPermissionStatus = when {
        overlayGranted -> OverlayPermissionStatus.GRANTED
        accessibilityOn -> OverlayPermissionStatus.OPTIONAL_ACCESSIBILITY_OVERLAY
        else -> OverlayPermissionStatus.NEEDED
    }

    /** 접근성 오버레이로 충분해서 '다른 앱 위에 표시'가 선택 사항인 상태인가. */
    fun isOptionalUsingAccessibility(overlayGranted: Boolean, accessibilityOn: Boolean): Boolean =
        !overlayGranted && accessibilityOn

    /** 권한 행에 표시할 상태 문구(한/영). */
    fun permissionLabel(overlayGranted: Boolean, accessibilityOn: Boolean, korean: Boolean): String =
        when (status(overlayGranted, accessibilityOn)) {
            OverlayPermissionStatus.GRANTED -> if (korean) KO_GRANTED_LABEL else EN_GRANTED_LABEL
            OverlayPermissionStatus.OPTIONAL_ACCESSIBILITY_OVERLAY -> if (korean) KO_OPTIONAL_LABEL else EN_OPTIONAL_LABEL
            OverlayPermissionStatus.NEEDED -> if (korean) KO_NEEDED_LABEL else EN_NEEDED_LABEL
        }
}
