package com.skyagent.app

/**
 * v1.2.8-test (code 59): API 키 같은 비밀값이 로그·오류 카드(lastCrash)·last_crash.txt 에 남지 않게 마스킹한다.
 *
 *  - URL 쿼리 `?key=...` / `&key=...` (Live API WebSocket 주소) → `key=***`
 *  - Google API 키 형식 `AIza…` → `***`
 *  - `Authorization: Bearer …` → `Bearer ***`
 *
 * Android 의존성이 없어 JVM 단위 테스트(SecretRedactorTest)에서 검증한다.
 */
object SecretRedactor {

    private val KEY_QUERY = Regex("([?&]key=)[^&\\s\"'<>]+")
    private val GOOGLE_API_KEY = Regex("AIza[0-9A-Za-z_\\-]{20,}")
    private val BEARER = Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-]+")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = KEY_QUERY.replace(text, "$1***")
        out = GOOGLE_API_KEY.replace(out, "***")
        out = BEARER.replace(out, "$1***")
        return out
    }

    /** 예외 메시지·스택 문자열을 마스킹한 한 줄로 만든다. */
    fun redactThrowable(t: Throwable): String = redact("${t.javaClass.name}: ${t.message ?: ""}")
}
