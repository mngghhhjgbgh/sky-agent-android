package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6(code 44): ToolResultPolicy 단위 테스트.
 *  - 실패·모호함·중복 생략·캐시 재전송 결과가 "완료"로 오해되지 않게 ok/executed_now/completed_action/not_done_yet 가 분리되는지
 *  - screen_changed=false 안내가 '완료'로 오해되지 않게 쓰였는지
 */
class ToolResultPolicyTest {

    @Test
    fun failureMarksNotDoneAndForbidsClaimingDone() {
        val f = ToolResultPolicy.failure(retryable = true)
        assertFalse(f.ok)
        assertFalse(f.executedNow)
        assertFalse(f.completedAction)
        assertTrue(f.notDoneYet)
        assertTrue(f.nextStepHint.contains("NOT completed"))
        assertTrue(f.nextStepHint.contains("Do NOT tell the user it is done"))
        assertTrue(f.nextStepHint.contains("not_done_yet=true"))
        assertTrue(f.hint.contains("get_screen_elements"))
        assertFalse(ToolResultPolicy.failure(retryable = false).nextStepHint.contains("retry with a corrected approach"))

        val s = ToolResultPolicy.success()
        assertTrue(s.ok)
        assertTrue(s.executedNow)
        assertTrue(s.completedAction)
        assertFalse(s.notDoneYet)
    }

    @Test
    fun suppressedResultIsSkippedNotDoneForEveryReason() {
        val reasons = listOf(
            CommandDeduplicator.REASON_SCREEN_UNCHANGED,
            CommandDeduplicator.REASON_SAME_TURN,
            CommandDeduplicator.REASON_IN_FLIGHT,
            CommandDeduplicator.REASON_COOLDOWN,
            "unknown"
        )
        for (r in reasons) {
            val s = ToolResultPolicy.suppressed(r, 2500L, 500L)
            assertEquals("skipped", s.status)
            assertFalse(s.ok)
            assertFalse(s.executedNow)
            assertFalse(s.completedAction)
            assertTrue(s.notDoneYet)
            assertTrue(s.duplicateSuppressed)
            assertTrue(s.alreadyExecuted)
            assertEquals(r, s.reason)
            assertEquals(2500L, s.windowMs)
            assertEquals(500L, s.elapsedMs)
            assertTrue("message should say not executed: ${s.message}", s.message.contains("실행되지 않았습니다"))
            assertTrue("message must forbid claiming done: ${s.message}", s.message.contains("완료라고 말하지 말"))
            assertTrue(s.instruction.contains("NOT executed"))
            assertTrue(s.nextStepHint.contains("nothing ran just now"))
        }
        val unchanged = ToolResultPolicy.suppressed(CommandDeduplicator.REASON_SCREEN_UNCHANGED, 4000L, 600L)
        assertTrue(unchanged.message.contains("효과가 없었을 수 있어요"))
    }

    @Test
    fun replayIsMarkedNotExecutedNow() {
        val r = ToolResultPolicy.replay()
        assertFalse(r.executedNow)
        assertTrue(r.replayed)
        assertTrue(r.nextStepHint.contains("did NOT run just now"))
    }

    @Test
    fun unchangedScreenHintDoesNotMeanDone() {
        val h = ToolResultPolicy.unchangedScreenHint()
        assertTrue(h.contains("does NOT mean the task is complete"))
        assertTrue(h.contains("Do NOT say it is done"))
        assertTrue(h.contains("Send/Submit button"))
        assertTrue(h.contains("action_buttons/ui_elements"))
    }

    @Test
    fun onlyTapFamilyRequiresScreenVerification() {
        assertTrue(ToolResultPolicy.requiresScreenVerification("tap"))
        assertTrue(ToolResultPolicy.requiresScreenVerification("tap_text"))
        assertTrue(ToolResultPolicy.requiresScreenVerification("click_text"))
        assertTrue(ToolResultPolicy.requiresScreenVerification("swipe"))
        assertTrue(ToolResultPolicy.requiresScreenVerification("scroll"))
        assertTrue(ToolResultPolicy.requiresScreenVerification("press_back"))
        assertTrue(ToolResultPolicy.requiresScreenVerification("press_home"))
        assertFalse(ToolResultPolicy.requiresScreenVerification("input_text"))
        assertFalse(ToolResultPolicy.requiresScreenVerification("get_screen_elements"))
        assertFalse(ToolResultPolicy.requiresScreenVerification("wait"))
    }
}
