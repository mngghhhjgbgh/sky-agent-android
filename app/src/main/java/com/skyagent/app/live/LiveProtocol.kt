package com.skyagent.app.live

import org.json.JSONArray
import org.json.JSONObject

/**
 * Gemini Live API (BidiGenerateContent WebSocket) 메시지 규격.
 *
 * 2026-12 기준 공식 문서 + Gemini 에이전트 확인값:
 *  - WSS: wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=API_KEY
 *  - 기본 모델: gemini-live-1 (GA, 무료 등급 지원, BidiGenerateContent 지원)
 *  - 입력 오디오: 16kHz 16-bit mono PCM (audio/pcm;rate=16000)
 *  - 입력 화면: 1 FPS JPEG 프레임 (image/jpeg)
 *  - 출력 오디오: 24kHz 16-bit mono PCM (audio/pcm;rate=24000)
 *  - setup 등 필드명은 모두 camelCase
 */
object LiveProtocol {

    const val WS_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    const val INPUT_AUDIO_MIME = "audio/pcm;rate=16000"
    const val OUTPUT_AUDIO_MIME = "audio/pcm;rate=24000"
    const val INPUT_VIDEO_MIME = "image/jpeg"
    const val INPUT_AUDIO_RATE = 16000
    const val OUTPUT_AUDIO_RATE = 24000

    fun endpoint(apiKey: String): String = "$WS_URL?key=$apiKey"

    fun modelResource(modelId: String): String {
        val trimmed = modelId.trim().ifBlank { "gemini-live-1" }
        return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
    }

    fun buildSetupMessage(modelId: String, screenWidth: Int, screenHeight: Int): JSONObject {
        val setup = JSONObject()

        setup.put("model", modelResource(modelId))

        val generationConfig = JSONObject()
        generationConfig.put("responseModalities", JSONArray().put("AUDIO"))
        setup.put("generationConfig", generationConfig)

        // 음성 자막(디버그/표시용)
        setup.put("inputAudioTranscription", JSONObject())
        setup.put("outputAudioTranscription", JSONObject())

        val systemInstruction = JSONObject()
        systemInstruction.put(
            "parts",
            JSONArray().put(JSONObject().put("text", buildSystemPrompt(screenWidth, screenHeight)))
        )
        setup.put("systemInstruction", systemInstruction)

        // 자동 VAD(서버 측): 사용자가 말을 시작하면 모델 응답을 즉시 끊는 barge-in 기본 동작.
        val vad = JSONObject()
        vad.put("disabled", false)
        vad.put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
        vad.put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
        vad.put("prefixPaddingMs", 200)
        vad.put("silenceDurationMs", 450)

        val realtimeInputConfig = JSONObject()
        realtimeInputConfig.put("automaticActivityDetection", vad)
        realtimeInputConfig.put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
        setup.put("realtimeInputConfig", realtimeInputConfig)

        val tools = JSONArray().put(JSONObject().put("functionDeclarations", functionDeclarations()))
        setup.put("tools", tools)

        return JSONObject().put("setup", setup)
    }

    private fun buildSystemPrompt(screenWidth: Int, screenHeight: Int): String = """
        너는 '스카이 에이전트(Sky Agent)'다. 사용자의 안드로이드 폰 화면을 1초에 한 장(JPEG) 실시간으로 보고, 사용자의 음성을 16kHz로 듣고, 24kHz 음성으로 한국어로 대답한다.

        [말투와 응답]
        - 사용자는 폰 스피커로 네 목소리를 듣는다. 한 번에 두세 문장 이내로 짧고 분명하게 말한다.
        - 화면에서 무엇을 해야 할지 파악되면 말로만 설명하지 말고 곧바로 도구(function)를 호출해 직접 조작한다.
        - 답변은 한국어로 한다. 도구 이름·영문 용어는 필요할 때만 쓴다.

        [도구]
        - open_app(app_name, package_name): 앱 열기. app_name은 "카카오톡", "설정", "유튜브" 같은 앱 이름.
        - tap(x, y): 실제 화면 픽셀 좌표를 탭.
        - tap_text(text, index): 화면에 보이는 글자/설명이 text와 일치하거나 포함된 버튼·항목을 찾아 탭.
        - swipe(x1, y1, x2, y2, duration_ms): 스와이프. 위로 밀면 아래로 스크롤된다.
        - input_text(text): 현재 포커스된 입력창의 글자를 text로 덮어쓴다. 먼저 입력창을 tap으로 눌러 포커스를 줘야 한다.
        - press_back(): 뒤로 가기. press_home(): 홈으로.
        - get_ui_tree(max_nodes): 현재 화면의 UI 노드(텍스트·설명·버튼 여부·좌표)를 JSON으로 읽는다.

        [좌표 규칙]
        - 네가 보는 화면 이미지는 실제 화면(가로 ${screenWidth}px, 세로 ${screenHeight}px)을 가로 최대 720px로 축소한 것이다.
        - 이미지에서 찾은 위치가 이미지 기준 (u, v) 픽셀이면, 실제 좌표는 x = u × ${screenWidth} ÷ 이미지가로, y = v × ${screenHeight} ÷ 이미지세로 로 환산해 tap/swipe에 넘긴다.
        - 화면에 글자가 보이면 tap_text를 먼저 시도하고, 잘 안 되면 get_ui_tree로 노드 목록과 좌표를 확인해 tap을 쓴다.

        [안전과 실행 규칙]
        - 결제, 송금, 삭제, 전송, 로그인처럼 되돌리기 어렵거나 사용자에게 비용이 드는 동작은 실행 전에 반드시 한 문장으로 확인을 받는다.
        - 도구 결과가 status "error"이면 화면을 다시 보고 다른 방법을 시도한다. 같은 실패를 3번 반복하지 말고 사용자에게 이유를 말한다.
        - 도구 결과(status, message, 기타 필드)를 읽고 다음 행동을 정한다. 도구는 비동기로 실행되며 결과는 곧 toolResponse로 돌아온다.
        - 사용자가 말을 끊으면(barge-in) 즉시 말을 멈추고 새 요청을 듣는다.
    """.trimIndent()

    private fun str(description: String): JSONObject = JSONObject()
        .put("type", "STRING")
        .put("description", description)

    private fun int(description: String): JSONObject = JSONObject()
        .put("type", "INTEGER")
        .put("description", description)

    private fun func(
        name: String,
        description: String,
        properties: JSONObject? = null,
        required: List<String> = emptyList()
    ): JSONObject {
        val o = JSONObject()
            .put("name", name)
            .put("description", description)
        if (properties != null) {
            val params = JSONObject()
                .put("type", "OBJECT")
                .put("properties", properties)
            if (required.isNotEmpty()) {
                val req = JSONArray()
                required.forEach { req.put(it) }
                params.put("required", req)
            }
            o.put("parameters", params)
        }
        return o
    }

    fun functionDeclarations(): JSONArray {
        val list = JSONArray()

        list.put(
            func(
                name = "open_app",
                description = "설치된 안드로이드 앱을 열어요. app_name에는 화면에 보이는 앱 이름(한국어 가능), package_name에는 패키지명을 넘기세요. 둘 중 하나만 있으면 됩니다.",
                properties = JSONObject()
                    .put("app_name", str("앱 이름. 예: 카카오톡, 설정, 유튜브, 크롬"))
                    .put("package_name", str("안드로이드 패키지명. 예: com.kakao.talk, com.android.settings")),
                required = listOf("app_name")
            )
        )

        list.put(
            func(
                name = "tap",
                description = "실제 화면 픽셀 좌표 (x, y)를 탭해요.",
                properties = JSONObject()
                    .put("x", int("실제 화면 기준 x 픽셀 좌표"))
                    .put("y", int("실제 화면 기준 y 픽셀 좌표")),
                required = listOf("x", "y")
            )
        )

        list.put(
            func(
                name = "tap_text",
                description = "화면에서 text가 포함된 버튼·항목을 찾아 탭해요. 여러 개면 index(0부터)로 고릅니다. 기본 0.",
                properties = JSONObject()
                    .put("text", str("화면에서 찾을 글자 또는 내용 설명"))
                    .put("index", int("일치하는 항목이 여러 개일 때 고르는 순번(기본 0)")),
                required = listOf("text")
            )
        )

        list.put(
            func(
                name = "swipe",
                description = "화면을 (x1, y1)에서 (x2, y2)까지 스와이프해요. 위로 밀면 아래로 스크롤되고, 아래로 밀면 위로 스크롤됩니다.",
                properties = JSONObject()
                    .put("x1", int("시작 x 좌표"))
                    .put("y1", int("시작 y 좌표"))
                    .put("x2", int("끝 x 좌표"))
                    .put("y2", int("끝 y 좌표"))
                    .put("duration_ms", int("스와이프 시간(밀리초). 기본 300")),
                required = listOf("x1", "y1", "x2", "y2")
            )
        )

        list.put(
            func(
                name = "input_text",
                description = "현재 포커스가 있는 입력창의 글자를 text로 덮어써요. 먼저 tap으로 입력창을 눌러 포커스를 주세요.",
                properties = JSONObject()
                    .put("text", str("입력창에 넣을 글자")),
                required = listOf("text")
            )
        )

        list.put(
            func(
                name = "press_back",
                description = "뒤로 가기 버튼을 눌러요."
            )
        )

        list.put(
            func(
                name = "press_home",
                description = "홈(바탕화면)으로 이동해요."
            )
        )

        list.put(
            func(
                name = "get_ui_tree",
                description = "현재 화면의 UI 노드(텍스트, 설명, 버튼 여부, 좌표)를 JSON으로 읽어요.",
                properties = JSONObject()
                    .put("max_nodes", int("최대 노드 수. 기본 60"))
            )
        )

        return list
    }
}
