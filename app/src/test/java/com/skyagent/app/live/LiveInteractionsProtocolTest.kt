package com.skyagent.app.live

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 53): Live Interactions 프로토콜(생성 본문 변환·이벤트 코덱·SDP 파서) 테스트. */
class LiveInteractionsProtocolTest {

    private fun sampleSetup(model: String = "gemini-live-1"): JSONObject {
        val decl = JSONObject()
            .put("name", "tap")
            .put("description", "tap a point")
            .put("parameters", JSONObject().put("type", "object"))
            .put("behavior", "BLOCKING")
        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", JSONArray().put(decl))
        )
        val vad = JSONObject()
            .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
            .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
            .put("prefixPaddingMs", 500)
            .put("silenceDurationMs", 650)
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL")))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "SYSTEM PROMPT"))))
            .put("tools", tools)
            .put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", vad))
        return JSONObject().put("setup", setup)
    }

    @Test
    fun createBodyForWebRtcOmitsAudioConfigAndUsesSnakeCaseLowercase() {
        val body = LiveInteractionsProtocol.buildCreateInteractionBody(
            sampleSetup(), "gemini-live-1", english = false,
            transport = LiveTransportPolicy.TRANSPORT_WEBRTC
        )
        assertEquals("gemini-live-1", body.getString("model"))
        assertFalse(body.getBoolean("store"))
        assertEquals("SYSTEM PROMPT", body.getString("system_instruction"))
        val gc = body.getJSONObject("generation_config")
        assertEquals("minimal", gc.getString("thinking_level"))
        val speech = gc.getJSONArray("speech_config")
        assertEquals(1, speech.length())
        assertEquals("Fola", speech.getJSONObject(0).getString("voice"))
        assertEquals("ko-KR", speech.getJSONObject(0).getString("language"))
        assertFalse("WebRTC 본문에는 audio_config 를 넣지 않는다", gc.has("audio_config"))
    }

    @Test
    fun automlToolsAreConvertedToFunctionTypeWithoutBehavior() {
        val body = LiveInteractionsProtocol.buildCreateInteractionBody(
            sampleSetup(), "gemini-live-1", english = true,
            transport = LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS
        )
        val tools = body.getJSONArray("tools")
        assertEquals(1, tools.length())
        val t = tools.getJSONObject(0)
        assertEquals("function", t.getString("type"))
        assertEquals("tap", t.getString("name"))
        assertEquals("tap a point", t.getString("description"))
        assertTrue(t.has("parameters"))
        assertFalse("Bidi 전용 behavior 필드는 제외", t.has("behavior"))
        val gc = body.getJSONObject("generation_config")
        assertEquals("en-US", gc.getJSONArray("speech_config").getJSONObject(0).getString("language"))
    }

    @Test
    fun duplexCreateBodyOmitsVadTuningAndNeverUsesMinimal() {
        val body = LiveInteractionsProtocol.buildCreateInteractionBody(
            sampleSetup("gemini-live-duplex-1"), "gemini-live-duplex-1", english = false,
            transport = LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS
        )
        val gc = body.getJSONObject("generation_config")
        // Bidi setup 의 MINIMAL 은 duplex 에서 금지라 "low" 로 보정된다(생략 시 기본 medium).
        assertEquals("low", gc.getString("thinking_level"))
        val audio = gc.getJSONObject("audio_config")
        assertEquals("auto", audio.getString("vad_mode"))
        assertEquals("audio/pcm;rate=16000", audio.getString("input_stream"))
        assertFalse("duplex 는 커스텀 VAD 손잡이 미지원", audio.has("silence_duration_ms"))
        assertFalse(audio.has("start_of_speech_sensitivity"))
    }

    @Test
    fun live1WebSocketBodyCarriesVadTuning() {
        val body = LiveInteractionsProtocol.buildCreateInteractionBody(
            sampleSetup(), "gemini-live-1", english = false,
            transport = LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS
        )
        val audio = body.getJSONObject("generation_config").getJSONObject("audio_config")
        assertEquals("auto", audio.getString("vad_mode"))
        assertEquals("high", audio.getString("start_of_speech_sensitivity"))
        assertEquals("low", audio.getString("end_of_speech_sensitivity"))
        assertEquals(500, audio.getInt("prefix_padding_ms"))
        assertEquals(650, audio.getInt("silence_duration_ms"))
    }

    @Test
    fun endpointUrlsMatchOfficialV1betaPaths() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions",
            LiveInteractionsProtocol.createInteractionUrl()
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions/abc123:webrtc",
            LiveInteractionsProtocol.webrtcExchangeUrl("abc123")
        )
        assertEquals(
            "wss://generativelanguage.googleapis.com/v1beta/interactions/live",
            LiveInteractionsProtocol.LIVE_WS_URL
        )
        assertEquals("events", LiveInteractionsProtocol.DATA_CHANNEL_LABEL)
    }

    @Test
    fun parseCreateResponseAndAnswerSdp() {
        assertEquals("int-001", LiveInteractionsProtocol.parseCreateResponseId("""{"id":"int-001"}"""))
        assertNull(LiveInteractionsProtocol.parseCreateResponseId("{}"))
        assertNull(LiveInteractionsProtocol.parseCreateResponseId("not json"))
        assertEquals("v=0\r\ns=-", LiveInteractionsProtocol.parseAnswerSdp("""{"answer_sdp":"v=0\r\ns=-"}"""))
        assertNull(LiveInteractionsProtocol.parseAnswerSdp("""{"answer_sdp":""}"""))
    }

    @Test
    fun clientEventBuildersMatchWireSchema() {
        val fc = LiveInteractionsProtocol.functionResultEvent("call1", "tap", JSONObject().put("ok", true))
        assertEquals("function_result", fc.getString("event_type"))
        assertEquals("call1", fc.getString("call_id"))
        assertEquals("tap", fc.getString("name"))
        assertFalse(fc.getBoolean("is_error"))
        assertTrue(fc.getJSONObject("result").getBoolean("ok"))

        val v = LiveInteractionsProtocol.videoAppendEvent("QUJD", LiveInteractionsProtocol.STREAM_ID_TOOL_SHOT)
        assertEquals("input.video.append", v.getString("event_type"))
        assertEquals("image/jpeg", v.getString("mime_type"))
        assertEquals("QUJD", v.getString("data"))
        assertEquals("tool_shot", v.getString("stream_id"))

        val t = LiveInteractionsProtocol.inputTextEvent("안녕")
        assertEquals("input", t.getString("event_type"))
        assertEquals("text", t.getJSONArray("content").getJSONObject(0).getString("type"))
        assertEquals("안녕", t.getJSONArray("content").getJSONObject(0).getString("text"))

        assertEquals("interaction.connect", LiveInteractionsProtocol.interactionConnectEvent("x").getString("event_type"))
        assertEquals("x", LiveInteractionsProtocol.interactionConnectEvent("x").getString("id"))
        assertEquals("interaction.complete", LiveInteractionsProtocol.interactionCompleteEvent().getString("event_type"))
        assertEquals("interaction.cancel", LiveInteractionsProtocol.interactionCancelEvent().getString("event_type"))
        assertEquals("interaction.disconnect", LiveInteractionsProtocol.interactionDisconnectEvent().getString("event_type"))

        val a = LiveInteractionsProtocol.audioAppendEvent("UENN")
        assertEquals("input.audio.append", a.getString("event_type"))
        assertEquals("UENN", a.getString("data"))
    }

    @Test
    fun decodeServerEvents() {
        val connected = LiveInteractionsProtocol.decodeServerEvent("""{"event_type":"interaction.connected"}""")
        assertEquals("interaction.connected", connected?.type)

        val status = LiveInteractionsProtocol.decodeServerEvent(
            """{"event_type":"interaction.status_update","interaction_id":"i1","status":"idle"}"""
        )
        assertEquals("idle", status?.status)

        val start = LiveInteractionsProtocol.decodeServerEvent(
            """{"event_type":"output.transcript.start","transcript_id":"t1","source":"user"}"""
        )
        assertEquals("user", start?.source)
        assertEquals("t1", start?.transcriptId)

        val delta = LiveInteractionsProtocol.decodeServerEvent(
            """{"event_type":"output.transcript.delta","transcript_id":"t1","text":"안녕","transcription_type":"final"}"""
        )
        assertEquals("안녕", delta?.text)
        assertFalse(delta!!.interim)

        val interim = LiveInteractionsProtocol.decodeServerEvent(
            """{"event_type":"output.transcript.delta","transcript_id":"t1","text":"안","transcription_type":"interim"}"""
        )
        assertTrue(interim!!.interim)

        val call = LiveInteractionsProtocol.decodeServerEvent(
            """{"event_type":"function_call","call_id":"c1","name":"tap","arguments":{"x":500,"y":500}}"""
        )
        assertEquals("c1", call?.callId)
        assertEquals("tap", call?.name)
        assertEquals(500, call?.args?.getInt("x"))

        val err = LiveInteractionsProtocol.decodeServerEvent(
            """{"event_type":"error","error":{"code":"INVALID_ARGUMENT","message":"bad"}}"""
        )
        assertEquals("INVALID_ARGUMENT", err?.errorCode)
        assertEquals("bad", err?.errorMessage)

        val audio = LiveInteractionsProtocol.decodeServerEvent(
            """{"event_type":"output.audio.append","data":"UENN","mime_type":"audio/pcm;rate=24000"}"""
        )
        assertEquals("UENN", audio?.audioBase64)

        assertEquals(
            "interaction.requires_reconnection",
            LiveInteractionsProtocol.decodeServerEvent("""{"event_type":"interaction.requires_reconnection"}""")?.type
        )
        assertNull(LiveInteractionsProtocol.decodeServerEvent("""{"no_event_type":1}"""))
        assertNull(LiveInteractionsProtocol.decodeServerEvent("not json"))
    }

    @Test
    fun transcriptSourceTrackerRemembersStartAndClearsOnStop() {
        val tracker = LiveInteractionsProtocol.TranscriptSourceTracker()
        tracker.onStart("t1", "user")
        tracker.onStart("t2", "model")
        assertEquals("user", tracker.sourceOf("t1"))
        assertEquals("model", tracker.sourceOf("t2"))
        assertEquals("model", tracker.sourceOf("unknown"))
        tracker.onStop("t1")
        assertEquals("model", tracker.sourceOf("t1"))
        assertNotNull(tracker)
    }

    // ---------------------------------------------------------------- v1.2.8-test (code 58)

    @Test
    fun toolShotGateSpacesConsecutiveToolScreenshotsByOneSecond() {
        assertEquals(1_100L, LiveInteractionsProtocol.TOOL_SHOT_MIN_INTERVAL_MS)
        val gate = LiveInteractionsProtocol.ToolShotGate()
        // 처음에는 기다리지 않는다.
        assertEquals(0L, gate.delayNeeded(1_000L))
        gate.markSent(1_000L)
        // 바로 연속 도구 호출 → 1.1초가 될 때까지 기다린다(조용한 1 FPS 드롭 방지).
        assertEquals(1_100L, gate.delayNeeded(1_000L))
        assertEquals(600L, gate.delayNeeded(1_500L))
        assertEquals(0L, gate.delayNeeded(2_100L))
        gate.markSent(2_100L)
        assertEquals(1_000L, gate.delayNeeded(2_200L))
        gate.reset()
        assertEquals(0L, gate.delayNeeded(2_200L))
    }
}
