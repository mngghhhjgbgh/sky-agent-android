package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 53): 모델별 Live 전송 정책 단위 테스트. */
class LiveTransportPolicyTest {

    @Test
    fun live1AndDuplexPreferWebRtcWithDifferentFallbacks() {
        assertTrue(LiveTransportPolicy.supportsWebRtc("gemini-live-1"))
        assertTrue(LiveTransportPolicy.supportsWebRtc("models/gemini-live-1"))
        assertEquals(LiveTransportPolicy.TRANSPORT_WEBRTC, LiveTransportPolicy.preferredTransport("gemini-live-1"))
        // gemini-live-1 폴백은 기존 BidiGenerateContent WebSocket
        assertEquals(LiveTransportPolicy.TRANSPORT_WS_BIDI, LiveTransportPolicy.fallbackTransport("gemini-live-1"))

        assertTrue(LiveTransportPolicy.supportsWebRtc("gemini-live-duplex-1"))
        assertEquals(LiveTransportPolicy.TRANSPORT_WEBRTC, LiveTransportPolicy.preferredTransport("gemini-live-duplex-1"))
        // duplex 는 BidiGenerateContent 미지원 → Live Interactions WebSocket 으로 폴백
        assertFalse(LiveTransportPolicy.supportsBidiWebSocket("gemini-live-duplex-1"))
        assertEquals(
            LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS,
            LiveTransportPolicy.fallbackTransport("gemini-live-duplex-1")
        )
    }

    @Test
    fun gemini4LiveStaysOnBidiWebSocketWithoutWebRtcFallback() {
        assertFalse(LiveTransportPolicy.supportsWebRtc("gemini-4-live"))
        assertEquals(LiveTransportPolicy.TRANSPORT_WS_BIDI, LiveTransportPolicy.preferredTransport("gemini-4-live"))
        assertNull(LiveTransportPolicy.fallbackTransport("gemini-4-live"))
        assertTrue(LiveTransportPolicy.supportsBidiWebSocket("gemini-4-live"))
    }

    @Test
    fun otherPresetsAlsoUseBidiWebSocket() {
        val models = listOf(
            "gemini-3.8-live",
            "gemini-3.8-live-extended-thinking",
            "gemini-3.1-flash-live-preview",
            "gemini-2.5-flash-native-audio-preview-12-2025"
        )
        for (m in models) {
            assertFalse(m, LiveTransportPolicy.supportsWebRtc(m))
            assertEquals(m, LiveTransportPolicy.TRANSPORT_WS_BIDI, LiveTransportPolicy.preferredTransport(m))
            assertNull(m, LiveTransportPolicy.fallbackTransport(m))
        }
    }

    @Test
    fun duplexVsLive1FeatureFlags() {
        assertTrue(LiveTransportPolicy.supportsDiscreteText("gemini-live-1"))
        assertFalse(LiveTransportPolicy.supportsDiscreteText("gemini-live-duplex-1"))
        assertFalse(LiveTransportPolicy.supportsDiscreteText("gemini-4-live"))
        assertTrue(LiveTransportPolicy.supportsInterruptedEvent("gemini-live-1"))
        assertFalse(LiveTransportPolicy.supportsInterruptedEvent("gemini-live-duplex-1"))
        assertTrue(LiveTransportPolicy.isDuplex("gemini-live-duplex-1"))
        assertFalse(LiveTransportPolicy.isDuplex("gemini-live-1"))
    }

    @Test
    fun thinkingLevelIsLowercaseAndDuplexRejectsMinimal() {
        // Live Interactions 는 소문자, Bidi setup 은 대문자 입력
        assertEquals("minimal", LiveTransportPolicy.thinkingLevelForInteractions("gemini-live-1", "MINIMAL"))
        assertEquals("minimal", LiveTransportPolicy.thinkingLevelForInteractions("gemini-live-1", null))
        assertEquals("high", LiveTransportPolicy.thinkingLevelForInteractions("gemini-live-1", "HIGH"))
        // duplex: minimal 거부 → low 로 내려 보정, 기본은 medium
        assertEquals("low", LiveTransportPolicy.thinkingLevelForInteractions("gemini-live-duplex-1", "MINIMAL"))
        assertEquals("medium", LiveTransportPolicy.thinkingLevelForInteractions("gemini-live-duplex-1", null))
        assertEquals("high", LiveTransportPolicy.thinkingLevelForInteractions("gemini-live-duplex-1", "HIGH"))
    }

    @Test
    fun transportLabelsDescribeFallbacks() {
        assertEquals("WebRTC (Live Interactions)", LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WEBRTC))
        assertEquals(
            "WebSocket (BidiGenerateContent)",
            LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_BIDI)
        )
        assertEquals(
            "WebSocket (BidiGenerateContent, fallback)",
            LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_BIDI, fallback = true)
        )
        assertEquals(
            "WebSocket (Live Interactions, fallback)",
            LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS, fallback = true)
        )
        // v1.2.8-test (code 54): 영구 실패 캐시로 WebRTC 를 건너뛴 경우 "cached fallback" 을 명확히 표시한다.
        assertEquals(
            "WebSocket (BidiGenerateContent, cached fallback)",
            LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_BIDI, fallback = true, cached = true)
        )
        assertEquals(
            "WebSocket (Live Interactions, cached fallback)",
            LiveTransportPolicy.transportLabel(LiveTransportPolicy.TRANSPORT_WS_INTERACTIONS, fallback = true, cached = true)
        )
    }
}
