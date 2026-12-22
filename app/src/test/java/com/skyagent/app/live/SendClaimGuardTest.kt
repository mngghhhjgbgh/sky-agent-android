package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6 (code 47): SendClaimGuard 단위 테스트.
 *  - 전송 미확인(DRAFT_READY / SEND_UNCERTAIN) 상태에서만 "보냈/전송했/sent" 클레임을 잡는다
 *  - 턴당 정확히 1회만 정정 문구를 돌려주고, 경고는 첫 감지에서만
 *  - 부정 표현("안 보냈", "not sent")은 클레임이 아니다
 *  - SENT_VERIFIED·새 사용자 턴·상태 TTL 에서는 잡지 않는다
 */
class SendClaimGuardTest {

    @Test
    fun idleStateNeverFlagsClaims() {
        val g = SendClaimGuard()
        val out = g.inspect("보냈어요!", 1_000L, ko = true)
        assertFalse(out.unverifiedClaim)
        assertFalse(out.shouldWarn)
        assertNull(out.correctionText)
        assertEquals(SendClaimGuard.SendState.IDLE, out.state)
    }

    @Test
    fun draftReadyFlagsKoreanClaimOncePerTurn() {
        val g = SendClaimGuard()
        g.onDraftTyped(1_000L)
        val first = g.inspect("메시지를 보냈어요", 1_100L, ko = true)
        assertTrue(first.unverifiedClaim)
        assertTrue(first.shouldWarn)
        assertNotNull(first.correctionText)
        assertTrue(first.correctionText!!.contains("sent_verified=false"))
        assertEquals(SendClaimGuard.SendState.DRAFT_READY, first.state)

        // 같은 턴에서 또 단정해도 경고·정정은 반복하지 않는다(무한 루프 방지)
        val second = g.inspect(" 방금 보냈어요", 1_500L, ko = true)
        assertTrue(second.unverifiedClaim)
        assertFalse(second.shouldWarn)
        assertNull(second.correctionText)
    }

    @Test
    fun uncertainStateFlagsEnglishClaimWithEnglishCorrection() {
        val g = SendClaimGuard()
        g.onSendAttempt(verified = false, nowMs = 2_000L)
        val out = g.inspect("Done, I sent it to her.", 2_100L, ko = false)
        assertTrue(out.unverifiedClaim)
        assertTrue(out.shouldWarn)
        assertNotNull(out.correctionText)
        assertTrue(out.correctionText!!.startsWith("[System check]"))
        assertEquals("sent", out.matched)
    }

    @Test
    fun verifiedSendNeverFlagsClaims() {
        val g = SendClaimGuard()
        g.onSendAttempt(verified = true, nowMs = 3_000L)
        val out = g.inspect("전송 완료했어요!", 3_100L, ko = true)
        assertFalse(out.unverifiedClaim)
        assertFalse(out.shouldWarn)
        assertNull(out.correctionText)
        assertEquals(SendClaimGuard.SendState.SENT_VERIFIED, out.state)
    }

    @Test
    fun negationIsNotAClaim() {
        val g = SendClaimGuard()
        g.onDraftTyped(1_000L)
        assertFalse(g.inspect("아직 안 보냈어요", 1_100L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 메시지를 못 보냈어요", 1_200L, ko = true).unverifiedClaim)
        val g2 = SendClaimGuard()
        g2.onSendAttempt(false, 1_000L)
        assertFalse(g2.inspect("It is not sent yet", 1_100L, ko = false).unverifiedClaim)
        assertFalse(g2.inspect("I haven't sent it", 1_200L, ko = false).unverifiedClaim)
    }

    @Test
    fun claimSplitAcrossDeltasIsDetectedOnceComplete() {
        val g = SendClaimGuard()
        g.onSendAttempt(false, 1_000L)
        assertFalse(g.inspect("지금 전송", 1_100L, ko = true).unverifiedClaim)
        val out = g.inspect(" 완료했어요", 1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertTrue(out.shouldWarn)
        assertNotNull(out.correctionText)
    }

    @Test
    fun newUserTurnResetsCorrectionAllowanceAndState() {
        val g = SendClaimGuard()
        g.onDraftTyped(1_000L)
        assertNotNull(g.inspect("보냈어요", 1_100L, ko = true).correctionText)
        g.onModelTurnComplete()
        assertNull(g.inspect("보냈어요", 1_500L, ko = true).correctionText)
        // 새 사용자 턴이면 상태·정정 횟수가 초기화된다
        g.onNewUserTurn()
        assertEquals(SendClaimGuard.SendState.IDLE, g.currentState(2_000L))
        assertFalse(g.inspect("보냈어요", 2_100L, ko = true).unverifiedClaim)
        g.onDraftTyped(2_200L)
        assertNotNull(g.inspect("보냈어요", 2_300L, ko = true).correctionText)
    }

    @Test
    fun staleStateExpiresAfterTtl() {
        val g = SendClaimGuard()
        g.onDraftTyped(1_000L)
        assertEquals(SendClaimGuard.SendState.DRAFT_READY, g.currentState(1_000L + SendClaimGuard.STATE_TTL_MS))
        assertEquals(SendClaimGuard.SendState.IDLE, g.currentState(1_000L + SendClaimGuard.STATE_TTL_MS + 1))
        assertFalse(g.inspect("보냈어요", 1_000L + SendClaimGuard.STATE_TTL_MS + 2, ko = true).unverifiedClaim)
    }

    @Test
    fun claimPhrasesAndWording() {
        assertNotNull(SendClaimGuard.findClaim("전송 완료!"))
        assertNotNull(SendClaimGuard.findClaim("발송했어요"))
        assertNotNull(SendClaimGuard.findClaim("Message sent."))
        assertNotNull(SendClaimGuard.findClaim("It has been sent"))
        assertNotNull(SendClaimGuard.findClaim("전송되었습니다"))
        assertNull(SendClaimGuard.findClaim("consent is required"))
        assertNull(SendClaimGuard.findClaim("present the results"))
        assertEquals("전송 미확인 — 실제 전송 여부 확인 필요", SendClaimGuard.warningText(true))
        assertEquals("Send not verified", SendClaimGuard.warningText(false))
        assertTrue(SendClaimGuard.correctionText(false).contains("sent_verified=false"))
    }
}
