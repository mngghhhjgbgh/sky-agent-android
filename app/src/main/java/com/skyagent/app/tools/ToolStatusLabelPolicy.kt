package com.skyagent.app.tools

/**
 * v1.2.8-test (code 61): 내부 도구 이름(tap_id, execute_actions …)을 사용자가 읽는 사람 말 상태 문구로
 * 바꾸는 순수 정책. 상태 카드·상단 알림·오버레이 배지가 모두 이 한 곳(SSOT)을 거친다.
 *
 *  - EN 문구에는 한글을 넣지 않는다(프롬프트·UI 언어 규칙).
 *  - 입력한 실제 문자열(input_text 의 text 인자)은 절대 문구에 붙이지 않는다(어깨너머·잠금화면 노출 차단).
 */
object ToolStatusLabelPolicy {

    /** 내부 도구 이름 → 사람 말 진행 문구(현재 언어). 알 수 없는 도구는 일반 문구. */
    fun label(toolName: String, korean: Boolean): String {
        val canonical = canonical(toolName)
        val ko = when (canonical) {
            "tap", "tap_id", "tap_text", "click_text", "double_tap", "long_press" -> "누르는 중"
            "input_text", "type_text" -> "입력하는 중"
            "scroll", "swipe" -> "화면 넘기는 중"
            "open_app", "launch_app" -> "앱 여는 중"
            "get_ui_tree", "get_screen_elements", "ui_elements", "read_screen", "inspect_screen" -> "화면 읽는 중"
            "wait", "wait_for_text" -> "기다리는 중"
            "draw_path", "draw_shape", "draw" -> "그리는 중"
            "highlight_screen", "highlight", "show_highlight", "clear_highlights", "clear_highlight" -> "표시하는 중"
            "execute_actions", "execute_action_batch" -> "작업 실행 중"
            "press_back", "press_home" -> "화면 이동 중"
            "remember_memory", "remember", "save_memory", "forget_memory", "forget", "delete_memory" -> "기억 정리 중"
            else -> "작업 중"
        }
        val en = when (canonical) {
            "tap", "tap_id", "tap_text", "click_text", "double_tap", "long_press" -> "Tapping"
            "input_text", "type_text" -> "Typing"
            "scroll", "swipe" -> "Scrolling"
            "open_app", "launch_app" -> "Opening app"
            "get_ui_tree", "get_screen_elements", "ui_elements", "read_screen", "inspect_screen" -> "Reading screen"
            "wait", "wait_for_text" -> "Waiting"
            "draw_path", "draw_shape", "draw" -> "Drawing"
            "highlight_screen", "highlight", "show_highlight", "clear_highlights", "clear_highlight" -> "Highlighting"
            "execute_actions", "execute_action_batch" -> "Running task"
            "press_back", "press_home" -> "Navigating"
            "remember_memory", "remember", "save_memory", "forget_memory", "forget", "delete_memory" -> "Updating memory"
            else -> "Working"
        }
        return if (korean) ko else en
    }

    /** 배치 스텝 진행 문구: "누르는 중 · 2/4" / "Tapping · 2/4". 잘못된 스텝 번호는 1..total 로 보정. */
    fun batchLabel(stepIndex1Based: Int, total: Int, stepToolName: String, korean: Boolean): String {
        val safeTotal = total.coerceAtLeast(1)
        val step = stepIndex1Based.coerceIn(1, safeTotal)
        return label(stepToolName, korean) + " · " + step + "/" + safeTotal
    }

    /** 이 도구가 진행 문구를 가진 "동작형" 도구인지(읽기·대기 포함 모든 도구가 해당). */
    fun isActionTool(toolName: String): Boolean = canonical(toolName).isNotEmpty()

    private fun canonical(toolName: String): String = try {
        CommandDeduplicator.canonicalToolName(toolName)
    } catch (_: Throwable) {
        toolName.trim().lowercase()
    }
}
