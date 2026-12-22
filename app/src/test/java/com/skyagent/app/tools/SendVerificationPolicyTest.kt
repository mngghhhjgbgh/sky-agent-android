package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6 (code 47): SendVerificationPolicy 단위 테스트 — 전송 3중 검증.
 *  - ① 입력창 소거(fieldCleared==true) + ② 화면/내용 변화(content/screen/button) + ③ 오류 없음
 *  - 하나라도 미충족·확인 불가(null)면 send_uncertain
 */
class SendVerificationPolicyTest {

    @Test
    fun verifiedOnlyWhenAllThreeChecksPass() {
        val ok = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(
                fieldCleared = true,
                contentChanged = true,
                screenChanged = true,
                sendButtonStateChanged = false,
                errorShown = false
            )
        )
        assertTrue(ok.sentVerified)
        assertTrue(ok.sent)
        assertEquals(ToolStatus.OK, ok.status)
        assertTrue(ok.failedChecks.isEmpty())
        assertTrue(ok.nextActionHint.contains("verified"))
    }

    @Test
    fun anyMissingCheckIsSendUncertain() {
        // ① 입력창이 안 비었음
        val notCleared = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = false, contentChanged = true)
        )
        assertFalse(notCleared.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, notCleared.status)
        assertTrue(notCleared.failedChecks.contains("field_not_cleared"))

        // ① 입력창을 읽을 수 없음(null)
        val unreadable = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = null, contentChanged = true)
        )
        assertFalse(unreadable.sentVerified)
        assertTrue(unreadable.failedChecks.contains("field_unreadable"))

        // ② 변화 신호 없음(입력창만 비었음)
        val noChange = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = true, contentChanged = false, screenChanged = false, sendButtonStateChanged = false)
        )
        assertFalse(noChange.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, noChange.status)
        assertTrue(noChange.failedChecks.contains("no_screen_or_content_change"))
        assertTrue(noChange.nextActionHint.contains("NOT verified"))
        assertTrue(noChange.nextActionHint.contains("Do NOT say it was sent"))

        // ③ 오류 표시
        val errored = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = true, contentChanged = true, errorShown = true)
        )
        assertFalse(errored.sentVerified)
        assertTrue(errored.failedChecks.contains("error_shown"))
    }

    @Test
    fun anySingleChangeSignalSatisfiesSecondCheck() {
        for (e in listOf(
            SendVerificationPolicy.Evidence(fieldCleared = true, contentChanged = true),
            SendVerificationPolicy.Evidence(fieldCleared = true, screenChanged = true),
            SendVerificationPolicy.Evidence(fieldCleared = true, sendButtonStateChanged = true)
        )) {
            assertTrue(SendVerificationPolicy.verify(e).sentVerified)
        }
    }

    @Test
    fun sentTextAppearsInScreenTextsByPrefix() {
        assertTrue(SendVerificationPolicy.sentTextAppears("안녕 친구야 오늘 뭐해?", listOf("이전 메시지", "안녕 친구야 오늘 뭐해?")))
        assertTrue(SendVerificationPolicy.sentTextAppears("hello there my friend", listOf("hello there my fri")))
        assertFalse(SendVerificationPolicy.sentTextAppears("안녕 친구야", listOf("이전 메시지", "다른 대화")))
        assertFalse(SendVerificationPolicy.sentTextAppears("", listOf("anything")))
        // 공백 정규화
        assertTrue(SendVerificationPolicy.sentTextAppears("hello   world", listOf("Hello World")))
    }

    @Test
    fun newScreenTextsAndErrorSigns() {
        val before = listOf("이전 메시지", "안녕")
        val after = listOf("이전 메시지", "안녕", "새 메시지", "전송 실패")
        val fresh = SendVerificationPolicy.newScreenTexts(before, after)
        assertEquals(listOf("새 메시지", "전송 실패"), fresh)
        assertTrue(SendVerificationPolicy.containsErrorSign(fresh))
        assertFalse(SendVerificationPolicy.containsErrorSign(listOf("새 메시지", "안녕")))
        // 긴 대화 본문은 오류로 보지 않는다
        val longBody = "error 라는 단어가 들어간 아주 긴 대화 메시지입니다. " + "x".repeat(90)
        assertFalse(SendVerificationPolicy.containsErrorSign(listOf(longBody)))
        assertTrue(SendVerificationPolicy.containsErrorSign(listOf("Could not send message")))
    }
}
