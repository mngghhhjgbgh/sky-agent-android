package com.skyagent.app.tools

/**
 * v1.2.9-test (code 71): "예고만 하고 멈춘 턴"(Intent-Only Stall) 전용 1회 넛지 정책 — 순수 Kotlin.
 *
 * 사용자 제보: `"행동을 먼저하고 말을하면 좋겠어"`.
 *  - 행동 요청 턴인데 모델이 도구를 한 번도 부르지 않고("toolCall 0회") 예고·대기 멘트만 남긴 채
 *    turnComplete(IDLE) 로 턴을 끝내면, 사용자는 아무 일도 일어나지 않은 채 기다리게 된다.
 *  - 이때 code 66 의 허위 완료 정정처럼 숨은 `clientContent` 1회 넛지로 "말 없이 지금 바로 도구를 호출하라"고 깨운다.
 *
 * 오탐을 막기 위해 다음 6가지가 **모두 참일 때만** 발동한다(턴당 1회 하드 락):
 *  1) 이번 사용자 발화가 행동 요청 턴(강한 실행 동사)이고, 순수 화면 읽기(OBSERVE_ONLY)가 아니며,
 *     진행 중 목표가 확인 질문(AWAITING_CLARIFY)·승인 대기(AWAITING_CONFIRM) 상태가 아님.
 *  2) 이번 사용자 턴의 toolCall 이 0회.
 *  3) CompletionClaimGuard 가 이번 턴에 허위 완료 정정(pendingClaimCorrection)을 발행하지 않음(상호 배타 — 정정이 우선).
 *  4) 출력 전사에 질문 표지("?", 까요, 나요, 누구, 어느, 맞나요, 할까요 / ?, which, who, should I, shall I)가 없음.
 *  5) 출력 전사에 "이미 / 없어요 / 못 찾 / 안 보여 / 불가능 / 할 수 없 / 실패"(EN: already, cannot, can't find, unable, failed)가 없음.
 *  6) 출력 전사에 미실행 예고 표지(할게요, 하겠습니다, 드릴게요, 볼게요, 눌러볼, 열어볼, 찾아볼, 잠시만 / I'll, I will, Let me, Going to, one moment)가 있음.
 *  + 턴당 1회 하드 락 — 다음 사용자 발화·인터럽트·재연결에서 리셋.
 */
class ActionStallNudgePolicy {

    data class Input(
        val actionRequestTurn: Boolean,
        val observeOnly: Boolean = false,
        val goalStatus: String = "",
        val toolCallsThisTurn: Int = 0,
        val claimCorrectionIssuedThisTurn: Boolean = false,
        val outputTranscript: String = ""
    )

    var sentThisTurn: Boolean = false
        private set

    fun onNewUserTurn() {
        sentThisTurn = false
    }

    fun reset() {
        sentThisTurn = false
    }

    /** 조건을 모두 만족하면 true (아직 발동 전 상태 표시는 호출자가 [markSent] 로 확정). */
    fun shouldNudge(input: Input): Boolean {
        if (sentThisTurn) return false
        if (!input.actionRequestTurn || input.observeOnly) return false
        val st = input.goalStatus.trim().uppercase()
        if (st == "AWAITING_CLARIFY" || st == "AWAITING_CONFIRM") return false
        if (input.toolCallsThisTurn > 0) return false
        if (input.claimCorrectionIssuedThisTurn) return false
        val text = input.outputTranscript.trim()
        if (text.isEmpty()) return false
        if (hasQuestionMarker(text)) return false
        if (hasUnavailableMarker(text)) return false
        if (!hasStallPreambleMarker(text)) return false
        return true
    }

    fun markSent() {
        sentThisTurn = true
    }

    companion object {
        /** `sendClientContent` 로 보낼 1회 넛지(대괄호 태그 없이 자연어 — 낭독 방지). */
        const val NUDGE_TEXT =
            "You only spoke without calling any tool. Do not speak; call the required tool immediately now."

        private val QUESTION_MARKERS_KO: List<String> = listOf(
            "까요", "나요", "누구", "어느", "맞나요", "할까요", "될까요", "있나요", "뭐예요", "뭐야", "일까요", "ㄹ까요"
        )
        private val QUESTION_MARKERS_EN: List<String> = listOf("which", "who ", "should i", "shall i", "would you like")

        private val UNAVAILABLE_MARKERS_KO: List<String> = listOf(
            "이미 ", "이미", "없어요", "없어", "없네", "못 찾", "못찾", "안 보여", "안보여", "불가능", "할 수 없", "할수 없", "안 돼", "안돼", "실패"
        )
        private val UNAVAILABLE_MARKERS_EN: List<String> = listOf(
            "already", "cannot", "can't find", "cant find", "unable", "not found", "failed", "isn't here", "not here"
        )

        private val STALL_MARKERS_KO: List<String> = listOf(
            "할게요", "하겠습니다", "하겠어요", "드릴게요", "볼게요", "눌러볼", "열어볼", "찾아볼", "해볼게", "잠시만", "잠깐만"
        )
        private val STALL_MARKERS_EN: List<String> = listOf(
            "i'll", "i will", "let me", "going to", "one moment", "just a moment", "hold on"
        )

        fun hasQuestionMarker(text: String): Boolean {
            if (text.contains("?")) return true
            if (QUESTION_MARKERS_KO.any { text.contains(it) }) return true
            val lower = text.lowercase()
            return QUESTION_MARKERS_EN.any { lower.contains(it) }
        }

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
    }
}
