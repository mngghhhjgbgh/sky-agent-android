package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.6: 사용자 발화 턴 시작·반복 요청 판정 단위 테스트. */
class UserTurnTrackerTest {

    @Test
    fun firstDeltaStartsNewTurnAndContinuationStaysInSameTurn() {
        val t = UserTurnTracker()
        val e1 = t.onInputDelta("유튜브", 1_000)
        assertTrue(e1.newTurn)
        assertFalse(e1.repeatAllowed)
        val e2 = t.onInputDelta("열어줘", 1_200)
        assertFalse(e2.newTurn)
        assertFalse(e2.repeatAllowed)
        assertEquals("유튜브열어줘", UserTurnTracker.normalize(t.currentUtterance()))
    }

    @Test
    fun deltaAfterModelTurnCompleteStartsNewTurn() {
        val t = UserTurnTracker()
        assertTrue(t.onInputDelta("유튜브 열어줘", 1_000).newTurn)
        t.onModelTurnComplete()
        val next = t.onInputDelta("설정 열어줘", 2_000)
        assertTrue(next.newTurn)
        assertFalse(next.repeatAllowed)
    }

    @Test
    fun longInactivityGapStartsNewTurnEvenWithoutTurnComplete() {
        val t = UserTurnTracker()
        assertTrue(t.onInputDelta("유튜브 열어줘", 1_000).newTurn)
        val e2 = t.onInputDelta("설정", 1_000 + UserTurnTracker.DEFAULT_INACTIVITY_GAP_MS + 500)
        assertTrue(e2.newTurn)
    }

    @Test
    fun explicitRepeatCueAllowsRepeatOnce() {
        val t = UserTurnTracker()
        t.onInputDelta("유튜브 열어줘", 1_000)
        t.onModelTurnComplete()
        val e = t.onInputDelta("한 번 더 눌러줘", 2_000)
        assertTrue(e.newTurn)
        assertTrue(e.repeatAllowed)
        // 같은 발화의 다음 조각에서는 다시 repeat 신호를 내지 않는다
        val e2 = t.onInputDelta("빨리", 2_100)
        assertFalse(e2.repeatAllowed)
    }

    @Test
    fun sameUtteranceRepeatedInNextTurnIsRepeatRequest() {
        val t = UserTurnTracker()
        t.onInputDelta("유튜브 열어줘", 1_000)
        t.onModelTurnComplete()
        val e = t.onInputDelta("유튜브 열어줘", 4_000)
        assertTrue(e.newTurn)
        assertTrue(e.repeatAllowed)
    }

    @Test
    fun newDifferentRequestIsNotRepeat() {
        val t = UserTurnTracker()
        t.onInputDelta("유튜브 열어줘", 1_000)
        t.onModelTurnComplete()
        val e = t.onInputDelta("설정 열어줘", 4_000)
        assertTrue(e.newTurn)
        assertFalse(e.repeatAllowed)
    }

    @Test
    fun chatTextAlwaysStartsNewTurnAndDetectsRepeat() {
        val t = UserTurnTracker()
        t.onInputDelta("카카오톡 열어줘", 1_000)
        t.onModelTurnComplete()
        val chat = t.onChatText("카톡 열어줘", 2_000)
        assertTrue(chat.newTurn)
        assertFalse(chat.repeatAllowed)
        val again = t.onChatText("다시 한번 열어줘", 5_000)
        assertTrue(again.newTurn)
        assertTrue(again.repeatAllowed)
    }

    @Test
    fun englishRepeatCuesWork() {
        assertTrue(UserTurnTracker.isRepeatRequest("Open YouTube again", "openyoutube"))
        assertTrue(UserTurnTracker.isRepeatRequest("once more", ""))
        assertFalse(UserTurnTracker.isRepeatRequest("open settings", "openyoutube"))
    }

    @Test
    fun interruptedMarksBoundaryForNextUserTurn() {
        val t = UserTurnTracker()
        t.onInputDelta("유튜브 열어줘", 1_000)
        t.onModelInterrupted()
        val next = t.onInputDelta("아니 그만", 1_500)
        assertTrue(next.newTurn)
    }
}
