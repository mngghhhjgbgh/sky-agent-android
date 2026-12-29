package com.skyagent.app.tools

/**
 * v1.2.10-test (code 77): 자주 쓰는 요청 빠른 실행 칩 — 순수 Kotlin 저장 규칙.
 *
 *  - 칩 탭은 항상 **독립 새 요청**이다(서비스 `sendUserText(independent = true)` → `ActionScopeTracker.onNewTurn(independent = true)`).
 *    질문 대기(AWAITING_CLARIFY)·정정 문맥이 열려 있어도 칩 문구가 이전 목표와 합쳐지지 않는다(Gemini Round 1).
 *  - 개수 ≤ [MAX_COUNT](12), 길이 ≤ [MAX_CHARS](80자), 공백 정리·중복 제거. 한 줄에 하나씩 직렬화한다.
 *  - 기본 칩 4개는 앱 표시 언어에 맞춰 준다.
 */
object QuickShortcuts {

    const val MAX_COUNT = 12
    const val MAX_CHARS = 80

    fun defaults(korean: Boolean): List<String> =
        if (korean) listOf("인스타 열어줘", "유튜브 열어줘", "카톡 열어줘", "홈으로 가")
        else listOf("Open Instagram", "Open YouTube", "Open KakaoTalk", "Go home")

    /** 공백·줄바꿈 정리, 빈 항목·중복 제거, 길이·개수 제한. */
    fun sanitize(items: List<String>): List<String> {
        val out = ArrayList<String>(MAX_COUNT)
        for (raw in items) {
            val t = raw.replace(Regex("\\s+"), " ").trim().take(MAX_CHARS)
            if (t.isEmpty()) continue
            if (out.any { it.equals(t, ignoreCase = true) }) continue
            out.add(t)
            if (out.size >= MAX_COUNT) break
        }
        return out
    }

    fun add(items: List<String>, text: String): List<String> = sanitize(items + text)

    fun remove(items: List<String>, text: String): List<String> =
        items.filter { !it.equals(text, ignoreCase = true) }

    /** SharedPreferences 문자열 저장: 한 줄에 하나. 줄바꿈은 공백으로 치환해 항목 구분을 깨지 않게 한다. */
    fun encode(items: List<String>): String =
        sanitize(items).joinToString("\n") { it.replace("\n", " ") }

    /** 저장 문자열 해독. 비어 있으면 빈 목록(호출부가 기본 칩으로 채운다). */
    fun decode(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return sanitize(raw.split("\n"))
    }
}
