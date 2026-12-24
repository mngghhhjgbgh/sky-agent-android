package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6 (code 47): ActionBatchPolicy 단위 테스트 — execute_actions(steps) 정책.
 *  - 최대 8스텝, 허용 동작 10종(swipe 추가, 별칭 포함), 허용 목록 밖 동작은 거부
 *  - typed_not_sent(input_text submit=false) 는 CONTINUE, send_uncertain·paused_screen_changed 는 PAUSE_FOR_MODEL
 *  - error·ambiguous·not_executed·not_completed 는 STOP
 *  - tap/tap_id 만 화면 지문 변경 시 일시정지 대상(requiresFreshScreen)
 */
class ActionBatchPolicyTest {

    @Test
    fun limitsAndAllowedActions() {
        assertEquals(8, ActionBatchPolicy.MAX_STEPS)
        val expected = setOf(
            "tap", "tap_id", "tap_text", "input_text", "swipe",
            "press_back", "press_home", "scroll", "wait", "open_app", "wait_for_text"
        )
        assertEquals(expected, ActionBatchPolicy.ALLOWED_ACTIONS)

        assertTrue(ActionBatchPolicy.isAllowed("wait_for_text"))
        assertFalse(ActionBatchPolicy.requiresFreshScreen("wait_for_text"))

        assertTrue(ActionBatchPolicy.isAllowed("tap"))
        assertTrue(ActionBatchPolicy.isAllowed("tap_id"))
        assertTrue(ActionBatchPolicy.isAllowed("swipe"))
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
    fun batchPauseForStaleScreenUsesFixedInitialFingerprint() {
        // 배치 시작 지문(100)이 고정 기준이다 — 스텝이 끝날 때마다 갱신하지 않는다.
        assertFalse(ActionBatchPolicy.batchPauseForStaleScreen(0, "tap", 100L, 200L))
        assertFalse(ActionBatchPolicy.batchPauseForStaleScreen(1, "tap", 100L, 100L))
        assertTrue(ActionBatchPolicy.batchPauseForStaleScreen(1, "tap", 100L, 200L))
        assertTrue(ActionBatchPolicy.batchPauseForStaleScreen(2, "tap_id", 100L, 200L))
        // tap_text·input_text·wait·wait_for_text 는 화면이 바뀌어도 계속 진행한다.
        assertFalse(ActionBatchPolicy.batchPauseForStaleScreen(1, "tap_text", 100L, 200L))
        assertFalse(ActionBatchPolicy.batchPauseForStaleScreen(1, "input_text", 100L, 200L))
        assertFalse(ActionBatchPolicy.batchPauseForStaleScreen(1, "wait_for_text", 100L, 200L))
        // 지문을 알 수 없으면 막지 않는다.
        assertFalse(ActionBatchPolicy.batchPauseForStaleScreen(1, "tap", -1L, 200L))
        assertFalse(ActionBatchPolicy.batchPauseForStaleScreen(1, "tap", 100L, -1L))
    }

    @Test
    fun successfulStepVerdict() {
        val v = ActionBatchPolicy.evaluateStep(
            status = "ok", ok = true, ambiguous = false, notDoneYet = false, completedAction = true, executedNow = true
        )
        assertTrue(v.ok)
        assertEquals(ToolStatus.BatchDecision.CONTINUE, v.decision)
        assertEquals("ok", v.reason)
        assertTrue(ActionBatchPolicy.StepOutcome(status = "ok", ok = true).verdict().ok)
    }

    @Test
    fun errorAmbiguousIncompleteStepsStop() {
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
        // ok 이지만 not_done_yet/completed_action=false (typed_not_sent 를 제외한 일반 미완료) → STOP
        val notCompleted = ActionBatchPolicy.evaluateStep("ok", true, false, notDoneYet = true, completedAction = false, executedNow = true)
        assertFalse(notCompleted.ok)
        assertEquals("not_completed", notCompleted.reason)
    }

    @Test
    fun typedNotSentContinuesAndUncertainPauses() {
        // v1.2.6 (code 47): input_text(submit=false) 는 배치를 멈추지 않고 다음 스텝(전송 버튼 tap)으로 이어간다.
        val typedOnly = ActionBatchPolicy.evaluateStep(
            "typed_not_sent", true, ambiguous = false, notDoneYet = true, completedAction = false, executedNow = true
        )
        assertTrue(typedOnly.ok)
        assertEquals(ToolStatus.BatchDecision.CONTINUE, typedOnly.decision)
        assertEquals("typed_not_sent", typedOnly.reason)

        // 전송 미확인 → 모델에게 일시정지
        val uncertain = ActionBatchPolicy.evaluateStep(
            "send_uncertain", false, ambiguous = false, notDoneYet = true, completedAction = false, executedNow = true
        )
        assertFalse(uncertain.ok)
        assertTrue(uncertain.pause)
        assertEquals("send_uncertain", uncertain.reason)

        // 화면 변경 일시정지
        val paused = ActionBatchPolicy.evaluateStep(
            "paused_screen_changed", true, ambiguous = false, notDoneYet = true, completedAction = false, executedNow = true
        )
        assertTrue(paused.pause)
        assertEquals("paused_screen_changed", paused.reason)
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
        // typed_not_sent 는 실패가 아니므로 통과하고, send_uncertain 이 첫 비-continue 다.
        val typed = ActionBatchPolicy.StepOutcome("typed_not_sent", true, notDoneYet = true, completedAction = false)
        val uncertain = ActionBatchPolicy.StepOutcome("send_uncertain", false, notDoneYet = true, completedAction = false)
        assertEquals(2, ActionBatchPolicy.firstFailureIndex(listOf(ok, typed, uncertain, ok)))
    }

    @Test
    fun requiresFreshScreenForCoordinateOrBlindStepAfterScreenChange() {
        // v1.2.7-test (code 51): 좌표·번호 의존 스텝 + 화면이 바뀐 새 화면에서 이어 하면 위험한 제스처·이동
        assertTrue(ActionBatchPolicy.requiresFreshScreen("tap"))
        assertTrue(ActionBatchPolicy.requiresFreshScreen("tap_id"))
        assertTrue(ActionBatchPolicy.requiresFreshScreen("swipe"))
        assertTrue(ActionBatchPolicy.requiresFreshScreen("scroll"))
        assertTrue(ActionBatchPolicy.requiresFreshScreen("press_back"))
        assertTrue(ActionBatchPolicy.requiresFreshScreen("press_home"))
        assertTrue(ActionBatchPolicy.requiresFreshScreen("open_app"))
        // 실행 시점에 텍스트·포커스로 다시 찾거나 화면을 바꾸지 않는 스텝은 계속 진행
        assertFalse(ActionBatchPolicy.requiresFreshScreen("tap_text"))
        assertFalse(ActionBatchPolicy.requiresFreshScreen("click_text"))
        assertFalse(ActionBatchPolicy.requiresFreshScreen("input_text"))
        assertFalse(ActionBatchPolicy.requiresFreshScreen("wait"))
    }

    @Test
    fun screenChangedComparesValidFingerprints() {
        assertTrue(ActionBatchPolicy.screenChanged(100L, 101L))
        assertFalse(ActionBatchPolicy.screenChanged(100L, 100L))
        assertFalse(ActionBatchPolicy.screenChanged(-1L, 100L))
        assertFalse(ActionBatchPolicy.screenChanged(100L, -1L))
    }
}
