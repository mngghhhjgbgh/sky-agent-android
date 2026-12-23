package com.skyagent.app.live

/**
 * v1.2.8-test (code 53): 모델별 전송 방식 선택 정책 — 순수 Kotlin(Android 의존성 없음).
 *
 * 공식 문서(Live Interactions API, v1beta, 2026-12):
 *  - Live Interactions(WebRTC `:webrtc` + "events" DataChannel, 또는 WebSocket `/v1beta/interactions/live`)는
 *    `gemini-live-1`(GA) 과 `gemini-live-duplex-1`(v1beta) 두 모델만 지원한다.
 *  - `gemini-4-live` 는 `BidiGenerateContent` WebSocket 전용이라 WebRTC(Live Interactions)를 쓸 수 없다.
 *  - `gemini-live-duplex-1` 은 `BidiGenerateContent` 를 지원하지 않는다(Live Interactions WebRTC/WebSocket 전용).
 *    그래서 duplex 의 WebSocket 폴백은 Live Interactions WebSocket 이어야 한다.
 *  - 모델별 대화 규칙 차이:
 *      · 중간 텍스트 턴(`input`)은 gemini-live-1 전용 (duplex 는 중간 텍스트 턴 없음)
 *      · `output.interrupted` 는 gemini-live-1 에서만 발생 (duplex 는 생략)
 *      · manual VAD 는 gemini-live-1 WebSocket 전용 (WebRTC·duplex 에선 거부)
 *      · thinking_level 소문자 (Live Interactions) — duplex 는 "minimal" 거부, 기본 "medium"
 */
object LiveTransportPolicy {

    const val TRANSPORT_WEBRTC = "webrtc"
    const val TRANSPORT_WS_BIDI = "ws_bidi"
    const val TRANSPORT_WS_INTERACTIONS = "ws_interactions"

    const val MODEL_LIVE_1 = "gemini-live-1"
    const val MODEL_DUPLEX_1 = "gemini-live-duplex-1"

    /** 모델 ID 에서 `models/` 접두사를 떼고 소문자로 정규화한다. */
    fun normalize(modelId: String): String = modelId.trim().removePrefix("models/").lowercase()

    fun isDuplex(modelId: String): Boolean = normalize(modelId).contains("duplex")

    /** Live Interactions WebRTC 를 지원하는 모델인지. */
    fun supportsWebRtc(modelId: String): Boolean {
        val id = normalize(modelId)
        return id == MODEL_LIVE_1 || id == MODEL_DUPLEX_1
    }

    /** 기존 BidiGenerateContent WebSocket 을 지원하는 모델인지 (duplex 는 미지원). */
    fun supportsBidiWebSocket(modelId: String): Boolean = !isDuplex(modelId)

    /** 이 모델에서 기본으로 시도할 전송 방식. */
    fun preferredTransport(modelId: String): String =
        if (supportsWebRtc(modelId)) TRANSPORT_WEBRTC else TRANSPORT_WS_BIDI

    /**
     * WebRTC 협상·연결이 실패했을 때 조용히 넘어갈 WebSocket 전송.
     *  - gemini-live-1 → BidiGenerateContent WebSocket(기존 검증된 경로)
     *  - gemini-live-duplex-1 → Live Interactions WebSocket (Bidi 미지원)
     *  - WebRTC 미지원 모델 → null (폴백 없음)
     */
    fun fallbackTransport(modelId: String): String? {
        if (!supportsWebRtc(modelId)) return null
        return if (supportsBidiWebSocket(modelId)) TRANSPORT_WS_BIDI else TRANSPORT_WS_INTERACTIONS
    }

    /** Live Interactions 의 중간 텍스트 턴(`input`)은 gemini-live-1 에서만 지원된다. */
    fun supportsDiscreteText(modelId: String): Boolean = normalize(modelId) == MODEL_LIVE_1

    /** `output.interrupted` 는 gemini-live-1 에서만 온다(duplex 는 의도적으로 생략). */
    fun supportsInterruptedEvent(modelId: String): Boolean = !isDuplex(modelId)

    /** BidiGenerateContent setup 의 thinkingConfig.thinkingLevel(대문자)을 Live Interactions 소문자 값으로 변환. */
    fun thinkingLevelForInteractions(modelId: String, setupThinkingLevel: String?): String {
        val raw = setupThinkingLevel?.trim()?.uppercase().orEmpty()
        if (isDuplex(modelId)) {
            // duplex: "minimal" 은 INVALID_ARGUMENT 로 거부, 기본값은 "medium"
            return when (raw) {
                "MINIMAL", "LOW" -> "low"
                "HIGH" -> "high"
                else -> "medium"
            }
        }
        // gemini-live-1: 기본값 "minimal" (최저 지연)
        return when (raw) {
            "LOW" -> "low"
            "MEDIUM" -> "medium"
            "HIGH" -> "high"
            else -> "minimal"
        }
    }

    /**
     * 진단 카드와 로그에 쓰는 전송 방식 이름.
     * v1.2.8-test (code 54): 영구 실패 캐시로 WebRTC 를 건너뛴 경우 cached 로 표시한다.
     */
    fun transportLabel(transport: String, fallback: Boolean = false, cached: Boolean = false): String = when (transport) {
        TRANSPORT_WEBRTC -> "WebRTC (Live Interactions)"
        TRANSPORT_WS_INTERACTIONS -> when {
            cached -> "WebSocket (Live Interactions, cached fallback)"
            fallback -> "WebSocket (Live Interactions, fallback)"
            else -> "WebSocket (Live Interactions)"
        }
        TRANSPORT_WS_BIDI -> when {
            cached -> "WebSocket (BidiGenerateContent, cached fallback)"
            fallback -> "WebSocket (BidiGenerateContent, fallback)"
            else -> "WebSocket (BidiGenerateContent)"
        }
        else -> when {
            cached -> "WebSocket (cached fallback)"
            fallback -> "WebSocket (fallback)"
            else -> "WebSocket"
        }
    }
}
