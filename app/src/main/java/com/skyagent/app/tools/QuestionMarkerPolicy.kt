package com.skyagent.app.tools

/**
 * v1.2.10-test (code 75): 질문 표지 단일 진실원천 — 순수 Kotlin.
 *
 * 사용자 제보(2026-12-28 15:07 KST): "또 화면을 실시간으로 인식안하는거같고 그리고 고친거 질문 안하던데".
 * 축 2(④ 경로 딜레마 질문)의 2·3차 원인:
 *  - `PreToolSpeechGate`가 HOLDING 중 toolCall 이 오면 보류 버퍼를 통째로 폐기하는데, 모델이 딜레마 질문을
 *    말한 직후 화면 확인용 읽기 도구(get_ui_tree/get_screen_elements)를 같은 턴에 부르면 질문 음성·전사가
 *    사라졌다. "질문인지"를 판정하는 기준이 필요하다.
 *  - `ActionStallNudgePolicy.hasQuestionMarker`는 구두점 없는 질문("…골라 주세요"·"어떤 걸로…")을 질문으로
 *    못 잡아, stall 표지가 섞인 질문 턴에 "말 없이 도구를 불러라" 넛지가 덮어쓸 수 있었다.
 *
 * Gemini Round 1(코드 75) 권고: "알려/말해/선택/골라/어떤/choose/or the" 같은 자유 어간은 예고 발화
 * ("결과를 알려드릴게요"·"첫 번째 항목을 선택할게요"·"어떤 앱인지 확인해볼게요")까지 오분류하므로,
 * **닫힌 질문구만** 허용하고, `isQuestionLike` 는 `?` 가 없을 때 예고 어미가 보이면 비질문으로 본다.
 */
object QuestionMarkerPolicy {

    /** 기존(code 71~74) 질문 표지 + code 75 닫힌 딜레마 질문구. */
    private val QUESTION_MARKERS_KO: List<String> = listOf(
        // code 71 기존 표지(유지)
        "까요", "나요", "누구", "어느", "맞나요", "할까요", "될까요", "있나요", "뭐예요", "뭐야", "일까요", "ㄹ까요",
        // code 75: 구두점 없는 딜레마 질문의 닫힌 질문구(Gemini Round 1 권장 집합)
        "골라 주세요", "골라주세요", "선택해 주세요", "선택해주세요", "알려 주세요", "알려주세요",
        "말해 주세요", "말해주세요", "중 어느", "중 어떤", "어떤 걸로", "어떤 거", "어떤 쪽"
    )

    private val QUESTION_MARKERS_EN: List<String> = listOf(
        // code 71 기존 표지(유지)
        "which", "who ", "should i", "shall i", "would you like",
        // code 75: 닫힌 질문구
        "which one", "which app", "choose one", "pick one", "which do you"
    )

    /**
     * 행동 예고 어미 — `?` 가 없는 발화에 이게 보이면 질문이 아니라 사전 예고로 본다.
     * `isQuestionLike` 에서만 쓴다(넛지 정책의 기존 STALL_MARKERS 보다 좁게 유지해
     * "잠시만요, 뭐로 할까요?" 같은 진짜 질문을 예고로 오분류하지 않는다).
     */
    private val ACTION_PREAMBLE_MARKERS_KO: List<String> = listOf(
        "할게요", "볼게요", "드릴게요", "하겠습니다", "하겠어요", "열게요", "누를게요", "찍을게요", "촬영할게요"
    )
    private val ACTION_PREAMBLE_MARKERS_EN: List<String> = listOf("i'll", "i will", "let me", "going to")

    fun hasQuestionMarker(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.contains("?")) return true
        if (QUESTION_MARKERS_KO.any { text.contains(it) }) return true
        val lower = text.lowercase()
        return QUESTION_MARKERS_EN.any { lower.contains(it) }
    }

    fun hasActionPreambleMarker(text: String): Boolean {
        if (text.isEmpty()) return false
        if (ACTION_PREAMBLE_MARKERS_KO.any { text.contains(it) }) return true
        val lower = text.lowercase()
        return ACTION_PREAMBLE_MARKERS_EN.any { lower.contains(it) }
    }

    /**
     * 보류 중인 발화(전사)가 "질문"인가 — PreToolSpeechGate 가 toolCall 수신 시 폐기 대신 플러시할지 판정.
     *  - `?` 가 있으면 예고 어미가 섞여도 질문으로 본다(진짜 질문 뒤 도구 호출).
     *  - `?` 가 없으면 예고 어미(할게요·i'll…)가 있는 순수 예고를 먼저 배제한 뒤 닫힌 질문구만 인정한다.
     */
    fun isQuestionLike(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.contains("?")) return true
        if (hasActionPreambleMarker(t)) return false
        return hasQuestionMarker(t)
    }
}
