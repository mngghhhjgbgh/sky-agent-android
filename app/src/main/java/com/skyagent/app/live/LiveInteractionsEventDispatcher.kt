package com.skyagent.app.live

import org.json.JSONObject

/**
 * v1.2.8-test (code 53): Live Interactions 서버 이벤트(WebRTC DataChannel / WebSocket 공통)를
 * 기존 [GeminiLiveClient.Listener] 콜백으로 번역한다.
 *
 * 도구·가드 계층(ToolExecutor, ActionScopeGuard, TapSnapshotGuard, CommandDeduplicator,
 * SendVerificationPolicy 등)은 전송 방식과 무관하게 같은 Listener 를 통해 동일하게 동작한다.
 *
 * 모델별 분기:
 *  - `output.interrupted` 는 gemini-live-1 에서만 전달한다(duplex 는 의도적으로 생략).
 *  - `interaction.status_update` 의 `idle` 이 턴 완료 신호다(thinking 이 켜진 gemini-live-1 은
 *    output.audio.stop 보다 idle 을 기다려야 한다 — 공식 문서).
 *  - WebSocket 의 `output.audio.append` 는 base64 24kHz PCM → [audioDecoder] 로 바이트로 풀어 onAudioData.
 *    WebRTC 에서는 오디오가 RTP 트랙으로 가므로 이 이벤트가 오지 않는다(오디오 재생은 WebRTC ADM 담당).
 */
class LiveInteractionsEventDispatcher(
    private val listener: GeminiLiveClient.Listener,
    private val modelId: String,
    private val audioDecoder: (String) -> ByteArray? = { null },
    private val onReady: () -> Unit = {},
    private val onTerminal: (code: Int, reason: String) -> Unit = { _, _ -> }
) {

    private val transcripts = LiveInteractionsProtocol.TranscriptSourceTracker()

    fun reset() {
        transcripts.clear()
    }

    /** 전송 계층(WebRTC PeerConnection/DataChannel)이 직접 감지한 종료를 터미널 처리 경로로 보낸다. */
    fun onTerminalForTransport(code: Int, reason: String) {
        onTerminal(code, reason)
    }

    fun dispatch(raw: String) {
        val ev = LiveInteractionsProtocol.decodeServerEvent(raw) ?: return
        dispatch(ev)
    }

    fun dispatch(ev: LiveInteractionsProtocol.DecodedEvent) {
        when (ev.type) {
            LiveInteractionsProtocol.EVENT_CONNECTED -> onReady()

            LiveInteractionsProtocol.EVENT_TRANSCRIPT_START ->
                transcripts.onStart(ev.transcriptId, ev.source)

            LiveInteractionsProtocol.EVENT_TRANSCRIPT_DELTA -> {
                if (ev.text.isEmpty()) return
                // v1.2.8 (code 53): 자막 원문 이벤트에 과도한 제어문자가 섞여 오면 기존 서비스 필터와 같은
                //   경로(onInputTranscription/onOutputTranscription)로 넘긴다(TranscriptSanitizer 가 서비스에서 처리).
                if (transcripts.sourceOf(ev.transcriptId) == "user") {
                    // v1.2.8-test (code 61): 사용자 잠정(interim) 전사는 버리지 않고 표시 전용 콜백으로 넘긴다.
                    //  (서버 가설 전체 교체형 — 확정 델타가 아닌 UI 전용이다. 모델 출력 interim 은 쓰지 않는다)
                    if (ev.interim) {
                        listener.onInputInterim(ev.text)
                    } else {
                        listener.onInputTranscription(ev.text)
                    }
                } else if (!ev.interim) {
                    listener.onOutputTranscription(ev.text)
                }
            }

            LiveInteractionsProtocol.EVENT_TRANSCRIPT_STOP -> transcripts.onStop(ev.transcriptId)

            LiveInteractionsProtocol.EVENT_INTERRUPTED -> {
                if (LiveTransportPolicy.supportsInterruptedEvent(modelId)) listener.onInterrupted()
            }

            LiveInteractionsProtocol.EVENT_FUNCTION_CALL -> {
                if (ev.name.isNotEmpty()) {
                    listener.onToolCall(ev.callId, ev.name, ev.args ?: JSONObject())
                }
            }

            LiveInteractionsProtocol.EVENT_AUDIO_APPEND -> {
                if (ev.audioBase64.isEmpty()) return
                val pcm = try {
                    audioDecoder(ev.audioBase64)
                } catch (_: Throwable) {
                    null
                }
                if (pcm != null && pcm.isNotEmpty()) listener.onAudioData(pcm)
            }

            LiveInteractionsProtocol.EVENT_STATUS_UPDATE -> when (ev.status) {
                "in_progress", "requires_action", "queued" -> listener.onModelTurn()
                "idle" -> {
                    listener.onGenerationComplete()
                    listener.onTurnComplete()
                }
                "completed" -> onTerminal(1000, "interaction_completed")
                "cancelled", "canceled" -> onTerminal(1000, "interaction_cancelled")
                "failed" -> onTerminal(1000, "interaction_failed")
                "incomplete", "budget_exceeded" -> onTerminal(1000, "interaction_${ev.status}")
                else -> { /* 알 수 없는 상태는 무시 */ }
            }

            LiveInteractionsProtocol.EVENT_REQUIRES_RECONNECTION ->
                onTerminal(1000, "requires_reconnection")

            LiveInteractionsProtocol.EVENT_COMPLETED ->
                onTerminal(1000, "interaction_completed")

            LiveInteractionsProtocol.EVENT_CANCELLED ->
                onTerminal(1000, "interaction_cancelled")

            LiveInteractionsProtocol.EVENT_ERROR -> {
                val text = if (ev.errorCode.isNotEmpty()) {
                    "Server error(${ev.errorCode}): ${ev.errorMessage}"
                } else {
                    "Server error: ${ev.errorMessage}"
                }
                listener.onFailure(RuntimeException(text))
            }

            else -> { /* step.*, usage_update, media.*, interaction.created 등은 무시 */ }
        }
    }
}
