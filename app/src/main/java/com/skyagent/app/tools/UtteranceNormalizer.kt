package com.skyagent.app.tools

/**
 * v1.2.9-test (code 64): 음성 전사(입력 자막)의 흔한 오인식을 정책 판정 전에 보정한다 — 순수 Kotlin.
 *
 * - 자막 표시(사용자에게 보이는 글)에는 쓰지 않는다. ActionScopeGuard·PendingConfirmationPolicy 같은
 *   **정책 판정 입력 직전에만** 적용한다.
 * - 과보정 금지: 실제 단어를 망가뜨릴 수 있는 일반 단어·짧은 조각은 바꾸지 않고,
 *   한국어 음성 인식에서 실제로 자주 나오는 명백한 오인식만 최소한으로 고친다.
 * - 문장부호("?" 등)는 지우지 않는다 — 관찰(질문) 판정이 "?"를 본다.
 */
object UtteranceNormalizer {

    /** (오인식, 바른 표기) — 위에서부터 차례로 치환한다. */
    private val REPLACEMENTS: List<Pair<String, String>> = listOf(
        // 명령·기능 이름
        "다엠" to "디엠",
        "디앰" to "디엠",
        "디엠창" to "디엠창",
        "까톡" to "카톡",
        "카톡톡" to "카톡",
        "유투브" to "유튜브",
        "유튜부" to "유튜브",
        "유튜버" to "유튜버", // 사람(크리에이터)은 그대로 둔다
        "인스타그람" to "인스타그램",
        "인스타게램" to "인스타그램",
        "스클로" to "스크롤",
        "스크롤" to "스크롤",
        "와이파리" to "와이파이",
        "블루투수" to "블루투스",
        "뒤로가기" to "뒤로가기",
        "뒤루가" to "뒤로가",
        // 어미 오인식(~조/죠 → ~줘)
        "열어조" to "열어줘",
        "열어죠" to "열어줘",
        "열어저" to "열어줘",
        "눌러조" to "눌러줘",
        "눌러죠" to "눌러줘",
        "누러조" to "눌러줘",
        "보내조" to "보내줘",
        "보내죠" to "보내줘",
        "지워조" to "지워줘",
        "지워죠" to "지워줘",
        "켜조" to "켜줘",
        "꺼조" to "꺼줘",
        "틀어조" to "틀어줘",
        "틀어죠" to "틀어줘",
        "해죠" to "해줘",
        "전송해조" to "전송해줘",
        "전송해죠" to "전송해줘",
        "보내죠요" to "보내줘요",
        "답장해조" to "답장해줘",
        "답장해죠" to "답장해줘",
        // v1.2.9-test (code 68): 문장 전체가 깨진 STT("사랑래라보내줘")는 여기서 무리하게 고치지 않고
        //  ClarificationPolicy 가 "딱 한 번 확인 질문"으로 처리한다(과보정 금지).
        "메세지" to "메시지",
        "메세지를" to "메시지를"
    )

    /** 문장부호는 유지하고 과도한 공백만 정리한다. */
    fun normalize(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        for ((from, to) in REPLACEMENTS) {
            if (from == to) continue
            if (s.contains(from)) s = s.replace(from, to)
        }
        s = s.replace(Regex("[\\u00A0\\t ]+"), " ")
        return s.trim()
    }
}
