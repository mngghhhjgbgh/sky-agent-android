package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 67.1, Round 3 적대적 리뷰 반영): 되묻기·오작동 방지 회귀 테스트.
 *  - "음" 같은 첫 STT 조각이 확인 대기 슬롯을 지우지 않는다(누적 자막에서 재판정).
 *  - 거부("아니")는 관찰 전용으로 멈춘다.
 *  - 조언 질문("지금 결제해도 돼?")·관찰 질문("이 글 읽어줄 수 있어?", "여기 검색 버튼 있어?")은 조작하지 않는다.
 *  - SEND 권한은 발화 직후 1턴·input_text 1턴 맥락까지만 상속한다.
 *  - 화면이 바뀐 뒤에는 유령 pending 승인이 남지 않는다.
 */
class ActionScopeGuardCode67Round3Test {

    private val deleteTarget = ActionScopeGuard.Target(label = "삭제", resId = "delete_button", iconHint = "delete")
    private val sendTarget = ActionScopeGuard.Target(label = "보내기", resId = "composer_send", iconHint = "send")

    @Test
    fun adviceQuestionsWithGatedSideEffectStayObserveOnly() {
        for (u in listOf("지금 결제해도 돼?", "이거 삭제해도 될까?", "여기서 전화해도 돼?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue(p.observeOnly)
            assertTrue(p.allowedSideEffects.isEmpty())
        }
        assertEquals(ActionScopeGuard.Intent.EXECUTE, ActionScopeGuard.analyze("설정 들어가도 돼?").intent)
    }

    @Test
    fun explicitObserveCueWinsOverRequestQuestionForm() {
        for (u in listOf("이 글 읽어줄 수 있어?", "이 화면 설명해줄 수 있어?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue(p.observeOnly)
        }
        assertEquals(ActionScopeGuard.Intent.EXECUTE, ActionScopeGuard.analyze("볼륨 좀 줄여줄 수 있어?").intent)
    }

    @Test
    fun englishNounQuestionsStayObserveOnly() {
        for (u in listOf("is there a delete button?", "where is the call button?", "here search button?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue("[$u] no side effects", p.allowedSideEffects.isEmpty())
        }
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, ActionScopeGuard.analyze("여기 검색 버튼 있어?").intent)
        // 명령형은 여전히 실행한다.
        assertEquals(ActionScopeGuard.Intent.EXECUTE, ActionScopeGuard.analyze("delete this").intent)
    }

    @Test
    fun passiveFirstSttChunkKeepsPendingSlotUntilConfirmChunkArrives() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        assertNotNull(t.pendingConfirmationValue())
        // 첫 조각 "음" 은 수동 추임새 — 대기 슬롯을 지우지 않는다.
        t.onNewTurn("음")
        assertNotNull("pending slot must survive passive first chunk", t.pendingConfirmationValue())
        // 누적 자막 "음, 응 눌러" 에서 확정된다.
        t.onUtterance("음, 응 눌러")
        assertNull(t.pendingConfirmationValue())
        assertTrue(ActionScopeGuard.SideEffect.DELETE in t.currentProfile().allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), deleteTarget))
    }

    @Test
    fun streamingConfirmInSameTurnViaOnUtteranceAlsoWorks() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        t.onNewTurn("음")
        t.onUtterance("음")
        assertNotNull(t.pendingConfirmationValue())
        t.onUtterance("음 응 그걸로")
        assertNull(t.pendingConfirmationValue())
        assertTrue(ActionScopeGuard.SideEffect.DELETE in t.currentProfile().allowedSideEffects)
    }

    @Test
    fun denialLocksIntoObserveOnlyStop() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        t.onNewTurn("아니")
        assertNull(t.pendingConfirmationValue())
        assertTrue("denial must not fall through to EXECUTE", t.currentProfile().observeOnly)
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, t.currentProfile().intent)
        assertNotNull("tap must be blocked after denial", t.checkTool("tap"))
        // 거부 뒤 새 실행 요청이 명확하면("아니 그거 말고 두 번째 눌러") 일반 실행으로 돌아간다.
        t.onNewTurn("아니 그거 말고 두 번째 눌러")
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
        assertNull(t.checkTool("tap"))
    }

    @Test
    fun sendPermissionInheritedThroughAckOnlyForOneTurn() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("디엠 보내")
        assertTrue(ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        t.onNewTurn("응 해")
        assertTrue(ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        t.onNewTurn("계속")
        assertFalse("SEND must not linger across repeated continuation turns",
            ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
    }

    @Test
    fun screenChangeInvalidatesStalePendingConfirmation() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        assertNotNull(t.pendingConfirmationValue())
        // 모델이 다른 버튼을 눌러 화면이 실제로 바뀌면 이전 대기 슬롯은 무효다.
        t.noteExecuted(succeeded = true, screenChanged = true)
        assertNull("stale pending must be cleared on screen change", t.pendingConfirmationValue())
        t.onNewTurn("응")
        assertFalse("stale approval must not grant SEND", ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
    }

    @Test
    fun generalNextTurnKeepsInputTextSendContextForOneTurnOnly() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("수연이한테 안녕 적어줘")
        t.recordInputText("com.kakao.talk")
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        // 다음 턴 일반 발화("파란 버튼 눌러줘")에도 문맥 1턴 유지(재차단·재질문 방지).
        t.onNewTurn("파란 버튼 눌러줘")
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        // 그 다음 턴은 만료.
        t.onNewTurn("설정 열어")
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
    }
}
