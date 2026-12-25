package com.skyagent.app.live

/**
 * v1.2.9-test (code 66): 일반 완료 보고 클레임 가드 — 순수 Kotlin.
 *
 * 기존 `SendClaimGuard`(code 47, 전송 전용)를 일반화해 **모든 완료 단정 발화**를 검증 원장과 대조한다:
 *   "열었어요 / 눌렀어요 / 바꿨어요 / 껐어요 / 켰어요 / 검색했어요 / 입력했어요 / 다 했어요 / 완료했어요 / 보냈어요 …"
 *
 *  - 도구 응답의 `verification.result`(verified/unverified/failed)와 기존 신호(sent_verified·typed_not_sent)를
 *    [ToolSignal] 로 받아 종류별 증거 원장(records)에 기록한다.
 *  - 자막(outputTranscription) 조각에서 완료 단정을 찾았을 때, 그 종류의 증거가 VERIFIED 가 아니면
 *      · 첫 감지에서 오버레이 경고(shouldWarn=true)
 *      · 턴당 정확히 1회 + 쿨다운 4초로 짧은 사실 정정 문구(correctionText)를 돌려준다
 *  - 부정("안 열었어요")·의문("열었나요?")·불확실("열었는지 확인해볼게요")은 클레임으로 보지 않는다.
 *  - '다 했어요'는 이번에 VERIFIED 증거가 하나 이상 있고, 미확인·실패 상태가 하나도 없을 때만 통과한다.
 *  - 새 사용자 턴에서 경고·정정 횟수만 초기화하고, 증거 원장은 TTL(180초) 동안 유지한다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(CompletionClaimGuardTest)로 검증한다.
 */
class CompletionClaimGuard(
    private val correctionCooldownMs: Long = CORRECTION_COOLDOWN_MS,
    private val stateTtlMs: Long = STATE_TTL_MS
) {

    enum class ClaimKind { SEND, OPEN, TAP, TOGGLE, CHANGE, SEARCH, TYPE, BACK, HOME, SCROLL, DONE }

    enum class EvidenceState { NONE, VERIFIED, UNVERIFIED, FAILED, DRAFT_READY }

    /** 도구 응답에서 뽑아낸 신호. SkyForegroundService 가 toolResponse 를 보고 채운다. */
    data class ToolSignal(
        val tool: String,
        val verificationResult: String = "",
        val status: String = "",
        val submit: Boolean = false,
        val textVerified: Boolean? = null,
        val sentVerified: Boolean? = null,
        val sendChecked: Boolean = false,
        val toggleChanged: Boolean = false,
        val targetLabel: String = "",
        /** v1.2.9-test (code 67): 중간 탐색 tap/scroll 이 unverified 여도 화면·전경 변화가 관찰됐다. */
        val screenChanged: Boolean = false,
        val foregroundChanged: Boolean = false
    )

    data class Outcome(
        val unverifiedClaim: Boolean,
        val shouldWarn: Boolean,
        val correctionText: String?,
        val matched: String,
        val kind: ClaimKind? = null,
        val evidence: EvidenceState = EvidenceState.NONE
    )

    private data class Record(var state: EvidenceState, var atMs: Long, val seq: Long)

    private val records = HashMap<ClaimKind, Record>()
    private val accumulated: StringBuilder = StringBuilder()
    private var warnedThisTurn: Boolean = false
    private var correctedThisTurn: Boolean = false
    private var lastCorrectionAtMs: Long = Long.MIN_VALUE

    /** v1.2.9-test (code 66.2): 정정 주입 직후의 모델 응답 1턴은 가드를 음소거한다(자기 정정 재발화 루프 방지). */
    private var inCorrectionTurn: Boolean = false

    /**
     * v1.2.9-test (code 67): 이번 턴에 마지막으로 verified 근거가 들어온 시각(ms).
     * 그보다 **먼저** 들어온 중간 tap·toggle 등의 unverified 는 뒤이은 verified 로 목표가 달성된 것으로 보고 오탐 정정하지 않는다.
     */
    private var latestVerifiedSeq: Long = -1L
    /** 도구 신호 기록마다 단조 증가하는 시퀀스 — 같은 ms 안의 VERIFIED→UNVERIFIED 순서도 정확히 보존한다(Round 3). */
    private var recordSeq: Long = 0L

    /** v1.2.9-test (code 67): 화면·전경 변화가 관찰된 중간 tap/scroll 의 unverified — 음성 정정 대신 경고만. */
    private val softUnverified: HashSet<ClaimKind> = HashSet()

    /** 현재 종류별 증거 상태(테스트·진단용). */
    @Synchronized
    fun evidenceOf(kind: ClaimKind, nowMs: Long): EvidenceState {
        expire(nowMs)
        return records[kind]?.state ?: EvidenceState.NONE
    }

    /** 도구 응답 신호를 증거 원장에 반영한다. */
    @Synchronized
    fun onToolSignal(signal: ToolSignal, nowMs: Long) {
        // v1.2.9-test (code 66.3): 새 도구 응답(원장 갱신) 시 정정 턴 음소거를 즉시 해제한다.
        inCorrectionTurn = false
        val tool = canonical(signal.tool)
        val status = signal.status.trim().lowercase()
        val result = signal.verificationResult.trim().lowercase()
        val state: EvidenceState? = when (result) {
            "verified" -> EvidenceState.VERIFIED
            "unverified" -> EvidenceState.UNVERIFIED
            "failed" -> EvidenceState.FAILED
            else -> null
        }
        when (tool) {
            "open_app" -> if (state != null) put(ClaimKind.OPEN, state, nowMs)
            "tap", "tap_text", "tap_id" -> if (state != null) {
                put(ClaimKind.TAP, state, nowMs)
                if (state == EvidenceState.UNVERIFIED && (signal.screenChanged || signal.foregroundChanged)) {
                    softUnverified.add(ClaimKind.TAP)
                } else {
                    softUnverified.remove(ClaimKind.TAP)
                }
                if (state == EvidenceState.VERIFIED) {
                    if (signal.toggleChanged) {
                        put(ClaimKind.TOGGLE, EvidenceState.VERIFIED, nowMs)
                        put(ClaimKind.CHANGE, EvidenceState.VERIFIED, nowMs)
                    }
                    if (looksLikeSearchTarget(signal.targetLabel)) {
                        put(ClaimKind.SEARCH, EvidenceState.VERIFIED, nowMs)
                    }
                }
            }
            "input_text" -> if (status == "typed_not_sent") {
                if (signal.textVerified == true) {
                    put(ClaimKind.TYPE, EvidenceState.VERIFIED, nowMs)
                    put(ClaimKind.CHANGE, EvidenceState.VERIFIED, nowMs)
                } else if (signal.textVerified == false) {
                    put(ClaimKind.TYPE, EvidenceState.UNVERIFIED, nowMs)
                }
                put(ClaimKind.SEND, EvidenceState.DRAFT_READY, nowMs)
            }
            "scroll", "swipe" -> if (state != null) {
                put(ClaimKind.SCROLL, state, nowMs)
                if (state == EvidenceState.UNVERIFIED && (signal.screenChanged || signal.foregroundChanged)) {
                    softUnverified.add(ClaimKind.SCROLL)
                } else {
                    softUnverified.remove(ClaimKind.SCROLL)
                }
            }
            "press_back" -> if (state != null) put(ClaimKind.BACK, state, nowMs)
            "press_home" -> if (state != null) put(ClaimKind.HOME, state, nowMs)
        }
        // 전송/제출 경로: input_text(submit=true) 또는 전송 버튼을 탭한 경우(send_checked=true, typed_not_sent 제외)
        val isSendTap = (tool == "tap" || tool == "tap_text" || tool == "tap_id") && signal.sendChecked
        val isSendSubmit = (tool == "input_text" || tool == "send") &&
            status != "typed_not_sent" && (signal.submit || signal.sendChecked || tool == "send")
        if (isSendTap || isSendSubmit) {
            when {
                signal.sentVerified == true -> {
                    put(ClaimKind.SEND, EvidenceState.VERIFIED, nowMs)
                    put(ClaimKind.SEARCH, EvidenceState.VERIFIED, nowMs)
                }
                status == "typed_not_sent" -> put(ClaimKind.SEND, EvidenceState.DRAFT_READY, nowMs)
                state == EvidenceState.FAILED -> put(ClaimKind.SEND, EvidenceState.FAILED, nowMs)
                else -> put(ClaimKind.SEND, EvidenceState.UNVERIFIED, nowMs)
            }
        }
        if (state == EvidenceState.VERIFIED || signal.sentVerified == true || signal.textVerified == true) {
            // 기록이 새로 없는 verified 신호(input_text status=ok 등)도 있으므로 마커 시퀀스를 하나 소비한다.
            latestVerifiedSeq = ++recordSeq
        }
    }

    @Synchronized
    fun onModelTurnComplete() {
        accumulated.setLength(0)
        inCorrectionTurn = false
    }

    /** 새 사용자 턴: 누적 자막·경고/정정 횟수·턴 한정 보조 상태만 초기화한다. 증거 원장은 TTL 로만 만료되고, 쿨다운은 턴을 넘어 유지한다. */
    @Synchronized
    fun onNewUserTurn() {
        accumulated.setLength(0)
        warnedThisTurn = false
        correctedThisTurn = false
        inCorrectionTurn = false
        latestVerifiedSeq = -1L
        softUnverified.clear()
    }

    /** v1.2.9-test (code 66.2): 정정 주입 직후 호출 — 다음 모델 응답 1턴은 검사하지 않는다. */
    @Synchronized
    fun onCorrectionInjected() {
        inCorrectionTurn = true
        accumulated.setLength(0)
    }

    @Synchronized
    fun reset() {
        records.clear()
        onNewUserTurn()
    }

    /** v1.2.9-test (code 66.2): 자막 조각을 누적만 한다(turnComplete 시점에 [evaluateTurn] 으로 1회 판정). */
    @Synchronized
    fun append(delta: String) {
        if (delta.isNotEmpty()) accumulated.append(delta)
    }

    /**
     * v1.2.9-test (code 66.2): 완성된 턴 자막으로 한 번 판정한다(스트리밍 중간 조각 매칭 오탐 방지).
     * 정정 주입 직후의 모델 응답 1턴(inCorrectionTurn)은 음소거한다.
     */
    @Synchronized
    fun evaluateTurn(nowMs: Long, ko: Boolean): Outcome = evaluateInternal(nowMs, ko)

    /**
     * v1.2.9-test (code 66.3): 스트리밍 중 UI 경고 배지만 먼저 띄우는 검사(정정 문구·횟수는 소모하지 않음).
     *  - 바지인·interactionStatus 보류·필러 억제로 handleModelTurnComplete 가 늦거나 건너뛰여도
     *    경고 표시가 늦거나 누락되지 않게 한다. 음성 정정은 turnComplete 시점 evaluateTurn 1회만.
     */
    @Synchronized
    fun warnOnly(nowMs: Long): Outcome {
        if (inCorrectionTurn) return Outcome(false, false, null, "")
        expire(nowMs)
        val text = accumulated.toString()
        if (text.isBlank()) return Outcome(false, false, null, "")
        val claim = findUnsatisfiedClaim(text, nowMs) ?: return Outcome(false, false, null, "")
        val shouldWarn = !warnedThisTurn
        if (shouldWarn) warnedThisTurn = true
        return Outcome(
            unverifiedClaim = true,
            shouldWarn = shouldWarn,
            correctionText = null,
            matched = claim.matched,
            kind = claim.kind,
            evidence = records[claim.kind]?.state ?: EvidenceState.NONE
        )
    }

    /**
     * 자막 조각 하나를 검사한다(호출자는 받은 delta 를 그대로 넘긴다 — 누적은 가드가 한다).
     */
    @Synchronized
    fun inspect(delta: String, nowMs: Long, ko: Boolean): Outcome {
        if (delta.isNotEmpty()) accumulated.append(delta)
        return evaluateInternal(nowMs, ko)
    }

    private fun evaluateInternal(nowMs: Long, ko: Boolean): Outcome {
        if (inCorrectionTurn) return Outcome(false, false, null, "")
        expire(nowMs)
        val text = accumulated.toString()
        if (text.isBlank()) return Outcome(false, false, null, "")
        val claim = findUnsatisfiedClaim(text, nowMs) ?: return Outcome(false, false, null, "")
        val kind = claim.kind
        val matched = claim.matched
        val state = records[kind]?.state ?: EvidenceState.NONE
        val shouldWarn = !warnedThisTurn
        if (shouldWarn) warnedThisTurn = true
        var correction: String? = null
        // v1.2.9-test (code 67): 화면·전경 변화가 관찰된 중간 탐색 tap/scroll 은 음성 정정을 끼워 넣지 않고 경고 배지만.
        // Round 3: DONE("완료했어요")는 모든 unverified 가 soft 또는 뒤이은 verified 로 정리된 경우에도 음성 정정 없이 경고만.
        val allUnverifiedAreSoft = records.entries.all { (k, r) ->
            r.state != EvidenceState.UNVERIFIED || k in softUnverified ||
                (k in RELAXABLE_WHEN_TURN_VERIFIED && r.seq < latestVerifiedSeq)
        }
        val doneSoft = kind == ClaimKind.DONE && allUnverifiedAreSoft &&
            records.values.none { it.state == EvidenceState.FAILED }
        val soft = (state == EvidenceState.UNVERIFIED && kind in softUnverified &&
            (records[kind]?.seq ?: Long.MAX_VALUE) > latestVerifiedSeq) || doneSoft
        val cooldownOk = lastCorrectionAtMs == Long.MIN_VALUE || nowMs - lastCorrectionAtMs >= correctionCooldownMs
        if (!soft && !correctedThisTurn && cooldownOk) {
            correctedThisTurn = true
            lastCorrectionAtMs = nowMs
            correction = correctionText(kind, matched, state, ko)
        }
        return Outcome(
            unverifiedClaim = true,
            shouldWarn = shouldWarn,
            correctionText = correction,
            matched = matched,
            kind = kind,
            evidence = state
        )
    }

    private fun put(kind: ClaimKind, state: EvidenceState, nowMs: Long) {
        recordSeq += 1L
        records[kind] = Record(state, nowMs, recordSeq)
    }

    private fun expire(nowMs: Long) {
        val it = records.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value.atMs > stateTtlMs) it.remove()
        }
    }

    private fun isSatisfied(kind: ClaimKind, nowMs: Long): Boolean {
        if (kind == ClaimKind.DONE) return doneSatisfied()
        val state = records[kind]?.state ?: return false
        if (state == EvidenceState.VERIFIED) return true
        // v1.2.9-test (code 67): 이 unverified 보다 **나중에** 같은 턴의 verified 근거가 있으면 목표 달성으로 본다.
        //  (Round 3: atMs 대신 단조 시퀀스로 비교 — 같은 ms 안 VERIFIED→UNVERIFIED 순서를 뒤집지 않는다.)
        val rec = records[kind]
        if (state == EvidenceState.UNVERIFIED && kind in RELAXABLE_WHEN_TURN_VERIFIED &&
            rec != null && rec.seq < latestVerifiedSeq
        ) return true
        return false
    }

    private fun doneSatisfied(): Boolean {
        var hasVerified = false
        var hasBad = false
        for ((kind, rec) in records) {
            if (kind == ClaimKind.DONE) continue
            when (rec.state) {
                EvidenceState.VERIFIED -> hasVerified = true
                EvidenceState.UNVERIFIED -> {
                    if (kind in RELAXABLE_WHEN_TURN_VERIFIED && rec.seq < latestVerifiedSeq) continue
                    hasBad = true
                }
                // Round 3: typed_not_sent(DRAFT_READY)는 SEND 주장("보냈어요")에서는 막지만,
                //  입력만 시킨 작업의 "완료했어요" 주장을 해위 완료로 오탐하지 않는다.
                EvidenceState.DRAFT_READY -> {}
                EvidenceState.FAILED -> hasBad = true
                EvidenceState.NONE -> {}
            }
        }
        return hasVerified && !hasBad
    }

    private data class FoundClaim(val kind: ClaimKind, val matched: String, val start: Int)

    /** 텍스트에서 아직 검증되지 않은 첫 번째 완료 단정을 찾는다. 문맥상 통과한 클레임(이미 verified)은 건너뛴다. */
    private fun findUnsatisfiedClaim(text: String, nowMs: Long): FoundClaim? {
        val found = ArrayList<FoundClaim>()
        for (kind in CLAIM_ORDER) {
            for (p in patternsFor(kind)) {
                val m = p.find(text) ?: continue
                if (!isContextClaim(text, m.range.first, m.range.last + 1)) continue
                found.add(FoundClaim(kind, m.value.trim(), m.range.first))
            }
        }
        if (found.isEmpty()) return null
        found.sortBy { it.start }
        for (f in found) {
            if (!isSatisfied(f.kind, nowMs)) return f
        }
        return null
    }

    companion object {
        /** 정정 주입 최소 간격(ms). */
        const val CORRECTION_COOLDOWN_MS = 4_000L

        /** 증거 원장 유효 시간(ms). */
        const val STATE_TTL_MS = 180_000L

        /** 같은 턴의 다른 verified 근거가 있으면 unverified 오탐을 통과시키는 종류(전송·앱 열기는 제외). */
        private val RELAXABLE_WHEN_TURN_VERIFIED: Set<ClaimKind> = setOf(
            ClaimKind.TAP, ClaimKind.TOGGLE, ClaimKind.CHANGE, ClaimKind.BACK,
            ClaimKind.HOME, ClaimKind.SCROLL, ClaimKind.SEARCH, ClaimKind.TYPE
        )

        private val CLAIM_ORDER: List<ClaimKind> = listOf(
            ClaimKind.SEND, ClaimKind.SEARCH, ClaimKind.TYPE, ClaimKind.OPEN, ClaimKind.TAP,
            ClaimKind.TOGGLE, ClaimKind.CHANGE, ClaimKind.BACK, ClaimKind.HOME, ClaimKind.SCROLL, ClaimKind.DONE
        )

        /** 한국어 과거형 어미 — "열었는지"(미확정) 같은 형태를 피하려고 어미를 명시한다. */
        private const val KO_PAST = "(?:어|어요|어용|습니다|다|음|네|네요|고|는데요|는데|지만|거든요|지|지요|죠)"

        private fun ko(stems: List<String>): List<Regex> =
            stems.map { Regex(it + KO_PAST) }

        private fun en(words: List<String>): List<Regex> =
            words.map { Regex("\\b" + it + "\\b", RegexOption.IGNORE_CASE) }

        private val SEND_PATTERNS: List<Regex> = listOf(
            Regex("보냈"), Regex("전송했"), Regex("전송\\s*완료"), Regex("전송되었"), Regex("발송했"),
            Regex("발송\\s*완료"), Regex("보내드렸"), Regex("보내놨어"), Regex("보내버렸"), Regex("전송\\s*성공"),
            Regex("\\bsent\\b", RegexOption.IGNORE_CASE), Regex("\\bmessage sent\\b", RegexOption.IGNORE_CASE),
            Regex("\\bi sent\\b", RegexOption.IGNORE_CASE), Regex("\\bhas been sent\\b", RegexOption.IGNORE_CASE),
            Regex("\\bwas sent\\b", RegexOption.IGNORE_CASE), Regex("\\bsent it\\b", RegexOption.IGNORE_CASE),
            Regex("\\bdelivered\\b", RegexOption.IGNORE_CASE)
        )

        private val OPEN_PATTERNS: List<Regex> =
            ko(listOf("열었", "열어놨어", "열어뒀", "오픈했", "실행했")) +
                en(listOf("opened", "launched", "started it"))

        private val TAP_PATTERNS: List<Regex> =
            ko(listOf("눌렀", "클릭했", "탭했", "선택했")) +
                en(listOf("tapped", "clicked", "pressed it"))

        private val TOGGLE_PATTERNS: List<Regex> =
            ko(listOf("켰", "껐", "켜놨어", "꺼놨어", "켜뒀", "꺼뒀", "토글했", "설정했", "변경했", "바꿨어", "바꿨")) +
                en(listOf("turned on", "turned off", "switched on", "switched off", "toggled", "enabled", "disabled"))

        private val CHANGE_PATTERNS: List<Regex> =
            ko(listOf("바꿨어", "바꿨", "변경했", "설정했", "수정했", "고쳤")) +
                en(listOf("changed", "updated", "edited", "set it to"))

        private val SEARCH_PATTERNS: List<Regex> =
            ko(listOf("검색했", "찾았", "찾아봤", "조회했")) +
                en(listOf("searched", "looked it up", "found it"))

        private val TYPE_PATTERNS: List<Regex> =
            ko(listOf("입력했", "적었", "썼어", "타이핑했")) +
                en(listOf("typed", "entered", "wrote it"))

        private val BACK_PATTERNS: List<Regex> =
            ko(listOf("뒤로\\s*갔", "돌아갔", "나갔", "닫았")) +
                en(listOf("went back", "navigated back", "closed it"))

        private val HOME_PATTERNS: List<Regex> =
            ko(listOf("홈으로\\s*갔", "홈\\s*화면으로\\s*갔", "홈에\\s*갔")) +
                en(listOf("went home", "pressed home"))

        private val SCROLL_PATTERNS: List<Regex> =
            ko(listOf("스크롤했", "스크롤\\s*완료", "스크롤해서", "스와이프했", "내려봤", "올려봤")) +
                en(listOf("scrolled", "swiped"))

        private val DONE_PATTERNS: List<Regex> =
            ko(listOf("다\\s*했", "다\\s*됐", "모두\\s*했", "전부\\s*했", "완료했", "완료됐", "끝냈", "끝났", "마쳤", "해냈", "처리했")) +
                en(listOf("all done", "all set", "finished", "completed", "done"))

        private fun patternsFor(kind: ClaimKind): List<Regex> = when (kind) {
            ClaimKind.SEND -> SEND_PATTERNS
            ClaimKind.OPEN -> OPEN_PATTERNS
            ClaimKind.TAP -> TAP_PATTERNS
            ClaimKind.TOGGLE -> TOGGLE_PATTERNS
            ClaimKind.CHANGE -> CHANGE_PATTERNS
            ClaimKind.SEARCH -> SEARCH_PATTERNS
            ClaimKind.TYPE -> TYPE_PATTERNS
            ClaimKind.BACK -> BACK_PATTERNS
            ClaimKind.HOME -> HOME_PATTERNS
            ClaimKind.SCROLL -> SCROLL_PATTERNS
            ClaimKind.DONE -> DONE_PATTERNS
        }

        /** 문맥 검사 — 부정·의문·불확실·역접·관형/조건 표현이면 클레임이 아니다. */
        internal fun isContextClaim(text: String, start: Int, end: Int): Boolean {
            val lower = text.lowercase()
            val from = (start - NEGATION_LOOKBEHIND).coerceAtLeast(0)
            // v1.2.9-test (code 66.3): 문장 구두점에서 앞쪽 탐색 창을 끊는다("아까 실패했어요. 열었어요"에서 앞 문장의 "실패"가 새 문장을 면제하지 않게).
            val prefix = lower.substring(from, start)
                .substringAfterLast('.').substringAfterLast('?').substringAfterLast('!')
                .substringAfterLast('\n').substringAfterLast('。')
            if (NEGATION_PREFIXES.any { it in prefix }) return false
            val afterRaw = text.substring(end).trimStart()
            val after = afterRaw.take(8).lowercase()
            if (after.startsWith("?") || after.startsWith("까") || after.startsWith("나요") ||
                after.startsWith("니") || after.startsWith("냐") || after.startsWith("을까")
            ) return false
            // "열었는지 확인해볼게요" 같은 미확정 표현
            if (after.startsWith("는지") || after.startsWith("는가") || after.startsWith("던지")) return false
            // v1.2.9-test (code 66.2): 관형·조건 어미("열었던", "검색했을 때", "했으면") 제외
            if (after.startsWith("던") || after.startsWith("을 때") || after.startsWith("을때") || after.startsWith("으면")) return false
            // v1.2.9-test (code 66.2/66.3): 후치 부정·역접·실패 보고("눌렀는데 반응이 없어요", "바꿨지만 그대로예요") 제외.
            //  뒤쪽 탐색 창도 문장 구두점에서 끊어("보냈어요. 다른 건 없나요?"는 클레임 유지) 다음 문장의 "없"에 면제되지 않게 한다.
            val afterWide = afterRaw.take(16).lowercase()
                .takeWhile { it != '.' && it != '?' && it != '!' && it != '\n' && it != '。' }
            if (POST_NEGATION_MARKERS.any { it in afterWide }) return false
            return true
        }

        private val POST_NEGATION_MARKERS: List<String> = listOf(
            "는데", "지만", "으나", "그대로", "실패", "없", "잘못", "아니", "안 ", "못 "
        )

        private val NEGATION_PREFIXES: List<String> = listOf(
            "안 ", "안보냈", "안보", "안열", "안바", "안켰", "안눌", "안했", "안됐",
            "못 ", "못보냈", "못보", "못했", "않", "아직 ", "아니", "not ", "n't ", "no ", "never ",
            "haven't", "hasn't", "didn't", "did not", "cannot", "can't", "unable"
        )

        private const val NEGATION_LOOKBEHIND = 16

        private fun canonical(raw: String): String = when (raw.trim().lowercase()) {
            "click_text" -> "tap_text"
            "back" -> "press_back"
            "home" -> "press_home"
            "type_text" -> "input_text"
            else -> raw.trim().lowercase()
        }

        private fun looksLikeSearchTarget(label: String): Boolean {
            val l = label.lowercase()
            if (l.isBlank()) return false
            return listOf("검색", "search", "찾기", "돋보기", "query", "magnif").any { it in l }
        }

        /** 오버레이/상태에 보여 줄 짧은 경고 문구. */
        fun warningText(kind: ClaimKind?, ko: Boolean): String = when (kind) {
            ClaimKind.SEND ->
                if (ko) "전송 미확인 — 실제 전송 여부 확인 필요" else "Send not verified"
            else ->
                if (ko) "완료 미확인 — 실제 결과 확인 필요" else "Completion not verified"
        }

        /** `sendClientContent` 로 주입할 짧은 사실 정정 문구. 대괄호 태그 없이 자연어로 쓴다(낭독 방지). */
        fun correctionText(kind: ClaimKind, matched: String, state: EvidenceState, ko: Boolean): String {
            val safe = matched.replace("\"", "").replace("\n", " ").take(24)
            val resultWord = if (state == EvidenceState.FAILED) "failed" else "unverified"
            return if (ko) {
                val sendNote = if (kind == ClaimKind.SEND) ", sent_verified=false" else ""
                "시스템 확인 결과, 방금 \"$safe\"라고 말했지만 실제 화면에서 확인된 증거가 없습니다" +
                    "(verification.result=$resultWord$sendNote). " +
                    "최신 화면과 ui_elements·verification.evidence를 확인하기 전에는 완료했다고 말하지 마세요. " +
                    "화면에서 결과가 확인되면 짧게 보고하고, 아니면 아직 안 됐다고 정직하게 말하거나 다음 동작을 이어가세요."
            } else {
                val sendNote = if (kind == ClaimKind.SEND) ", sent_verified=false" else ""
                "System check: you just claimed \"$safe\" but there is no verified evidence on the latest screen " +
                    "(verification.result=$resultWord$sendNote). Do not say it is done until you confirm it on " +
                    "the latest screen, ui_elements and verification.evidence. If confirmed, report briefly; " +
                    "otherwise say honestly it is not done yet or do the next needed step."
            }
        }
    }
}
