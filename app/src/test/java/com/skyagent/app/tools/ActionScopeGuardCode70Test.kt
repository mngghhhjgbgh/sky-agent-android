package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 70): 부작용 게이트·대기 상태 과잉 질문 억제 테스트.
 *  - 구어 활용(댓글 써/남겨/전해/날려 …)이 SEND.userCues 에서 빠져 명확한 전송 지시가
 *    SIDE_EFFECT_NOT_REQUESTED("진행할까요?" 질문 강제)로 막히던 오차단을 없앤다.
 *  - 확인 질문·부작용 승인 "대기 중" 재주입 TTL 은 20초로 줄인다(승인·확인 슬롯 유효시간 45초는 유지).
 */
class ActionScopeGuardCode70Test {

    @Test
    fun colloquialSendVerbsUnlockTheSendGate() {
        for (u in listOf("댓글 써줘", "댓글 남겨줘", "메시지 남겨줘", "답글 써줘", "수연이한테 전해줘", "영상 날려줘", "메시지 써줘")) {
            val b = ActionScopeGuard.evaluateTargetTap(u, ActionScopeGuard.Target(label = "게시"))
            assertNull("[$u] should allow send button", b)
            assertTrue("[$u] mentions SEND", ActionScopeGuard.SideEffect.SEND in ActionScopeGuard.sideEffectsMentioned(u))
        }
    }

    @Test
    fun sendConjugationDoesNotUnlockOtherHighRiskGates() {
        val blocked = ActionScopeGuard.evaluateTargetTap("댓글 써줘", ActionScopeGuard.Target(label = "삭제"))
        assertNotNull(blocked)
        assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, blocked!!.reasonCode)
        assertEquals(ActionScopeGuard.SideEffect.DELETE.id, blocked.category)
        // 전송을 시키지 않은 발화는 여전히 막는다
        val sendBlocked = ActionScopeGuard.evaluateTargetTap("인스타 열어줘", ActionScopeGuard.Target(label = "전송"))
        assertNotNull(sendBlocked)
        assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, sendBlocked!!.reasonCode)
        assertEquals(ActionScopeGuard.SideEffect.SEND.id, sendBlocked.category)
    }

    @Test
    fun awaitingGoalInjectionExpiresAfterFortyFiveSeconds() {
        // v1.2.10-test (code 77): 20초 → 45초. 질문을 들은 뒤 20초 넘게 생각해도 짧은 답("어", "기본 카메라")이
        //  문맥을 잃고 비동작으로 막히던 문제를 고치기 위해, 대기 문맥 창을 승인·확인 슬롯 유효시간(45초)과 같게 맞췄다.
        assertEquals(45_000L, ActionScopeTracker.AWAITING_GOAL_TTL_MS)
        assertEquals(45_000L, ActionScopeTracker.FOLLOWUP_GOAL_TTL_MS)
        var now = 1_000_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사랑래라 보내줘")
        t.requestSendClarify("사랑해", now)
        t.onTurnCompleted()
        assertEquals("AWAITING_CLARIFY", t.currentGoalStatus())
        now += 20_000L
        assertEquals("사랑래라 보내줘", t.currentGoal())
        now += 25_000L
        assertEquals("사랑래라 보내줘", t.currentGoal())
        now += 1L
        assertEquals("", t.currentGoal())
        assertNull(t.activeGoalValue())
    }
}
