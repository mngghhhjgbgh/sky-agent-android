package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): PendingConfirmationPolicy — 부작용 확인 교착 해소 정책 단위 테스트.
 */
class PendingConfirmationPolicyTest {

    private fun pending(effect: ActionScopeGuard.SideEffect, at: Long = 1_000L) =
        PendingConfirmationPolicy.Pending(category = effect, targetLabel = "보내기", createdAtMs = at, turnId = 1L)

    @Test
    fun ttlIs20Seconds() {
        assertEquals(20_000L, PendingConfirmationPolicy.TTL_MS)
    }

    @Test
    fun generalSendConfirmedByShortAckWithinTtl() {
        val p = pending(ActionScopeGuard.SideEffect.SEND)
        val d = PendingConfirmationPolicy.evaluate(p, "어", 1_000L + 5_000L)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED, d.outcome)
        assertEquals(ActionScopeGuard.SideEffect.SEND, d.grantedEffect)
        assertNull(d.remaining)
    }

    @Test
    fun generalSendConfirmedByPressOrYesWords() {
        for (u in listOf("응", "네", "눌러", "눌러라", "해", "진행해", "보내", "그래", "맞아", "어 눌러")) {
            val d = PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.SEND), u, 2_000L)
            assertEquals("[$u] should confirm SEND", PendingConfirmationPolicy.Outcome.CONFIRMED, d.outcome)
        }
    }

    @Test
    fun highRiskPurchaseIsNotOpenedByBareOneSyllableAck() {
        val p = pending(ActionScopeGuard.SideEffect.PURCHASE)
        for (u in listOf("어", "응", "네", "그래", "맞아", "해")) {
            val d = PendingConfirmationPolicy.evaluate(p, u, 2_000L)
            assertEquals("[$u] must keep pending for PURCHASE", PendingConfirmationPolicy.Outcome.KEPT_PENDING, d.outcome)
            assertNull(d.grantedEffect)
        }
    }

    @Test
    fun highRiskPurchaseOpenedOnlyByNamedActionOrTargetPlusVerb() {
        val p = pending(ActionScopeGuard.SideEffect.PURCHASE).copy(targetLabel = "결제하기")
        for (u in listOf("응 결제해", "결제해", "결제해줘", "결제하기 눌러", "결제하기 눌러줘", "구매할래 결제")) {
            val d = PendingConfirmationPolicy.evaluate(p, u, 2_000L)
            assertEquals("[$u] should confirm PURCHASE", PendingConfirmationPolicy.Outcome.CONFIRMED, d.outcome)
            assertEquals(ActionScopeGuard.SideEffect.PURCHASE, d.grantedEffect)
        }
    }

    @Test
    fun highRiskGenericActionWordsWithoutCategoryOrTargetKeepPending() {
        // Gemini Round 2: 고위험에서는 범용 실행어 단독("응 해", "눌러", "해줘", "진행해")도 부족하다.
        val p = pending(ActionScopeGuard.SideEffect.PURCHASE).copy(targetLabel = "결제하기")
        for (u in listOf("응 해", "그래 해", "눌러", "눌러줘", "해줘", "해", "진행해", "오케이 해")) {
            val d = PendingConfirmationPolicy.evaluate(p, u, 2_000L)
            assertEquals("[$u] must keep pending for PURCHASE", PendingConfirmationPolicy.Outcome.KEPT_PENDING, d.outcome)
            assertNull(d.grantedEffect)
        }
        // 동작 이름이 아니라 동작 낱말만 있는 "그래 해/진행해" 는 고위험에서 보류 유지.
        assertEquals(PendingConfirmationPolicy.Outcome.KEPT_PENDING,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.CALL), "그래 해", 2_000L).outcome)
    }

    @Test
    fun highRiskDeleteAndBlockAndCallFollowSameTwoTierRule() {
        assertEquals("delete ack", PendingConfirmationPolicy.Outcome.KEPT_PENDING,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE), "응", 2_000L).outcome)
        assertEquals("delete named", PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE), "삭제해", 2_000L).outcome)
        assertEquals("delete target+verb", PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE).copy(targetLabel = "삭제"), "삭제 버튼 눌러", 2_000L).outcome)
        assertEquals("block ack", PendingConfirmationPolicy.Outcome.KEPT_PENDING,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.BLOCK_REPORT), "응 눌러", 2_000L).outcome)
        assertEquals("block named", PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.BLOCK_REPORT), "차단해", 2_000L).outcome)
        assertEquals("call ack", PendingConfirmationPolicy.Outcome.KEPT_PENDING,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.CALL), "응 해", 2_000L).outcome)
        assertEquals("call named", PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.CALL), "전화해", 2_000L).outcome)
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.PURCHASE))
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.DELETE))
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.BLOCK_REPORT))
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.CALL))
        assertEquals(4, PendingConfirmationPolicy.HIGH_RISK.size)
    }

    @Test
    fun denialCancelsPending() {
        val p = pending(ActionScopeGuard.SideEffect.DELETE)
        for (u in listOf("아니", "아니 취소", "취소", "하지 마", "하지마", "됐어", "그만", "말고")) {
            val d = PendingConfirmationPolicy.evaluate(p, u, 2_000L)
            assertEquals("[$u] must deny", PendingConfirmationPolicy.Outcome.DENIED, d.outcome)
            assertNull(d.remaining)
        }
    }

    @Test
    fun expiredPendingIsNoLongerConfirmed() {
        val p = pending(ActionScopeGuard.SideEffect.SEND, at = 1_000L)
        val at21s = PendingConfirmationPolicy.evaluate(p, "눌러", 1_000L + 20_001L)
        assertEquals(PendingConfirmationPolicy.Outcome.NONE, at21s.outcome)
        assertNull(at21s.grantedEffect)
        // 경계(정확히 20초)는 아직 유효
        val at20s = PendingConfirmationPolicy.evaluate(p, "눌러", 1_000L + 20_000L)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED, at20s.outcome)
    }

    @Test
    fun unrelatedUtteranceClearsPendingInsteadOfConfirming() {
        val p = pending(ActionScopeGuard.SideEffect.SEND)
        for (u in listOf("인스타 열어", "유튜브 틀어줘", "지금 몇 시야?", "화면에 뭐가 있어?")) {
            val d = PendingConfirmationPolicy.evaluate(p, u, 2_000L)
            assertEquals("[$u] should be treated as a new request", PendingConfirmationPolicy.Outcome.NONE, d.outcome)
        }
    }

    @Test
    fun requestForDifferentSideEffectIsNewRequestNotConfirmation() {
        // 좋아요 확인 대기 중 "삭제해" → 좋아요 확인이 아니라 다른 부작용 요청.
        val d = PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.LIKE), "삭제해", 2_000L)
        assertEquals(PendingConfirmationPolicy.Outcome.NONE, d.outcome)
        assertNull(d.grantedEffect)
    }

    @Test
    fun categoryIdRoundTrips() {
        assertEquals(ActionScopeGuard.SideEffect.SEND, PendingConfirmationPolicy.categoryOf("send"))
        assertEquals(ActionScopeGuard.SideEffect.BLOCK_REPORT, PendingConfirmationPolicy.categoryOf("block_report"))
        assertNull(PendingConfirmationPolicy.categoryOf(""))
        assertNull(PendingConfirmationPolicy.categoryOf("none"))
    }

    @Test
    fun pureAckAndAffirmativeHelpers() {
        assertTrue(PendingConfirmationPolicy.isPureAck("어"))
        assertTrue(PendingConfirmationPolicy.isPureAck("응."))
        assertFalse(PendingConfirmationPolicy.isPureAck("응 해"))
        assertFalse(PendingConfirmationPolicy.isAffirmative("인스타 열어"))
        assertFalse(PendingConfirmationPolicy.isAffirmative("유튜브 틀어줘"))
        assertTrue(PendingConfirmationPolicy.isAffirmative("응 해"))
        assertTrue(PendingConfirmationPolicy.isExplicitAcceptance(pending(ActionScopeGuard.SideEffect.DELETE), "응 삭제해"))
        assertFalse(PendingConfirmationPolicy.isExplicitAcceptance(pending(ActionScopeGuard.SideEffect.DELETE), "응"))
        assertFalse(PendingConfirmationPolicy.isExplicitAcceptance(pending(ActionScopeGuard.SideEffect.DELETE), "응 해"))
        assertNull(PendingConfirmationPolicy.evaluate(null, "눌러", 2_000L).grantedEffect)
    }
}
