package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v1.2.8-test (code 54): 하단 오버레이 배지 3단계 상태 전이·문구 단위 테스트.
 *  - 시작 직후·WebRTC→WS 폴백·재연결 중: "연결 중" / "Connecting"
 *  - setupComplete/interaction.connected: 기존 활성 문구("제미나이가 사용 중" 등)
 *  - 폴백까지 모두 실패한 터미널 오류만: "연결 실패" / "Connection failed"
 */
class ConnectionBadgePolicyTest {

    @Test
    fun labelsMatchTheThreeStatesInKoreanAndEnglish() {
        assertEquals("연결 중", ConnectionBadgePolicy.label(ConnectionBadgeState.CONNECTING, true, "제미나이가 사용 중"))
        assertEquals("Connecting", ConnectionBadgePolicy.label(ConnectionBadgeState.CONNECTING, false, "Gemini is active"))
        assertEquals("연결 실패", ConnectionBadgePolicy.label(ConnectionBadgeState.FAILED, true, "제미나이가 사용 중"))
        assertEquals("Connection failed", ConnectionBadgePolicy.label(ConnectionBadgeState.FAILED, false, "Gemini is active"))
        assertEquals("제미나이가 사용 중", ConnectionBadgePolicy.label(ConnectionBadgeState.ACTIVE, true, "제미나이가 사용 중"))
        assertEquals("Gemini is active", ConnectionBadgePolicy.label(ConnectionBadgeState.ACTIVE, false, "Gemini is active"))
    }

    @Test
    fun fallbackAndReconnectStayConnectingNeverFailed() {
        var state = ConnectionBadgePolicy.transition(ConnectionBadgeState.CONNECTING, ConnectionBadgeEvent.SESSION_START)
        assertEquals(ConnectionBadgeState.CONNECTING, state)
        // WebRTC 실패 → WS 폴백: 여전히 연결 중
        state = ConnectionBadgePolicy.transition(state, ConnectionBadgeEvent.TRANSPORT_FALLBACK)
        assertEquals(ConnectionBadgeState.CONNECTING, state)
        assertEquals("연결 중", ConnectionBadgePolicy.label(state, true, "제미나이가 사용 중"))
        // 자동 재연결 시도 중에도 연결 중
        state = ConnectionBadgePolicy.transition(state, ConnectionBadgeEvent.RECONNECTING)
        assertEquals(ConnectionBadgeState.CONNECTING, state)
        // 연결이 끊겨 재연결로 들어가도 FAILED 로 깜빡이지 않는다.
        state = ConnectionBadgePolicy.transition(ConnectionBadgeState.ACTIVE, ConnectionBadgeEvent.RECONNECTING)
        assertEquals(ConnectionBadgeState.CONNECTING, state)
    }

    @Test
    fun connectedSwitchesToActiveAndTerminalFailureShowsFailedThenResets() {
        var state = ConnectionBadgePolicy.transition(ConnectionBadgeState.CONNECTING, ConnectionBadgeEvent.CONNECTED)
        assertEquals(ConnectionBadgeState.ACTIVE, state)
        assertEquals("제미나이가 사용 중", ConnectionBadgePolicy.label(state, true, "제미나이가 사용 중"))
        // 터미널 실패만 "연결 실패"
        state = ConnectionBadgePolicy.transition(state, ConnectionBadgeEvent.TERMINAL_FAILURE)
        assertEquals(ConnectionBadgeState.FAILED, state)
        assertEquals("연결 실패", ConnectionBadgePolicy.label(state, true, "제미나이가 사용 중"))
        // 세션 정리 후 다음 시작은 다시 "연결 중"
        state = ConnectionBadgePolicy.transition(state, ConnectionBadgeEvent.STOPPED)
        assertEquals(ConnectionBadgeState.CONNECTING, state)
        state = ConnectionBadgePolicy.transition(state, ConnectionBadgeEvent.SESSION_START)
        assertEquals(ConnectionBadgeState.CONNECTING, state)
    }
}
