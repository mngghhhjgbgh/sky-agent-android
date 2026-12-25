package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 69): 진행 중 작업(activeGoal) 수명주기 테스트.
 *
 * 제보: "인스타로 디엠 보내줘"라고만 했는데 이전에 일했던 여자친구 DM 방으로 들어감.
 * 원인 중 하나는 완료된 작업("아니몬한테 디엠 보내줘")이 재연결 컨텍스트([진행 중인 요청])로 계속 재주입되던 것.
 *  - 정상 턴 완료·취소·TTL 만료 후에는 currentGoal() 이 "" 이어야 한다(재연결 setup 에 안 붙는다).
 *  - 확인 질문·부작용 승인 대기·배치 잔여 단계가 있으면 상태와 함께 유지한다.
 *  - 새 독립 요청은 이전 목표를 대체한다.
 */
class ActionScopeGuardCode69GoalTest {

    private class Clock(var now: Long = 1_000_000L)

    private fun tracker(clock: Clock) = ActionScopeTracker(clock = { clock.now })

    @Test
    fun completedTurnNoLongerInjectsPreviousGoal() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("아니몬한테 인스타 디엠 보내줘")
        assertEquals("아니몬한테 인스타 디엠 보내줘", t.currentGoal())
        assertEquals("EXECUTING", t.currentGoalStatus())
        // 모델 턴 정상 종료(응답 완료) → 진행 중 작업 아님
        t.onTurnCompleted()
        assertEquals("", t.currentGoal())
        assertEquals("", t.currentGoalStatus())
        assertNull(t.activeGoalValue())
    }

    @Test
    fun newIndependentRequestDoesNotInheritOldGoalText() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("아니몬한테 인스타 디엠 보내줘")
        t.onTurnCompleted()
        c.now += 5_000L
        t.onNewTurn("인스타로 디엠 보내줘")
        assertEquals("인스타로 디엠 보내줘", t.currentGoal())
        assertFalse(t.currentGoal().contains("아니몬"))
    }

    @Test
    fun continuationRevivesRecentGoalOnlyWithinWindow() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("아니몬한테 인스타 디엠 보내줘")
        t.onTurnCompleted()
        c.now += 10_000L
        t.onNewTurn("계속해")
        assertEquals("아니몬한테 인스타 디엠 보내줘", t.currentGoal())
        assertEquals("EXECUTING", t.currentGoalStatus())
        // 완료 후 아주 오래 지난 "계속해"는 옛 목표를 되살리지 않는다.
        t.onTurnCompleted()
        c.now += ActionScopeTracker.RESUME_GOAL_WINDOW_MS + 1_000L
        t.onNewTurn("계속해")
        assertEquals("", t.currentGoal())
    }

    @Test
    fun awaitingClarifyKeepsGoalWithWaitingStatus() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("사랑래라 보내줘")
        t.requestSendClarify("사랑해", c.now)
        t.onTurnCompleted()
        assertEquals("AWAITING_CLARIFY", t.currentGoalStatus())
        assertEquals("사랑래라 보내줘", t.currentGoal())
        // 긍정 답 → 실행 단계로 복귀
        c.now += 1_000L
        t.onNewTurn("응")
        assertEquals("EXECUTING", t.currentGoalStatus())
        assertEquals("사랑래라 보내줘", t.currentGoal())
        // 실행까지 끝난 턴은 비운다
        t.recordInputText("com.instagram.android")
        t.onTurnCompleted()
        assertEquals("", t.currentGoal())
    }

    @Test
    fun awaitingConfirmKeepsGoalWithWaitingStatus() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("이 사진 삭제해줘")
        t.noteBlocked(
            ActionScopeGuard.REASON_SIDE_EFFECT,
            stopTurn = true,
            category = ActionScopeGuard.SideEffect.DELETE.id,
            targetLabel = "사진"
        )
        t.onTurnCompleted()
        assertEquals("AWAITING_CONFIRM", t.currentGoalStatus())
        assertEquals("이 사진 삭제해줘", t.currentGoal())
        // 승인 → 실행 단계로 복귀
        c.now += 1_000L
        t.onNewTurn("응")
        assertEquals("EXECUTING", t.currentGoalStatus())
        assertEquals("이 사진 삭제해줘", t.currentGoal())
    }

    @Test
    fun pendingChecklistKeepsGoalActive() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("인스타로 디엠 보내줘")
        t.onTurnCompleted(keepForPendingWork = true)
        assertEquals("EXECUTING", t.currentGoalStatus())
        assertEquals("인스타로 디엠 보내줘", t.currentGoal())
    }

    @Test
    fun activeGoalExpiresAfterTtl() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("인스타로 디엠 보내줘")
        c.now += ActionScopeTracker.ACTIVE_GOAL_TTL_MS + 1L
        assertEquals("", t.currentGoal())
        assertNull(t.activeGoalValue())
    }

    @Test
    fun interruptedGoalIsNotInjectedButCanResume() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("아니몬한테 인스타 디엠 보내줘")
        t.onInterrupted()
        // 바지인 직후 재연결에는 주입하지 않는다
        assertEquals("", t.currentGoal())
        // 이어가기 발화가 오면 곧바로 다시 연다(40초 이내)
        c.now += 5_000L
        t.onNewTurn("계속해")
        assertEquals("아니몬한테 인스타 디엠 보내줘", t.currentGoal())
        // 인터럽트 후 오래 지났으면 만료된다
        t.onInterrupted()
        c.now += ActionScopeTracker.INTERRUPTED_GOAL_TTL_MS + 1_000L
        assertEquals("", t.currentGoal())
        t.onNewTurn("계속해")
        assertEquals("", t.currentGoal())
    }

    @Test
    fun hardCancelClosesGoal() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("아니몬한테 인스타 디엠 보내줘")
        t.onNewTurn("그만")
        assertEquals("", t.currentGoal())
        assertTrue(ActionScopeGuard.isHardCancelRequest("하지마"))
        assertTrue(ActionScopeGuard.isHardCancelRequest("취소해"))
        assertFalse(ActionScopeGuard.isHardCancelRequest("뒤로 가"))
    }

    @Test
    fun clarifyDenyClosesGoal() {
        val c = Clock()
        val t = tracker(c)
        t.onNewTurn("사랑래라 보내줘")
        t.requestSendClarify("사랑해", c.now)
        t.onNewTurn("아니")
        assertEquals("", t.currentGoal())
        assertNull(t.activeGoalValue())
    }

    @Test
    fun continuationAccumulationKeepsGoalText() {
        val c = Clock()
        val t = tracker(c)
        // 첫 조각이 짧은 긍정("어")처럼 들어와도 누적 발화가 새 요청이면 그 문장이 목표가 된다.
        t.onNewTurn("어")
        t.onUtterance("어 인스타로 디엠 보내줘")
        assertEquals("어 인스타로 디엠 보내줘", t.currentGoal())
    }
}
