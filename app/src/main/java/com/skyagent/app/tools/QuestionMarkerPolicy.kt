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
        "할게요", "볼게요", "드릴게요", "하겠습니다", "하겠어요", "열게요", "누를게요", "찍을게요", "촬영할게요",
        // v1.2.10-test (code 75, Gemini Round 2 P1): 진행형 예고(질문 아님) — "어느 버튼인지 확인 중입니다" 류 오플러시 방지
        "확인 중", "확인중", "찾고 있", "보고 있", "찾는 중", "살펴보", "체크 중", "체크중"
    )
    private val ACTION_PREAMBLE_MARKERS_EN: List<String> = listOf(
        "i'll", "i will", "let me", "going to",
        // v1.2.10-test (code 75, Gemini Round 2 P1): "Checking which app is open"·"Looking up who sent it"
        "checking", "looking", "searching"
    )

    /**
     * v1.2.10-test (code 75, Gemini Round 2 P1): PreToolSpeechGate 전용 **엄격한 직접 질문** 판정.
     *  - `?` 또는 질문 종결 어미(까요·나요) · 닫힌 요청 질문구(골라 주세요·어느 쪽 등)만 인정한다.
     *  - `hasQuestionMarker` 의 넓은 단일어(누구·어느·which·who)는 포함하지 않는다 —
     *    "어느 버튼인지 확인 중입니다"·"누구 채팅방인지 찾고 있어요"·"Checking which app is open" 같은
     *    진행형 예고가 질문으로 오분류되어 code 71 침묵 규칙을 깨지 않게 한다.
     *  - ActionStallNudgePolicy 는 종전처럼 넓은 [hasQuestionMarker] 를 쓴다(넛지 과잉 억제 방지).
     */
    private val STRICT_QUESTION_PHRASES_KO: List<String> = listOf(
        "까요", "나요", "골라 주세요", "골라주세요", "선택해 주세요", "선택해주세요", "알려 주세요", "알려주세요",
        "말해 주세요", "말해주세요", "중 어느", "중 어떤", "어떤 걸로", "어떤 거", "어떤 쪽", "어느 쪽", "어느 것", "어느 앱",
        // v1.2.10-test (code 77, Gemini Round 1): 음성 출력 전사에 '?'가 빠진 구두 질문 어미 — 닫힌 것만 추가.
        //  "인가"("로딩 중인가 봐요")·"어때"("이 결과 어때요?")는 일반 마무리문 오탐이 있어 넣지 않는다.
        "할래", "할래요", "인가요", "어느 걸", "어느걸", "뭐로 할", "뭘로 할", "어느 쪽으로"
    )
    private val STRICT_QUESTION_PHRASES_EN: List<String> = listOf(
        "which one", "which app", "choose one", "pick one", "which do you",
        "should i", "shall i", "would you like", "do you want", "or the default"
    )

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

    /**
     * PreToolSpeechGate 보류분이 "직접 질문"인가 — `?`·질문 종결 어미·닫힌 요청 질문구만 인정(넓은 단어 배제).
     */
    fun isStrictDirectQuestion(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.contains("?")) return true
        if (hasActionPreambleMarker(t)) return false
        if (STRICT_QUESTION_PHRASES_KO.any { t.contains(it) }) return true
        val lower = t.lowercase()
        return STRICT_QUESTION_PHRASES_EN.any { lower.contains(it) }
    }

    /**
     * v1.2.10-test (code 76, Gemini Round 1 F4): 작업 완료·잡담 뒤의 마무리 의례 질문
     *  ("더 도와드릴까요?", "다른 필요한 거 있나요?", "Anything else?", "How can I help?")은
     *  사용자 답을 기다리는 딜레마·확인 질문이 아니다 — onModelAskedQuestion() 발동에서 제외한다.
     */
    private val COURTESY_CLOSING_KO: List<String> = listOf(
        "더 도와", "도와드릴까요", "도와 드릴까요", "필요한 게 있", "필요한 거 있", "필요한 것 있",
        "또 필요한", "다른 것도 필요", "다른 거 필요", "더 필요한", "추가로 필요한", "더 해드릴", "또 도와"
    )
    private val COURTESY_CLOSING_EN: List<String> = listOf(
        "anything else", "anything more", "how can i help", "can i help you", "is there anything",
        "need anything else", "what else can i", "may i help"
    )

    fun isCourtesyClosingQuestion(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (COURTESY_CLOSING_KO.any { t.contains(it) }) return true
        val lower = t.lowercase()
        return COURTESY_CLOSING_EN.any { lower.contains(it) }
    }
}
