package com.skyagent.app.live

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 62): 화면 그림 그리기(오버레이 잉크) 복구 — 도구 선언·프롬프트 계약 테스트.
 *  - draw_shape: arrow + to_x/to_y + color/width_dp/ttl_ms/mode
 *  - draw_path: color/width_dp/ttl_ms/mode
 *  - clear_highlights: 하이라이트+그림 일괄 삭제 문구
 *  - 프롬프트 예산(KO ≤ 6500, EN ≤ 9000)과 EN 한글 0자, EN 선언 한글 0자.
 */
class LiveProtocolCode62Test {

    private fun findDecl(english: Boolean, name: String): JSONObject {
        val arr = LiveProtocol.functionDeclarations(english)
        assertNotNull(arr)
        assertTrue("declarations not empty", arr.length() > 0)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("name") == name) return o
        }
        throw AssertionError("missing declaration $name (english=$english)")
    }

    private fun props(o: JSONObject): JSONObject =
        o.getJSONObject("parameters").getJSONObject("properties")

    /** 스키마 프로퍼티는 {"type":..,"description":..} JSONObject → 설명 문자열만 꺼낸다. */
    private fun propDesc(p: JSONObject, key: String): String =
        p.getJSONObject(key).optString("description", "")

    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun englishDrawShapeDeclaresArrowCoordinatesAndInkOptions() {
        val shape = findDecl(true, "draw_shape")
        val desc = shape.getString("description")
        assertTrue(desc.contains("arrow"))
        assertTrue(desc.contains("glowing ink"))
        val p = props(shape)
        assertTrue(propDesc(p, "shape").contains("arrow"))
        for (key in listOf("to_x", "to_y", "color", "width_dp", "ttl_ms", "mode", "x", "y", "width", "height", "rotation")) {
            assertTrue("draw_shape missing $key", p.has(key))
        }
        assertTrue(propDesc(p, "color").contains("cyan"))
        assertTrue(propDesc(p, "mode").contains("overlay"))
        assertTrue(propDesc(p, "mode").contains("touch"))
    }

    @Test
    fun koreanAndEnglishDrawPathExposeInkOptions() {
        for (english in listOf(true, false)) {
            val path = findDecl(english, "draw_path")
            val desc = path.getString("description")
            if (english) assertTrue(desc.contains("glowing ink")) else assertTrue(desc.contains("잉크"))
            val p = props(path)
            for (key in listOf("points", "strokes", "closed", "smooth", "duration_ms", "color", "width_dp", "ttl_ms", "mode")) {
                assertTrue("draw_path($english) missing $key", p.has(key))
            }
        }
    }

    @Test
    fun clearHighlightsAlsoClearsInkInBothLanguages() {
        assertTrue(findDecl(true, "clear_highlights").getString("description").contains("drawings"))
        assertTrue(findDecl(false, "clear_highlights").getString("description").contains("그림"))
    }

    @Test
    fun code62PromptsMentionOverlayInkDrawingAndRoleSplit() {
        val ko = LiveProtocol.koreanPromptForTest()
        val en = LiveProtocol.englishPromptForTest()
        assertTrue(ko.contains("draw_path·draw_shape"))
        assertTrue(ko.contains("잉크"))
        assertTrue(ko.contains("highlight_screen"))
        assertTrue(ko.contains("clear_highlights"))
        assertTrue(en.contains("draw_path / draw_shape"))
        assertTrue(en.contains("glowing ink"))
        assertTrue(en.contains("highlight_screen"))
        assertTrue(en.contains("clear_highlights"))
    }

    @Test
    fun promptBudgetsAndEnglishHangulFreeStayRespected() {
        val ko = LiveProtocol.koreanPromptForTest()
        val en = LiveProtocol.englishPromptForTest()
        assertTrue("KO prompt ${ko.length} > 6500", ko.length <= 6500)
        assertTrue("EN prompt ${en.length} > 9000", en.length <= 9000)
        assertEquals(0, hangul.findAll(en).count())
        val enDecls = LiveProtocol.functionDeclarations(true).toString()
        assertEquals(0, hangul.findAll(enDecls).count())
        val koDecls: JSONArray = LiveProtocol.functionDeclarations(false)
        assertTrue(koDecls.length() >= 16)
        assertFalse(hangul.findAll(ko).count() < 100)
    }
}
