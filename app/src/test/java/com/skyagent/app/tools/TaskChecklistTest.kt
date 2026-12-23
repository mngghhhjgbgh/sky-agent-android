package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6 (code 47): TaskChecklist 단위 테스트.
 *  - 배치 등록/완료/일시정지/실패 기록과 remaining 계산
 *  - 완료 시 allDone 스냅샷 후 자동 리셋
 *  - 새 사용자 발화: 이어가기 표현이면 유지, 다른 요청이면 리셋
 */
class TaskChecklistTest {

    private fun batch() = listOf(
        TaskChecklist.StepInput("open_app", "open_app 인스타그램"),
        TaskChecklist.StepInput("tap_text", "tap_text 수연"),
        TaskChecklist.StepInput("input_text", "input_text text=\"안녕\""),
        TaskChecklist.StepInput("tap_id", "tap_id id=3")
    )

    @Test
    fun registersBatchAndReportsProgress() {
        val c = TaskChecklist()
        assertNull(c.progressFor("ok"))
        c.registerBatch(batch())
        val p = c.progressFor("ok")
        assertNotNull(p)
        assertEquals(4, p!!.total)
        assertEquals(0, p.completed)
        assertEquals(0, p.current?.step)
        assertEquals(4, p.remaining.size)
        assertFalse(p.allDone)
        assertEquals("ok", p.lastVerifiedState)
    }

    @Test
    fun advancingStepsUpdatesCurrentAndRemaining() {
        val c = TaskChecklist()
        c.registerBatch(batch())
        c.markStepDone(0, "ok")
        c.markStepDone(1, "ok")
        val p = c.progressFor("typed_not_sent")!!
        assertEquals(2, p.completed)
        assertEquals(2, p.current?.step)
        assertEquals("input_text", p.current?.action)
        assertEquals(2, p.remaining.size)
        assertEquals("typed_not_sent", p.lastVerifiedState)
    }

    @Test
    fun pausedStepStaysInRemainingWithReason() {
        val c = TaskChecklist()
        c.registerBatch(batch())
        c.markStepDone(0, "ok")
        c.markPaused(1, ToolStatus.PAUSED_SCREEN_CHANGED)
        val p = c.progressFor(ToolStatus.PAUSED_SCREEN_CHANGED)!!
        assertEquals(1, p.completed)
        assertEquals(1, p.current?.step)
        assertEquals("paused", p.current?.state)
        assertEquals(3, p.remaining.size)
        assertEquals(ToolStatus.PAUSED_SCREEN_CHANGED, p.lastVerifiedState)
    }

    @Test
    fun failedStepIsDroppedFromRemaining() {
        val c = TaskChecklist()
        c.registerBatch(batch())
        c.markStepDone(0, "ok")
        c.markFailed(1, "error")
        val p = c.progressFor("error")!!
        assertEquals(1, p.completed)
        assertEquals(2, p.remaining.size)
        assertEquals(2, p.remaining.first().step)
        assertEquals("error", p.lastVerifiedState)
    }

    @Test
    fun allDoneEmitsFinalSnapshotThenClears() {
        val c = TaskChecklist()
        c.registerBatch(batch())
        for (i in 0 until 4) c.markStepDone(i, "ok")
        val p = c.progressFor("ok")
        assertNotNull(p)
        assertTrue(p!!.allDone)
        assertEquals(4, p.completed)
        assertTrue(p.remaining.isEmpty())
        assertNull(c.progressFor("ok"))
        assertTrue(c.isEmpty())
    }

    @Test
    fun newUserUtteranceResetsOnlyForDifferentRequest() {
        val c = TaskChecklist()
        c.registerBatch(batch())
        // 짧은 맞장구·이어가기는 유지
        assertFalse(c.onUserUtterance("어"))
        assertFalse(c.onUserUtterance("계속"))
        assertFalse(c.onUserUtterance("다시 해줘"))
        assertFalse(c.onUserUtterance("ok"))
        assertEquals(4, c.size())
        // 전혀 다른 새 요청은 리셋
        assertTrue(c.onUserUtterance("유튜브 열어서 강아지 영상 틀어줘"))
        assertTrue(c.isEmpty())
        // 비어 있을 때는 false
        assertFalse(c.onUserUtterance("또 다른 요청"))
    }

    @Test
    fun continuationClassification() {
        assertTrue(TaskChecklist.isContinuationUtterance("어"))
        assertTrue(TaskChecklist.isContinuationUtterance("계속해"))
        assertTrue(TaskChecklist.isContinuationUtterance("continue"))
        assertTrue(TaskChecklist.isContinuationUtterance("   "))
        assertFalse(TaskChecklist.isContinuationUtterance("인스타 열고 수연에게 안녕이라고 보내줘"))
        assertFalse(TaskChecklist.isContinuationUtterance("다시 인스타 열어서 메시지 보내줘"))
    }

    @Test
    fun resumePhrasesKeepChecklistAndCurrentStepLabel() {
        val c = TaskChecklist()
        c.registerBatch(batch())
        // v1.2.8-test (code 57): 재개·이어가기 표현은 체크리스트를 리셋하지 않는다.
        assertFalse(c.onUserUtterance("다시말해봐"))
        assertFalse(c.onUserUtterance("하던 거 다시 해"))
        assertFalse(c.onUserUtterance("계속해"))
        assertFalse(c.onUserUtterance("응 해"))
        assertEquals(4, c.size())
        assertEquals("open_app 인스타그램", c.currentStepLabel())
        c.markStepDone(0, "ok")
        assertEquals("tap_text 수연", c.currentStepLabel())
        // 전혀 다른 요청은 리셋되고 남은 단계도 비워진다.
        assertTrue(c.onUserUtterance("지금 몇 시야?"))
        assertEquals("", c.currentStepLabel())
    }
}
