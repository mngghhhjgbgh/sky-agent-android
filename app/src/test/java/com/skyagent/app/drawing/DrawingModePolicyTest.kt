package com.skyagent.app.drawing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 62): 그리기 모드 정책 — 일반 앱은 오버레이 잉크, 실제 드로잉 캔버스 앱만 자동 touch.
 */
class DrawingModePolicyTest {

    @Test
    fun genericAppsDefaultToOverlayInk() {
        assertEquals(DrawingModePolicy.Mode.OVERLAY, DrawingModePolicy.resolve("", "com.android.settings"))
        assertEquals(DrawingModePolicy.Mode.OVERLAY, DrawingModePolicy.resolve("", "com.instagram.android"))
        assertEquals(DrawingModePolicy.Mode.OVERLAY, DrawingModePolicy.resolve("", ""))
        assertEquals(DrawingModePolicy.Mode.OVERLAY, DrawingModePolicy.resolve("auto", "com.kakao.talk"))
    }

    @Test
    fun knownCanvasAppsAutoSwitchToTouchCanvas() {
        assertEquals(DrawingModePolicy.Mode.TOUCH_CANVAS, DrawingModePolicy.resolve("", "com.samsung.android.app.notes"))
        assertEquals(DrawingModePolicy.Mode.TOUCH_CANVAS, DrawingModePolicy.resolve("", "jp.ne.ibis.ibispaintx.app"))
        assertEquals(DrawingModePolicy.Mode.TOUCH_CANVAS, DrawingModePolicy.resolve("", "COM.SAMSUNG.ANDROID.APP.NOTES"))
        assertTrue(DrawingModePolicy.isCanvasPackage("com.sec.android.mimage.photoretouching"))
        assertFalse(DrawingModePolicy.isCanvasPackage("com.android.chrome"))
    }

    @Test
    fun explicitModeOverridesAutoDetection() {
        // 캔버스 앱이라도 mode="overlay" 면 화면 위 잉크로(예: "저 브러시 버튼에 동그라미 쳐줘")
        assertEquals(DrawingModePolicy.Mode.OVERLAY, DrawingModePolicy.resolve("overlay", "com.samsung.android.app.notes"))
        assertEquals(DrawingModePolicy.Mode.OVERLAY, DrawingModePolicy.resolve("오버레이", "com.samsung.android.app.notes"))
        // 일반 앱에서도 mode="touch" 면 실제 드래그
        assertEquals(DrawingModePolicy.Mode.TOUCH_CANVAS, DrawingModePolicy.resolve("touch", "com.android.settings"))
        assertEquals(DrawingModePolicy.Mode.TOUCH_CANVAS, DrawingModePolicy.resolve("캔버스", "com.android.settings"))
    }

    @Test
    fun noteAppsWithoutEditorCanvasFallBackToOverlay() {
        // Round 6 P0-5: 삼성 노트 목록/팝업(편집 캔버스 없음, editorHint=false)에서는 드래그 대신 오버레이 잉크
        assertEquals(
            DrawingModePolicy.Mode.OVERLAY,
            DrawingModePolicy.resolve("", "com.samsung.android.app.notes", editorHint = false)
        )
        assertEquals(
            DrawingModePolicy.Mode.TOUCH_CANVAS,
            DrawingModePolicy.resolve("", "com.samsung.android.app.notes", editorHint = true)
        )
        assertTrue(DrawingModePolicy.needsEditorHint("com.samsung.android.app.notes"))
        // Round 8 P1-1: 펜업은 여는 순간이 캔버스라 editorHint 없이 바로 TOUCH_CANVAS
        assertFalse(DrawingModePolicy.needsEditorHint("com.sec.android.app.penup"))
        // 서비스는 삼성 노트만 편집 툴바로 판별하고 펜업은 항상 editorHint=true 로 넘긴다
        assertEquals(DrawingModePolicy.Mode.TOUCH_CANVAS, DrawingModePolicy.resolve("", "com.sec.android.app.penup"))
        assertFalse(DrawingModePolicy.needsEditorHint("jp.ne.ibis.ibispaintx.app"))
        // 명시 mode 는 editorHint 보다 우선
        assertEquals(
            DrawingModePolicy.Mode.OVERLAY,
            DrawingModePolicy.resolve("overlay", "com.samsung.android.app.notes", editorHint = true)
        )
    }

    @Test
    fun normalizeModeHandlesAliasesAndUnknown() {
        assertEquals("overlay", DrawingModePolicy.normalizeMode(" ink "))
        assertEquals("touch", DrawingModePolicy.normalizeMode("DRAW_APP"))
        assertEquals("", DrawingModePolicy.normalizeMode("whatever"))
    }
}
