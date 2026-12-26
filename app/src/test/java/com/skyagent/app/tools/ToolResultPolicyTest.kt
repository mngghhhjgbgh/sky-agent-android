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
    fun everyNextStepHintForbidsSpeakingInternalTerms() {
        // v1.2.9-test (code 71): 좌표·tap_id·res_id 같은 내부 식별자는 판단용일 뿐 사용자에게 낭독하지 않고,
        // 진행 중에는 말 없이 다음 도구를 호출하도록 공용 SILENT_STEP_RULE 로 끝낸다.
        val rule = ToolResultPolicy.SILENT_STEP_RULE
        assertTrue(rule.contains("never read them aloud"))
        assertTrue(rule.contains("Internal fields"))
        assertTrue(rule.contains("call the next tool silently with zero speech"))
        assertFalse(rule.contains("Opened your DMs."))
        assertFalse(rule.contains("state only the short natural outcome"))
        val hints = listOf(
            ToolResultPolicy.failure(retryable = true).nextStepHint,
            ToolResultPolicy.failure(retryable = false).nextStepHint,
            ToolResultPolicy.suppressed(CommandDeduplicator.REASON_SAME_TURN, 1000L, 100L).nextStepHint,
            ToolResultPolicy.replay().nextStepHint,
            ToolResultPolicy.nextStepHint(),
            ToolResultPolicy.unchangedScreenHint()
        )
        for (h in hints) {
            assertTrue("hint must end with the speech rule: $h", h.endsWith(rule))
            assertFalse("no 'state only the short natural outcome' speech cue: $h", h.contains("state only the short natural outcome"))
        }
        // 정상 진행 경로(nextStepHint)에는 발화 지시(tell the user)가 없다.
        assertFalse(ToolResultPolicy.nextStepHint().contains("tell the user"))
        assertTrue(ToolResultPolicy.nextStepHint().contains("call the next tool silently without speaking"))
        // 실패·중복생략은 미완료 보고 1문장은 허용한다.
        assertTrue(ToolResultPolicy.failure(true).nextStepHint.contains("say in one short sentence that it is not done yet"))
        assertTrue(ToolResultPolicy.suppressed(CommandDeduplicator.REASON_SAME_TURN, 1000L, 100L).nextStepHint.contains("nothing ran just now"))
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

    @Test
    fun sideEffectConfirmGuidanceIsNaturalAndAsksOnce() {
        // v1.2.9-test (code 67): "진행할까요?" 한 마디로 1회만 묻고, 짧은 긍정 1회로 끝낸다.
        val ko = ToolResultPolicy.sideEffectConfirmMessage("공유", "share")
        assertTrue(ko.contains("진행할까요?"))
        assertFalse(ko.contains("명시적으로"))
        assertFalse(ko.contains("정말 누를까요?"))
        assertEquals("진행할까요?", ToolResultPolicy.SIDE_EFFECT_CONFIRM_QUESTION_KO)
        val hint = ToolResultPolicy.sideEffectConfirmHint("공유", "share")
        assertTrue(hint.contains("Ask the user once briefly"))
        assertTrue(hint.contains("call this exact tap again right away"))
        assertTrue(hint.contains("Never say the user"))
        assertFalse(hint.contains("never asked for"))
        assertTrue(hint.endsWith(ToolResultPolicy.SILENT_STEP_RULE))
        assertTrue(ToolResultPolicy.HINT_STALL_OR_BUDGET.contains("without asking follow-up questions"))
    }
}
