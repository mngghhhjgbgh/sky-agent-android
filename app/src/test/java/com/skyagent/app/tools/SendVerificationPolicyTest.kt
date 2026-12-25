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
        // ① 입력창에 글이 그대로 남음(보낸 글이 안 보임) → 미검증 + 재전송 탭 허용
        val notCleared = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = false, contentChanged = true)
        )
        assertFalse(notCleared.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, notCleared.status)
        assertTrue(notCleared.failedChecks.contains("field_not_cleared"))
        assertTrue(notCleared.resendAllowed)

        // ① 입력창을 읽을 수 없음(null), 보낸 글도 안 보임 → 미검증, 재전송 금지(이미 전송됐을 수 있음)
        val unreadable = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = null, contentChanged = true)
        )
        assertFalse(unreadable.sentVerified)
        assertTrue(unreadable.failedChecks.contains("field_unreadable"))
        assertFalse(unreadable.resendAllowed)
        assertTrue(unreadable.nextActionHint.contains("Do NOT type or send the same message again"))

        // v1.2.9-test (code 68.4): 입력창이 비어도 동반 변화(content/screen/button)가 전혀 없으면 성공으로 보지 않는다
        //  (X 오탑·포커스 이동 오독 False Positive 방지 — Round 2 R2-01). 재전송도 유도하지 않는다.
        val clearedOnly = SendVerificationPolicy.verify(
            SendVerificationPolicy.Evidence(fieldCleared = true, contentChanged = false, screenChanged = false, sendButtonStateChanged = false)
        )
        assertFalse(clearedOnly.sentVerified)
        assertTrue(clearedOnly.failedChecks.contains("no_screen_or_content_change"))
        assertFalse(clearedOnly.resendAllowed)
        assertTrue(clearedOnly.nextActionHint.contains("Do NOT type or send the same message again"))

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
