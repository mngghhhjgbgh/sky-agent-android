package com.skyagent.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 61): 잠정 사용자 전사(userInterim) · 잠정 표시 플래그(userProvisional) 상태 테스트.
 *  - 잠정 텍스트는 표시 전용 슬롯이며 확정 대화 기록(turns)에는 들어가지 않는다.
 */
class AgentStateInterimTest {

    @Test
    fun interimIsSeparateFromConfirmedTurnsAndCanBeReplaced() {
        AgentState.resetTranscript()
        AgentState.setUserInterim("인스")
        assertEquals("인스", AgentState.userInterim.value)
        assertTrue("interim must not create a confirmed turn", AgentState.turns.value.isEmpty())

        // WebRTC interim 은 전체 교체형 — 앞 음절이 바뀌어도 새 값으로 교체된다.
        AgentState.setUserInterim("인스타 열어")
        assertEquals("인스타 열어", AgentState.userInterim.value)
        assertTrue(AgentState.turns.value.isEmpty())

        // final 델타가 오면 확정 기록에 들어가고 잠정 슬롯은 서비스가 비운다.
        AgentState.clearUserInterim()
        AgentState.appendUserText("인스타 열어")
        assertEquals("인스타 열어", AgentState.turns.value.last().userText)
        assertEquals("", AgentState.userInterim.value)
    }

    @Test
    fun provisionalFlagMarksWsDeltasUntilModelAnswers() {
        AgentState.resetTranscript()
        AgentState.appendUserText("유튜브 검색해")
        AgentState.markUserProvisional()
        assertTrue(AgentState.userProvisional.value)
        AgentState.clearUserProvisional()
        assertFalse(AgentState.userProvisional.value)
    }

    @Test
    fun clearInterimResetsBothSlotsAndResetTranscriptClearsEverything() {
        AgentState.resetTranscript()
        AgentState.setUserInterim("잠정")
        AgentState.markUserProvisional()
        AgentState.clearInterim()
        assertEquals("", AgentState.userInterim.value)
        assertFalse(AgentState.userProvisional.value)

        AgentState.appendUserText("확정")
        AgentState.setUserInterim("잠정2")
        AgentState.resetTranscript()
        assertTrue(AgentState.turns.value.isEmpty())
        assertEquals("", AgentState.userInterim.value)
        assertFalse(AgentState.userProvisional.value)
    }

    @Test
    fun interimSetterStripsControlNoise() {
        AgentState.resetTranscript()
        AgentState.setUserInterim("<noise> 안녕 ")
        assertFalse(AgentState.userInterim.value.contains("<noise>"))
        assertTrue(AgentState.userInterim.value.contains("안녕"))
    }
}
