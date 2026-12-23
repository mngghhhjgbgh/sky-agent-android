package com.skyagent.app.overlay

/**
 * v1.2.8-test (code 54): 하단 오버레이 배지(기존 "제미나이가 사용 중" 자리)의 3단계 연결 상태 — 순수 Kotlin.
 *
 *  - CONNECTING: 시작 직후·WebRTC→WebSocket 폴백·자동 재연결 중 → "연결 중" / "Connecting"
 *  - ACTIVE: setupComplete / interaction.connected 이후 → 기존 활성 문구("제미나이가 사용 중" 등)
 *  - FAILED: 폴백·재시도까지 모두 실패(또는 401/403 인증 실패·모든 모델 할당량 소진) → "연결 실패" / "Connection failed"
 *
 * 재시도·폴백 도중에는 FAILED 로 깜빡이지 않고 CONNECTING 을 유지한다.
 */
enum class ConnectionBadgeState { CONNECTING, ACTIVE, FAILED }

/** 배지 상태를 바꾸는 사건. */
enum class ConnectionBadgeEvent {
    SESSION_START,
    TRANSPORT_FALLBACK,
    RECONNECTING,
    CONNECTED,
    TERMINAL_FAILURE,
    STOPPED
}

object ConnectionBadgePolicy {

    const val KO_CONNECTING = "연결 중"
    const val EN_CONNECTING = "Connecting"
    const val KO_FAILED = "연결 실패"
    const val EN_FAILED = "Connection failed"

    /** 현재 상태에서 사건이 일어났을 때의 다음 배지 상태. */
    fun transition(current: ConnectionBadgeState, event: ConnectionBadgeEvent): ConnectionBadgeState = when (event) {
        ConnectionBadgeEvent.SESSION_START,
        ConnectionBadgeEvent.TRANSPORT_FALLBACK,
        ConnectionBadgeEvent.RECONNECTING -> ConnectionBadgeState.CONNECTING
        ConnectionBadgeEvent.CONNECTED -> ConnectionBadgeState.ACTIVE
        ConnectionBadgeEvent.TERMINAL_FAILURE -> ConnectionBadgeState.FAILED
        ConnectionBadgeEvent.STOPPED -> ConnectionBadgeState.CONNECTING
    }

    /**
     * 배지에 표시할 문구.
     *  - CONNECTING / FAILED 는 상태 문구
     *  - ACTIVE 는 기존 활성 문구(모델별 "제미나이가 사용 중" 등 activeLabel)
     */
    fun label(state: ConnectionBadgeState, korean: Boolean, activeLabel: String): String = when (state) {
        ConnectionBadgeState.CONNECTING -> if (korean) KO_CONNECTING else EN_CONNECTING
        ConnectionBadgeState.FAILED -> if (korean) KO_FAILED else EN_FAILED
        ConnectionBadgeState.ACTIVE -> activeLabel
    }
}
