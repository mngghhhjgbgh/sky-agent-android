package com.skyagent.app.live

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 54): WebRTC 즉시 폴백·영구 실패 캐시 정책 단위 테스트.
 *  - HTTP 400/401/403/404/429 같은 명확한 거절은 9초 타임아웃을 기다리지 않고 즉시 WS 폴백.
 *  - 401/403/404 등 권한·티어·엔드포인트 거절은 (API 키 + 모델) 단위로 기억해 다음 세션부터 WebRTC 를 건너뛴다.
 *  - 429(할당량)·408(타임아웃)·5xx 는 캐시하지 않는다. 키가 바뀌면 지문이 달라져 자동으로 미스.
 */
class WebRtcFallbackPolicyTest {

    @After
    fun cleanup() {
        WebRtcFailureCache.clear()
    }

    @Test
    fun immediateFallbackCovers4xxRejectionsExceptTimeout() {
        for (code in listOf(400, 401, 403, 404, 405, 410, 415, 422, 429)) {
            assertTrue("[$code] immediate fallback", WebRtcFallbackPolicy.isImmediateFallbackStatus(code))
        }
        assertFalse(WebRtcFallbackPolicy.isImmediateFallbackStatus(408))
        assertFalse(WebRtcFallbackPolicy.isImmediateFallbackStatus(500))
        assertFalse(WebRtcFallbackPolicy.isImmediateFallbackStatus(503))
        assertFalse(WebRtcFallbackPolicy.isImmediateFallbackStatus(200))
    }

    @Test
    fun cacheableStatusesArePermanentRejectionsOnly() {
        for (code in listOf(400, 401, 403, 404)) {
            assertTrue("[$code] cacheable", WebRtcFallbackPolicy.isCacheableFailureStatus(code))
        }
        // 할당량(429), 요청 타임아웃(408), 서버 오류(5xx)는 일시적이므로 캐시하지 않는다.
        for (code in listOf(408, 429, 500, 502, 503, 504)) {
            assertFalse("[$code] not cacheable", WebRtcFallbackPolicy.isCacheableFailureStatus(code))
        }
    }

    @Test
    fun parseHttpStatusReadsStatusFromFailureMessages() {
        assertEquals(403, WebRtcFallbackPolicy.parseHttpStatus("HTTP 403: PERMISSION_DENIED"))
        assertEquals(429, WebRtcFallbackPolicy.parseHttpStatus("HTTP 429: quota exceeded"))
        assertEquals(401, WebRtcFallbackPolicy.parseHttpStatus("HTTP 401: UNAUTHENTICATED"))
        assertNull(WebRtcFallbackPolicy.parseHttpStatus("HTTP/2 403"))
        assertNull(WebRtcFallbackPolicy.parseHttpStatus("timeout"))
        assertNull(WebRtcFallbackPolicy.parseHttpStatus(null))
        assertNull(WebRtcFallbackPolicy.parseHttpStatus(""))
    }

    @Test
    fun failureCacheRemembersKeyAndModelOnlyForCacheableStatuses() {
        val key = "AIza-test-key-0001"
        assertFalse(WebRtcFailureCache.isCached(key, "gemini-live-1"))
        assertTrue(WebRtcFailureCache.record(key, "gemini-live-1", 403))
        assertTrue(WebRtcFailureCache.isCached(key, "gemini-live-1"))
        assertEquals(403, WebRtcFailureCache.entry(key, "gemini-live-1")?.httpCode)
        // 다른 모델은 별도 키 — 아직 캐시되지 않았다.
        assertFalse(WebRtcFailureCache.isCached(key, "gemini-live-duplex-1"))
        // 429·5xx 는 기록하지 않는다.
        assertFalse(WebRtcFailureCache.record(key, "gemini-live-duplex-1", 429))
        assertFalse(WebRtcFailureCache.isCached(key, "gemini-live-duplex-1"))
        assertFalse(WebRtcFailureCache.record(key, "gemini-live-duplex-1", 503))
        assertFalse(WebRtcFailureCache.isCached(key, "gemini-live-duplex-1"))
        // 같은 모델의 429 뒤에도 기존 403 캐시는 유지된다.
        assertFalse(WebRtcFailureCache.record(key, "gemini-live-1", 429))
        assertTrue(WebRtcFailureCache.isCached(key, "gemini-live-1"))
        assertEquals(403, WebRtcFailureCache.entry(key, "gemini-live-1")?.httpCode)
    }

    @Test
    fun changingApiKeyResetsCacheAutomatically() {
        val oldKey = "AIza-old-key"
        val newKey = "AIza-new-key"
        WebRtcFailureCache.record(oldKey, "gemini-live-1", 404)
        assertTrue(WebRtcFailureCache.isCached(oldKey, "gemini-live-1"))
        // 키가 바뀌면 지문이 달라져 자동으로 미스(리셋) — 별도 clear 호출 없이도 WebRTC 를 다시 시도한다.
        assertFalse(WebRtcFailureCache.isCached(newKey, "gemini-live-1"))
        // 빈 키는 캐시하지 않는다.
        assertFalse(WebRtcFailureCache.record("", "gemini-live-1", 403))
        assertFalse(WebRtcFailureCache.isCached("   ", "gemini-live-1"))
    }

    @Test
    fun fingerprintDoesNotContainRawKeyAndIsStable() {
        val key = "AIzaSySeCrEtExampleKey123456"
        val fp1 = WebRtcFailureCache.fingerprint(key)
        val fp2 = WebRtcFailureCache.fingerprint(key)
        assertEquals(24, fp1.length)
        assertEquals(fp1, fp2)
        assertFalse(fp1.contains(key))
        assertFalse(fp1.contains("AIza"))
        assertTrue(WebRtcFailureCache.fingerprint("another-key") != fp1)
        assertEquals("", WebRtcFailureCache.fingerprint("  "))
        // 모델 ID 의 models/ 접두사·대소문자는 같은 모델로 정규화한다.
        WebRtcFailureCache.record(key, "models/gemini-live-1", 400)
        assertTrue(WebRtcFailureCache.isCached(key, "gemini-live-1"))
        assertNotNull(WebRtcFailureCache.entry(key, "gemini-live-1"))
    }

    @Test
    fun timeoutConstantIsShortenedFromNineSeconds() {
        assertEquals(3_500L, DualTransportLiveClient.WEBRTC_NEGOTIATION_TIMEOUT_MS)
        assertTrue(DualTransportLiveClient.WEBRTC_NEGOTIATION_TIMEOUT_MS < 9_000L)
    }
}
