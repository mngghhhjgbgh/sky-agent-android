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
 * v1.2.8-test (code 58) — code 53 의 치명적 구멍 두 가지를 고친다:
 *  1) [isFullDisplay] ±2px 조건은 실제 기기에서 거의 항상 false 다. Android 의
 *     AccessibilityWindowInfo.getBoundsInScreen() 은 창 프레임이 아니라 **터치 가능 영역(regionInScreen)** 의
 *     외접 사각형이라, 위쪽의 상태바·내비게이션바·IME 등 터치 창이 차감된 값이 온다(AOSP
 *     AccessibilityWindowManager.createWindowInfoListLocked 의 unaccountedSpace REVERSE_DIFFERENCE).
 *     그래서 일반 앱은 상태바/내비바 인셋 때문에 full display 와 ±2px 일치하지 않아 늘 MediaProjection 으로
 *     폴백했고, 하단 배지가 캡처에 찍혀 button 가림 제보로 이어졌다.
 *     → 이제 **창 루트 노드의 화면 bounds**(상태바·내비바만큼만 줄어든 프레임, 분할/다이얼로그가 아니면 화면의
 *       75% 이상)로 후보를 고르고, takeScreenshotOfWindow 가 돌려준 HardwareBuffer 를 실제 화면 위치에 합성한다.
 *  2) HardwareBuffer 의 크기·원점은 AccessibilityWindowInfo.bounds 가 아니라 창 Surface(DecorView) 자체의
 *     크기·원점이다(CTS AccessibilityTakeScreenshotTest 가 activityRootView width/height 와 비교).
 *     - 버퍼가 디스플레이 크기와 ±2px 이내(edge-to-edge 전체 화면 Surface)면 원점 (0,0) 그대로 쓴다.
 *     - 버퍼가 더 작으면(상태바/내비바 인셋만큼 작은 창) 창 루트의 화면 원점을 전체 디스플레이 캔버스 위에
 *       합성해 0~1000 정규화 좌표를 1:1 로 유지한다. 원점을 믿을 수 없으면 MediaProjection 으로 안전 폴백.
 *  3) 키보드(IME)가 떠 있거나 최상단에 활성 TYPE_SYSTEM 창(알림창·퀵패널)이 있으면 takeScreenshotOfWindow 는
 *     앱 창만 찍어 키보드·시스템 시트가 누락되므로 MediaProjection 폴백(진단 사유 표시).
 *  4) 팝업/다이얼로그처럼 최상단 앱 창이 화면을 덮지 않으면(75% 미만) MediaProjection 폴백.
 *  5) 실패(스로틀링·FLAG_SECURE·무효 windowId 등)하면 오류 코드별 쿨다운 뒤 MediaProjection 폴백, 쿨다운 후 재시도.
 */
object WindowCapturePolicy {

    /** Android 14 (Build.VERSION_CODES.UPSIDE_DOWN_CAKE) — takeScreenshotOfWindow 최소 API. */
    const val MIN_API = 34

    const val SOURCE_WINDOW = "window"
    const val SOURCE_MEDIA_PROJECTION = "media_projection"

    const val BOUNDS_TOLERANCE_PX = 2

    /** v1.2.8-test (code 58): 창 루트가 디스플레이의 이 비율 이상을 덮으면 "전체 화면 앱 창"으로 본다.
     *  분할 화면(50%)·작은 팝업/다이얼로그는 제외하고, 상태바/내비바 인셋이 있는 일반 앱(≈92~96%)은 포함. */
    const val MIN_COVER_FRACTION = 0.75f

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

    /** 폴백 사유(진단 카드 `Capture: ... · <reason>` 에 그대로 표시). */
    const val REASON_API = "api<34"
    const val REASON_NO_ACCESSIBILITY = "no_accessibility"
    const val REASON_COOLDOWN = "cooldown"
    const val REASON_IME_VISIBLE = "ime_visible"
    const val REASON_SYSTEM_ON_TOP = "system_window_on_top"
    const val REASON_NO_APP_WINDOW = "no_app_window"
    const val REASON_NOT_FULLSCREEN = "no_fullscreen_app_window"
    const val REASON_ORIGIN_UNKNOWN = "content_origin_unknown"

    /** 창 하나의 메타데이터(접근성 서비스가 AccessibilityWindowInfo·루트 노드에서 읽어 넘긴다). */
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
        val overlay: Boolean = false,
        /** v1.2.8-test (code 58): 창 루트 노드(DecorView)의 화면 bounds. WindowInfo.bounds(터치영역 외접)와 다르다. */
        val rootLeft: Int = Int.MIN_VALUE,
        val rootTop: Int = Int.MIN_VALUE,
        val rootRight: Int = Int.MIN_VALUE,
        val rootBottom: Int = Int.MIN_VALUE,
        /** v1.2.8-test (code 58): 창 Surface(하드웨어 버퍼) 원점의 화면 좌표 = 루트 화면 bounds − 루트 창 내부 bounds. */
        val originX: Int = Int.MIN_VALUE,
        val originY: Int = Int.MIN_VALUE
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val hasRootBounds: Boolean get() =
            rootLeft != Int.MIN_VALUE && rootRight > rootLeft && rootBottom > rootTop
        val rootWidth: Int get() = if (hasRootBounds) (rootRight - rootLeft).coerceAtLeast(0) else 0
        val rootHeight: Int get() = if (hasRootBounds) (rootBottom - rootTop).coerceAtLeast(0) else 0
        val hasOrigin: Boolean get() = originX != Int.MIN_VALUE && originY != Int.MIN_VALUE
    }

    data class Choice(val source: String, val target: WindowInfo?, val reason: String)

    /**
     * v1.2.8-test (code 58): HardwareBuffer 를 전체 디스플레이 캔버스의 어디에 놓을지.
     *  - [fullDisplay] true 면 버퍼 자체가 이미 디스플레이 크기(원점 0,0)라는 뜻.
     */
    data class Placement(
        val destLeft: Int,
        val destTop: Int,
        val destWidth: Int,
        val destHeight: Int,
        val fullDisplay: Boolean
    )

    fun supportsWindowCapture(apiLevel: Int): Boolean = apiLevel >= MIN_API

    /** 창 bounds(터치영역 외접)가 전체 디스플레이와 일치하는지(허용 오차 [tolerance] px). — code 53 규칙 유지(테스트용). */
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

    /**
     * v1.2.8-test (code 58): 최상단 앱 창이 "화면을 덮는 메인 앱 창"인가.
     *  - 기준 사각형: 루트 노드의 화면 bounds(있으면) — 터치영역 외접(WindowInfo.bounds)은 상태바·내비바·IME 가
     *    차감된 값이라 쓰지 않는다. 루트 bounds 가 없을 때만 WindowInfo.bounds 로 대체.
     *  - 디스플레이 밖으로 넘치지 않고(±tolerance), 디스플레이 면적의 [MIN_COVER_FRACTION] 이상.
     */
    fun coversDisplay(
        w: WindowInfo,
        displayW: Int,
        displayH: Int,
        tolerance: Int = BOUNDS_TOLERANCE_PX
    ): Boolean {
        if (displayW <= 0 || displayH <= 0) return false
        val l: Int
        val t: Int
        val r: Int
        val b: Int
        if (w.hasRootBounds) {
            l = w.rootLeft; t = w.rootTop; r = w.rootRight; b = w.rootBottom
        } else {
            if (w.width <= 0 || w.height <= 0) return false
            l = w.left; t = w.top; r = w.right; b = w.bottom
        }
        if (r <= l || b <= t) return false
        if (l < -tolerance || t < -tolerance) return false
        if (r > displayW + tolerance || b > displayH + tolerance) return false
        val area = (r - l).toLong() * (b - t).toLong()
        val screen = displayW.toLong() * displayH.toLong()
        if (screen <= 0L) return false
        return area.toFloat() / screen.toFloat() >= MIN_COVER_FRACTION
    }

    /**
     * v1.2.8-test (code 58): takeScreenshotOfWindow 버퍼(w×h)를 전체 디스플레이 캔버스 어디에 놓을지 계산한다.
     *  - 버퍼가 디스플레이 크기와 ±2px 이내 → 이미 전체 화면 Surface → [Placement] fullDisplay=true, (0,0).
     *  - 버퍼가 더 작으면 → 창 루트에서 구한 Surface 원점(originX, originY)에 1:1 합성. 원점이 없거나
     *    버퍼가 디스플레이 밖으로 나가면 null(→ MediaProjection 안전 폴백).
     */
    fun compositePlacement(
        w: WindowInfo,
        displayW: Int,
        displayH: Int,
        bufferW: Int,
        bufferH: Int,
        tolerance: Int = BOUNDS_TOLERANCE_PX
    ): Placement? {
        if (displayW <= 0 || displayH <= 0 || bufferW <= 0 || bufferH <= 0) return null
        if (abs(bufferW - displayW) <= tolerance && abs(bufferH - displayH) <= tolerance) {
            return Placement(0, 0, displayW, displayH, fullDisplay = true)
        }
        if (!w.hasOrigin) return null
        val ox = w.originX
        val oy = w.originY
        if (ox < -tolerance || oy < -tolerance) return null
        if (ox + bufferW > displayW + tolerance || oy + bufferH > displayH + tolerance) return null
        val left = ox.coerceAtLeast(0)
        val top = oy.coerceAtLeast(0)
        val destW = minOf(bufferW, displayW - left)
        val destH = minOf(bufferH, displayH - top)
        if (destW <= 0 || destH <= 0) return null
        return Placement(
            left, top, destW, destH,
            fullDisplay = left == 0 && top == 0 && destW == displayW && destH == displayH
        )
    }

    /** Z-order 정렬: layer 내림차순 → active → focused → windowId 오름차순. */
    fun order(windows: List<WindowInfo>): List<WindowInfo> =
        windows.sortedWith(
            compareByDescending<WindowInfo> { it.layer }
                .thenByDescending { it.active }
                .thenByDescending { it.focused }
                .thenBy { it.windowId }
        )

    /** Z-order 최상단 "다른 앱"의 TYPE_APPLICATION 창(자기 패키지·오버레이·시스템 창 제외). */
    fun topOtherAppWindow(windows: List<WindowInfo>, ownPackage: String): WindowInfo? {
        val pkg = ownPackage.trim()
        return order(windows).firstOrNull { w ->
            w.isApplication && !w.overlay && !w.ownPackage &&
                w.windowId >= 0 && (pkg.isEmpty() || w.packageName != pkg)
        }
    }

    /**
     * 캡처 대상: Z-order 최상단 **다른 앱**의 TYPE_APPLICATION 창이 디스플레이를 덮을 때( [coversDisplay] ).
     * 분할 화면·팝업·다이얼로그는 null → MediaProjection 폴백.
     */
    fun selectTarget(
        windows: List<WindowInfo>,
        displayW: Int,
        displayH: Int,
        ownPackage: String
    ): WindowInfo? {
        val top = topOtherAppWindow(windows, ownPackage) ?: return null
        if (!coversDisplay(top, displayW, displayH)) return null
        return top
    }

    /**
     * v1.2.8-test (code 58): 앱 창보다 위(Z-order)에 활성 상태인 비-앱 창(알림창·퀵패널·시스템 시트 등)이 있는가.
     * 자기 패키지 오버레이(우리 HUD)는 제외. 키보드(IME)는 보통 active 가 아니지만, active 라면 역시
     * 시스템 창이 덮은 것으로 보고 MediaProjection 폴백한다(어차피 imeVisible 로도 폴백).
     */
    fun systemWindowOnTop(windows: List<WindowInfo>, ownPackage: String): Boolean {
        val pkg = ownPackage.trim()
        val ordered = order(windows)
        for (w in ordered) {
            if (w.isApplication) return false // 최상단 앱 창을 만났다 → 그 위에는 활성 비-앱 창이 없다
            if (w.ownPackage) continue
            if (pkg.isNotEmpty() && w.packageName == pkg) continue
            if (w.windowId < 0) continue
            if (w.overlay && w.active) return true
        }
        return false
    }

    fun chooseSource(
        apiLevel: Int,
        accessibilityAvailable: Boolean,
        windows: List<WindowInfo>,
        displayW: Int,
        displayH: Int,
        ownPackage: String,
        cooldownUntilMs: Long,
        nowMs: Long,
        imeVisible: Boolean = false
    ): Choice {
        if (!supportsWindowCapture(apiLevel)) return Choice(SOURCE_MEDIA_PROJECTION, null, REASON_API)
        if (!accessibilityAvailable) return Choice(SOURCE_MEDIA_PROJECTION, null, REASON_NO_ACCESSIBILITY)
        if (imeVisible) return Choice(SOURCE_MEDIA_PROJECTION, null, REASON_IME_VISIBLE)
        if (systemWindowOnTop(windows, ownPackage)) {
            return Choice(SOURCE_MEDIA_PROJECTION, null, REASON_SYSTEM_ON_TOP)
        }
        if (nowMs < cooldownUntilMs) return Choice(SOURCE_MEDIA_PROJECTION, null, REASON_COOLDOWN)
        val top = topOtherAppWindow(windows, ownPackage)
            ?: return Choice(SOURCE_MEDIA_PROJECTION, null, REASON_NO_APP_WINDOW)
        if (!coversDisplay(top, displayW, displayH)) {
            return Choice(SOURCE_MEDIA_PROJECTION, null, REASON_NOT_FULLSCREEN)
        }
        return Choice(SOURCE_WINDOW, top, "window")
    }

    /**
     * v1.2.10-test (code 75, Gemini Round 1 P0): `takeScreenshotOfWindow` 는 시스템 최소 간격(≈333ms)이 있어
     * toolResponse 용 fresh 캡처 직후 정기 틱이 ~333ms 안에 겹치면 `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`
     * 로 실패하고 쿨다운(1.2초)·MediaProjection 폴백을 불렀다. 요청 간 최소 간격을 이 값으로 지킨다.
     */
    const val SCREENSHOT_MIN_GAP_MS = 350L

    /** 마지막 창 캡처 요청으로부터 최소 간격이 지나려면 얼마나 더 기다려야 하는가(0 = 지금 가능). */
    fun minGapRemainingMs(nowMs: Long, lastRequestAtMs: Long, minGapMs: Long = SCREENSHOT_MIN_GAP_MS): Long {
        if (lastRequestAtMs <= 0L) return 0L
        return (minGapMs - (nowMs - lastRequestAtMs)).coerceAtLeast(0L)
    }

    /**
     * v1.2.10-test (code 75): inFlight 요청의 콜백이 오지 않아 굪은 경우 판정.
     * (콜백 1회 유실로 inFlight 가 영구 true 가 되면 창 캡처가 재시작 전까지 0 FPS 가 됐다 — 워치독용)
     */
    fun inFlightTimedOut(nowMs: Long, inFlightSinceMs: Long, timeoutMs: Long): Boolean =
        inFlightSinceMs > 0L && nowMs - inFlightSinceMs >= timeoutMs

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

    /** 진단 카드용 캡처 방식 라벨. v1.2.8-test (code 58): 폴백 사유를 항상 함께 표시한다. */
    fun captureLabel(usingWindow: Boolean, reason: String = ""): String = if (usingWindow) {
        "Capture: Window (API 34+, HUD excluded)"
    } else {
        val r = reason.trim()
        if (r.isEmpty()) "Capture: MediaProjection (fallback)"
        else "Capture: MediaProjection (fallback · $r)"
    }
}
