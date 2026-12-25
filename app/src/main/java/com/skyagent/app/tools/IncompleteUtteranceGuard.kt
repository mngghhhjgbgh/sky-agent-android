package com.skyagent.app.tools

/**
 * v1.2.9-test (code 64): 미완성 발화 조기 실행 방어 — 순수 Kotlin.
 *
 * 왜 필요한가: 서버 VAD 가 발화 끝을 확정할 때까지 기다리지만, 사용자가 "카톡 열어서 …"처럼
 * 문장 중간에서 잠깐 숨을 고르면 서버가 그 시점을 턴 끝으로 확정할 수 있고, 모델이 곧바로 도구를
 * 불러 엉뚱한 중간 동작(open_app 등)을 실행해 버린다. (코드 60에서 로컬 audioStreamEnd 자동 전송을
 * 없애 턴을 늦추는 신호는 없다 — 대신 모델의 **도구 호출**을 짧게 1회 보류해 후속 음성을 기다린다.)
 *
 * 동작:
 *  - [isLikelyIncomplete]: 확정 전사가 접속어("그리고/그래서/근데/일단…")나 연결어미("~는데/~면/~고/~서/
 *    ~니까/~다가/~면서") 또는 조사("카톡으로/인스타에서")로 끝나면 미완성으로 본다.
 *  - 보류는 **발화 턴당 1회**만([shouldHold]) — [holdMs] 만큼 기다려 그 사이 새 전사 조각(델타)이
 *    들어오면([noteSpeechActivity] 로 세대 증가) 호출을 취소하고, 조용하면 그대로 실행한다.
 *  - 통신·권한·대화는 하지 않는다. ToolExecutor 가 실행 직전에 부르고, 보류 중 새 자막이 오면 취소한다.
 */
class IncompleteUtteranceGuard(private val holdMs: Long = HOLD_MS) {

    @Volatile
    private var speechGeneration: Long = 0L

    /** 보류를 이미 한 번 쓴 사용자 턴 id(없으면 -1). */
    private var heldTurnId: Long = -1L

    /** 도구 호출을 보류할 시간(ms). */
    fun holdMs(): Long = holdMs

    /** 현재 발화 세대 — 보류 시작 시점에 기록해 두고, 깨어났을 때 달라졌으면 취소한다. */
    fun generation(): Long = speechGeneration

    /** 새 음성 전사 조각·새 발화가 들어왔을 때 호출한다(보류 중이던 호출을 취소하게 만든다). */
    fun noteSpeechActivity() {
        speechGeneration++
    }

    /** 새 사용자 턴·재연결에서 호출 — 턴당 1회 제한을 푼다. */
    fun resetForNewTurn() {
        heldTurnId = -1L
        speechGeneration++
    }

    /**
     * 이 도구 호출을 보류할지 판정한다. 같은 턴에서 이미 한 번 보류했으면 false(두 번째 호출은 그대로 실행).
     */
    @Synchronized
    fun shouldHold(turnId: Long, utterance: String): Boolean {
        if (heldTurnId == turnId) return false
        if (!isLikelyIncomplete(utterance)) return false
        heldTurnId = turnId
        return true
    }

    companion object {
        /** 도구 호출 보류 시간(ms). 서버 VAD 의 900ms 보다 짧게 — 후속 음성이 오면 곧바로 취소된다. */
        const val HOLD_MS = 650L

        /** 이것만 있으면 문장이 끝나지 않은 접속어. */
        private val STANDALONE_INCOMPLETE: Set<String> = setOf(
            "그리고", "그래서", "근데", "그런데", "일단", "먼저", "잠깐", "잠깐만",
            "또", "그다음", "그 다음", "그다음에", "그냥", "아 그리고", "그러니까", "그럼", "그리고는", "그리고 나서", "다음에",
            "그리고 또", "아니", "아니고", "말고", "그리고 말고", "있잖아", "근데 말이야"
        )

        /** 이 어미로 끝나면 말이 이어질 가능성이 높다. */
        private val CONNECTIVE_SUFFIXES: List<String> = listOf(
            "는데", "은데", "인데", "니까", "으니까", "다가", "면서", "으면서", "으면", "려고", "하려고",
            "지만", "거든", "거나", "든가", "어서", "아서", "해서", "구요", "고요", "는데요", "인데요", "은데요", "면", "으려고"
        )

        /** "~면" 으로 끝나지만 명사인 말(용언 연결어미가 아님). */
        private val NON_VERB_MYEON: Set<String> = setOf(
            "화면", "장면", "측면", "단면", "후면", "전면", "표면", "안면", "이면", "뒷면", "앞면", "옆면", "문면"
        )

        /** 말끝에 붙는 연결 조사(목적지·수단) — 이 단어로 끝나면 대상만 말하고 동작을 안 했다. */
        private val CONNECTIVE_PARTICLES: List<String> = listOf(
            "에서", "으로", "에게", "한테", "까지", "부터", "처럼", "보다", "하고서", "로는", "을", "를", "이랑", "랑", "하고"
        )

        /** "-고" 로 끝나지만 문장이 완결된 말(명사·감탄). */
        private val NON_VERB_GO_ENDINGS: Set<String> = setOf(
            "광고", "신고", "최고", "창고", "보고", "참고", "재고", "사고", "번호", "그렇고", "이렇고", "저렇고", "아니고", "그리고"
        )

        /** 이 표현으로 끝나면 이미 완결된 문장이다(보류하지 않는다). */
        private val COMPLETE_EXCLUSIONS: List<String> = listOf(
            "고 싶어", "고 싶어요", "고 싶었어요", "고 싶습니다", "고 있어", "고 있어요", "고 계세요", "고 있음", "고 있습니다",
            "고 있잖아", "하고 싶어", "하고 싶어요", "볼래", "할래", "줄래", "줄래요", "해줘", "해 줘", "해주세요", "해 줘요"
        )

        /**
         * 확정 전사 [text] 가 아직 말이 끝나지 않은 것으로 보이는지 판정한다.
         * 예: "카톡 열어서" → true, "카톡 열어줘" → false, "일단" → true, "그리고요?" → false
         */
        fun isLikelyIncomplete(text: String): Boolean {
            val t = text.trim().trimEnd('.', ',', '!', '?', '~', '…', ' ')
            if (t.isEmpty()) return false
            val spaced = t.replace(Regex("\\s+"), " ").lowercase()
            if (spaced in STANDALONE_INCOMPLETE) return true
            for (ex in COMPLETE_EXCLUSIONS) {
                if (spaced.endsWith(ex)) return false
            }
            for (w in listOf("그리고", "그래서", "근데", "그런데", "일단", "그다음", "그 다음", "아 그리고", "그러니까")) {
                if (spaced == w || spaced.endsWith(" $w")) return true
            }
            val lastWord = spaced.split(' ').lastOrNull().orEmpty()
            if (lastWord.length < 2) return false
            if (lastWord.endsWith("면")) return lastWord !in NON_VERB_MYEON
            if (CONNECTIVE_SUFFIXES.any { lastWord.endsWith(it) }) return true
            if (lastWord.endsWith("고") && lastWord !in NON_VERB_GO_ENDINGS) return true
            if (lastWord.length >= 3 && CONNECTIVE_PARTICLES.any { lastWord.endsWith(it) }) return true
            return false
        }
    }
}
