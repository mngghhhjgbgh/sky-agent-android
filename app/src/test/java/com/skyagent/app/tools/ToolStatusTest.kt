package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6 (code 47): ToolStatus 호환 헬퍼 단위 테스트.
 *  - 중복 차단 성공 기록(isExecSucceeded)은 ok·typed_not_sent 만 true
 *  - 배치 판정(batchDecision): typed_not_sent→CONTINUE, send_uncertain/paused_screen_changed→PAUSE_FOR_MODEL,
 *    error/ambiguous/not_executed/not_completed→STOP
 */
class ToolStatusTest {

    @Test
    fun statusConstantsAreDistinct() {
        val all = setOf(
            ToolStatus.OK, ToolStatus.ERROR, ToolStatus.SKIPPED, ToolStatus.TYPED_NOT_SENT,
            ToolStatus.SEND_UNCERTAIN, ToolStatus.PAUSED_SCREEN_CHANGED
        )
        assertEquals(6, all.size)
        assertEquals("typed_not_sent", ToolStatus.TYPED_NOT_SENT)
        assertEquals("send_uncertain", ToolStatus.SEND_UNCERTAIN)
        assertEquals("paused_screen_changed", ToolStatus.PAUSED_SCREEN_CHANGED)
        assertEquals("ok", ToolStatus.normalize("  OK "))
    }

    @Test
    fun execSucceededOnlyForOkAndTypedNotSent() {
        assertTrue(ToolStatus.isExecSucceeded("ok"))
        assertTrue(ToolStatus.isExecSucceeded(" OK "))
        assertTrue(ToolStatus.isExecSucceeded("typed_not_sent"))
        assertFalse(ToolStatus.isExecSucceeded("send_uncertain"))
        assertFalse(ToolStatus.isExecSucceeded("paused_screen_changed"))
        assertFalse(ToolStatus.isExecSucceeded("skipped"))
        assertFalse(ToolStatus.isExecSucceeded("error"))
        assertFalse(ToolStatus.isExecSucceeded(""))
    }

    @Test
    fun execResultClassification() {
        assertEquals(ToolStatus.ExecResult.SUCCESS, ToolStatus.execResult("ok", ok = true))
        assertEquals(ToolStatus.ExecResult.PARTIAL, ToolStatus.execResult("typed_not_sent", ok = true))
        assertEquals(ToolStatus.ExecResult.UNCERTAIN, ToolStatus.execResult("send_uncertain", ok = false))
        assertEquals(ToolStatus.ExecResult.FAILED, ToolStatus.execResult("error", ok = false))
        assertEquals(ToolStatus.ExecResult.FAILED, ToolStatus.execResult("skipped", ok = false))
        assertEquals(ToolStatus.ExecResult.FAILED, ToolStatus.execResult("ok", ok = false))
    }

    @Test
    fun batchDecisionContinuesOnTypedNotSent() {
        assertEquals(
            ToolStatus.BatchDecision.CONTINUE,
            ToolStatus.batchDecision("typed_not_sent", ok = true, notDoneYet = true, completedAction = false)
        )
        assertEquals(
            "typed_not_sent",
            ToolStatus.batchReason("typed_not_sent", ok = true, notDoneYet = true, completedAction = false)
        )
        assertEquals(ToolStatus.BatchDecision.CONTINUE, ToolStatus.batchDecision("ok", ok = true))
    }

    @Test
    fun batchDecisionPausesOnUncertainAndScreenChanged() {
        assertEquals(
            ToolStatus.BatchDecision.PAUSE_FOR_MODEL,
            ToolStatus.batchDecision("send_uncertain", ok = false, notDoneYet = true, completedAction = false)
        )
        assertEquals(
            "send_uncertain",
            ToolStatus.batchReason("send_uncertain", ok = false, notDoneYet = true, completedAction = false)
        )
        assertEquals(
            ToolStatus.BatchDecision.PAUSE_FOR_MODEL,
            ToolStatus.batchDecision("paused_screen_changed", ok = true, notDoneYet = true, completedAction = false)
        )
        assertEquals(
            "paused_screen_changed",
            ToolStatus.batchReason("paused_screen_changed", ok = true, notDoneYet = true, completedAction = false)
        )
    }

    @Test
    fun batchDecisionStopsOnErrorsAmbiguousNotExecutedNotCompleted() {
        assertEquals(ToolStatus.BatchDecision.STOP, ToolStatus.batchDecision("error", ok = false))
        assertEquals(ToolStatus.BatchDecision.STOP, ToolStatus.batchDecision("skipped", ok = false))
        assertEquals(ToolStatus.BatchDecision.STOP, ToolStatus.batchDecision("ok", ok = true, ambiguous = true))
        assertEquals(ToolStatus.BatchDecision.STOP, ToolStatus.batchDecision("ok", ok = true, executedNow = false))
        assertEquals(
            ToolStatus.BatchDecision.STOP,
            ToolStatus.batchDecision("ok", ok = true, notDoneYet = true, completedAction = false)
        )
        assertEquals("error", ToolStatus.batchReason("error", ok = false))
        assertEquals("ambiguous", ToolStatus.batchReason("ok", ok = true, ambiguous = true))
        assertEquals("not_executed", ToolStatus.batchReason("ok", ok = true, executedNow = false))
        assertEquals("not_completed", ToolStatus.batchReason("ok", ok = true, notDoneYet = true, completedAction = false))
    }
}
