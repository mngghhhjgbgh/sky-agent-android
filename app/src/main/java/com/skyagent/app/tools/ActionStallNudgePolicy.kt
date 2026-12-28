package com.skyagent.app.tools

/**
 * v1.2.9-test (code 71): "예고만 하고 멈춘 턴"(Intent-Only Stall) 전용 1회 넛지 정책 — 순수 Kotlin.
 *
 * v1.2.10 (code 73): **다단계 중간 멈춤(Unfinished-Work Stall)** 대응 확장.
 *  - code 71 규칙은 `toolCall == 0회`인 턴만 봤다. 그래서 한 발화에 여러 일을 시킨 뒤
 *    1~2단계를 수행하고 말로만 마무리하거나(예: "이제 다음 거 할게요…" 후 턴 종료) 배치가
 *    일시정지(paused_*)된 채 턴이 끝나면 아무도 이어서 진행시키지 않아 사용자 눈에는 "중간에 멈춤"이 됐다.
 *  - 이제 두 갈래로 판정한다.
 *    A) Intent-Only Stall(기존): toolCall 0회 + 예고 표지 + 질문/미발견 아님 → 턴당 1회.
 *    B) Unfinished-Work Stall(신규): toolCall ≥1회여도 ① 체크리스트에 남은 단계가 있거나
 *       (일시정지된 execute_actions), ② 여러 일 요청(multiTaskTurn)인데 턴이 끝났고 출력에
 *       이어가기·예고 표지("이제/다음으로/할게요…")가 있으며 최종 완료·질문·미발견 표지가 없을 때
 *       "남은 단계가 있으니 말 없이 다음 도구를 호출하라"는 숨은 clientContent 넛지를 보낸다.
 *       (v1.2.10 Gemini Round 2 P1-2: 빈 자막만으로 깨우지 않는다 — 단발 요청 오발동 방지. 사용자 바지인
 *        턴·서버 IN_PROGRESS·모델 생성 중에도 절대 발동하지 않는다.)
 *    - B 는 턴당 최대 [MAX_NUDGES_PER_TURN]회까지(다단계에서 한 번 깨워도 또 멈추는 경우가 있어 1회 제한을 풀었다).
 *    - CompletionClaimGuard 정정이 발행된 턴·확인/승인 대기(AWAITING_*)·관찰 전용·질문/미발견/최종보고 표지에서는 절대 발동하지 않는다.
 *  - 넛지 문구는 대괄호 태그 없는 영문 자연어(낭독 금지·EN 한글 0자).
 */
class ActionStallNudgePolicy(private val maxNudgesPerTurn: Int = MAX_NUDGES_PER_TURN) {

    data class Input(
        val actionRequestTurn: Boolean,
        val observeOnly: Boolean = false,
        val goalStatus: String = "",
        val toolCallsThisTurn: Int = 0,
        val claimCorrectionIssuedThisTurn: Boolean = false,
        val outputTranscript: String = "",
        /** v1.2.10 (code 73): TaskChecklist 에 아직 끝나지 않은 단계(대기·진행·일시정지)가 남아 있는가. */
        val unfinishedWork: Boolean = false,
        /** v1.2.10 (code 73): 이번 사용자 발화가 여러 일(순차 연결어·여러 동작)을 한 번에 요청했는가. */
        val multiTaskTurn: Boolean = false,
        /** v1.2.10 (code 73): 이번 턴에 사용자 바지인·수동 정지가 있었다(그 뒤 빈 자막 종료에 넛지 금지 — Gemini R2 P1-2). */
        val userInterrupted: Boolean = false,
        /** v1.2.10-test (code 76): 마지막 도구 호출 이후 모델이 오디오를 냈는가(빈 전사 + 오디오 → 질문·보고 중일 수 있어 넛지 금지). */
        val modelSpokeAudioSinceLastTool: Boolean = false
    )

    data class Decision(val text: String, val kind: String)

    /** v1.2.9-test (code 71): Intent-Only(예고만 하고 도구 0회) 넛지를 이미 보냈는가 — 턴당 1회 하드 락. */
    var sentThisTurn: Boolean = false
        private set

    /** v1.2.10 (code 73): 이번 사용자 턴에서 보낸 넛지 총 횟수(두 갈래 합산, 상한 [maxNudgesPerTurn]). */
    var nudgesSentThisTurn: Int = 0
        private set

    /** v1.2.10 (code 73): 마지막 넛지를 보낸 시점의 이번 턴 도구 호출 수 — 이후 홈 진전(도구 호출)이 없으면 다시 넛지하지 않는다. */
    private var lastNudgeToolCalls: Int = -1

    /** decide() 가 마지막으로 판정한 입력의 도구 호출 수( markSent 기본값용). */
    private var lastDecidedToolCalls: Int = -1

    fun onNewUserTurn() {
        sentThisTurn = false
        nudgesSentThisTurn = 0
        lastNudgeToolCalls = -1
        lastDecidedToolCalls = -1
    }

    fun reset() {
        sentThisTurn = false
        nudgesSentThisTurn = 0
        lastNudgeToolCalls = -1
        lastDecidedToolCalls = -1
    }

    /**
     * 지금 넛지를 보내야 하는지 판정한다. 보내야 하면 문구·종류를 돌려주고, 아니면 null.
     * 호출자는 실제 전송에 성공한 뒤 [markSent] 를 부른다.
     */
    fun decide(input: Input): Decision? {
        if (!input.actionRequestTurn || input.observeOnly) return null
        // v1.2.10 (code 73): 사용자 바지인·수동 정지 직후의 턴 종료에는 절대 넛지하지 않는다.
        if (input.userInterrupted) return null
        val st = input.goalStatus.trim().uppercase()
        if (st == "AWAITING_CLARIFY" || st == "AWAITING_CONFIRM") return null
        // v1.2.10-test (code 76): 진행 중인 작업이 없으면(IDLE — 완료·취소·비동작 턴) 넛지하지 않는다.
        if (st == "IDLE") return null
        if (input.claimCorrectionIssuedThisTurn) return null
        val text = input.outputTranscript.trim()
        // v1.2.10-test (code 76): 모델이 오디오를 냈는데 전사가 아직 비어 있으면(질문·완료 보고가 늦게 전사되는 중일 수 있다)
        //  넛지 금지 — 사용자가 말하지 않았는데 다음 도구를 강제로 호출시키지 않는다.
        //  오디오 없이 전사만 빈 "침묵 정지"는 아래 Mode B(unfinishedWork + EXECUTING)에서만 종전처럼 깨운다(code 73 자산 보존).
        if (text.isEmpty() && input.modelSpokeAudioSinceLastTool) return null
        if (hasQuestionMarker(text)) return null
        if (hasUnavailableMarker(text)) return null
        if (nudgesSentThisTurn >= maxNudgesPerTurn) return null
        // v1.2.10 (code 73): 넛지 뒤에 도구 호출이 한 번도 없이 또 턴이 끝났으면(연속 무도구) 잔소리 루프 방지 — 중단.
        //  넛지 뒤에 새 도구 호출이 있었다면(진전) 다음 체크포인트에서 다시 깨울 수 있다.
        if (nudgesSentThisTurn > 0 && input.toolCallsThisTurn <= lastNudgeToolCalls) return null
        lastDecidedToolCalls = input.toolCallsThisTurn

        // A) Intent-Only Stall — toolCall 0회 + 예고 표지 (턴당 1회)
        if (input.toolCallsThisTurn <= 0) {
            if (sentThisTurn) return null
            if (text.isEmpty()) return null
            if (!hasStallPreambleMarker(text)) return null
            return Decision(NUDGE_TEXT, KIND_INTENT_ONLY)
        }

        // B) Unfinished-Work Stall — 도구는 호출했지만 남은 일이 있는데 턴이 끝남
        if (hasFinalReportMarker(text)) return null
        if (input.unfinishedWork) {
            // 남은 단계가 체크리스트에 있다 — 일시정지 응답 뒤 침묵 종료 등도 깨운다(빈 자막은 멀티태스크 추측으로 깨우지 않음).
            return Decision(UNFINISHED_NUDGE_TEXT, KIND_UNFINISHED_WORK)
        }
        // v1.2.10 (code 73) Gemini R2 P1-2: 빈 자막 멀티태스크 오탐 제거 — 명시적 예고/이어가기 표지가 있을 때만.
        if (input.multiTaskTurn && (hasStallPreambleMarker(text) || hasContinuationMarker(text))) {
            return Decision(UNFINISHED_NUDGE_TEXT, KIND_UNFINISHED_WORK)
        }
        return null
    }

    /** 기존 호환: 넛지 대상이면 true. */
    fun shouldNudge(input: Input): Boolean = decide(input) != null

    /** 실제로 넛지를 주입했을 때 호출한다(Intent-Only 락 + 총 횟수 증가 + 무도구 연속 캡 기준 갱신). */
    fun markSent(kind: String = KIND_INTENT_ONLY, toolCallsAtNudge: Int = lastDecidedToolCalls) {
        if (kind == KIND_INTENT_ONLY) sentThisTurn = true
        nudgesSentThisTurn += 1
        lastNudgeToolCalls = toolCallsAtNudge
    }

    /** v1.2.9-test (code 71) 호환 오버로드. */
    fun markSent() = markSent(KIND_INTENT_ONLY)

    companion object {
        /** `sendClientContent` 로 보낼 1회 넛지(대괄호 태그 없이 자연어 — 낭독 방지). */
        const val NUDGE_TEXT =
            "You only spoke without calling any tool. Do not speak; call the required tool immediately now."

        /** v1.2.10 (code 73): 남은 단계가 있는데 턴을 끝낸 경우의 넛지. */
        const val UNFINISHED_NUDGE_TEXT =
            "The user's request is not finished yet — steps are still remaining. Do not speak; call the next required tool now and continue until the whole request is done."

        const val KIND_INTENT_ONLY = "intent_only"
        const val KIND_UNFINISHED_WORK = "unfinished_work"

        /** v1.2.10 (code 73): 다단계 작업에서 한 턴에 허용하는 총 넛지 횟수. */
        const val MAX_NUDGES_PER_TURN = 3

        private val UNAVAILABLE_MARKERS_KO: List<String> = listOf(
            "이미 ", "이미", "없어요", "없어", "없네", "못 찾", "못찾", "안 보여", "안보여", "불가능", "할 수 없", "할수 없", "안 돼", "안돼", "실패"
        )
        private val UNAVAILABLE_MARKERS_EN: List<String> = listOf(
            "already", "cannot", "can't find", "cant find", "unable", "not found", "failed", "isn't here", "not here"
        )

        private val STALL_MARKERS_KO: List<String> = listOf(
            "할게요", "하겠습니다", "하겠어요", "드릴게요", "볼게요", "눌러볼", "열어볼", "찾아볼", "해볼게", "잠시만", "잠깐만",
            "열게요", "보낼게요", "할 거예요", "할거예요", "할 건데요",
            // v1.2.10 (code 74): 사진·촬영 예고("사진 찍을게요")도 예고-멈춤으로 잡는다.
            "찍을게요", "촬영할게요"
        )
        private val STALL_MARKERS_EN: List<String> = listOf(
            "i'll", "i will", "let me", "going to", "one moment", "just a moment", "hold on"
        )

        /** v1.2.10 (code 73): "이제 다음 단계로" 뉘앙스 — 멀티태스크 중간 중단 감지용. */
        private val CONTINUATION_MARKERS_KO: List<String> = listOf(
            "다음으로", "그다음", "그 다음", "다음은", "이제", "이어서", "계속해서", "그리고 나서", "그리고나서", "다음 단계"
        )
        private val CONTINUATION_MARKERS_EN: List<String> = listOf(
            "next,", "next step", "next i", "then i", "after that", "now i", "now let", "moving on", "next up"
        )

        /** v1.2.10 (code 73): 최종 완료 보고로 보이는 표현 — 남은 일이 있어도 이 말 뒤엔 넛지를 보내지 않는다(허위 완료는 CompletionClaimGuard 담당). */
        private val FINAL_REPORT_MARKERS_KO: List<String> = listOf(
            "다 됐", "다됐", "모두 완료", "모두 했", "모두했", "다 했어", "다했어", "끝났", "완료했", "전부 했", "전부했", "작업 완료", "요청 완료"
        )
        private val FINAL_REPORT_MARKERS_EN: List<String> = listOf(
            "all done", "all finished", "is done", "are done", "completed", "finished", "task complete"
        )

        /** v1.2.10 (code 73): 한 발화에 여러 일을 시켰다고 볼 수 있는 순차·병렬 연결 표지. */
        private val MULTITASK_MARKERS: List<String> = listOf(
            "그리고", "그다음", "그 다음", "하고 나서", "하고나서", "하고서", "또 ", "먼저", "다음에", "이따", "후에",
            "하고 ", "해서", "갔다가", "and then", "after that", "also ", "first ", "then "
        )

        /** v1.2.10 (code 73): 한국어 연결어미("열고 ", "검색하며 ")로 두 가지 일을 이은 발화. */
        private val MULTITASK_CONNECTIVE_REGEX = Regex("[가-힣](고|며)\\s")

        /**
         * v1.2.10-test (code 75): 질문 표지는 [QuestionMarkerPolicy] 단일 진실원천을 쓴다.
         * 기존 code 71 표지 + 구두점 없는 딜레마 질문의 닫힌 질문구("골라 주세요"·"어떤 걸로" 등)를
         * 함께 인정해, 질문 턴에 stall 넛지가 덮어쓰지 않게 한다.
         */
        fun hasQuestionMarker(text: String): Boolean = QuestionMarkerPolicy.hasQuestionMarker(text)

        fun hasUnavailableMarker(text: String): Boolean {
            if (UNAVAILABLE_MARKERS_KO.any { text.contains(it) }) return true
            val lower = text.lowercase()
            return UNAVAILABLE_MARKERS_EN.any { lower.contains(it) }
        }

        fun hasStallPreambleMarker(text: String): Boolean {
            if (STALL_MARKERS_KO.any { text.contains(it) }) return true
            val lower = text.lowercase()
            return STALL_MARKERS_EN.any { lower.contains(it) }
        }

        fun hasContinuationMarker(text: String): Boolean {
            if (CONTINUATION_MARKERS_KO.any { text.contains(it) }) return true
            val lower = text.lowercase()
            return CONTINUATION_MARKERS_EN.any { lower.contains(it) }
        }

        fun hasFinalReportMarker(text: String): Boolean {
            if (FINAL_REPORT_MARKERS_KO.any { text.contains(it) }) return true
            val lower = text.lowercase()
            return FINAL_REPORT_MARKERS_EN.any { lower.contains(it) }
        }

        /** v1.2.10 (code 73): 사용자 발화가 여러 일을 한 번에 요청한 멀티태스크인가(보수적 표지 기반). */
        fun isMultiTaskUtterance(text: String): Boolean {
            // v1.2.10 (code 73): 인용구 내부("도착했고 곧 갈게")의 연결어미는 제외한다(Gemini R2 P1-2).
            val unquoted = stripQuotedSegments(text).trim()
            val lower = unquoted.lowercase()
            if (lower.isEmpty()) return false
            if (MULTITASK_MARKERS.any { lower.contains(it) }) return true
            return MULTITASK_CONNECTIVE_REGEX.containsMatchIn(unquoted)
        }

        /** v1.2.10 (code 73): 따옴표로 인용한 발화 내용을 제거한다(보낼 메시지 속 연결어미 오탐 방지). */
        fun stripQuotedSegments(text: String): String {
            if (text.isEmpty()) return text
            val sb = StringBuilder(text.length)
            var quote: Char = '\u0000'
            for (c in text) {
                val isOpen = quote == '\u0000' && (c == '\'' || c == '"' || c == '\u2018' || c == '\u201C' || c == '\u300C' || c == '\u300E')
                if (isOpen) {
                    quote = c
                    sb.append(' ')
                    continue
                }
                if (quote != '\u0000') {
                    val matchesClose = when (quote) {
                        '\'' -> c == '\''
                        '"' -> c == '"'
                        '\u2018' -> c == '\u2019' || c == '\''
                        '\u201C' -> c == '\u201D' || c == '"'
                        '\u300C' -> c == '\u300D'
                        '\u300E' -> c == '\u300F'
                        else -> false
                    }
                    if (matchesClose) {
                        quote = '\u0000'
                    }
                    sb.append(' ')
                    continue
                }
                sb.append(c)
            }
            return sb.toString()
        }
    }
}
