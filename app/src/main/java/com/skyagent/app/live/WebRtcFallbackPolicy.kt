package com.skyagent.app.live

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * v1.2.8-test (code 54): WebRTC → WebSocket 즉시 폴백 정책과 API키·모델 단위 실패 캐시 — 순수 Kotlin(Android 의존성 없음).
 *
 * 왜 필요한가(실기기 제보 "시작하면 연결되는데 오래걸리고"):
 *  - code 53 은 WebRTC 협상을 9초까지 기다린 뒤에야 WebSocket 으로 넘어갔다.
 *  - Live Interactions API(:webrtc · /interactions)가 권한·티어·엔드포인트 문제(HTTP 400/401/403/404)나
 *    할당량(429)으로 거절하면 다시 시도해도 같은 결과라, 그 세션은 곧바로(0ms) WebSocket 으로 내려간다.
 *  - 401/403/404 등 영구 거절은 (API 키 + 모델) 단위로 메모리에 기억해 다음 세션부터는 WebRTC 를 아예
 *    시도하지 않고 곧장 WebSocket 으로 직행한다. 캐시 키에 키 지문(SHA-256 앞 12바이트)이 들어가므로
 *    사용자가 API 키를 바꾸면 자동으로 미스(리셋)가 된다. 원문 키는 어디에도 저장하지 않는다.
 *  - 429(할당량)는 일시적이라 바로 폴백하되 캐시하지 않는다. 5xx·네트워크·타임아웃도 캐시하지 않는다.
 */
object WebRtcFallbackPolicy {

    /** 429 Too Many Requests(할당량·속도 제한). */
    const val HTTP_TOO_MANY_REQUESTS = 429

    /** 408 Request Timeout 은 일시적이므로 즉시 폴백 대상에서 제외한다. */
    const val HTTP_REQUEST_TIMEOUT = 408

    /**
     * "명확한 거절" 응답이라 9초 타임아웃을 기다리지 않고 곧바로 WebSocket 으로 폴백할 HTTP 상태.
     * 400/401/403/404/429 등 4xx 전부(408 만 예외).
     */
    fun isImmediateFallbackStatus(httpCode: Int): Boolean =
        httpCode in 400..499 && httpCode != HTTP_REQUEST_TIMEOUT

    private val CACHEABLE_STATUSES: Set<Int> = setOf(400, 401, 403, 404, 405, 410, 415, 422)

    /**
     * 다음 세션부터 WebRTC 시도를 건너뛰게 "영구 실패 캐시"에 남길 HTTP 상태인지.
     *  - 400(BAD REQUEST/INVALID_ARGUMENT) · 401 · 403 · 404 · 405 · 410 · 415 · 422
     *  - 429(할당량)·408(타임아웃)·5xx 는 일시적일 수 있으므로 캐시하지 않는다.
     */
    fun isCacheableFailureStatus(httpCode: Int): Boolean = httpCode in CACHEABLE_STATUSES

    private val HTTP_STATUS_RE = Regex("""\bHTTP\s+(\d{3})\b""")

    /** "HTTP 403: ..." 처럼 오류 메시지·종료 사유에 들어 있는 HTTP 상태 코드를 읽는다. */
    fun parseHttpStatus(message: String?): Int? {
        if (message.isNullOrBlank()) return null
        val m = HTTP_STATUS_RE.find(message) ?: return null
        return m.groupValues[1].toIntOrNull()
    }
}

/**
 * v1.2.8-test (code 54): Live Interactions WebRTC 영구 실패 기억(프로세스 메모리, 스레드 안전).
 * 키 원문은 보관하지 않고 SHA-256 지문만 캐시 키로 쓴다. API 키가 바뀌면 지문이 달라져 자동으로 미스가 된다.
 */
object WebRtcFailureCache {

    data class Entry(val httpCode: Int, val recordedAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    /** API 키를 SHA-256 앞 12바이트(24 hex)로 줄인 지문. 빈 키는 빈 문자열. */
    fun fingerprint(apiKey: String): String {
        val key = apiKey.trim()
        if (key.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(24)
        for (i in 0 until 12) sb.append("%02x".format(digest[i]))
        return sb.toString()
    }

    private fun cacheKey(apiKey: String, modelId: String): String {
        val fp = fingerprint(apiKey)
        if (fp.isEmpty()) return ""
        return fp + "|" + LiveTransportPolicy.normalize(modelId)
    }

    /** 이 API 키 + 모델이 이미 영구 실패로 기억돼 있는지(→ WebRTC 건너뛰고 곧장 WebSocket). */
    fun isCached(apiKey: String, modelId: String): Boolean {
        val k = cacheKey(apiKey, modelId)
        return k.isNotEmpty() && entries.containsKey(k)
    }

    /** 캐시 가능한 HTTP 상태(400/401/403/404 등)면 기록한다. 기록했으면 true. */
    fun record(
        apiKey: String,
        modelId: String,
        httpCode: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!WebRtcFallbackPolicy.isCacheableFailureStatus(httpCode)) return false
        val k = cacheKey(apiKey, modelId)
        if (k.isEmpty()) return false
        entries[k] = Entry(httpCode, nowMs)
        return true
    }

    fun entry(apiKey: String, modelId: String): Entry? {
        val k = cacheKey(apiKey, modelId)
        if (k.isEmpty()) return null
        return entries[k]
    }

    /** 테스트·키 변경 시 초기화용. */
    fun clear() {
        entries.clear()
    }

    fun size(): Int = entries.size
}
