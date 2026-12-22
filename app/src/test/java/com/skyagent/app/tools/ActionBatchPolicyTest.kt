package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8 (code 46): ActionBatchPolicy 단위 테스트 — execute_actions(steps) 의 fail-fast 정책.
 *  - 최대 6스텝, 허용 동작 9종(별칭 포함), 허용 목록 밖 동작은 거부
 *  - 한 스텝의 ok=false / ambiguous / not_done_yet / completed_action=false / executed_now=false 는 즉시 중단
 *  - firstFailureIndex 가 처음 실패하는 스텝을 정확히 가리킨다
 */
class ActionBatchPolicyTest {

    @Test
    fun limitsAndAllowedActions() {
        assertEquals(6, ActionBatchPolicy.MAX_STEPS)
        val expected = setOf(
            "tap", "tap_id", "tap_text", "input_text", "press_back", "press_home", "scroll", "wait", "open_app"
        )
        assertEquals(expected, ActionBatchPolicy.ALLOWED_ACTIONS)

        assertTrue(ActionBatchPolicy.isAllowed("tap"))
        assertTrue(ActionBatchPolicy.isAllowed("tap_id"))
        assertTrue(ActionBatchPolicy.isAllowed("  INPUT_TEXT "))
        // 별칭은 정식 이름으로 합쳐 허용한다.
        assertTrue(ActionBatchPolicy.isAllowed("click_text"))
        assertTrue(ActionBatchPolicy.isAllowed("type_text"))
        assertTrue(ActionBatchPolicy.isAllowed("back"))
        assertTrue(ActionBatchPolicy.isAllowed("home"))
        assertEquals("tap_text", ActionBatchPolicy.canonicalAction("click_text"))
        assertEquals("press_back", ActionBatchPolicy.canonicalAction("back"))
        assertEquals("press_home", ActionBatchPolicy.canonicalAction("home"))
        assertEquals("input_text", ActionBatchPolicy.canonicalAction("type_text"))
        // 허용하지 않는 동작
        assertFalse(ActionBatchPolicy.isAllowed("highlight_screen"))
        assertFalse(ActionBatchPolicy.isAllowed("remember_memory"))
        assertFalse(ActionBatchPolicy.isAllowed("draw_path"))
        assertFalse(ActionBatchPolicy.isAllowed("execute_actions"))
        assertFalse(ActionBatchPolicy.isAllowed(""))
    }

    @Test
    fun successfulStepVerdict() {
        val v = ActionBatchPolicy.evaluateStep(
            status = "ok", ok = true, ambiguous = false, notDoneYet = false, completedAction = true, executedNow = true
        )
        assertTrue(v.ok)
        assertEquals("ok", v.reason)
        assertTrue(ActionBatchPolicy.StepOutcome(status = "ok", ok = true).verdict().ok)
    }

    @Test
    fun errorAmbiguousIncompleteStepsFail() {
        // status=error / ok=false
        assertFalse(ActionBatchPolicy.evaluateStep("error", false, false, true, false, false).ok)
        assertEquals("error", ActionBatchPolicy.evaluateStep("error", false, false, true, false, false).reason)
        // ambiguous=true (예: open_app 후보 여러 개)
        val amb = ActionBatchPolicy.evaluateStep("ok", true, ambiguous = true, notDoneYet = false, completedAction = true, executedNow = true)
        assertFalse(amb.ok)
        assertEquals("ambiguous", amb.reason)
        // 중복 생략·미실행(executed_now=false)
        val notExec = ActionBatchPolicy.evaluateStep("ok", true, false, false, true, executedNow = false)
        assertFalse(notExec.ok)
        assertEquals("not_executed", notExec.reason)
        // input_text(submit=false) 처럼 입력만 된 미완료
        val typedOnly = ActionBatchPolicy.evaluateStep("ok", true, false, notDoneYet = true, completedAction = false, executedNow = true)
        assertFalse(typedOnly.ok)
        assertEquals("not_completed", typedOnly.reason)
        val notCompleted = ActionBatchPolicy.evaluateStep("ok", true, false, false, completedAction = false, executedNow = true)
        assertFalse(notCompleted.ok)
        assertEquals("not_completed", notCompleted.reason)
    }

    @Test
    fun firstFailureIndexStopsAtFirstBadStep() {
        val ok = ActionBatchPolicy.StepOutcome("ok", true)
        val outcomes = listOf(
            ok,
            ok.copy(),
            ActionBatchPolicy.StepOutcome("ok", true, notDoneYet = true, completedAction = false),
            ok,
            ActionBatchPolicy.StepOutcome("error", false, notDoneYet = true, completedAction = false, executedNow = false),
            ok
        )
        assertEquals(2, ActionBatchPolicy.firstFailureIndex(outcomes))
        assertEquals(-1, ActionBatchPolicy.firstFailureIndex(listOf(ok, ok, ok)))
        assertEquals(0, ActionBatchPolicy.firstFailureIndex(listOf(ActionBatchPolicy.StepOutcome("ok", true, ambiguous = true))))
        assertEquals(-1, ActionBatchPolicy.firstFailureIndex(emptyList()))
    }
}
