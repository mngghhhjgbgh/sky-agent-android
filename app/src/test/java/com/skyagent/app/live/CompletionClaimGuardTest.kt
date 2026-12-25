package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 66): CompletionClaimGuard — 일반 완료 보고 클레임 가드 테스트.
 */
class CompletionClaimGuardTest {

    private fun signal(
        tool: String,
        result: String = "",
        status: String = "ok",
        submit: Boolean = false,
        textVerified: Boolean? = null,
        sentVerified: Boolean? = null,
        sendChecked: Boolean = false,
        toggleChanged: Boolean = false,
        targetLabel: String = ""
    ) = CompletionClaimGuard.ToolSignal(
        tool = tool, verificationResult = result, status = status, submit = submit,
        textVerified = textVerified, sentVerified = sentVerified, sendChecked = sendChecked,
        toggleChanged = toggleChanged, targetLabel = targetLabel
    )

    @Test
    fun noEvidenceClaimIsFlaggedOncePerTurn() {
        val g = CompletionClaimGuard()
        val first = g.inspect("인스타그램 열었어요", 1_000L, ko = true)
        assertTrue(first.unverifiedClaim)
        assertTrue(first.shouldWarn)
        assertEquals(CompletionClaimGuard.ClaimKind.OPEN, first.kind)
        assertNotNull(first.correctionText)
        assertTrue(first.correctionText!!.contains("verification.result=unverified"))
        assertFalse(first.correctionText!!.startsWith("["))

        // 같은 턴에서 또 단정해도 경고·정정은 반복하지 않는다(루프 방지)
        val second = g.inspect(" 방금 열었어요", 1_500L, ko = true)
        // OPEN 은 여전히 미검증이지만 이미 정정했으므로 새 정정 없음
        assertTrue(second.unverifiedClaim)
        assertFalse(second.shouldWarn)
        assertNull(second.correctionText)
    }

    @Test
    fun verifiedOpenAllowsClaim() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        val out = g.inspect("인스타그램 열었어요", 1_100L, ko = true)
        assertFalse(out.unverifiedClaim)
        assertFalse(out.shouldWarn)
        assertNull(out.correctionText)
    }

    @Test
    fun unverifiedOrFailedToolStillFlagsClaim() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "open_app", result = "unverified"), 1_000L)
        val out = g.inspect("열었어요", 1_100L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.EvidenceState.UNVERIFIED, out.evidence)
        assertNotNull(out.correctionText)
    }

    @Test
    fun sendClaimHonorsSentVerifiedAndDraftStates() {
        val g = CompletionClaimGuard()
        // 입력만 됨 → 초안 상태
        g.onToolSignal(
            signal(tool = "input_text", result = "verified", status = "typed_not_sent", textVerified = true, sentVerified = false, sendChecked = false),
            1_000L
        )
        assertEquals(CompletionClaimGuard.EvidenceState.DRAFT_READY, g.evidenceOf(CompletionClaimGuard.ClaimKind.SEND, 1_100L))
        val draft = g.inspect("메시지 보냈어요", 1_100L, ko = true)
        assertTrue(draft.unverifiedClaim)
        assertTrue(draft.correctionText!!.contains("sent_verified=false"))

        // 전송 미확인
        val g2 = CompletionClaimGuard()
        g2.onToolSignal(
            signal(tool = "tap_text", result = "unverified", status = "send_uncertain", sentVerified = false, sendChecked = true),
            1_000L
        )
        assertTrue(g2.inspect("Sent it!", 1_100L, ko = false).unverifiedClaim)

        // 전송 확인됨
        val g3 = CompletionClaimGuard()
        g3.onToolSignal(
            signal(tool = "input_text", result = "verified", status = "ok", submit = true, textVerified = true, sentVerified = true, sendChecked = true),
            1_000L
        )
        val ok = g3.inspect("메시지 보냈어요", 1_100L, ko = true)
        assertFalse(ok.unverifiedClaim)
        assertNull(ok.correctionText)
    }

    @Test
    fun toggleClaimNeedsVerifiedToggleEvidence() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "tap_id", result = "verified", toggleChanged = true), 1_000L)
        assertFalse(g.inspect("알림 켰어요", 1_100L, ko = true).unverifiedClaim)

        val g2 = CompletionClaimGuard()
        g2.onToolSignal(signal(tool = "tap_id", result = "verified", toggleChanged = false), 1_000L)
        // 토글 변화가 확인되지 않았으므로 "켰어요" 는 클레임
        assertTrue(g2.inspect("알림 켰어요", 1_100L, ko = true).unverifiedClaim)
    }

    @Test
    fun searchTypeBackScrollHomeVerification() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "tap_id", result = "verified", targetLabel = "검색"), 1_000L)
        assertFalse(g.inspect("검색했어요", 1_100L, ko = true).unverifiedClaim)

        val g2 = CompletionClaimGuard()
        g2.onToolSignal(signal(tool = "input_text", result = "verified", status = "typed_not_sent", textVerified = true, sentVerified = false), 1_000L)
        assertFalse(g2.inspect("입력했어요", 1_100L, ko = true).unverifiedClaim)
        assertTrue(g2.inspect("뒤로 갔어요", 1_200L, ko = true).unverifiedClaim)

        val g3 = CompletionClaimGuard()
        g3.onToolSignal(signal(tool = "press_back", result = "verified"), 1_000L)
        assertFalse(g3.inspect("뒤로 갔어요", 1_100L, ko = true).unverifiedClaim)

        val g4 = CompletionClaimGuard()
        g4.onToolSignal(signal(tool = "scroll", result = "verified"), 1_000L)
        assertFalse(g4.inspect("스크롤했어요", 1_100L, ko = true).unverifiedClaim)

        val g5 = CompletionClaimGuard()
        g5.onToolSignal(signal(tool = "press_home", result = "verified"), 1_000L)
        assertFalse(g5.inspect("홈으로 갔어요", 1_100L, ko = true).unverifiedClaim)
    }

    @Test
    fun doneClaimNeedsVerifiedActionAndNoUnresolved() {
        // 아무 증거도 없이 "다 했어요" → 클레임
        val g = CompletionClaimGuard()
        assertTrue(g.inspect("다 했어요", 1_000L, ko = true).unverifiedClaim)

        // 검증된 동작만 있으면 "다 했어요" 통과
        val g2 = CompletionClaimGuard()
        g2.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        assertFalse(g2.inspect("다 했어요", 1_100L, ko = true).unverifiedClaim)

        // 미확인 동작이 하나라도 남아 있으면 통과 불가
        val g3 = CompletionClaimGuard()
        g3.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        g3.onToolSignal(signal(tool = "tap_text", result = "unverified"), 1_100L)
        val out = g3.inspect("전부 완료했어요", 1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.DONE, out.kind)
        assertTrue(out.correctionText!!.contains("verification.result=unverified"))
    }

    @Test
    fun negationQuestionAndUncertainFormsAreNotClaims() {
        val g = CompletionClaimGuard()
        assertFalse(g.inspect("아직 안 열었어요", 1_100L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 열지 못했어요", 1_200L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 열었나요?", 1_300L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 열었는지 확인해볼게요", 1_400L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" It is not opened yet", 1_500L, ko = false).unverifiedClaim)
        assertFalse(g.inspect(" Did I open it?", 1_600L, ko = false).unverifiedClaim)
    }

    @Test
    fun postNegationConcessiveAndConditionalFormsAreNotClaims() {
        // v1.2.9-test (code 66.2): 정상적인 실패 보고·관형/조건절을 클레임으로 잡지 않는다
        val g = CompletionClaimGuard()
        assertFalse(g.inspect("전송 버튼을 눌렀는데 반응이 없어요", 1_100L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 설정을 바꿨지만 그대로예요", 1_200L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 아까 열었던 창에서 봤어요", 1_300L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 검색했을 때 나오는 메뉴", 1_400L, ko = true).unverifiedClaim)
        assertFalse(g.inspect(" 실패했으면 다시 해볼게요", 1_500L, ko = true).unverifiedClaim)
    }

    @Test
    fun sentenceBoundaryStopsCrossSentenceExemption() {
        // v1.2.9-test (code 66.3): 다음 문장의 "없"이 앞 문장의 허위 완료를 면제하지 않는다
        val g = CompletionClaimGuard()
        val out = g.inspect("메시지 보냈어요. 다른 건 없나요?", 1_100L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.SEND, out.kind)

        // 앞 문장의 "실패"도 새 문장을 면제하지 않는다
        val g2 = CompletionClaimGuard()
        val out2 = g2.inspect("아까 실패했어요. 이번엔 열었어요", 1_100L, ko = true)
        assertTrue(out2.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.OPEN, out2.kind)
    }

    @Test
    fun warnOnlyDoesNotConsumeCorrection() {
        val g = CompletionClaimGuard()
        g.append("메시지 보냈어요")
        val w = g.warnOnly(1_000L)
        assertTrue(w.unverifiedClaim)
        assertTrue(w.shouldWarn)
        assertNull(w.correctionText)
        // turnComplete 판정에서는 경고는 반복하지 않지만 정정 문구는 이번 턴 처음으로 나온다
        val turn = g.evaluateTurn(1_100L, ko = true)
        assertTrue(turn.unverifiedClaim)
        assertFalse(turn.shouldWarn)
        assertNotNull(turn.correctionText)
    }

    @Test
    fun newToolSignalReleasesCorrectionMute() {
        val g = CompletionClaimGuard()
        g.onCorrectionInjected()
        g.append("죄송해요, 보냈어요라고 잘못 말했어요")
        assertFalse(g.evaluateTurn(1_000L, ko = true).unverifiedClaim)
        // 새 도구 응답이 오면 음소거를 풀고 다음 발화를 다시 검사한다
        g.onToolSignal(signal(tool = "scroll", result = "unverified"), 1_100L)
        g.append(" \n인스타그램 열었어요")
        val out = g.evaluateTurn(1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.OPEN, out.kind)
    }

    @Test
    fun correctionTurnIsMutedAndTurnEvaluationWorks() {
        val g = CompletionClaimGuard()
        // 스트리밍 대신 turnComplete 시점 평가: 조각을 누적하고 evaluateTurn 으로 1회 판정
        g.append("메시지 ")
        g.append("보냈어요")
        val first = g.evaluateTurn(1_000L, ko = true)
        assertTrue(first.unverifiedClaim)
        assertNotNull(first.correctionText)

        // 정정 주입 직후의 모델 응답 1턴은 음소거(자기 정정 재발화 오탐 방지)
        g.onCorrectionInjected()
        g.append("죄송해요, 보냈어요라고 잘못 말씀드렸어요")
        assertFalse(g.evaluateTurn(1_500L, ko = true).unverifiedClaim)
        g.onModelTurnComplete()

        // 다음 새 턴에서 쿨다운이 지나면 다시 잡는다
        g.onNewUserTurn()
        g.append("인스타그램 열었어요")
        val next = g.evaluateTurn(6_000L, ko = true)
        assertTrue(next.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.OPEN, next.kind)
        assertNotNull(next.correctionText)
    }

    @Test
    fun earlierSatisfiedClaimDoesNotMaskLaterUnverifiedClaim() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        assertNull(g.inspect("인스타그램 열었어요. ", 1_100L, ko = true).correctionText)
        // 같은 턴에 이어서 검증되지 않은 전송 클레임 → 잡아야 한다
        val out = g.inspect("그리고 메시지 보냈어요", 1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.SEND, out.kind)
        assertNotNull(out.correctionText)
    }

    @Test
    fun englishClaimsAndCorrections() {
        val g = CompletionClaimGuard()
        val out = g.inspect("I sent the message — all done!", 1_100L, ko = false)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.SEND, out.kind)
        assertTrue(out.correctionText!!.startsWith("System check"))
        assertTrue(out.correctionText!!.contains("sent_verified=false"))
        assertEquals("Send not verified", CompletionClaimGuard.warningText(out.kind, false))
        assertEquals("Completion not verified", CompletionClaimGuard.warningText(CompletionClaimGuard.ClaimKind.OPEN, false))
    }

    @Test
    fun cooldownAndNewUserTurnSemantics() {
        val g = CompletionClaimGuard()
        assertNotNull(g.inspect("열었어요", 1_000L, ko = true).correctionText)
        // 새 사용자 턴이면 정정 허용이 다시 열리지만 쿨다운(4초) 안이면 정정하지 않는다
        g.onNewUserTurn()
        val again = g.inspect("열었어요", 2_000L, ko = true)
        assertTrue(again.unverifiedClaim)
        assertTrue(again.shouldWarn)
        assertNull(again.correctionText)
        // 쿨다운이 지나면 다시 1회 정정
        val later = g.inspect(" 열었어요", 6_000L, ko = true)
        assertTrue(later.unverifiedClaim)
        assertNotNull(later.correctionText)
    }

    @Test
    fun evidenceExpiresAfterTtl() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        assertFalse(g.inspect("열었어요", 1_500L, ko = true).unverifiedClaim)

        val g2 = CompletionClaimGuard()
        g2.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        val t = 1_000L + CompletionClaimGuard.STATE_TTL_MS + 10
        assertEquals(CompletionClaimGuard.EvidenceState.NONE, g2.evidenceOf(CompletionClaimGuard.ClaimKind.OPEN, t))
        assertTrue(g2.inspect("열었어요", t, ko = true).unverifiedClaim)
    }

    @Test
    fun modelTurnCompleteClearsAccumulatedTranscriptOnly() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "open_app", result = "unverified"), 1_000L)
        assertFalse(g.inspect("열", 1_100L, ko = true).unverifiedClaim)
        // 문장이 이어져 완성형이 되면 잡는다
        val out = g.inspect("었어요", 1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        g.onModelTurnComplete()
        // 누적 자막이 비워졌으므로 다음 조각의 이전 문장은 다시 보지 않는다
        assertFalse(g.inspect(" 그리고", 1_300L, ko = true).unverifiedClaim)
        assertNotNull(out.correctionText)
    }

    // ------------------------------------------------------------ v1.2.9-test (code 67): 오탐 정정 완화

    @Test
    fun earlierUnverifiedTapAfterLaterVerifiedStepDoesNotTriggerCorrection() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "tap_text", result = "unverified"), 1_000L)
        g.onToolSignal(signal(tool = "input_text", result = "verified", textVerified = true), 1_100L)
        // 앞선 중간 tap unverified 는 뒤이은 verified 로 목표가 달성된 것으로 보고 정정하지 않는다.
        val out = g.inspect("눌렀어요", 1_200L, ko = true)
        assertFalse(out.unverifiedClaim)
        assertNull(out.correctionText)
    }

    @Test
    fun laterUnverifiedActionIsStillFlaggedEvenAfterVerifiedStep() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        g.onToolSignal(signal(tool = "tap_text", result = "unverified"), 1_100L)
        val out = g.inspect("눌렀어요", 1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.TAP, out.kind)
        assertNotNull(out.correctionText)
    }

    @Test
    fun unverifiedSendIsStillCorrectedEvenAfterEarlierVerifiedStep() {
        val g = CompletionClaimGuard()
        g.onToolSignal(signal(tool = "input_text", result = "verified", textVerified = true), 1_000L)
        g.onToolSignal(signal(tool = "tap_text", result = "unverified", sendChecked = true, sentVerified = false), 1_100L)
        val out = g.inspect("보냈어요", 1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.SEND, out.kind)
        assertNotNull(out.correctionText)
    }

    @Test
    fun screenChangedSoftUnverifiedTapWarnsWithoutVoiceCorrection() {
        val g = CompletionClaimGuard()
        g.onToolSignal(
            CompletionClaimGuard.ToolSignal(tool = "tap_text", verificationResult = "unverified", status = "ok", screenChanged = true),
            1_000L
        )
        val out = g.inspect("눌렀어요", 1_200L, ko = true)
        assertTrue(out.unverifiedClaim)
        assertNull("중간 탐색 tap 은 음성 정정 대신 경고만", out.correctionText)
    }

    // ------------------------------------------------------------ v1.2.9-test (code 67.1, Round 3)

    @Test
    fun doneClaimWithOnlySoftUnverifiedTapWarnsWithoutVoiceCorrection() {
        val g = CompletionClaimGuard()
        g.onToolSignal(
            CompletionClaimGuard.ToolSignal(tool = "tap_text", verificationResult = "unverified", status = "ok", screenChanged = true),
            1_000L
        )
        val out = g.inspect("다 했어요", 1_100L, ko = true)
        assertTrue("DONE still flagged as unverified", out.unverifiedClaim)
        assertNull("soft unverified tap → warning only, no voice correction", out.correctionText)
    }

    @Test
    fun typedNotSentDoesNotBlockDoneClaimForTypingTask() {
        val g = CompletionClaimGuard()
        g.onToolSignal(
            signal(tool = "input_text", result = "verified", status = "typed_not_sent", textVerified = true, sentVerified = false),
            1_000L
        )
        val done = g.inspect("완료했어요", 1_100L, ko = true)
        assertFalse("typing task done claim is legitimate", done.unverifiedClaim)
        // SEND 주장("보냈어요")은 여전히 정정한다.
        val sent = g.inspect("메시지 보냈어요", 1_200L, ko = true)
        assertTrue(sent.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.SEND, sent.kind)
    }

    @Test
    fun sameMillisecondVerifiedThenUnverifiedStillFlagsLaterAction() {
        val g = CompletionClaimGuard()
        // 같은 nowMs 로 verified 기록 후 곧바로 unverified 기록 — 순서(시퀀스)로 판단해야 한다.
        g.onToolSignal(signal(tool = "open_app", result = "verified"), 1_000L)
        g.onToolSignal(signal(tool = "tap_text", result = "unverified"), 1_000L)
        val out = g.inspect("눌렀어요", 1_100L, ko = true)
        assertTrue("later unverified tap must still be flagged", out.unverifiedClaim)
        assertEquals(CompletionClaimGuard.ClaimKind.TAP, out.kind)
        assertNotNull(out.correctionText)
    }
}
