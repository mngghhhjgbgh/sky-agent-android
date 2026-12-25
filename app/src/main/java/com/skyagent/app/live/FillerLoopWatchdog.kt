package com.skyagent.app.live

/**
 * v1.2.9-test (code 65): 모델 자기 대기 멘트(필러) 무한 루프 감지 워치독 — 순수 Kotlin.
 *
 * 왜 필요한가(실기기 제보, 2026-12-25):
 *  - 마이크를 음소거한 상태에서 채팅으로 "인스타"를 보냈는데 인스타는 열리지 않고, 응답 자막이
 *    `네... 잠시만요... 어... 그래요... 음... 잠시만요... 어... 네... 잠시만요... 어... 알겠어요...` 처럼
 *    짧은 맞장구·대기 멘트만 무한 반복됐다. (EchoGate 무관 — 오디오 업링크 0프레임)
 *  - 2026-12 gemini-4-live 무료 키에서 toolCall 없이 필러만 반복하며 interactionStatus 가 IN_PROGRESS 로
 *    남는 서버 버그 보고들이 있으며, 배경 추론 모드(thinkingLevel LOW+)에서는 모델이 진행 멘트를 말하며
 *    여러 세그먼트(turnComplete + IN_PROGRESS)로 턴을 나눈다.
 *  - 클라이언트가 아무리 프로토콜을 맞춰도, 서버가 필러만 쏟아내며 도구 호출을 안 하면 사용자는 멈출 수
 *    없다. 이 워치독은 그런 퇴행을 4~6초 안에 감지해 서비스가 재생·억제를 즉시 끊게 한다.
 *
 * 감지 규칙(턴 단위, toolCall 0회일 때만):
 *  1) 이번 턴에 받은 모델 출력 전사 전체가 "필러 어휘"로만 이루어져 있고 필러 토큰이 [maxFillerTokens]개 이상
 *     (예: "네 / 잠시만요 / 어 / 그래요 / 음" = 5토큰) → 발동.
 *  2) 첫 모델 출력 뒤 [stallMs] 이상 지났는데 필러 토큰이 [minStallFillerTokens]개 이상이고 실질 글자(비필러)가
 *     [maxNonFillerChars]자 이하 → 발동.
 *  3) turnComplete(interactionStatus=IN_PROGRESS)가 toolCall 없이 [inProgressBurstLimit]회 연속 → 문구와 무관하게 발동.
 *
 * 안전장치(오탐 방지):
 *  - 실질 내용(비필러 글자)이 [maxNonFillerChars]자를 넘으면 절대 발동하지 않는다("네, 잠시만요. 인스타그램을 열게요" 같은 정상 서두).
 *  - 이번 턴에 toolCall 이 한 번이라도 오면 발동하지 않는다(도구가 정상 진행 중).
 *  - 새 사용자 턴·인터럽트·턴 종료에서 [reset] 한다.
 */
class FillerLoopWatchdog(
    private val maxFillerTokens: Int = MAX_FILLER_TOKENS,
    private val maxNonFillerChars: Int = MAX_NON_FILLER_CHARS,
    private val stallMs: Long = STALL_MS,
    private val minStallFillerTokens: Int = MIN_STALL_FILLER_TOKENS,
    private val inProgressBurstLimit: Int = IN_PROGRESS_BURST_LIMIT
) {

    data class Verdict(val triggered: Boolean, val reason: String = "")

    private var active: Boolean = false
    private var triggeredThisTurn: Boolean = false
    private var toolCalls: Int = 0
    private val accumulated = StringBuilder()
    private var firstOutputAtMs: Long = 0L
    private var inProgressSegments: Int = 0

    /** 새 사용자 턴 시작. */
    fun onUserTurn(nowMs: Long) {
        reset()
        active = true
    }

    /** 이번 턴에 toolCall 이 수신됐다 — 정상 진행 중이므로 필러 조건은 더 이상 발동하지 않는다. */
    fun onToolCall() {
        toolCalls++
    }

    /** 모델 출력 전사 조각(outputTranscription). */
    fun onOutputDelta(text: String, nowMs: Long): Verdict {
        if (!active || triggeredThisTurn) return Verdict(false)
        val norm = normalize(text)
        if (norm.isEmpty()) return Verdict(false)
        if (firstOutputAtMs <= 0L) firstOutputAtMs = nowMs
        if (accumulated.length < MAX_ACCUMULATED_CHARS) accumulated.append(norm)
        if (toolCalls > 0) return Verdict(false)
        val (tokens, nonFiller) = tokenizeFillers(accumulated.toString())
        if (nonFiller > maxNonFillerChars) return Verdict(false)
        if (tokens >= maxFillerTokens) return fire(REASON_FILLER_TOKENS)
        val elapsed = nowMs - firstOutputAtMs
        if (elapsed >= stallMs && tokens >= minStallFillerTokens) return fire(REASON_FILLER_STALL)
        return Verdict(false)
    }

    /**
     * turnComplete 수신. interactionStatus 가 IN_PROGRESS 이면 배경 추론 모드의 중간 세그먼트다.
     * toolCall 없이 이러한 세그먼트가 반복되면 문구와 무관하게 발동한다.
     */
    fun onTurnComplete(interactionStatus: String, nowMs: Long): Verdict {
        if (!active || triggeredThisTurn) return Verdict(false)
        if (interactionStatus.trim().equals(STATUS_IN_PROGRESS, ignoreCase = true)) {
            inProgressSegments++
            if (toolCalls == 0 && inProgressSegments >= inProgressBurstLimit) {
                return fire(REASON_IN_PROGRESS_FILLERS)
            }
        }
        return Verdict(false)
    }

    /** 턴 종료·인터럽트·새 세션 — 다음 사용자 턴까지 대기. */
    fun reset() {
        active = false
        triggeredThisTurn = false
        toolCalls = 0
        accumulated.setLength(0)
        firstOutputAtMs = 0L
        inProgressSegments = 0
    }

    /** 진단·테스트용 현재 누적 상태. */
    fun snapshot(): Snapshot {
        val (tokens, nonFiller) = tokenizeFillers(accumulated.toString())
        return Snapshot(active, triggeredThisTurn, toolCalls, tokens, nonFiller, inProgressSegments)
    }

    data class Snapshot(
        val active: Boolean,
        val triggered: Boolean,
        val toolCalls: Int,
        val fillerTokens: Int,
        val nonFillerChars: Int,
        val inProgressSegments: Int
    )

    private fun fire(reason: String): Verdict {
        triggeredThisTurn = true
        return Verdict(true, reason)
    }

    companion object {
        const val MAX_FILLER_TOKENS = 5
        const val MAX_NON_FILLER_CHARS = 6
        const val STALL_MS = 6_000L
        const val MIN_STALL_FILLER_TOKENS = 3
        const val IN_PROGRESS_BURST_LIMIT = 3
        const val MAX_ACCUMULATED_CHARS = 400

        const val REASON_FILLER_TOKENS = "filler_tokens"
        const val REASON_FILLER_STALL = "filler_stall"
        const val REASON_IN_PROGRESS_FILLERS = "in_progress_fillers"

        private const val STATUS_IN_PROGRESS = "IN_PROGRESS"

        /** 맞장구·대기 멘트 어휘(정규화: 한글/영문 소문자만). 긴 단어부터 매칭하도록 길이 내림차순. */
        val FILLER_WORDS: Set<String> = setOf(
            "네", "예", "응", "어", "아", "음", "흠", "음음", "어어", "네네", "아아",
            "그래요", "그래", "그래그래", "그렇군요", "그렇네요", "알겠어요", "알겠습니다", "알겠어",
            "잠시만요", "잠시만", "잠깐만요", "잠깐만", "잠시", "잠깐", "저기요", "있잖아요",
            "오케이", "오키", "ok", "okay", "yes", "hmm", "um", "uh", "이고", "음어"
        )

        private val SORTED_FILLER_WORDS: List<String> = FILLER_WORDS.sortedByDescending { it.length }

        /** 구두점·공백·기호를 제거한다(한글/영문 소문자/숫자만). */
        fun normalize(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text.lowercase()) {
                if (ch in 'a'..'z' || ch in '0'..'9' || ch in '\uAC00'..'\uD7A3') sb.append(ch)
            }
            return sb.toString()
        }

        /**
         * 정규화 문자열 [norm] 을 필러 어휘로 최대한 토큰화했을 때 (필러 토큰 수, 남은 비필러 글자 수).
         * DP 로 전체 문자열을 필러 토큰/비필러 글자(1자)로 분할하되 필러 토큰 수를 최대화한다.
         */
        fun tokenizeFillers(norm: String): Pair<Int, Int> {
            if (norm.isEmpty()) return 0 to 0
            val n = norm.length
            val tokens = IntArray(n + 1) { -1 }
            val leftover = IntArray(n + 1) { Int.MAX_VALUE }
            tokens[0] = 0
            leftover[0] = 0
            for (i in 0 until n) {
                if (tokens[i] < 0) continue
                // 1) 비필러 글자 하나 소비
                if (tokens[i] > tokens[i + 1] || (tokens[i] == tokens[i + 1] && leftover[i] + 1 < leftover[i + 1])) {
                    tokens[i + 1] = tokens[i]
                    leftover[i + 1] = leftover[i] + 1
                }
                // 2) 필러 토큰 하나 소비(긴 것부터)
                for (w in SORTED_FILLER_WORDS) {
                    if (w.length <= n - i && norm.regionMatches(i, w, 0, w.length)) {
                        val j = i + w.length
                        if (tokens[i] + 1 > tokens[j] || (tokens[i] + 1 == tokens[j] && leftover[i] < leftover[j])) {
                            tokens[j] = tokens[i] + 1
                            leftover[j] = leftover[i]
                        }
                    }
                }
            }
            return if (tokens[n] < 0) 0 to n else tokens[n] to leftover[n]
        }
    }
}
