package com.skyagent.app.live

/**
 * v1.2.8-test (code 59) #14: 온디바이스 로컬 고속 라우터(Fast Local Reflex) — 순수 Kotlin.
 *
 * "뒤로 가", "홈으로", "위로 올려", "아래로 내려", "유튜브 열어줘" 같은 **명확한 단발 명령**은
 * 클라우드 왕복( VAD + TTFT 0.4~1.0초 )을 기다리지 않고 로컬에서 즉시 실행한다.
 *
 * 오탐 방지 원칙:
 *  - 문장 전체(공백·마침표 제거)가 정해진 정확한 표현과 **완전히 같을 때만** 매칭한다(부분 문자열 매칭 없음).
 *  - "뒤로 가지마", "홈 화면에 뭐가 있어?" 같은 문장·질문은 절대 매칭되지 않는다.
 *  - 앱 열기는 "○○ 열어/열어줘/켜줘" 꼴의 짧은 명령만 받고, 나머지는 클라우드 모델이 판단한다.
 */
object LocalReflexPolicy {

    enum class Action { BACK, HOME, SCROLL_UP, SCROLL_DOWN, OPEN_APP }

    data class Match(val action: Action, val appQuery: String = "")

    private val BACK = setOf(
        "뒤로", "뒤로가", "뒤로가줘", "뒤로가기", "뒤로가봐",
        "이전", "이전화면", "이전화면으로", "이전화면으로가", "이전화면가", "이전으로가", "돌아가", "돌아가줘"
    )

    private val HOME = setOf(
        "홈", "홈으로", "홈으로가", "홈으로가줘", "홈화면", "홈화면으로", "홈화면으로가", "홈화면으로가줘",
        "바탕화면", "바탕화면으로", "바탕화면으로가", "메인화면으로가", "메인으로가"
    )

    private val UP = setOf(
        "위로올려", "위로올려줘", "위로올려봐", "위로스크롤", "스크롤올려", "스크롤올려줘", "화면위로올려", "위로좀올려"
    )

    private val DOWN = setOf(
        "아래로내려", "아래로내려줘", "아래로내려봐", "아래로내려가", "아래로스크롤", "스크롤내려", "스크롤내려줘",
        "화면아래로내려", "아래로좀내려"
    )

    private val OPEN_SUFFIXES = listOf("열어줘", "열어봐", "열어", "켜줘", "켜", "실행해줘", "실행해")

    fun match(utterance: String): Match? {
        val compact = utterance.trim().lowercase().replace(Regex("\\s+"), "")
            .trimEnd('.', '!', '?', '~', ',')
        if (compact.isEmpty() || compact.length > 24) return null
        if (compact in BACK) return Match(Action.BACK)
        if (compact in HOME) return Match(Action.HOME)
        if (compact in UP) return Match(Action.SCROLL_UP)
        if (compact in DOWN) return Match(Action.SCROLL_DOWN)
        for (suffix in OPEN_SUFFIXES) {
            if (compact.endsWith(suffix)) {
                val app = compact.removeSuffix(suffix).trim()
                // 앱 이름만 있는 짧은 명령 (예: "유튜브열어줘", "카톡켜줘")
                if (app.length in 2..16) return Match(Action.OPEN_APP, app)
            }
        }
        return null
    }
}
