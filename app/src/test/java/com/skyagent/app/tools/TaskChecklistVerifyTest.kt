package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 66): TaskChecklist — 스텝별 사후 검증 상태(verified / attempted_unverified / failed) 테스트.
 */
class TaskChecklistVerifyTest {

    private fun steps() = listOf(
        TaskChecklist.StepInput("open_app", "open_app 인스타그램"),
        TaskChecklist.StepInput("tap_text", "tap_text 메시지"),
        TaskChecklist.StepInput("input_text", "input_text text=\"안녕\""),
        TaskChecklist.StepInput("tap_id", "tap_id id=3")
    )

    @Test
    fun allVerifiedStepsStillCompleteAndClear() {
        val c = TaskChecklist()
        c.registerBatch(steps())
        for (i in 0 until 4) c.markStepDone(i, "ok", TaskChecklist.VerifyState.VERIFIED)
        val p = c.progressFor("ok")
        assertNotNull(p)
        assertTrue(p!!.allDone)
        assertEquals(4, p.verified)
        assertEquals(0, p.unverified)
        assertEquals(0, p.failedVerify)
        assertNull(c.progressFor("ok"))
    }

    @Test
    fun doneButUnverifiedStepPreventsAllDoneAndStaysRemaining() {
        val c = TaskChecklist()
        c.registerBatch(steps())
        c.markStepDone(0, "ok", TaskChecklist.VerifyState.VERIFIED)
        c.markStepDoneUnverified(1, "attempted_unverified")
        c.markStepDone(2, "ok", TaskChecklist.VerifyState.VERIFIED)
        c.markStepDone(3, "ok", TaskChecklist.VerifyState.VERIFIED)
        val p = c.progressFor("paused_unverified")!!
        assertFalse(p.allDone)
        assertEquals(4, p.total)
        assertEquals(4, p.completed)
        assertEquals(3, p.verified)
        assertEquals(1, p.unverified)
        assertTrue(p.remaining.any { it.step == 1 && it.verify == "attempted_unverified" })
        // 완료로 보지 않으므로 체크리스트를 비우지 않는다
        assertNotNull(c.progressFor("paused_unverified"))
        assertEquals(4, c.size())
    }

    @Test
    fun pausedUnverifiedStepRecordsVerifyState() {
        val c = TaskChecklist()
        c.registerBatch(steps())
        c.markStepDone(0, "ok")
        c.markPaused(1, ToolStatus.PAUSED_UNVERIFIED)
        val p = c.progressFor(ToolStatus.PAUSED_UNVERIFIED)!!
        assertEquals(1, p.completed)
        assertEquals(1, p.verified)
        assertEquals(1, p.unverified)
        assertEquals("paused", p.current?.state)
        assertEquals("attempted_unverified", p.current?.verify)
        assertEquals(1, p.current?.step)
    }

    @Test
    fun failedStepRecordsFailedVerify() {
        val c = TaskChecklist()
        c.registerBatch(steps())
        c.markStepDone(0, "ok")
        c.markFailed(1, "verification_failed")
        val p = c.progressFor("error")!!
        assertEquals(1, p.completed)
        assertEquals(1, p.verified)
        assertEquals(1, p.failedVerify)
        assertFalse(p.allDone)
        assertEquals(2, p.remaining.size)
    }
}
