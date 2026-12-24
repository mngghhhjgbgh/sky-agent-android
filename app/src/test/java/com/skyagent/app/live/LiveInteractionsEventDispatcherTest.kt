package com.skyagent.app.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 53): Live Interactions 서버 이벤트 → 기존 Listener 번역 테스트. */
class LiveInteractionsEventDispatcherTest {

    private class FakeListener : GeminiLiveClient.Listener {
        val events = mutableListOf<String>()
        override fun onOpen() { events.add("open") }
        override fun onSetupComplete() { events.add("setup") }
        override fun onAudioData(pcm: ByteArray) { events.add("audio:${pcm.size}") }
        override fun onModelTurn() { events.add("modelTurn") }
        override fun onInterrupted() { events.add("interrupted") }
        override fun onGenerationComplete() { events.add("genComplete") }
        override fun onTurnComplete() { events.add("turnComplete") }
        override fun onInputTranscription(text: String) { events.add("in:$text") }
        override fun onInputInterim(text: String) { events.add("inInterim:$text") }
        override fun onOutputTranscription(text: String) { events.add("out:$text") }
        override fun onToolCall(id: String, name: String, args: JSONObject) { events.add("tool:$id:$name") }
        override fun onToolCallCancellation(ids: List<String>) { events.add("cancel") }
        override fun onGoAway(timeLeft: String) { events.add("goAway") }
        override fun onSessionResumptionUpdate(handle: String, resumable: Boolean) { events.add("resume") }
        override fun onClosed(code: Int, reason: String) { events.add("closed:$code:$reason") }
        override fun onFailure(t: Throwable) { events.add("failure:${t.message}") }
    }

    private fun dispatcher(
        model: String,
        listener: FakeListener,
        onReady: () -> Unit = {},
        onTerminal: (Int, String) -> Unit = { _, _ -> }
    ) = LiveInteractionsEventDispatcher(
        listener = listener,
        modelId = model,
        audioDecoder = { b64 -> if (b64 == "QUJD") byteArrayOf(1, 2, 3) else null },
        onReady = onReady,
        onTerminal = onTerminal
    )

    @Test
    fun connectedEventCallsOnReady() {
        val l = FakeListener()
        var readyCount = 0
        val d = dispatcher("gemini-live-1", l, onReady = { readyCount++ })
        d.dispatch("""{"event_type":"interaction.connected"}""")
        assertEquals(1, readyCount)
        assertTrue(l.events.isEmpty())
    }

    @Test
    fun transcriptDeltasRouteBySourceAndDeliverUserInterimOnly() {
        val l = FakeListener()
        val d = dispatcher("gemini-live-1", l)
        d.dispatch("""{"event_type":"output.transcript.start","transcript_id":"u1","source":"user"}""")
        d.dispatch("""{"event_type":"output.transcript.start","transcript_id":"m1","source":"model"}""")
        d.dispatch("""{"event_type":"output.transcript.delta","transcript_id":"u1","text":"인스타 열어","transcription_type":"final"}""")
        d.dispatch("""{"event_type":"output.transcript.delta","transcript_id":"u1","text":"인스","transcription_type":"interim"}""")
        d.dispatch("""{"event_type":"output.transcript.delta","transcript_id":"m1","text":"열었어요","transcription_type":"final"}""")
        d.dispatch("""{"event_type":"output.transcript.delta","transcript_id":"m1","text":"열었","transcription_type":"interim"}""")
        // v1.2.8-test (code 61): 사용자 interim 은 표시 전용 콜백으로 전달, 모델 interim 은 쓰지 않는다.
        assertEquals(listOf("in:인스타 열어", "inInterim:인스", "out:열었어요"), l.events)
    }

    @Test
    fun functionCallBecomesOnToolCallWithSameIdNameArgs() {
        val l = FakeListener()
        val d = dispatcher("gemini-live-1", l)
        d.dispatch("""{"event_type":"function_call","call_id":"c9","name":"tap","arguments":{"x":500,"y":320}}""")
        assertEquals(listOf("tool:c9:tap"), l.events)
    }

    @Test
    fun duplicatedEventInterruptedIsDeliveredOnlyOnLive1() {
        val l1 = FakeListener()
        dispatcher("gemini-live-1", l1).dispatch("""{"event_type":"output.interrupted"}""")
        assertEquals(listOf("interrupted"), l1.events)

        val l2 = FakeListener()
        dispatcher("gemini-live-duplex-1", l2).dispatch("""{"event_type":"output.interrupted"}""")
        assertTrue("duplex 는 output.interrupted 를 무시한다", l2.events.isEmpty())
    }

    @Test
    fun statusUpdatesMapToModelTurnAndTurnComplete() {
        val l = FakeListener()
        val d = dispatcher("gemini-live-1", l)
        d.dispatch("""{"event_type":"interaction.status_update","status":"in_progress"}""")
        d.dispatch("""{"event_type":"interaction.status_update","status":"idle"}""")
        assertEquals(listOf("modelTurn", "genComplete", "turnComplete"), l.events)
    }

    @Test
    fun terminalStatusAndLifecycleEventsUseOnTerminal() {
        val terminals = mutableListOf<String>()
        val l = FakeListener()
        val d = dispatcher("gemini-live-1", l, onTerminal = { code, reason -> terminals.add("$code:$reason") })
        d.dispatch("""{"event_type":"interaction.status_update","status":"completed"}""")
        d.dispatch("""{"event_type":"interaction.requires_reconnection"}""")
        d.dispatch("""{"event_type":"interaction.cancelled"}""")
        assertEquals(
            listOf("1000:interaction_completed", "1000:requires_reconnection", "1000:interaction_cancelled"),
            terminals
        )
    }

    @Test
    fun errorEventBecomesServerErrorFailure() {
        val l = FakeListener()
        val d = dispatcher("gemini-live-1", l)
        d.dispatch("""{"event_type":"error","error":{"code":"INVALID_ARGUMENT","message":"bad setup"}}""")
        assertEquals(listOf("failure:Server error(INVALID_ARGUMENT): bad setup"), l.events)
    }

    @Test
    fun websocketAudioAppendIsDecodedAndDelivered() {
        val l = FakeListener()
        val d = dispatcher("gemini-live-duplex-1", l)
        d.dispatch("""{"event_type":"output.audio.append","data":"QUJD","mime_type":"audio/pcm;rate=24000"}""")
        assertEquals(listOf("audio:3"), l.events)
    }

    @Test
    fun stepAndUsageEventsAreIgnored() {
        val l = FakeListener()
        val d = dispatcher("gemini-live-1", l)
        d.dispatch("""{"event_type":"step.start","index":0}""")
        d.dispatch("""{"event_type":"step.delta","index":0}""")
        d.dispatch("""{"event_type":"usage_update","tokens":10}""")
        d.dispatch("""{"event_type":"interaction.created","interaction_id":"x"}""")
        assertTrue(l.events.isEmpty())
    }
}
