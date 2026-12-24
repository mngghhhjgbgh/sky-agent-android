package com.skyagent.app.live

import org.json.JSONArray
import org.json.JSONObject

/**
 * v1.2.8-test (code 53): Google Live Interactions API(v1beta) 프로토콜 — 순수 Kotlin(org.json 만 사용).
 *
 * 공식 문서 `https://aistudio.google.com/docs/live-api/live-interactions` (2026-12) 기준:
 *  - `POST https://generativelanguage.googleapis.com/v1beta/interactions`  (x-goog-api-key) → `{ "id": "..." }`
 *    · `store: false` 필수, `model` = gemini-live-1 | gemini-live-duplex-1
 *    · `system_instruction`(문자열), `tools` = [{ type:"function", name, description, parameters }]
 *    · `generation_config` = { thinking_level(소문자), speech_config:[{voice, language}], audio_config{...} }
 *    · WebRTC 는 audio 가 RTP 트랙이므로 audio_config(vad/vad_mode) 생략, manual VAD 는 WebRTC 에서 400.
 *  - `POST /v1beta/interactions/{id}:webrtc`  body `{ "offer_sdp": "..." }` → `{ "answer_sdp": "..." }`
 *  - `WSS /v1beta/interactions/live` : `interaction.connect` 로 pre-created interaction 에 붙는다.
 *  - DataChannel 이름은 항상 `"events"`. JSON 이벤트는 한 줄짜리 JSON 객체.
 *  - 클라이언트→서버: `input`(gemini-live-1 전용), `input.video.append`(1 FPS, DataChannel 은 원본 JPEG < 48KiB),
 *    `input.audio.append`(WebSocket 전용), `function_result`, `interaction.complete/cancel/disconnect/connect`.
 *  - 서버→클라이언트: `interaction.connected`, `interaction.status_update`, `output.transcript.*`, `output.interrupted`,
 *    `function_call`, `output.audio.*`(WS), `interaction.requires_reconnection`, `interaction.completed/cancelled`, `error`.
 */
object LiveInteractionsProtocol {

    const val API_BASE = "https://generativelanguage.googleapis.com/v1beta"
    const val LIVE_WS_URL = "wss://generativelanguage.googleapis.com/v1beta/interactions/live"

    const val DATA_CHANNEL_LABEL = "events"

    /** 화면 프레임용 DataChannel/WS stream_id */
    const val STREAM_ID_SCREEN = "screen"

    /** 도구 실행 직후 스크린샷용 별도 stream_id — 1 FPS 제한은 stream_id 별로 적용된다. */
    const val STREAM_ID_TOOL_SHOT = "tool_shot"

    /**
     * v1.2.8-test (code 58): 공식 문서상 같은 stream_id 로 1 FPS 를 넘겨 보낸 input.video.append 프레임은
     * 에러 이벤트 없이 조용히 드롭된다. 연속 도구 호출(1초 이내)에서 도구 스크린샷(번호 배지 그림)이
     * 통째로 사라지지 않도록 tool_shot 스트림 송시 사이에 이 간격을 지킨다.
     */
    const val TOOL_SHOT_MIN_INTERVAL_MS = 1_100L

    /** v1.2.8-test (code 58): tool_shot 스트림 최소 간격 계산기(순수 Kotlin — JVM 테스트 대상). */
    class ToolShotGate(private val minIntervalMs: Long = TOOL_SHOT_MIN_INTERVAL_MS) {
        private var lastSentAtMs: Long = Long.MIN_VALUE

        /** 지금 보내기 전에 기다려야 할 시간(ms). 한 번도 안 보냈으면 0. */
        fun delayNeeded(nowMs: Long): Long {
            val last = lastSentAtMs
            if (last == Long.MIN_VALUE) return 0L
            val elapsed = nowMs - last
            if (elapsed >= minIntervalMs) return 0L
            return (minIntervalMs - elapsed).coerceIn(0L, minIntervalMs)
        }

        fun markSent(nowMs: Long) {
            lastSentAtMs = nowMs
        }

        fun reset() {
            lastSentAtMs = Long.MIN_VALUE
        }
    }

    /** DataChannel SCTP 64KiB 한도에서 base64(+33%)를 빼고 남는 안전한 원본 JPEG 상한. */
    const val MAX_DATACHANNEL_JPEG_BYTES = 48 * 1024

    const val DEFAULT_VOICE = "Fola"
    const val INPUT_AUDIO_STREAM = "audio/pcm;rate=16000"

    const val EVENT_CONNECTED = "interaction.connected"
    const val EVENT_STATUS_UPDATE = "interaction.status_update"
    const val EVENT_REQUIRES_RECONNECTION = "interaction.requires_reconnection"
    const val EVENT_COMPLETED = "interaction.completed"
    const val EVENT_CANCELLED = "interaction.cancelled"
    const val EVENT_TRANSCRIPT_START = "output.transcript.start"
    const val EVENT_TRANSCRIPT_DELTA = "output.transcript.delta"
    const val EVENT_TRANSCRIPT_STOP = "output.transcript.stop"
    const val EVENT_INTERRUPTED = "output.interrupted"
    const val EVENT_FUNCTION_CALL = "function_call"
    const val EVENT_AUDIO_APPEND = "output.audio.append"
    const val EVENT_ERROR = "error"

    fun createInteractionUrl(): String = "$API_BASE/interactions"

    fun webrtcExchangeUrl(interactionId: String): String =
        "$API_BASE/interactions/${interactionId.trim()}:webrtc"

    // ---------------------------------------------------------------- REST

    /**
     * BidiGenerateContent 용 `setup` 메시지(기존 LiveProtocol.buildSetupMessage 결과)를
     * Live Interactions `POST /v1beta/interactions` 본문으로 변환한다.
     *
     * @param transport TRANSPORT_WEBRTC 이면 audio_config 를 넣지 않는다(오디오는 RTP, manual VAD 금지).
     *                  TRANSPORT_WS_INTERACTIONS 이면 16kHz PCM input_stream + auto VAD(+live-1 튜닝)을 넣는다.
     */
    fun buildCreateInteractionBody(
        setupMessage: JSONObject,
        modelId: String,
        english: Boolean,
        transport: String
    ): JSONObject {
        val setup = setupMessage.optJSONObject("setup") ?: JSONObject()
        val body = JSONObject()
        body.put("model", LiveTransportPolicy.normalize(modelId))
        body.put("store", false)

        val systemText = extractSystemInstruction(setup)
        if (systemText.isNotEmpty()) body.put("system_instruction", systemText)

        val tools = convertTools(setup.optJSONArray("tools"))
        if (tools.length() > 0) body.put("tools", tools)

        val generationConfig = JSONObject()
        val thinkingRaw: String? = try {
            setup.optJSONObject("generationConfig")
                ?.optJSONObject("thinkingConfig")
                ?.let { if (it.has("thinkingLevel")) it.optString("thinkingLevel", "") else null }
        } catch (_: Throwable) {
            null
        }
        generationConfig.put(
            "thinking_level",
            LiveTransportPolicy.thinkingLevelForInteractions(modelId, thinkingRaw)
        )
        // speech_config 는 반드시 배열이어야 한다(평평한 객체는 검증 실패).
        generationConfig.put(
            "speech_config",
            JSONArray().put(
                JSONObject()
                    .put("voice", DEFAULT_VOICE)
                    .put("language", if (english) "en-US" else "ko-KR")
            )
        )
        if (transport != LiveTransportPolicy.TRANSPORT_WEBRTC) {
            generationConfig.put("audio_config", buildAudioConfig(setup, modelId))
        }
        body.put("generation_config", generationConfig)
        return body
    }

    private fun extractSystemInstruction(setup: JSONObject): String {
        val parts = setup.optJSONObject("systemInstruction")?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val text = parts.optJSONObject(i)?.optString("text", "").orEmpty()
            if (text.isNotEmpty()) sb.append(text)
        }
        return sb.toString()
    }

    /**
     * BidiGenerateContent 도구 선언(`tools:[{functionDeclarations:[{name,description,parameters,behavior}]}]`)을
     * Live Interactions 도구(`[{type:"function", name, description, parameters}]`)로 변환한다.
     * `behavior` 필드는 Interactions FunctionT 스키마에 없으므로 제외한다.
     */
    fun convertTools(setupTools: JSONArray?): JSONArray {
        val out = JSONArray()
        if (setupTools == null) return out
        for (i in 0 until setupTools.length()) {
            val group = setupTools.optJSONObject(i) ?: continue
            val decls = group.optJSONArray("functionDeclarations")
            if (decls != null) {
                for (j in 0 until decls.length()) {
                    val d = decls.optJSONObject(j) ?: continue
                    val name = d.optString("name", "").trim()
                    if (name.isEmpty()) continue
                    val tool = JSONObject()
                    tool.put("type", "function")
                    tool.put("name", name)
                    val desc = d.optString("description", "")
                    if (desc.isNotEmpty()) tool.put("description", desc)
                    val params = d.optJSONObject("parameters")
                    if (params != null) tool.put("parameters", params)
                    out.put(tool)
                }
            }
            if (group.has("googleSearch") || group.optString("type", "") == "google_search") {
                out.put(JSONObject().put("type", "google_search"))
            }
        }
        return out
    }

    private fun buildAudioConfig(setup: JSONObject, modelId: String): JSONObject {
        val audio = JSONObject()
        audio.put("input_stream", INPUT_AUDIO_STREAM)
        audio.put("vad_mode", "auto")
        // duplex 는 manual VAD·커스텀 VAD 손잡이를 지원하지 않는다 → 전송하지 않는다.
        if (LiveTransportPolicy.isDuplex(modelId)) return audio
        val vad = setup.optJSONObject("realtimeInputConfig")?.optJSONObject("automaticActivityDetection")
        if (vad != null) {
            val start = vad.optString("startOfSpeechSensitivity", "")
            val end = vad.optString("endOfSpeechSensitivity", "")
            audio.put(
                "start_of_speech_sensitivity",
                if (start.contains("HIGH")) "high" else if (start.contains("LOW")) "low" else "high"
            )
            audio.put(
                "end_of_speech_sensitivity",
                if (end.contains("LOW")) "low" else if (end.contains("HIGH")) "high" else "low"
            )
            audio.put("prefix_padding_ms", vad.optInt("prefixPaddingMs", 500).coerceIn(0, 5000))
            audio.put("silence_duration_ms", vad.optInt("silenceDurationMs", 650).coerceIn(0, 5000))
        }
        return audio
    }

    // ---------------------------------------------------------------- client -> server events

    fun interactionConnectEvent(interactionId: String): JSONObject = JSONObject()
        .put("event_type", "interaction.connect")
        .put("id", interactionId.trim())

    fun interactionCompleteEvent(): JSONObject = JSONObject().put("event_type", "interaction.complete")

    fun interactionCancelEvent(): JSONObject = JSONObject().put("event_type", "interaction.cancel")

    fun interactionDisconnectEvent(): JSONObject = JSONObject().put("event_type", "interaction.disconnect")

    /** WebSocket 전용: 16kHz 16-bit mono PCM 한 조각(base64). */
    fun audioAppendEvent(pcmBase64: String): JSONObject = JSONObject()
        .put("event_type", "input.audio.append")
        .put("data", pcmBase64)

    /** WebSocket·WebRTC DataChannel: 1 FPS JPEG 프레임(base64, DataChannel 은 원본 < 48KiB). */
    fun videoAppendEvent(jpegBase64: String, streamId: String): JSONObject = JSONObject()
        .put("event_type", "input.video.append")
        .put("mime_type", "image/jpeg")
        .put("data", jpegBase64)
        .put("stream_id", streamId)

    /** 중간 텍스트 턴 — gemini-live-1 전용 (`content:[{type:"text", text}]`). */
    fun inputTextEvent(text: String): JSONObject {
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        return JSONObject()
            .put("event_type", "input")
            .put("content", content)
    }

    /** 도구 결과 — `{event_type, call_id, name, is_error, result}`. */
    fun functionResultEvent(
        callId: String,
        name: String,
        result: JSONObject,
        isError: Boolean = false
    ): JSONObject = JSONObject()
        .put("event_type", "function_result")
        .put("call_id", callId)
        .put("name", name)
        .put("is_error", isError)
        .put("result", result)

    // ---------------------------------------------------------------- parsing

    fun parseCreateResponseId(text: String): String? = try {
        val json = JSONObject(text)
        val id = json.optString("id", "").trim()
        if (id.isEmpty()) null else id
    } catch (_: Throwable) {
        null
    }

    fun parseAnswerSdp(text: String): String? = try {
        val json = JSONObject(text)
        val sdp = json.optString("answer_sdp", "")
        if (sdp.isBlank()) null else sdp
    } catch (_: Throwable) {
        null
    }

    /** 서버 JSON 이벤트를 공통 구조로 디코딩한다. `event_type` 이 없으면 null. */
    data class DecodedEvent(
        val type: String,
        val status: String = "",
        val source: String = "",
        val transcriptId: String = "",
        val text: String = "",
        val interim: Boolean = false,
        val callId: String = "",
        val name: String = "",
        val args: JSONObject? = null,
        val audioBase64: String = "",
        val mimeType: String = "",
        val errorCode: String = "",
        val errorMessage: String = ""
    )

    fun decodeServerEvent(raw: String): DecodedEvent? {
        val json = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return null
        }
        val type = json.optString("event_type", "").trim()
        if (type.isEmpty()) return null
        return when (type) {
            EVENT_STATUS_UPDATE -> DecodedEvent(type, status = json.optString("status", ""))
            EVENT_TRANSCRIPT_START -> DecodedEvent(
                type,
                source = json.optString("source", "model").ifBlank { "model" },
                transcriptId = json.optString("transcript_id", "")
            )
            EVENT_TRANSCRIPT_DELTA -> DecodedEvent(
                type,
                transcriptId = json.optString("transcript_id", ""),
                text = json.optString("text", ""),
                interim = json.optString("transcription_type", "") == "interim"
            )
            EVENT_TRANSCRIPT_STOP -> DecodedEvent(type, transcriptId = json.optString("transcript_id", ""))
            EVENT_FUNCTION_CALL -> DecodedEvent(
                type,
                callId = json.optString("call_id", ""),
                name = json.optString("name", ""),
                args = json.optJSONObject("arguments") ?: parseJsonObjectOrNull(json.optString("arguments", ""))
            )
            EVENT_AUDIO_APPEND -> DecodedEvent(
                type,
                audioBase64 = json.optString("data", ""),
                mimeType = json.optString("mime_type", "")
            )
            EVENT_ERROR -> {
                val err = json.optJSONObject("error")
                DecodedEvent(
                    type,
                    errorCode = err?.let { it.optString("code", "") } ?: json.optString("code", ""),
                    errorMessage = err?.let { it.optString("message", "") } ?: json.optString("message", "")
                )
            }
            else -> DecodedEvent(type)
        }
    }

    private fun parseJsonObjectOrNull(text: String): JSONObject? {
        val t = text.trim()
        if (!t.startsWith("{")) return null
        return try {
            JSONObject(t)
        } catch (_: Throwable) {
            null
        }
    }

    /** transcript_id 별 발화자(source: user/model) 추적 — delta 이벤트에는 source 가 없다. */
    class TranscriptSourceTracker {
        private val sources = HashMap<String, String>()

        fun onStart(transcriptId: String, source: String) {
            if (transcriptId.isNotEmpty()) sources[transcriptId] = source.ifBlank { "model" }
        }

        fun sourceOf(transcriptId: String): String = sources[transcriptId] ?: "model"

        fun onStop(transcriptId: String) {
            sources.remove(transcriptId)
        }

        fun clear() {
            sources.clear()
        }
    }
}
