package com.skyagent.app.local

import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import com.google.ai.edge.litertlm.ToolSet

/**
 * v1.1.6: LiteRT-LM 네이티브 도구 호출(ReflectionTool)용 도구 모음.
 *
 *  - `tool(LocalToolSet(handler))` 로 `ConversationConfig.tools` 에 넣으면 LiteRT-LM 이
 *    Gemma 4 채팅 템플릿의 `<|tool>declaration:...` 로 선언을 넣고,
 *    모델이 `<|tool_call>call:name{...}<tool_call|>` 를 출력하면 자동으로 이 함수를 실행해
 *    결과(문자열)를 `<|tool_response>` 로 모델에 되돌려 준다. (automaticToolCalling)
 *  - 반환하는 문자열은 "결과 + 최신 화면 상태"다. 호출부(LocalAgentController)가 채운다.
 *  - 파라미터 이름·설명은 짧고 분명하게 유지한다(소형 모델이 따르기 쉽게).
 */
class LocalToolSet(private val handler: Handler) : ToolSet {

    interface Handler {
        fun openApp(appName: String): String
        fun tapText(text: String): String
        fun tap(x: Int, y: Int): String
        fun inputText(text: String, submit: Boolean): String
        fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): String
        fun back(): String
        fun home(): String
        fun waitMs(ms: Int): String
        fun highlight(x: Int, y: Int, label: String): String
        fun remember(content: String): String
        fun forget(query: String): String
    }

    @Tool(description = "휴대폰 앱을 연다. 예: 카카오톡, 네이버 지도, 유튜브")
    fun open_app(@ToolParam(description = "앱 이름 (예: 카카오톡)") app_name: String): String =
        handler.openApp(app_name)

    @Tool(description = "화면에서 글자가 같은 요소를 찾아 누른다. 화면 목록의 글자를 그대로 쓴다.")
    fun tap_text(@ToolParam(description = "누를 요소의 글자 (예: 검색)") text: String): String =
        handler.tapText(text)

    @Tool(description = "화면의 한 위치를 누른다. 좌표는 0~1000이며 화면 목록의 x,y를 그대로 쓴다.")
    fun tap(
        @ToolParam(description = "x 좌표 (0~1000)") x: Int,
        @ToolParam(description = "y 좌표 (0~1000)") y: Int
    ): String = handler.tap(x, y)

    @Tool(description = "입력창에 글자를 넣는다. submit=true면 넣은 뒤 검색·엔터를 누른다.")
    fun input_text(
        @ToolParam(description = "입력할 글자") text: String,
        @ToolParam(description = "true면 입력 후 검색/엔터 (기본 false)") submit: Boolean = false
    ): String = handler.inputText(text, submit)

    @Tool(description = "화면을 손가락으로 민다(스크롤). 아래로 스크롤은 500,800 → 500,300")
    fun swipe(
        @ToolParam(description = "시작 x (0~1000)") x1: Int,
        @ToolParam(description = "시작 y (0~1000)") y1: Int,
        @ToolParam(description = "끝 x (0~1000)") x2: Int,
        @ToolParam(description = "끝 y (0~1000)") y2: Int
    ): String = handler.swipe(x1, y1, x2, y2)

    @Tool(description = "이전 화면으로 돌아간다.")
    fun back(): String = handler.back()

    @Tool(description = "홈 화면으로 간다.")
    fun home(): String = handler.home()

    @Tool(description = "화면이 바뀔 때까지 잠시 기다린다.")
    fun wait(@ToolParam(description = "기다릴 시간 ms (100~5000)") duration_ms: Int): String =
        handler.waitMs(duration_ms)

    @Tool(description = "화면의 한 위치를 빛나는 표시로 보여 준다. 누르지는 않는다.")
    fun highlight_screen(
        @ToolParam(description = "x 좌표 (0~1000)") x: Int,
        @ToolParam(description = "y 좌표 (0~1000)") y: Int,
        @ToolParam(description = "표시 이름 (짧게, 없으면 빈 문자열)") label: String = ""
    ): String = handler.highlight(x, y, label)

    @Tool(description = "사용자에 대해 기억할 사실을 저장한다. 비밀번호·카드번호는 저장하지 않는다.")
    fun remember_memory(@ToolParam(description = "기억할 내용") content: String): String =
        handler.remember(content)

    @Tool(description = "저장해 둔 기억을 지운다.")
    fun forget_memory(@ToolParam(description = "지울 기억의 검색어") query: String): String =
        handler.forget(query)
}
