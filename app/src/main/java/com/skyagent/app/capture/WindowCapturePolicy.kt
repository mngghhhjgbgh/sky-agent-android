package com.skyagent.app.capture

import kotlin.math.abs

/**
 * v1.2.8-test (code 53): Sky Agent 자체 오버레이(HUD: 하단 "제미나이가 사용 중" 배지·자막·커서·엣지 글로우)가
 * 화면 캡처에 찍혀 AI 가 뒤쪽 버튼을 "가려진" 것으로 오인하는 문제를 막기 위한 캡처 소스 선택 정책 — 순수 Kotlin.
 *
 * Android 14+(API 34, UPSIDE_DOWN_CAKE)의 `AccessibilityService.takeScreenshotOfWindow(windowId, ...)` 는
 * 지정한 앱 창의 **내용만** 캡처하므로, 접근성 오버레이(우리 HUD)나 다른 시스템 창이 찍히지 않고
 * 사용자 화면 깜빡임도 없다(공식 문서: "capture the window contents without the screenshot being covered by
 * the overlay contents drawn on the screen").
 *
 * 안전 규칙:
 *  1) API 34 미만이면 MediaProjection(ScreenCapturer) 폴백.
 *  2) 접근성 서비스 없음 · 쿨다운 중이면 폴백.
 *  3) 대상은 Z-order 최상단 **다른 앱의 TYPE_APPLICATION 창**(자기 패키지·오버레이·시스템 창 제외).
 *  4) 최상단 앱 창의 bounds 가 전체 디스플레이와 일치([BOUNDS_TOLERANCE_PX] 이내)할 때만 창 캡처 사용.
 *     분할 화면·팝업·다이얼로그처럼 전체 화면이 아니면 좌표가 어긋날 수 있으므로 MediaProjection 폴백.
 *     (전체 화면 앱 창이면 창 캡처 이미지 = 전체 디스플레이 1:1 → 기존 0~1000 정규화 좌표와 그대로 호환)
 *  5) 실패(스로틀링·FLAG_SECURE·무효 windowId 등)하면 오류 코드별 쿨다운 뒤 MediaProjection 폴백, 쿨다운 후 재시도.
 */
object WindowCapturePolicy {

    /** Android 14 (Build.VERSION_CODES.UPSIDE_DOWN_CAKE) — takeScreenshotOfWindow 최소 API. */
    const val MIN_API = 34

    const val SOURCE_WINDOW = "window"
    const val SOURCE_MEDIA_PROJECTION = "media_projection"

    const val BOUNDS_TOLERANCE_PX = 2

    /** AccessibilityService ERROR_TAKE_SCREENSHOT_* 상수 값(API 30/34 문서). */
    const val CODE_INTERNAL = 1
    const val CODE_NO_ACCESSIBILITY_ACCESS = 2
    const val CODE_INTERVAL_TIME_SHORT = 3
    const val CODE_INVALID_DISPLAY = 4
    const val CODE_INVALID_WINDOW = 5
    const val CODE_SECURE_WINDOW = 6

    /** 쿨다운(ms): 실패 원인별로 MediaProjection 폴백을 유지한 뒤 창 캡처를 다시 시도한다. */
    const val COOLDOWN_INTERVAL_SHORT_MS = 1_200L
    const val COOLDOWN_INVALID_WINDOW_MS = 1_500L
    const val COOLDOWN_SECURE_MS = 60_000L
    const val COOLDOWN_DEFAULT_MS = 10_000L

    /** 창 하나의 메타데이터(접근성 서비스가 AccessibilityWindowInfo 에서 읽어 넘긴다). */
    data class WindowInfo(
        val windowId: Int,
        val packageName: String = "",
        val isApplication: Boolean,
        val ownPackage: Boolean = false,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
        val active: Boolean = false,
        val focused: Boolean = false,
        val layer: Int = 0,
        /** TYPE_SYSTEM · TYPE_INPUT_METHOD · TYPE_ACCESSIBILITY_OVERLAY 등 앱 창이 아닌 오버레이. */
        val overlay: Boolean = false
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    data class Choice(val source: String, val target: WindowInfo?, val reason: String)

    fun supportsWindowCapture(apiLevel: Int): Boolean = apiLevel >= MIN_API

    /** 창 bounds 가 전체 디스플레이와 일치하는지(허용 오차 [tolerance] px). */
    fun isFullDisplay(
        w: WindowInfo,
        displayW: Int,
        displayH: Int,
        tolerance: Int = BOUNDS_TOLERANCE_PX
    ): Boolean {
        if (displayW <= 0 || displayH <= 0) return false
        if (w.width <= 0 || w.height <= 0) return false
        return abs(w.left) <= tolerance && abs(w.top) <= tolerance &&
            abs(w.right - displayW) <= tolerance && abs(w.bottom - displayH) <= tolerance
    }

    /** Z-order 정렬: layer 내림차순 → active → focused → windowId 오름차순. */
    fun order(windows: List<WindowInfo>): List<WindowInfo> =
        windows.sortedWith(
            compareByDescending<WindowInfo> { it.layer }
                .thenByDescending { it.active }
                .thenByDescending { it.focused }
                .thenBy { it.windowId }
        )

    /**
     * 캡처 대상: Z-order 최상단 **다른 앱**의 TYPE_APPLICATION 창.
     * (자기 패키지 · ownPackage · 오버레이/시스템 창 제외)
     * 단, 그 최상단 앱 창이 전체 디스플레이가 아니면(분할 화면·팝업·다이얼로그) null → MediaProjection 폴백.
     */
    fun selectTarget(
        windows: List<WindowInfo>,
        displayW: Int,
        displayH: Int,
        ownPackage: String
    ): WindowInfo? {
        val pkg = ownPackage.trim()
        val top = order(windows).firstOrNull { w ->
            w.isApplication && !w.overlay && !w.ownPackage &&
                w.windowId >= 0 && (pkg.isEmpty() || w.packageName != pkg)
        } ?: return null
        if (!isFullDisplay(top, displayW, displayH)) return null
        return top
    }

    fun chooseSource(
        apiLevel: Int,
        accessibilityAvailable: Boolean,
        windows: List<WindowInfo>,
        displayW: Int,
        displayH: Int,
        ownPackage: String,
        cooldownUntilMs: Long,
        nowMs: Long
    ): Choice {
        if (!supportsWindowCapture(apiLevel)) return Choice(SOURCE_MEDIA_PROJECTION, null, "api<34")
        if (!accessibilityAvailable) return Choice(SOURCE_MEDIA_PROJECTION, null, "no_accessibility")
        if (nowMs < cooldownUntilMs) return Choice(SOURCE_MEDIA_PROJECTION, null, "cooldown")
        val target = selectTarget(windows, displayW, displayH, ownPackage)
            ?: return Choice(SOURCE_MEDIA_PROJECTION, null, "no_fullscreen_app_window")
        return Choice(SOURCE_WINDOW, target, "window")
    }

    fun cooldownAfterFailure(errorCode: Int): Long = when (errorCode) {
        CODE_INTERVAL_TIME_SHORT -> COOLDOWN_INTERVAL_SHORT_MS
        CODE_INVALID_WINDOW, CODE_INVALID_DISPLAY -> COOLDOWN_INVALID_WINDOW_MS
        CODE_SECURE_WINDOW -> COOLDOWN_SECURE_MS
        else -> COOLDOWN_DEFAULT_MS
    }

    fun describeError(errorCode: Int): String = when (errorCode) {
        CODE_INTERNAL -> "internal_error"
        CODE_NO_ACCESSIBILITY_ACCESS -> "no_accessibility_access"
        CODE_INTERVAL_TIME_SHORT -> "interval_too_short"
        CODE_INVALID_DISPLAY -> "invalid_display"
        CODE_INVALID_WINDOW -> "invalid_window"
        CODE_SECURE_WINDOW -> "secure_window"
        else -> "error_$errorCode"
    }

    /** 진단 카드용 캡처 방식 라벨. */
    fun captureLabel(usingWindow: Boolean): String = if (usingWindow) {
        "Capture: Window (API 34+, HUD excluded)"
    } else {
        "Capture: MediaProjection (fallback)"
    }
}
