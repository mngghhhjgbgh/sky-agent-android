package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 61): 배지 활동 상태·무응답 단계·표시 우선순위 단위 테스트.
 */
class ActivityStatePolicyTest {

    private val hangul = Regex("[\\uAC00-\\uD7A3\\u3131-\\u318E]")
    private val activeLabel = "제미나이가 사용 중"
    private val activeLabelEn = "Gemini is active"

    @Test
    fun stallTimersMapToStages() {
        assertEquals(900L, ActivityStatePolicy.THINKING_DELAY_MS)
        assertEquals(3000L, ActivityStatePolicy.THINKING_SLOW_DELAY_MS)
        assertEquals(7500L, ActivityStatePolicy.WAITING_SERVER_DELAY_MS)
        assertEquals(AgentActivityState.THINKING, ActivityStatePolicy.stateForStallElapsed(900))
        assertEquals(AgentActivityState.THINKING, ActivityStatePolicy.stateForStallElapsed(2999))
        assertEquals(AgentActivityState.THINKING_SLOW, ActivityStatePolicy.stateForStallElapsed(3000))
        assertEquals(AgentActivityState.WAITING_SERVER, ActivityStatePolicy.stateForStallElapsed(7500))
    }

    @Test
    fun defaultModelLabelStaysForListeningThinkingAndSpeaking() {
        for (state in listOf(AgentActivityState.LISTENING, AgentActivityState.THINKING, AgentActivityState.SPEAKING)) {
            assertEquals(activeLabel, ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, state, "누르는 중", activeLabel, true))
            assertEquals(activeLabelEn, ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, state, "Tapping", activeLabelEn, false))
        }
    }

    @Test
    fun slowStallAndExecutingTemporarilyReplaceTheLabel() {
        assertEquals("잠시 생각 중…", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, AgentActivityState.THINKING_SLOW, "", activeLabel, true))
        assertEquals("Still thinking…", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, AgentActivityState.THINKING_SLOW, "", activeLabelEn, false))
        assertEquals("응답 기다리는 중…", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, AgentActivityState.WAITING_SERVER, "", activeLabel, true))
        assertEquals("Waiting for reply…", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, AgentActivityState.WAITING_SERVER, "", activeLabelEn, false))
        assertEquals("누르는 중 · 2/4", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, AgentActivityState.EXECUTING, "누르는 중 · 2/4", activeLabel, true))
        // 실행 문구가 비어 있으면 기본 라벨로 폴백한다.
        assertEquals(activeLabel, ActivityStatePolicy.badgeLabel(ConnectionBadgeState.ACTIVE, AgentActivityState.EXECUTING, "", activeLabel, true))
    }

    @Test
    fun connectionStatesAlwaysWinOverActivity() {
        assertEquals("연결 중", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.CONNECTING, AgentActivityState.EXECUTING, "누르는 중", activeLabel, true))
        assertEquals("연결 실패", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.FAILED, AgentActivityState.SPEAKING, "누르는 중", activeLabel, true))
        assertEquals("Connecting", ActivityStatePolicy.badgeLabel(ConnectionBadgeState.CONNECTING, AgentActivityState.LISTENING, "", activeLabelEn, false))
    }

    @Test
    fun indicatorModesFollowConnectionAndActivity() {
        assertEquals(IndicatorMode.CONNECTING, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.CONNECTING, AgentActivityState.LISTENING))
        assertEquals(IndicatorMode.FAILED, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.FAILED, AgentActivityState.LISTENING))
        assertEquals(IndicatorMode.LISTENING, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.ACTIVE, AgentActivityState.LISTENING))
        assertEquals(IndicatorMode.THINKING, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.ACTIVE, AgentActivityState.THINKING))
        assertEquals(IndicatorMode.THINKING, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.ACTIVE, AgentActivityState.THINKING_SLOW))
        assertEquals(IndicatorMode.THINKING, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.ACTIVE, AgentActivityState.WAITING_SERVER))
        assertEquals(IndicatorMode.EXECUTING, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.ACTIVE, AgentActivityState.EXECUTING))
        assertEquals(IndicatorMode.SPEAKING, ActivityStatePolicy.indicatorMode(ConnectionBadgeState.ACTIVE, AgentActivityState.SPEAKING))
    }

    @Test
    fun stopButtonOnlyWhileExecutingOrSpeakingWhenConnected() {
        assertTrue(ActivityStatePolicy.showsStopButton(ConnectionBadgeState.ACTIVE, AgentActivityState.EXECUTING))
        assertTrue(ActivityStatePolicy.showsStopButton(ConnectionBadgeState.ACTIVE, AgentActivityState.SPEAKING))
        assertFalse(ActivityStatePolicy.showsStopButton(ConnectionBadgeState.ACTIVE, AgentActivityState.LISTENING))
        assertFalse(ActivityStatePolicy.showsStopButton(ConnectionBadgeState.ACTIVE, AgentActivityState.THINKING))
        assertFalse(ActivityStatePolicy.showsStopButton(ConnectionBadgeState.CONNECTING, AgentActivityState.EXECUTING))
        assertFalse(ActivityStatePolicy.showsStopButton(ConnectionBadgeState.FAILED, AgentActivityState.SPEAKING))
    }

    @Test
    fun newStatusWordsContainNoHangulInEnglish() {
        assertFalse(hangul.containsMatchIn(ActivityStatePolicy.EN_THINKING_SLOW))
        assertFalse(hangul.containsMatchIn(ActivityStatePolicy.EN_WAITING_SERVER))
        assertFalse(hangul.containsMatchIn(ActivityStatePolicy.EN_STOPPED))
        assertEquals("중단됨", ActivityStatePolicy.stoppedLabel(true))
        assertEquals("Stopped", ActivityStatePolicy.stoppedLabel(false))
    }
}
