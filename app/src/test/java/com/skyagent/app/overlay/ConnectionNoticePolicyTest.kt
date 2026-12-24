package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 61): 연결·서버 오류 사람 말 안내 정책 단위 테스트.
 */
class ConnectionNoticePolicyTest {

    private val hangul = Regex("[\\uAC00-\\uD7A3\\u3131-\\u318E]")

    @Test
    fun noticesHideRawCodesFromUserTextButKeepDiagnostics() {
        for (issue in ConnectionIssue.values()) {
            val ko = ConnectionNoticePolicy.notice(issue, 1006, true)
            val en = ConnectionNoticePolicy.notice(issue, 1006, false)
            assertFalse("KO text must not contain raw code: ${ko.captionText}", ko.captionText.contains("1006"))
            assertFalse("KO badge must not contain raw code: ${ko.badgeText}", ko.badgeText.contains("1006"))
            assertFalse("EN text must not contain raw code: ${en.captionText}", en.captionText.contains("1006"))
            assertFalse("EN badge/text must contain no Hangul: ${en.badgeText} / ${en.captionText}", hangul.containsMatchIn(en.badgeText) || hangul.containsMatchIn(en.captionText))
            assertTrue("diagnostic keeps issue", ko.diagnosticRaw.contains(issue.name.lowercase()))
            assertTrue("diagnostic keeps code", ko.diagnosticRaw.contains("1006"))
        }
    }

    @Test
    fun closeCodesMapToHumanIssues() {
        assertEquals(ConnectionIssue.DROPPED, ConnectionNoticePolicy.issueForCloseCode(1006))
        assertEquals(ConnectionIssue.SERVER_ERROR, ConnectionNoticePolicy.issueForCloseCode(1011))
        assertEquals(ConnectionIssue.SERVER_ERROR, ConnectionNoticePolicy.issueForCloseCode(1012))
        assertEquals(ConnectionNoticePolicy.notice(ConnectionIssue.DROPPED, 1006, true).captionText, ConnectionNoticePolicy.reconnectNoticeText(true))
    }

    @Test
    fun recoveredAndReconnectTextsAreHuman() {
        assertEquals("연결됐어요", ConnectionNoticePolicy.recoveredText(true))
        assertEquals("Back online", ConnectionNoticePolicy.recoveredText(false))
        assertEquals("연결이 잠깐 끊겨서 다시 잇고 있어요", ConnectionNoticePolicy.reconnectNoticeText(true))
        assertTrue(ConnectionNoticePolicy.notice(ConnectionIssue.TERMINAL, null, true).captionText.contains("다시 시도"))
    }

    @Test
    fun existingThreeStateBadgePolicyIsUnchanged() {
        // code 54 의 3단계 배지 정책은 그대로 보존된다(NoticePolicy 가 이를 대체하지 않는다).
        assertEquals("연결 중", ConnectionBadgePolicy.label(ConnectionBadgeState.CONNECTING, true, "제미나이가 사용 중"))
        assertEquals("연결 실패", ConnectionBadgePolicy.label(ConnectionBadgeState.FAILED, true, "제미나이가 사용 중"))
        assertEquals("제미나이가 사용 중", ConnectionBadgePolicy.label(ConnectionBadgeState.ACTIVE, true, "제미나이가 사용 중"))
    }
}
