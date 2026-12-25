package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): ActionVerificationReport — 오탭·조기 완료 보고 검증 신호 테스트.
 */
class ActionVerificationReportTest {

    @Test
    fun targetMatchLevels() {
        assertEquals(ActionVerificationReport.EXACT, ActionVerificationReport.targetMatch("보내기", "보내기"))
        assertEquals(ActionVerificationReport.EXACT, ActionVerificationReport.targetMatch("보내기", "보내기 ", "send_button"))
        assertEquals(ActionVerificationReport.PARTIAL, ActionVerificationReport.targetMatch("보내기", "보내기 버튼"))
        assertEquals(ActionVerificationReport.PARTIAL, ActionVerificationReport.targetMatch("메시지 보내기", "보내기"))
        assertEquals(ActionVerificationReport.MISMATCH, ActionVerificationReport.targetMatch("보내기", "삭제"))
        assertEquals(ActionVerificationReport.UNVERIFIED, ActionVerificationReport.targetMatch("", "보내기"))
        assertEquals(ActionVerificationReport.UNVERIFIED, ActionVerificationReport.targetMatch("보내기", ""))
        // res_id 로도 맞출 수 있다.
        assertEquals(ActionVerificationReport.PARTIAL, ActionVerificationReport.targetMatch("send", "", "send_button"))
    }

    @Test
    fun fingerprintChangesWhenStructureChangesAndIgnoresNothingElse() {
        val before = listOf(
            ActionVerificationReport.Element(text = "프로필", desc = "", zone = "top_bar"),
            ActionVerificationReport.Element(text = "메시지", desc = "", zone = "body")
        )
        val same = before.map { it.copy() }
        val after = listOf(
            ActionVerificationReport.Element(text = "프로필", desc = "", zone = "top_bar"),
            ActionVerificationReport.Element(text = "보냄", desc = "", zone = "body")
        )
        val fpBefore = ActionVerificationReport.uiFingerprint(before, "com.instagram.android", 0)
        val fpSame = ActionVerificationReport.uiFingerprint(same, "com.instagram.android", 0)
        val fpAfter = ActionVerificationReport.uiFingerprint(after, "com.instagram.android", 0)
        assertEquals(fpBefore, fpSame)
        assertTrue(fpBefore != fpAfter)
        assertNull(ActionVerificationReport.fingerprintChanged(null, fpBefore))
        assertFalse(ActionVerificationReport.fingerprintChanged(fpBefore, fpSame)!!)
        assertTrue(ActionVerificationReport.fingerprintChanged(fpBefore, fpAfter)!!)
        // 포커스 입력창 길이·포그라운드 앱도 지문에 들어간다.
        assertTrue(ActionVerificationReport.uiFingerprint(before, "com.instagram.android", 3) != fpBefore)
        assertTrue(ActionVerificationReport.uiFingerprint(before, "com.kakao.talk", 0) != fpBefore)
        // 상위 20개까지만 본다.
        val many = (0 until 30).map { ActionVerificationReport.Element(text = "e$it") }
        assertEquals(
            ActionVerificationReport.uiFingerprint(many.take(20), "app", 0),
            ActionVerificationReport.uiFingerprint(many, "app", 0)
        )
    }

    @Test
    fun warningInjectionRules() {
        assertEquals("", ActionVerificationReport.warningFor(ActionVerificationReport.EXACT, true))
        assertEquals("", ActionVerificationReport.warningFor("", null))
        assertEquals("", ActionVerificationReport.warningFor(ActionVerificationReport.UNVERIFIED, true))
        assertTrue(ActionVerificationReport.warningFor(ActionVerificationReport.MISMATCH, true).contains("MISMATCH"))
        assertTrue(ActionVerificationReport.warningFor(ActionVerificationReport.EXACT, false).contains("ui_fingerprint_changed=false"))
        // 둘 다 나쁘면 오탭 경고를 우선한다.
        assertEquals(
            ActionVerificationReport.WARNING_TARGET_MISMATCH,
            ActionVerificationReport.warningFor(ActionVerificationReport.MISMATCH, false)
        )
    }
}
