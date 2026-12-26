package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10 (code 73): 멀티태스크 중간 멈춤·클릭 지연 수정의 순수 Kotlin 계약 테스트.
 *  - TaskChecklist.hasRemainingWork / remainingWorkCount (일시정지 뒤 "남은 일 있음" 신호)
 *  - SendAttemptGuard.hasRecentAttempt (전송 흐름이 아닐 때 tap 좌표 스캔 생략)
 *  - ActionScopeGuard.MAX_ACTIONS_PER_TURN = 36 (멀티태스크 예산)
 *  - ScreenSettlePolicy: 줄어든 고정 최소 대기·revision 폴백 간격
 */
class MultitaskSpeedCode73Test {

    // ------------------------------------------------------------ TaskChecklist 남은 일

    @Test
    fun checklistReportsRemainingWorkWhilePausedOrPending() {
        val c = TaskChecklist()
        assertFalse("empty checklist has no remaining work", c.hasRemainingWork())
        c.registerBatch(
            listOf(
                TaskChecklist.StepInput("open_app", "open_app 인스타그램"),
                TaskChecklist.StepInput("tap_id", "tap_id id=3"),
                TaskChecklist.StepInput("input_text", "input_text text=\"안녕\"")
            )
        )
        assertTrue(c.hasRemainingWork())
        assertEquals(3, c.remainingWorkCount())
        c.markStepDone(0, "ok", TaskChecklist.VerifyState.VERIFIED)
        assertEquals(2, c.remainingWorkCount())
        // 배치가 일시정지되면 그 단계부터 남은 일로 센다.
        c.markPaused(1, ToolStatus.PAUSED_SCREEN_CHANGED)
        assertTrue(c.hasRemainingWork())
        assertEquals(2, c.remainingWorkCount())
        // 모든 단계가 검증까지 끝나면 남은 일 없음(진행 스냅샷이 allDone 이며 목록을 비운다).
        c.markStepDone(1, "ok", TaskChecklist.VerifyState.VERIFIED)
        c.markStepDone(2, "ok", TaskChecklist.VerifyState.VERIFIED)
        val snap = c.progressFor("ok")
        assertTrue(snap != null && snap.allDone)
        assertFalse(c.hasRemainingWork())
        assertEquals(0, c.remainingWorkCount())
    }

    @Test
    fun checklistWithUnverifiedDoneStepStillCountsAsRemaining() {
        val c = TaskChecklist()
        c.registerBatch(listOf(TaskChecklist.StepInput("tap_id", "tap_id id=1")))
        c.markStepDoneUnverified(0)
        // 미검증으로 완료 처리된 스텝은 remaining 목록에 남지만 '남은 작업 수'(대기·진행·일시정지)에는 넣지 않는다.
        assertEquals(0, c.remainingWorkCount())
        val snap = c.progressFor("ok")
        assertTrue(snap != null && !snap.allDone)
        assertEquals(1, snap!!.unverified)
    }

    // ------------------------------------------------------------ SendAttemptGuard 저비용 선검사

    @Test
    fun sendGuardHasRecentAttemptDetectsOnlyFreshAttempts() {
        val g = SendAttemptGuard()
        val now = 100_000L
        assertFalse("no attempts yet", g.hasRecentAttempt(now))
        g.record(SendAttemptGuard.Attempt(text = "사랑해", atMs = now - 1_000L, fieldCleared = true, turnId = 1))
        assertTrue("fresh attempt", g.hasRecentAttempt(now))
        assertTrue("within explicit window", g.hasRecentAttempt(now, 5_000L))
        assertFalse("outside explicit window", g.hasRecentAttempt(now, 500L))
        // 기본 창은 max(RETYPE_TTL 25s, COMPOSER_TTL 12s) = 25s
        assertTrue(g.hasRecentAttempt(now - 1_000L + 24_000L))
        assertFalse(g.hasRecentAttempt(now - 1_000L + 25_001L))
        g.clear()
        assertFalse(g.hasRecentAttempt(now))
    }

    // ------------------------------------------------------------ 예산·안정화 수치

    @Test
    fun multitaskBudgetAllowsThreeSubtasksWhileStillBounding() {
        assertEquals(36, ActionScopeGuard.MAX_ACTIONS_PER_TURN)
        val t = ActionScopeTracker()
        t.onNewTurn("인스타 열고 수연한테 메시지 보내고 유튜브에서 노래 검색해줘")
        for (i in 1..36) {
            assertEquals("action $i allowed", null, t.checkTool("tap_text"))
        }
        val over = t.checkTool("tap_text")
        assertTrue(over != null && over.reasonCode == ActionScopeGuard.REASON_BUDGET && over.stopTurn)
        // 무진전 3연속 잠금은 그대로 유지(폭주 방지)
        assertEquals(3, ActionScopeGuard.MAX_NO_PROGRESS_STREAK)
    }

    @Test
    fun pingPongCycleDetectsAlternatingFingerprints() {
        assertFalse(ActionBatchPolicy.isPingPongCycle(emptyList(), 1L))
        assertFalse(ActionBatchPolicy.isPingPongCycle(listOf(1L, 2L), 1L))
        // A B A B: 최근 [1,2,1] 뒤 2 가 오면 핑폴(토글 반복) — 진전으로 세지 않는다
        assertTrue(ActionBatchPolicy.isPingPongCycle(listOf(1L, 2L, 1L), 2L))
        assertFalse(ActionBatchPolicy.isPingPongCycle(listOf(1L, 2L, 1L), 3L))
        // 알 수 없는 지문(-1)은 판정하지 않는다
        assertFalse(ActionBatchPolicy.isPingPongCycle(listOf(-1L, 2L, -1L), 2L))
    }

    @Test
    fun settleFallbackBudgetIsFasterThanBefore() {
        // 이벤트가 없는 화면(게임·캔버스)의 revision 폴백: minMs + 2*pollMs (probe 2회) 기준.
        val tap = ScreenSettlePolicy.specFor("tap")
        assertEquals(120L, tap.minMs)
        assertEquals(120L, tap.pollMs)
        assertEquals(2, tap.stableChecks)
        val fallbackWorst = tap.minMs + tap.pollMs * tap.stableChecks
        assertTrue("eventless tap fallback <= 400ms (was 650ms): $fallbackWorst", fallbackWorst <= 400L)
        // 이벤트 기반 조용 시간(240ms)은 전환 애니메이션 정확도 때문에 유지한다.
        assertEquals(240L, ScreenSettlePolicy.EVENT_QUIET_MS)
        // open_app 스플래시 대기 규격은 유지.
        val open = ScreenSettlePolicy.specFor("open_app")
        assertEquals(500L, open.minMs)
        assertEquals(2000L, open.maxMs)
        assertTrue(open.requireContentReady)
        // 캡처↔스캔 재시도 간격 축소
        assertEquals(100L, ScreenSettlePolicy.CAPTURE_RETRY_DELAY_MS)
        // 이벤트가 오면 최소 대기와 무관하게 조용 시간(240ms)에 즉시 정착한다.
        assertTrue(ScreenSettlePolicy.isSettledByEvents(tap, 100L, sawUiEvent = true, sinceLastEventMs = 240L))
    }
}
