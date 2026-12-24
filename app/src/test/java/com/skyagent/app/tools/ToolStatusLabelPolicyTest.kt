package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 61): 내부 도구 이름 → 사람 말 상태 문구 정책 단위 테스트.
 */
class ToolStatusLabelPolicyTest {

    private val hangul = Regex("[\\uAC00-\\uD7A3\\u3131-\\u318E]")

    @Test
    fun koreanLabelsAreHumanWordsNotToolNames() {
        assertEquals("누르는 중", ToolStatusLabelPolicy.label("tap_id", true))
        assertEquals("누르는 중", ToolStatusLabelPolicy.label("tap_text", true))
        assertEquals("입력하는 중", ToolStatusLabelPolicy.label("input_text", true))
        assertEquals("화면 넘기는 중", ToolStatusLabelPolicy.label("scroll", true))
        assertEquals("앱 여는 중", ToolStatusLabelPolicy.label("open_app", true))
        assertEquals("화면 읽는 중", ToolStatusLabelPolicy.label("get_ui_tree", true))
        assertEquals("기다리는 중", ToolStatusLabelPolicy.label("wait_for_text", true))
        assertEquals("그리는 중", ToolStatusLabelPolicy.label("draw_path", true))
        assertEquals("표시하는 중", ToolStatusLabelPolicy.label("highlight_screen", true))
        assertEquals("작업 실행 중", ToolStatusLabelPolicy.label("execute_actions", true))
        assertEquals("작업 중", ToolStatusLabelPolicy.label("unknown_tool", true))
    }

    @Test
    fun englishLabelsContainNoHangul() {
        val tools = listOf(
            "tap", "tap_id", "tap_text", "input_text", "scroll", "swipe", "open_app",
            "get_ui_tree", "get_screen_elements", "wait", "wait_for_text", "draw_path",
            "highlight_screen", "execute_actions", "press_back", "remember_memory", "unknown_tool"
        )
        for (tool in tools) {
            val label = ToolStatusLabelPolicy.label(tool, false)
            assertTrue("empty EN label for $tool", label.isNotBlank())
            assertFalse("EN label must not contain Hangul for $tool: $label", hangul.containsMatchIn(label))
        }
    }

    @Test
    fun batchLabelShowsStepAndClampsOutOfRange() {
        assertEquals("누르는 중 · 2/4", ToolStatusLabelPolicy.batchLabel(2, 4, "tap_id", true))
        assertEquals("Tapping · 2/4", ToolStatusLabelPolicy.batchLabel(2, 4, "tap_id", false))
        assertEquals("입력하는 중 · 1/1", ToolStatusLabelPolicy.batchLabel(0, 0, "input_text", true))
        assertEquals("앱 여는 중 · 3/3", ToolStatusLabelPolicy.batchLabel(9, 3, "open_app", true))
        // EN 배치 문구에도 한글이 없어야 한다.
        assertFalse(hangul.containsMatchIn(ToolStatusLabelPolicy.batchLabel(1, 3, "input_text", false)))
    }

    @Test
    fun toolNamesAreNeverReturnedAsLabels() {
        for (tool in listOf("tap_id", "execute_actions", "input_text")) {
            assertFalse(ToolStatusLabelPolicy.label(tool, true).contains(tool))
            assertFalse(ToolStatusLabelPolicy.label(tool, false).contains(tool))
        }
    }
}
