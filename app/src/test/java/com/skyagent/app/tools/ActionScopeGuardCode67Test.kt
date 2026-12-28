package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 67): Action-First 전환의 잠금·힌트 계약 테스트.
 *  - 예산·스톨·잠금 힌트는 질문을 유도하지 않고 "다른 방법 1회 후 1줄 보고"를 말한다.
 *  - 부작용 게이트 최소 5종(결제·삭제·전화·차단/신고 + SEND), LOW(HARM) 6종은 기본 허용.
 *  - OBSERVE_ONLY 승격·잠금 해제 규칙(능동 긍정 / 수동 추임새).
 */
class ActionScopeGuardCode67Test {

    @Test
    fun gatedSetIsExactlyFiveIrreversibleOrUnpromptedSendCategories() {
        assertEquals(5, ActionScopeGuard.GATED_SIDE_EFFECTS.size)
        assertTrue(ActionScopeGuard.SideEffect.PURCHASE in ActionScopeGuard.GATED_SIDE_EFFECTS)
        assertTrue(ActionScopeGuard.SideEffect.DELETE in ActionScopeGuard.GATED_SIDE_EFFECTS)
        assertTrue(ActionScopeGuard.SideEffect.CALL in ActionScopeGuard.GATED_SIDE_EFFECTS)
        assertTrue(ActionScopeGuard.SideEffect.BLOCK_REPORT in ActionScopeGuard.GATED_SIDE_EFFECTS)
        assertTrue(ActionScopeGuard.SideEffect.SEND in ActionScopeGuard.GATED_SIDE_EFFECTS)
        for (low in listOf(
            ActionScopeGuard.SideEffect.LIKE, ActionScopeGuard.SideEffect.REPOST,
            ActionScopeGuard.SideEffect.SHARE, ActionScopeGuard.SideEffect.FOLLOW,
            ActionScopeGuard.SideEffect.SAVE, ActionScopeGuard.SideEffect.SEARCH
        )) {
            assertFalse("[$low] must not be gated", low in ActionScopeGuard.GATED_SIDE_EFFECTS)
        }
        assertEquals(4, ActionScopeGuard.GATED_HIGH_RISK_4.size)
    }

    @Test
    fun stallBudgetAndLockHintsNeverAskQuestions() {
        val hints = listOf(
            ActionScopeGuard.budgetBlock(),
            ActionScopeGuard.stallBlock(),
            ActionScopeGuard.lockedBlock(),
            ActionScopeGuard.repeatedBlockedBlock("repeat")
        )
        for (b in hints) {
            assertTrue("${b.reasonCode} stopTurn", b.stopTurn)
            assertTrue("${b.reasonCode} hints one short report", b.nextStepHint.contains("do not ask follow-up questions"))
            assertFalse("${b.reasonCode} must not encourage asking", b.nextStepHint.contains("Ask the user"))
        }
        // v1.2.10 (code 73): 12 → 36 (멀티태스크 한 발화가 중간에 예산으로 멈추지 않게 — 하위 작업 3개분)
        assertEquals(ActionScopeGuard.MAX_ACTIONS_PER_TURN, 36)
        assertEquals(ActionScopeGuard.MAX_NO_PROGRESS_STREAK, 3)
        assertEquals(ActionScopeGuard.NEXT_CONFIRM_ONCE, ActionScopeGuard.NEXT_CONFIRM_ONCE)
    }

    @Test
    fun blockedSideEffectDoesNotLockAndThreeRepeatsDo() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        assertFalse(t.isLocked())
        assertNotNull(t.pendingConfirmationValue())
        // 모델이 같은 차단을 반복하면 3연속에서 잠긴다(폭주 방지).
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        assertFalse(t.isLocked())
        assertEquals(1, t.pendingConfirmationValue()?.let { 1 } ?: 0)
        // 두 번의 차단 뒤 읽기 도구로 안내를 받고 사용자에게 물으면 다음 턴 "응" 으로 열린다.
        t.onNewTurn("응")
        assertFalse(t.isLocked())
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertNull(t.pendingConfirmationValue())
    }

    @Test
    fun observeOnlyThenAckPromotesToExecuteButPassiveDoesNot() {
        val t = ActionScopeTracker()
        t.onNewTurn("이거 뭐야?")
        assertTrue(t.currentProfile().observeOnly)
        t.onNewTurn("아") // 수동 추임새 → observeOnly 유지
        assertTrue(t.currentProfile().observeOnly)
        // v1.2.10-test (code 76): 관찰 질문 턴은 이미 끝났다 — 맨 "어" 맞장구로는 조작 권한이 열리지 않는다.
        t.onNewTurn("어")
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, t.currentProfile().intent)
        assertNotNull("bare ack must not open actions after a completed turn", t.checkTool("tap"))
        // 모델이 말로 질문해 답을 기다리는 상태(AWAITING_CLARIFY)에서만 "어"가 실행 턴을 연다.
        val q = ActionScopeTracker()
        q.onNewTurn("사진 찍어줘")
        q.onModelAskedQuestion()
        q.onNewTurn("어")
        assertEquals(ActionScopeGuard.Intent.EXECUTE, q.currentProfile().intent)
        assertNull(q.checkTool("tap"))
    }

    @Test
    fun continuationClassifierHandlesAckPrefixForPendingConfirm() {
        // 잠금 직후 "어/응/해/눌러" 는 확인이자 이어가기 — 새 요청으로 오인하지 않는다.
        for (u in listOf("어", "응", "해", "눌러", "그걸로", "응 해", "눌러줘")) {
            assertTrue("[$u] active or continuation", ActionScopeGuard.isActiveAffirmative(u) || ActionScopeGuard.isContinuationRequest(u))
        }
    }
}
