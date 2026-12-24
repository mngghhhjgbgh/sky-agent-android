package com.skyagent.app.overlay

/**
 * v1.2.8-test (code 61): 연결·서버 오류를 사람 말 문구로 바꾸는 순수 정책.
 *
 *  - 사용자에게 보이는 상태(상태 카드·알림·자막 안내)에는 "1006", "1011" 같은 원문 코드를 노출하지 않는다.
 *  - 원문 코드와 시도 횟수 등 디버깅 정보는 diagnosticRaw 로만 남겨 진단 카드/로그에서 쓴다.
 *  - 기존 [ConnectionBadgePolicy] 의 3단계 배지 문구(연결 중 / 제미나이가 사용 중 / 연결 실패)는 그대로 유지한다.
 */
data class ConnectionNotice(
    val badgeText: String,
    val captionText: String,
    val diagnosticRaw: String,
    val severity: NoticeSeverity
)

enum class NoticeSeverity { INFO, WARN, ERROR }

enum class ConnectionIssue {
    /** 네트워크·소켓이 끊겨 자동 재연결 중 (1006 등) */
    DROPPED,
    /** 서버 일시 오류 (1011·1012·1013, HTTP 5xx) */
    SERVER_ERROR,
    /** 할당량 때문에 다음 모델로 자동 전환 중 */
    MODEL_SWITCH,
    /** 사용량 한도·요청 과다 (429) */
    RATE_LIMITED,
    /** 인증·API 키 오류 (401·403) */
    AUTH_FAILED,
    /** 인터넷 연결이 없는 상태 */
    OFFLINE,
    /** 재연결 한도까지 실패한 최종 실패 */
    TERMINAL
}

object ConnectionNoticePolicy {

    fun notice(issue: ConnectionIssue, code: Int? = null, korean: Boolean): ConnectionNotice {
        val diag = buildString {
            append(issue.name.lowercase())
            if (code != null) append(" code=").append(code)
        }
        return when (issue) {
            ConnectionIssue.DROPPED -> ConnectionNotice(
                badgeText = if (korean) "다시 연결 중" else "Reconnecting",
                captionText = if (korean) "연결이 잠깐 끊겨서 다시 잇고 있어요" else "Connection dropped, reconnecting…",
                diagnosticRaw = diag,
                severity = NoticeSeverity.WARN
            )
            ConnectionIssue.SERVER_ERROR -> ConnectionNotice(
                badgeText = if (korean) "다시 연결 중" else "Reconnecting",
                captionText = if (korean) "서버가 잠시 불안정해서 다시 연결 중이에요" else "Server hiccup, reconnecting…",
                diagnosticRaw = diag,
                severity = NoticeSeverity.WARN
            )
            ConnectionIssue.MODEL_SWITCH -> ConnectionNotice(
                badgeText = if (korean) "모델 전환 중" else "Switching",
                captionText = if (korean) "다른 모델로 자연스럽게 바꾸고 있어요" else "Switching to backup model…",
                diagnosticRaw = diag,
                severity = NoticeSeverity.INFO
            )
            ConnectionIssue.RATE_LIMITED -> ConnectionNotice(
                badgeText = if (korean) "잠시 대기 중" else "Retrying soon",
                captionText = if (korean) "요청이 많아 잠시 뒤 다시 시도할게요" else "Rate limit reached, retrying soon",
                diagnosticRaw = diag,
                severity = NoticeSeverity.WARN
            )
            ConnectionIssue.AUTH_FAILED -> ConnectionNotice(
                badgeText = if (korean) "키 확인 필요" else "Check API key",
                captionText = if (korean) "API 키 설정을 확인해 주세요" else "Please check your API key",
                diagnosticRaw = diag,
                severity = NoticeSeverity.ERROR
            )
            ConnectionIssue.OFFLINE -> ConnectionNotice(
                badgeText = if (korean) "오프라인" else "Offline",
                captionText = if (korean) "인터넷 연결을 확인해 주세요" else "No internet connection",
                diagnosticRaw = diag,
                severity = NoticeSeverity.WARN
            )
            ConnectionIssue.TERMINAL -> ConnectionNotice(
                badgeText = if (korean) "연결 실패" else "Connection failed",
                captionText = if (korean) "연결하지 못했어요. 다시 시도해 주세요" else "Could not connect. Please try again",
                diagnosticRaw = diag,
                severity = NoticeSeverity.ERROR
            )
        }
    }

    /** 복구 직후 짧게 보여 줄 문구. */
    fun recoveredText(korean: Boolean): String = if (korean) "연결됐어요" else "Back online"

    /** 다시 연결 시도 안내(자막/로그용) — 원문 코드 대신 이 문구를 쓴다. */
    fun reconnectNoticeText(korean: Boolean): String =
        notice(ConnectionIssue.DROPPED, null, korean).captionText

    /**
     * 닫힘 코드를 사용자용 이슈로 분류한다(1006 → 끊김, 1011/1012/1013 → 서버 오류, 그 밖의 비정상 종료 → 끊김).
     */
    fun issueForCloseCode(code: Int): ConnectionIssue = when (code) {
        1000, 1001 -> ConnectionIssue.DROPPED
        1011, 1012, 1013 -> ConnectionIssue.SERVER_ERROR
        else -> ConnectionIssue.DROPPED
    }
}
