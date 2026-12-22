package com.skyagent.app.live

/**
 * v1.2.6 (code 47): 자막(outputAudioTranscription) 전송 완료 클레임 경보·1회 정정 가드 — 순수 Kotlin.
 *
 * 증상 ①("전송 안 했는데 전송했다 함")의 2차 보정:
 *  - 클라이언트가 정직한 `sent_verified=false` 신호를 주더라도 모델이 자막에서 "보냈어요!"라고 말하는
 *    잔여 허위 발화를 코드가 받쳐 준다.
 *  - 상태가 `DRAFT_READY`(입력만 됨) 또는 `SEND_UNCERTAIN`(전송 미확인)이고 자막에 완료 단정 표현
 *    ("보냈", "전송했", "전송 완료", "발송했", "sent", "message sent" …)이 나오면:
 *      ① [Outcome.shouldWarn] = true → 서비스가 오버레이/상태에 짧은 경고 표시
 *      ② 턴당 정확히 1회만 [Outcome.correctionText] 를 돌려줘 `send_client_content` 로 짧은 사실 정정 주입
 *         (무한 루프·중복 발화 방지: correctedThisTurn + cooldownMs 이중 가드)
 *  - 부정 표현("안 보냈", "못 보냈", "not sent", "haven't sent" …)은 클레임으로 보지 않는다.
 *  - 새 사용자 턴([onNewUserTurn])에서만 상태와 정정 횟수를 초기화한다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(SendClaimGuardTest)에서 가짜 시계로 검증한다.
 */
class SendClaimGuard(
    private val correctionCooldownMs: Long = CORRECTION_COOLDOWN_MS,
    private val stateTtlMs: Long = STATE_TTL_MS
) {

    enum class SendState { IDLE, DRAFT_READY, SEND_UNCERTAIN, SENT_VERIFIED }

    data class Outcome(
        val unverifiedClaim: Boolean,
        val shouldWarn: Boolean,
        val correctionText: String?,
        val matched: String,
        val state: SendState
    )

    private var state: SendState = SendState.IDLE
    private var stateAtMs: Long = 0L
    private var accumulated: StringBuilder = StringBuilder()
    private var warnedThisTurn: Boolean = false
    private var correctedThisTurn: Boolean = false
    private var lastCorrectionAtMs: Long = Long.MIN_VALUE

    @Synchronized
    fun currentState(nowMs: Long): SendState {
        expireIfStale(nowMs)
        return state
    }

    /** input_text(submit=false) — 입력만 된 초안이 있다. */
    @Synchronized
    fun onDraftTyped(nowMs: Long) {
        state = SendState.DRAFT_READY
        stateAtMs = nowMs
    }

    /** 전송 시도 결과 — verified=true 면 SENT_VERIFIED, 아니면 SEND_UNCERTAIN. */
    @Synchronized
    fun onSendAttempt(verified: Boolean, nowMs: Long) {
        state = if (verified) SendState.SENT_VERIFIED else SendState.SEND_UNCERTAIN
        stateAtMs = nowMs
        if (verified) {
            // 확인된 전송은 경고 대상이 아니다.
            warnedThisTurn = false
        }
    }

    /** 모델 턴(응답 세그먼트)이 끝나면 누적 자막만 비운다. 상태·정정 횟수는 유지. */
    @Synchronized
    fun onModelTurnComplete() {
        accumulated = StringBuilder()
    }

    /** 새 사용자 턴 시작 — 상태·누적 자막·정정 횟수를 모두 초기화한다. */
    @Synchronized
    fun onNewUserTurn() {
        state = SendState.IDLE
        stateAtMs = 0L
        accumulated = StringBuilder()
        warnedThisTurn = false
        correctedThisTurn = false
        lastCorrectionAtMs = Long.MIN_VALUE
    }

    private fun expireIfStale(nowMs: Long) {
        if (state != SendState.IDLE && stateAtMs > 0L && nowMs - stateAtMs > stateTtlMs) {
            state = SendState.IDLE
        }
    }

    /**
     * 자막 조각 하나를 검사한다. 호출자는 받은 delta 를 그대로 넘긴다(누적은 가드가 한다).
     * @param ko true 면 한국어 경고·정정 문구, false 면 영어.
     */
    @Synchronized
    fun inspect(delta: String, nowMs: Long, ko: Boolean): Outcome {
        if (delta.isNotEmpty()) accumulated.append(delta)
        expireIfStale(nowMs)
        val unverified = state == SendState.DRAFT_READY || state == SendState.SEND_UNCERTAIN
        if (!unverified) {
            return Outcome(false, false, null, "", state)
        }
        val matched = findClaim(accumulated.toString()) ?: return Outcome(false, false, null, "", state)
        val shouldWarn = !warnedThisTurn
        if (shouldWarn) warnedThisTurn = true
        var correction: String? = null
        val cooldownOk = lastCorrectionAtMs == Long.MIN_VALUE || nowMs - lastCorrectionAtMs >= correctionCooldownMs
        if (!correctedThisTurn && cooldownOk) {
            correctedThisTurn = true
            lastCorrectionAtMs = nowMs
            correction = correctionText(ko)
        }
        return Outcome(true, shouldWarn, correction, matched, state)
    }

    companion object {
        /** 정정 주입 최소 간격(ms). */
        const val CORRECTION_COOLDOWN_MS = 4_000L

        /** 전송 상태 기억 유효 시간(ms) — 이보다 오래되면 경고 대상에서 빠진다. */
        const val STATE_TTL_MS = 180_000L

        private val CLAIM_PATTERNS: List<Regex> = listOf(
            Regex("보냈"),
            Regex("전송했"),
            Regex("전송\\s*완료"),
            Regex("전송되었"),
            Regex("발송했"),
            Regex("발송\\s*완료"),
            Regex("보내드렸"),
            Regex("보내놨어"),
            Regex("보내버렸"),
            Regex("전송\\s*성공"),
            Regex("\\bsent\\b", RegexOption.IGNORE_CASE),
            Regex("\\bmessage sent\\b", RegexOption.IGNORE_CASE),
            Regex("\\bi sent\\b", RegexOption.IGNORE_CASE),
            Regex("\\bhas been sent\\b", RegexOption.IGNORE_CASE),
            Regex("\\bwas sent\\b", RegexOption.IGNORE_CASE),
            Regex("\\bsent it\\b", RegexOption.IGNORE_CASE),
            Regex("\\bdelivered\\b", RegexOption.IGNORE_CASE)
        )

        private val NEGATION_PREFIXES: List<String> = listOf(
            "안 ", "안보냈", "못 ", "못보냈", "못했", "않", "아직 ", "아니", "not ", "n't ", "no ", "never ",
            "haven't", "hasn't", "didn't", "did not", "cannot", "can't", "unable"
        )

        private const val NEGATION_LOOKBEHIND = 16

        /** 자막(누적 포함)에 "보냈다" 완료 단정 표현이 있는지 — 앞에 부정어가 있으면 무시한다. */
        fun findClaim(text: String): String? {
            if (text.isBlank()) return null
            val lower = text.lowercase()
            for (p in CLAIM_PATTERNS) {
                val m = p.find(text) ?: continue
                val start = m.range.first
                val from = (start - NEGATION_LOOKBEHIND).coerceAtLeast(0)
                val prefix = lower.substring(from, start)
                if (NEGATION_PREFIXES.any { it in prefix }) continue
                return m.value
            }
            return null
        }

        /** 오버레이/상태에 보여 줄 짧은 경고 문구. */
        fun warningText(ko: Boolean): String =
            if (ko) "전송 미확인 — 실제 전송 여부 확인 필요" else "Send not verified"

        /** `send_client_content` 로 주입할 짧은 사실 정정 문구. */
        fun correctionText(ko: Boolean): String =
            if (ko) {
                "[시스템 확인] 아직 전송이 확인되지 않았습니다(sent_verified=false). " +
                    "최신 화면과 ui_elements로 실제 전송 여부를 확인하기 전에는 보냈다고 말하지 마세요. " +
                    "입력창에 글이 남아 있으면 action_buttons의 전송 버튼을 tap/tap_id로 누르고, " +
                    "그래도 확인되지 않으면 아직 전송되지 않았다고 사용자에게 정직하게 말하세요."
            } else {
                "[System check] The send has NOT been verified yet (sent_verified=false). " +
                    "Do not tell the user it was sent until you confirm it on the latest screen/ui_elements. " +
                    "If the text is still in the input field, tap the Send button from action_buttons with tap/tap_id; " +
                    "if it still cannot be confirmed, tell the user plainly that it has not been sent yet."
            }
    }
}
