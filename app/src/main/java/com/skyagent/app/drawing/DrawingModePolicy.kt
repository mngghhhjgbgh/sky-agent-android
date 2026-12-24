package com.skyagent.app.drawing

/**
 * v1.2.8-test (code 62): 그리기 실행 모드 결정 순수 정책 (제미나이 Round 5 설계).
 *
 *  - OVERLAY (기본, 95%): 모든 일반 앱·홈·브라우저·메신저에서는 dispatchGesture 를 절대 쏘지 않고
 *    TYPE_ACCESSIBILITY_OVERLAY 잉크 레이어(InkOverlayView)에 그린다. 아래 앱 터치는 100% 통과.
 *  - TOUCH_CANVAS: 실제 드로잉 캔버스 앱(삼성 노트·펜업·갤러리 편집·스케치북·ibisPaint 등)에서는
 *    기존처럼 dispatchGesture 로 실제 캔버스에 획을 입력한다(그동안 64dp 커서가 경로를 따라감).
 *    단 모델이 mode="overlay" 를 명시하면(예: "저 브러시 버튼에 동그라미 쳐줘") 캔버스 앱에서도 오버레이로 그린다.
 *  - mode="touch" 를 명시하면 일반 앱에서도 강제로 터치 드래그.
 */
object DrawingModePolicy {

    enum class Mode { OVERLAY, TOUCH_CANVAS }

    /** 알려진 드로잉 캔버스 앱 패키지 — 여기서만 자동으로 TOUCH_CANVAS 로 간다. */
    val CANVAS_PACKAGES: Set<String> = setOf(
        "com.samsung.android.app.notes",
        "com.sec.android.app.penup",
        "com.sec.android.mimage.photoretouching",
        "com.adsk.sketchbook",
        "jp.ne.ibis.ibispaintx.app",
        "com.brakefield.painter",
        "com.medibang.android.paint.tablet",
        "com.concepts.app"
    )

    /** mode 인자 정규화: "overlay" | "touch" | ""(자동). */
    fun normalizeMode(raw: String): String = when (raw.trim().lowercase()) {
        "overlay", "ink", "오버레이", "화면" -> "overlay"
        "touch", "canvas", "draw_app", "터치", "캔버스" -> "touch"
        else -> ""
    }

    /**
     * 최종 모드 결정. 잘못된 패키지(빈 문자열)면 안전하게 OVERLAY.
     * [editorHint] 는 현재 창이 실제 편집 캔버스 상태인가(예: 삼성 노트 편집 화면=EditText 존재).
     *  노트 목록·팝업 같은 비편집 화면에서는 false → OVERLAY 로 그려 "목록을 드래그해 버리는" 오발을 막는다.
     */
    fun resolve(requestedMode: String, foregroundPackage: String, editorHint: Boolean = true): Mode =
        when (normalizeMode(requestedMode)) {
            "overlay" -> Mode.OVERLAY
            "touch" -> Mode.TOUCH_CANVAS
            else -> {
                val pkg = foregroundPackage.trim().lowercase()
                if (editorHint && pkg.isNotEmpty() && pkg in CANVAS_PACKAGES) Mode.TOUCH_CANVAS else Mode.OVERLAY
            }
        }

    /**
     * 편집 캔버스 존재 여부를 확인해야 하는 패키지 — 삼성 노트만(목록/검색창과 편집 화면이 공존).
     * 펜업(PENUP)은 여는 순간이 곧 드로잉 캔버스라 일반 캔버스 앱으로 둔다(Round 8 리뷰 P1-1).
     */
    fun needsEditorHint(pkg: String): Boolean = pkg.trim().lowercase() == "com.samsung.android.app.notes"

    fun isCanvasPackage(pkg: String): Boolean = pkg.trim().lowercase() in CANVAS_PACKAGES
}
