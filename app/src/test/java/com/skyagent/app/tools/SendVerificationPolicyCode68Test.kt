package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 68): 전송 성공 오판(False Negative) 회귀 테스트.
 *
 * 제보 증거(인스타 DM "사랑해" 2번 전송): 입력창이 비워지고 말풍선 2개가 보이는데도
 * 앱이 send_uncertain(false negative)을 내며 재입력·재전송·`+` 오클릭까지 갔다.
 * 다중 성공 신호(OR/가중치) 판정과 "재전송 금지" 안내를 고정한다.
 */
class SendVerificationPolicyCode68Test {

    @Test
    fun fieldClearedNeedsCompanionChangeForVerified() {
        // v1.2.9-test (code 68.4 — R2-01): 입력창 소거 단독(무변화)은 AMBIGUOUS_HOLD — 성공으로 보지 않고 재전송도 금지한다.
        val clearedOnly = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(
                fieldCleared = true,
                contentChanged = false,
                screenChanged = false,
                sendButtonStateChanged = false,
                errorShown = false
            )
        )
        assertFalse(clearedOnly.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, clearedOnly.status)
        assertTrue(clearedOnly.failedChecks.contains("no_screen_or_content_change"))
        assertFalse(clearedOnly.resendAllowed)
        assertTrue(clearedOnly.nextActionHint.contains("Do NOT type or send the same message again"))
        // 동반 변화(화면 변화·버튼 변화·내용 변화 중 하나)가 있으면 성공으로 본다.
        for (e in listOf(
            SendVerificationPolicy.Evidence(fieldCleared = true, screenChanged = true),
            SendVerificationPolicy.Evidence(fieldCleared = true, sendButtonStateChanged = true),
            SendVerificationPolicy.Evidence(fieldCleared = true, contentChanged = true)
        )) {
            val v = SendVerificationPolicy.verify(e)
            assertTrue(v.sentVerified)
            assertEquals(ToolStatus.OK, v.status)
            assertTrue(v.failedChecks.isEmpty())
            assertFalse(v.resendAllowed)
            assertTrue(v.nextActionHint.contains("Send verified"))
        }
    }

    @Test
    fun sentTextVisibleRescuesUnreadableOrStillReadableField() {
        // 입력창을 다시 읽지 못해도(fieldCleared=null) 보낸 말풍선이 보이면 성공.
        val unreadable = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = null, sentTextAppeared = true, contentChanged = true)
        )
        assertTrue(unreadable.sentVerified)
        assertTrue(unreadable.sentTextAppeared)
        assertTrue(unreadable.nextActionHint.contains("sent_text_visible=true"))

        // 입력창에 글자가 남아 보이더라도 보낸 글이 대화에 보이면 전송 성공(재전송 veto 해제).
        val stillHasDraft = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = false, sentTextAppeared = true)
        )
        assertTrue(stillHasDraft.sentVerified)
        assertFalse(stillHasDraft.resendAllowed)

        // 입력창은 비었고 말풍선도 보이면(정상 경로)
        val both = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = true, sentTextAppeared = true, screenChanged = true)
        )
        assertTrue(both.sentVerified)
    }

    @Test
    fun unverifiedWithoutDraftInFieldNeverEncouragesResend() {
        // 입력창이 비었는데 말풍선이 아직 안 보이고 동반 변화도 없음 → 미확인(AMBIGUOUS_HOLD). 재입력·재전송 금지.
        val v = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = true, sentTextAppeared = false, errorShown = false)
        )
        assertFalse(v.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, v.status)
        assertFalse(v.resendAllowed)
        assertTrue(v.nextActionHint.contains("Do NOT type or send the same message again"))

        // 입력창을 못 읽었고 말풍선도 안 보임 → 미확인 + 재전송 금지 안내
        val u = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = null, sentTextAppeared = false, contentChanged = true)
        )
        assertFalse(u.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, u.status)
        assertFalse(u.resendAllowed)
        assertTrue(u.nextActionHint.contains("Do NOT type or send the same message again"))
        assertTrue(u.nextActionHint.contains("it WAS sent"))
        assertFalse(u.nextActionHint.contains("retry the send"))
    }

    @Test
    fun resendAllowedOnlyWhenDraftStillInField() {
        val stillDraft = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = false, sentTextAppeared = false, contentChanged = false)
        )
        assertFalse(stillDraft.sentVerified)
        assertTrue(stillDraft.resendAllowed)
        assertTrue(stillDraft.nextActionHint.contains("tap it ONCE more"))
        assertTrue(stillDraft.nextActionHint.contains("Do NOT retype the text"))
    }

    @Test
    fun errorShownBlocksSuccessEvenIfFieldCleared() {
        val v = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = true, sentTextAppeared = true, errorShown = true)
        )
        assertFalse(v.sentVerified)
        assertTrue(v.failedChecks.contains("error_shown"))
        assertFalse(v.resendAllowed)
    }

    @Test
    fun emptyDraftIsNeverVerified() {
        val v = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = true, sentTextAppeared = true, draftWasNonEmpty = false)
        )
        assertFalse(v.sentVerified)
        assertTrue(v.failedChecks.contains("empty_draft"))
        assertFalse(v.resendAllowed)
    }

    @Test
    fun sentMessageTextIsNotMistakenForErrorToast() {
        // 보낸 문구가 "시험 실패했어" 여도 그 말풍선을 오류로 오인하지 않는다.
        val newTexts = listOf("시험 실패했어", "오전 9:41")
        assertTrue(SendVerificationPolicy.containsErrorSign(newTexts)) // 원래 함수는 오류로 본다
        assertFalse(SendVerificationPolicy.containsErrorSignExcept(newTexts, "시험 실패했어"))
        // 전송 실패 말풍선의 재시도 안내(contentDescription 포함)도 오류로 잡는다.
        assertTrue(SendVerificationPolicy.containsErrorSign(listOf("다시 시도")))
        assertTrue(SendVerificationPolicy.containsErrorSign(listOf("Not delivered")))
        assertTrue(SendVerificationPolicy.containsErrorSign(listOf("Message failed to send. Retry")))
        // 진짜 오류 토스트는 여전히 오류로 잡는다.
        assertTrue(SendVerificationPolicy.containsErrorSignExcept(listOf("시험 실패했어", "전송 실패 — 다시 시도"), "시험 실패했어"))
    }

    @Test
    fun repeatedMessageCountIncreaseIsTheNewBubbleSignal() {
        // R2-01: 대화방에 이미 있는 문구를 다시 보낸 경우 — 단순 포함이 아니라 출현 횟수 1→2 증가로 판정한다.
        assertEquals(1, SendVerificationPolicy.sentTextCount(listOf("이전 대화", "사랑해"), "사랑해"))
        assertEquals(2, SendVerificationPolicy.sentTextCount(listOf("사랑해", "사랑해"), "사랑해"))
        assertTrue(SendVerificationPolicy.sentTextNewlyAppeared("사랑해", listOf("이전 대화"), listOf("이전 대화", "사랑해")))
        assertTrue(SendVerificationPolicy.sentTextNewlyAppeared("사랑해", listOf("사랑해"), listOf("사랑해", "사랑해")))
        assertFalse(SendVerificationPolicy.sentTextNewlyAppeared("사랑해", listOf("사랑해"), listOf("사랑해")))
        assertFalse(SendVerificationPolicy.sentTextNewlyAppeared("사랑해", listOf("사랑해", "사랑해"), listOf("사랑해")))
        // "이전 메시지"가 접두사 "사랑해"와 무관하면 세지 않는다
        assertFalse(SendVerificationPolicy.sentTextNewlyAppeared("사랑해", listOf("이전 메시지"), listOf("이전 메시지")))
    }

    @Test
    fun sentTextAppearsHandlesSpacingCaseAndPunctuation() {
        assertTrue(SendVerificationPolicy.sentTextAppears("사랑해", listOf("이전 대화", "  사랑해  ")))
        assertTrue(SendVerificationPolicy.sentTextAppears("사랑해!", listOf("사랑해")))
        assertTrue(SendVerificationPolicy.sentTextAppears("Good  Morning", listOf("good morning :)")))
        assertFalse(SendVerificationPolicy.sentTextAppears("사랑해", listOf("싫어해", "사랑")))
        assertFalse(SendVerificationPolicy.sentTextAppears("", listOf("사랑해")))
    }
}
