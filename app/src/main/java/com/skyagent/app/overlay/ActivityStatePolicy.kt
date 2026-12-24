package com.skyagent.app.overlay

/**
 * v1.2.8-test (code 61): 오버레이 배지의 활동 상태(듣는 중 / 생각 중 / 실행 중 / 말하는 중)를
 * 연결 상태(ConnectionBadgeState)와 분리해 관리하는 순수 정책.
 *
 *  - 연결 상태가 ACTIVE 가 아니면(연결 중·연결 실패) 연결 문구가 항상 우선한다.
 *  - ACTIVE 일 때:
 *      LISTENING(기본) · THINKING(초반) · SPEAKING → 기존 모델 라벨 그대로(예: "제미나이가 사용 중")
 *        + 좌측 미니 인디케이터(점 호흡 / 3-dot / 3-bar)로만 구분 (평상시 배지 폭 변동 0).
 *      EXECUTING → 도구 진행 문구(예: "누르는 중", "누르는 중 · 2/4")
 *      THINKING_SLOW(3초 초과) → "잠시 생각 중…"
 *      WAITING_SERVER(7.5초 초과) → "응답 기다리는 중…"
 *  - 무응답(사일런트 스톨) 타이머 기준: 마지막 사용자 전사 이후 900ms → THINKING,
 *    3000ms → THINKING_SLOW, 7500ms → WAITING_SERVER.
 */
enum class AgentActivityState {
    LISTENING,
    THINKING,
    THINKING_SLOW,
    WAITING_SERVER,
    EXECUTING,
    SPEAKING
}

/** 배지 좌측 미니 인디케이터 모양. */
enum class IndicatorMode {
    CONNECTING,
    FAILED,
    LISTENING,
    THINKING,
    EXECUTING,
    SPEAKING
}

object ActivityStatePolicy {

    /** 마지막 사용자 전사 이후 THINKING(3-dot) 까지의 시간 — 서버 VAD 700ms + 200ms 여유. */
    const val THINKING_DELAY_MS = 900L
    /** "잠시 생각 중…" 전환 시각 — 정상 VAD+네트워크(~1.6초) 오탐 방지. */
    const val THINKING_SLOW_DELAY_MS = 3000L
    /** "응답 기다리는 중…" 전환 시각. */
    const val WAITING_SERVER_DELAY_MS = 7500L

    const val KO_THINKING_SLOW = "잠시 생각 중…"
    const val EN_THINKING_SLOW = "Still thinking…"
    const val KO_WAITING_SERVER = "응답 기다리는 중…"
    const val EN_WAITING_SERVER = "Waiting for reply…"
    const val KO_STOPPED = "중단됨"
    const val EN_STOPPED = "Stopped"

    /** 마지막 사용자 전사 이후 경과 시간에 따른 무응답 단계 상태. */
    fun stateForStallElapsed(elapsedMs: Long): AgentActivityState = when {
        elapsedMs >= WAITING_SERVER_DELAY_MS -> AgentActivityState.WAITING_SERVER
        elapsedMs >= THINKING_SLOW_DELAY_MS -> AgentActivityState.THINKING_SLOW
        else -> AgentActivityState.THINKING
    }

    /** 배지에 표시할 문구. 연결 상태가 ACTIVE 가 아니면 연결 문구가 우선. */
    fun badgeLabel(
        connection: ConnectionBadgeState,
        activity: AgentActivityState,
        executingLabel: String,
        defaultActiveLabel: String,
        korean: Boolean
    ): String = when (connection) {
        ConnectionBadgeState.CONNECTING, ConnectionBadgeState.FAILED ->
            ConnectionBadgePolicy.label(connection, korean, defaultActiveLabel)
        ConnectionBadgeState.ACTIVE -> when (activity) {
            AgentActivityState.LISTENING,
            AgentActivityState.THINKING,
            AgentActivityState.SPEAKING -> defaultActiveLabel
            AgentActivityState.THINKING_SLOW -> if (korean) KO_THINKING_SLOW else EN_THINKING_SLOW
            AgentActivityState.WAITING_SERVER -> if (korean) KO_WAITING_SERVER else EN_WAITING_SERVER
            AgentActivityState.EXECUTING -> executingLabel.ifBlank { defaultActiveLabel }
        }
    }

    /** 배지 좌측 미니 인디케이터 모양. */
    fun indicatorMode(connection: ConnectionBadgeState, activity: AgentActivityState): IndicatorMode =
        when (connection) {
            ConnectionBadgeState.CONNECTING -> IndicatorMode.CONNECTING
            ConnectionBadgeState.FAILED -> IndicatorMode.FAILED
            ConnectionBadgeState.ACTIVE -> when (activity) {
                AgentActivityState.LISTENING -> IndicatorMode.LISTENING
                AgentActivityState.THINKING,
                AgentActivityState.THINKING_SLOW,
                AgentActivityState.WAITING_SERVER -> IndicatorMode.THINKING
                AgentActivityState.EXECUTING -> IndicatorMode.EXECUTING
                AgentActivityState.SPEAKING -> IndicatorMode.SPEAKING
            }
        }

    /** 실행 중·말하는 중일 때만 배지 우측 정지 버튼을 보여 준다. */
    fun showsStopButton(connection: ConnectionBadgeState, activity: AgentActivityState): Boolean =
        connection == ConnectionBadgeState.ACTIVE &&
            (activity == AgentActivityState.EXECUTING || activity == AgentActivityState.SPEAKING)

    /** 바지인으로 중단했을 때 잠깐 보여 줄 문구. */
    fun stoppedLabel(korean: Boolean): String = if (korean) KO_STOPPED else EN_STOPPED
}
