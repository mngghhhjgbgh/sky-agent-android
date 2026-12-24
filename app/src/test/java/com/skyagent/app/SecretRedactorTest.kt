package com.skyagent.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 59): API 키 마스킹 유틸 테스트. */
class SecretRedactorTest {

    @Test
    fun masksKeyQueryParameter() {
        val url = "wss://generativelanguage.googleapis.com/ws/x.BidiGenerateContent?key=AIzaSyA1234567890abcdefghij"
        val out = SecretRedactor.redact(url)
        assertFalse(out.contains("AIzaSy"))
        assertTrue(out.contains("key=***"))
        assertTrue(out.startsWith("wss://generativelanguage.googleapis.com/ws/x.BidiGenerateContent"))
    }

    @Test
    fun masksKeyInMiddleOfQueryString() {
        val s = "https://example.com/x?foo=1&key=secret123&bar=2"
        assertEquals("https://example.com/x?foo=1&key=***&bar=2", SecretRedactor.redact(s))
    }

    @Test
    fun masksBareGoogleApiKeyAndBearerToken() {
        val s = "error with AIzaSyABCDEFGHIJKLMNOPQRSTUVWXYZ01234 and Authorization: Bearer abc.def-123"
        val out = SecretRedactor.redact(s)
        assertFalse(out.contains("AIzaSyA"))
        assertFalse(out.contains("abc.def-123"))
        assertTrue(out.contains("Bearer ***"))
    }

    @Test
    fun plainTextIsUntouched() {
        val s = "Gemini Live error: HTTP 429 quota exceeded (keyboard, monkey)"
        assertEquals(s, SecretRedactor.redact(s))
    }
}
