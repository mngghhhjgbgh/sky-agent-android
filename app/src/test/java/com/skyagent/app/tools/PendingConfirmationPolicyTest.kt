package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): PendingConfirmationPolicy — 부작용 확인 교착 해소 정책 단위 테스트.
 * v1.2.9-test (code 67): 1단계 단회 확인 · TTL 45초 · 30자 긍정 · 고위험 4종도 짧은 긍정 1회로 CONFIRMED.
 */
class PendingConfirmationPolicyTest {

    private fun pending(effect: ActionScopeGuard.SideEffect, at: Long = 1_000L) =
        PendingConfirmationPolicy.Pending(category = effect, targetLabel = "보내기", createdAtMs = at, turnId = 1L)

    @Test
    fun ttlIs45Seconds() {
        assertEquals(45_000L, PendingConfirmationPolicy.TTL_MS)
        assertEquals(30, PendingConfirmationPolicy.MAX_REPLY_CHARS)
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
        for (u in listOf("응", "네", "눌러", "눌러라", "해", "진행해", "보내", "그래", "맞아", "어 눌러", "그거", "그걸로", "아 그거", "ㅇㅋ", "ㅇㅇ", "좋아", "오케이")) {
            val d = PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.SEND), u, 2_000L)
            assertEquals("[$u] should confirm SEND", PendingConfirmationPolicy.Outcome.CONFIRMED, d.outcome)
        }
    }

    @Test
    fun highRiskPurchaseIsConfirmedBySingleShortAck() {
        // code 67: 고위험 4종도 1단계 단회 확인 — 짧은 긍정 1회면 즉시 CONFIRMED.
        val p = pending(ActionScopeGuard.SideEffect.PURCHASE)
        for (u in listOf("어", "응", "네", "그래", "맞아", "해", "눌러", "ㅇㅋ", "그걸로", "아 그거", "응 해", "진행해")) {
            val d = PendingConfirmationPolicy.evaluate(p, u, 2_000L)
            assertEquals("[$u] should confirm PURCHASE", PendingConfirmationPolicy.Outcome.CONFIRMED, d.outcome)
            assertEquals(ActionScopeGuard.SideEffect.PURCHASE, d.grantedEffect)
            assertNull(d.remaining)
        }
    }

    @Test
    fun highRiskPurchaseNamedActionStillConfirms() {
        val p = pending(ActionScopeGuard.SideEffect.PURCHASE).copy(targetLabel = "결제하기")
        for (u in listOf("응 결제해", "결제해", "결제해줘", "결제하기 눌러", "결제하기 눌러줘", "구매할래 결제", "응 빨리 결제해서 마무리해줘")) {
            val d = PendingConfirmationPolicy.evaluate(p, u, 2_000L)
            assertEquals("[$u] should confirm PURCHASE", PendingConfirmationPolicy.Outcome.CONFIRMED, d.outcome)
            assertEquals(ActionScopeGuard.SideEffect.PURCHASE, d.grantedEffect)
        }
    }

    @Test
    fun highRiskDeleteBlockCallFollowSingleStepRule() {
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE), "응", 2_000L).outcome)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE), "삭제해", 2_000L).outcome)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.BLOCK_REPORT), "응 눌러", 2_000L).outcome)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.CALL), "응 해", 2_000L).outcome)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.CALL), "전화해", 2_000L).outcome)
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.PURCHASE))
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.DELETE))
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.BLOCK_REPORT))
        assertTrue(PendingConfirmationPolicy.HIGH_RISK.contains(ActionScopeGuard.SideEffect.CALL))
        assertEquals(4, PendingConfirmationPolicy.HIGH_RISK.size)
    }

    @Test
    fun passiveBackchannelDoesNotConfirm() {
        // "아/음/오" 같은 수동적 추임새는 확인 긍정이 아니다.
        for (u in listOf("아", "음", "오", "아하", "그렇구나")) {
            val d = PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE), u, 2_000L)
            assertEquals("[$u] must not confirm", PendingConfirmationPolicy.Outcome.NONE, d.outcome)
            assertNull(d.grantedEffect)
        }
    }

    @Test
    fun longReplyOver30CharsIsNotConfirmation() {
        val p = pending(ActionScopeGuard.SideEffect.DELETE)
        // 30자 이하 긍정은 확인.
        val short = "응 빨리 삭제해서 마무리해줘"
        assertTrue(short.replace(" ", "").length <= PendingConfirmationPolicy.MAX_REPLY_CHARS)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED, PendingConfirmationPolicy.evaluate(p, short, 2_000L).outcome)
        // 31자 이상은 새 요청으로 본다(NONE).
        val long = "응 빨리 삭제해서 마무리해줘 그리고 나머지 메시지들도 전부 다 확인하고 처리해줘"
        assertTrue(long.replace(" ", "").length > PendingConfirmationPolicy.MAX_REPLY_CHARS)
        assertEquals(PendingConfirmationPolicy.Outcome.NONE, PendingConfirmationPolicy.evaluate(p, long, 2_000L).outcome)
        assertFalse(PendingConfirmationPolicy.isAffirmative(long))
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
        val at46s = PendingConfirmationPolicy.evaluate(p, "눌러", 1_000L + 45_001L)
        assertEquals(PendingConfirmationPolicy.Outcome.NONE, at46s.outcome)
        assertNull(at46s.grantedEffect)
        // 경계(정확히 45초)는 아직 유효
        val at45s = PendingConfirmationPolicy.evaluate(p, "눌러", 1_000L + 45_000L)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED, at45s.outcome)
        // 44.999초도 유효
        val at44_999 = PendingConfirmationPolicy.evaluate(p, "응", 1_000L + 44_999L)
        assertEquals(PendingConfirmationPolicy.Outcome.CONFIRMED, at44_999.outcome)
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
        // 삭제 확인 대기 중 "결제해" → 삭제 확인이 아니라 다른 게이트 부작용 요청.
        val d = PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE), "결제해", 2_000L)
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
        assertTrue(PendingConfirmationPolicy.isAffirmative("그걸로"))
        assertTrue(PendingConfirmationPolicy.isAffirmative("아 그거"))
        assertFalse(PendingConfirmationPolicy.isAffirmative("아"))
        assertTrue(PendingConfirmationPolicy.isExplicitAcceptance(pending(ActionScopeGuard.SideEffect.DELETE), "응 삭제해"))
        assertFalse(PendingConfirmationPolicy.isExplicitAcceptance(pending(ActionScopeGuard.SideEffect.DELETE), "응"))
        assertNull(PendingConfirmationPolicy.evaluate(null, "눌러", 2_000L).grantedEffect)
    }

    // ------------------------------------------------------------ v1.2.9-test (code 67.1, Round 3): 오매칭 방지

    @Test
    fun unrelatedTopicWithNonGatedSideEffectDoesNotConfirmPurchaseOrDelete() {
        val purchase = pending(ActionScopeGuard.SideEffect.PURCHASE)
        val delete = pending(ActionScopeGuard.SideEffect.DELETE)
        for (u in listOf("유튜브 검색해", "이거 저장해", "좋아요 눌러", "이거 공유해줘")) {
            assertEquals("[$u] must not confirm PURCHASE", PendingConfirmationPolicy.Outcome.NONE,
                PendingConfirmationPolicy.evaluate(purchase, u, 2_000L).outcome)
            assertEquals("[$u] must not confirm DELETE", PendingConfirmationPolicy.Outcome.NONE,
                PendingConfirmationPolicy.evaluate(delete, u, 2_000L).outcome)
        }
    }

    @Test
    fun singleSyllableAndEnglishTokensDoNotMatchInsideOtherWords() {
        val p = pending(ActionScopeGuard.SideEffect.PURCHASE)
        for (u in listOf("open tiktok", "open google", "go back", "콜라 담아줘", "okay한지 확인해줘")) {
            assertFalse("[$u] not affirmative", PendingConfirmationPolicy.isAffirmative(u))
            assertEquals("[$u] must not confirm", PendingConfirmationPolicy.Outcome.NONE,
                PendingConfirmationPolicy.evaluate(p, u, 2_000L).outcome)
        }
        // 정확 토큰·동사형은 여전히 긍정이다.
        for (u in listOf("ok", "go ahead", "tap it", "콜", "눌러줘", "삭제해줘~~")) {
            assertTrue("[$u] affirmative", PendingConfirmationPolicy.isAffirmative(u))
        }
    }

    @Test
    fun questionLikeReplyDoesNotConfirm() {
        val p = pending(ActionScopeGuard.SideEffect.PURCHASE)
        for (u in listOf("결제 버튼 어디 있어?", "이거 진짜 결제야?", "뭐야 이거?", "설명해줘")) {
            assertFalse("[$u] not affirmative", PendingConfirmationPolicy.isAffirmative(u))
            assertEquals("[$u] must not confirm", PendingConfirmationPolicy.Outcome.NONE,
                PendingConfirmationPolicy.evaluate(p, u, 2_000L).outcome)
        }
        // 확인 대기 중 다른 부작용을 말해도 승인되지 않는다.
        assertEquals(PendingConfirmationPolicy.Outcome.NONE,
            PendingConfirmationPolicy.evaluate(pending(ActionScopeGuard.SideEffect.DELETE), "이거 삭제 말고 결제해", 2_000L).outcome)
    }
}
