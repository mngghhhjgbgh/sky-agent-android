package com.skyagent.app.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 68): 못 알아들었을 때 1회 확인 질문 슬롯(ActionScopeTracker) 테스트.
 *  - 확인 대기 중에는 같은 문구의 input_text 가 허용되지 않는다.
 *  - 사용자가 "응/어/맞아"라고 답하면 같은 문구가 1회 허용되고, 한 번 쓰면 소모된다.
 *  - "음" 같은 첫 STT 조각은 대기를 유지하고, 누적 자막에서 확정된다.
 *  - 부정("아니")은 관찰 전용으로 멈춘다 / 무관한 새 요청은 대기 슬롯을 해제한다.
 */
class ActionScopeGuardCode68ClarifyTest {

    @Test
    fun clarifySlotOpensAsksOnceAndPassesAfterYes() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", now)
        // 질문하기 전에는 같은 문구 input_text 불가
        assertNotNull(t.pendingClarifyValue())
        assertFalse(t.isSendTextConfirmed("사랑해"))
        // 긍정 답 → 같은 문구 1회 허용
        t.onNewTurn("응")
        assertNull(t.pendingClarifyValue())
        assertTrue(t.isSendTextConfirmed("사랑해"))
        assertTrue(t.isSendTextConfirmed("사랑해!"))
        assertFalse(t.isSendTextConfirmed("잘 자"))
        assertFalse(t.isLocked())
        // input_text 실행 후 소모
        t.recordInputText("com.instagram.android")
        assertFalse(t.isSendTextConfirmed("사랑해"))
    }

    @Test
    fun negativeReplyStopsTurnAsObserveOnly() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", 1_000L)
        t.onNewTurn("아니")
        assertNull(t.pendingClarifyValue())
        assertFalse(t.isSendTextConfirmed("사랑해"))
        assertTrue(t.currentProfile().observeOnly)
    }

    @Test
    fun passiveFirstChunkKeepsSlotAndAccumulatedSubtitleConfirms() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", 1_000L)
        t.onNewTurn("음")
        assertNotNull(t.pendingClarifyValue())
        t.onUtterance("음, 응 맞아")
        assertNull(t.pendingClarifyValue())
        assertTrue(t.isSendTextConfirmed("사랑해"))
        // 보내기 맥락(SEND)이 확인 턴에서도 유지된다
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
    }

    @Test
    fun expiredClarifySlotIsIgnored() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", now)
        now += ClarificationPolicy.CONFIRM_TTL_MS + 1_000L
        t.onNewTurn("응")
        assertNull(t.pendingClarifyValue())
        assertFalse(t.isSendTextConfirmed("사랑해"))
    }

    @Test
    fun negativeReplyWithCancelPhraseStopsNotCorrects() {
        // R3-01: 부정어 + 취소·거절 표현은 정정이 아니라 중단이다.
        assertFalse(ActionScopeGuard.isCorrectionPayload("아니 보내지 마"))
        assertFalse(ActionScopeGuard.isCorrectionPayload("아니야 취소해"))
        assertFalse(ActionScopeGuard.isCorrectionPayload("아니 됐어"))
        assertFalse(ActionScopeGuard.isCorrectionPayload("아니 안 보낼래"))
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", 1_000L)
        t.onNewTurn("아니 보내지 마")
        assertNull(t.pendingClarifyValue())
        assertTrue(t.currentProfile().observeOnly)
        assertFalse(t.currentProfile().sendContextUnlocked)
    }

    @Test
    fun negativeReplyWithNewPayloadIsCorrectionNotStop() {
        // R2-04: "아니 보고 싶어" 처럼 부정어 뒤에 새 내용이 있으면 작업 종료가 아니라 SEND 맥락을 유지한 정정으로 처리한다.
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", 1_000L)
        t.onNewTurn("아니 보고 싶어")
        assertNull(t.pendingClarifyValue())
        assertFalse(t.isSendTextConfirmed("사랑해"))
        assertFalse(t.currentProfile().observeOnly)
        assertTrue(t.currentProfile().sendContextUnlocked)
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertTrue(ActionScopeGuard.isCorrectionPayload("아니 보고 싶어"))
        assertFalse(ActionScopeGuard.isCorrectionPayload("아니"))
    }

    @Test
    fun unrelatedOtherSideEffectRequestIsNotConfirmReply() {
        // 대기 중 다른 부작용 동작("좋아요 눌러")을 말하면 확인 답이 아니라 새 요청으로 본다.
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", 1_000L)
        t.onNewTurn("좋아요 눌러")
        assertNull(t.pendingClarifyValue())
        assertFalse(t.isSendTextConfirmed("사랑해"))
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.LIKE))
    }

    @Test
    fun newUnrelatedRequestReplacesPendingClarify() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("사랑래라보내줘")
        t.requestSendClarify("사랑해", 1_000L)
        t.onNewTurn("유튜브 열어줘")
        assertNull(t.pendingClarifyValue())
        assertFalse(t.isSendTextConfirmed("사랑해"))
        assertFalse(t.currentProfile().observeOnly)
    }
}
