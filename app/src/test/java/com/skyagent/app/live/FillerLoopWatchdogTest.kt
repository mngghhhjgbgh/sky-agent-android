package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 65): FillerLoopWatchdog — 모델 자기 대기 멘트(필러) 무한 루프 감지 테스트.
 */
class FillerLoopWatchdogTest {

    private fun feed(watchdog: FillerLoopWatchdog, deltas: List<String>, startMs: Long = 1_000L, stepMs: Long = 400L): FillerLoopWatchdog.Verdict {
        var verdict = FillerLoopWatchdog.Verdict(false)
        var now = startMs
        for (d in deltas) {
            verdict = watchdog.onOutputDelta(d, now)
            if (verdict.triggered) return verdict
            now += stepMs
        }
        return verdict
    }

    @Test
    fun realIncidentFillerSequenceTriggers() {
        // 실기기 제보 그대로의 자막 시퀀스
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        val deltas = listOf("네... ", "잠시만요... ", "어... ", "그래요... ", "음... ", "잠시만요... ", "어... ", "네... ", "잠시만요... ", "어... ", "알겠어요...")
        var triggeredAt = -1
        var now = 1_000L
        for ((i, d) in deltas.withIndex()) {
            val v = w.onOutputDelta(d, now)
            if (v.triggered) {
                triggeredAt = i
                assertEquals(FillerLoopWatchdog.REASON_FILLER_TOKENS, v.reason)
                break
            }
            now += 400L
        }
        assertTrue("incident filler loop must trigger the watchdog", triggeredAt in 0..5)
        val snap = w.snapshot()
        assertTrue(snap.triggered)
        assertTrue("filler tokens counted (now ${snap.fillerTokens})", snap.fillerTokens >= FillerLoopWatchdog.MAX_FILLER_TOKENS)
    }

    @Test
    fun normalOpeningWithRealContentDoesNotTrigger() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        // 정상 서두: 필러 뒤에 실질 내용이 이어진다.
        feed(w, listOf("네, ", "잠시만요. ", "인스타그램을 ", "열어 드릴게요."))
        assertFalse(w.snapshot().triggered)
        val snap = w.snapshot()
        assertTrue("non-filler content counted", snap.nonFillerChars > FillerLoopWatchdog.MAX_NON_FILLER_CHARS)
    }

    @Test
    fun singleShortAckDoesNotTriggerWithinSixSeconds() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        assertFalse(w.onOutputDelta("네... ", 1_000L).triggered)
        assertFalse(w.onOutputDelta("잠시만요...", 1_500L).triggered)
        assertFalse(w.onOutputDelta("어", 2_000L).triggered)
        // 6초가 지나기 전에는 3~4토큰이라도 발동하지 않는다.
        assertFalse(w.onOutputDelta("음", 5_000L).triggered)
        assertFalse(w.snapshot().triggered)
    }

    @Test
    fun stallTimeWithRepeatedFillersTriggers() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        assertFalse(w.onOutputDelta("잠시만요 ", 1_000L).triggered)
        assertFalse(w.onOutputDelta("잠시만요 ", 1_500L).triggered)
        assertFalse(w.onOutputDelta("잠시만요 ", 2_000L).triggered)
        // 3토큰은 아직 maxFillerTokens(5) 미만 — 시간 경과(6초)와 함께 발동
        val v = w.onOutputDelta("잠시만요 ", 7_500L)
        assertTrue(v.triggered)
        assertEquals(FillerLoopWatchdog.REASON_FILLER_STALL, v.reason)
    }

    @Test
    fun toolCallSuppressesAllFillerConditions() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        w.onToolCall()
        feed(w, listOf("네 ", "잠시만요 ", "어 ", "그래요 ", "음 ", "잠시만요 ", "어 "))
        assertFalse("tool call in turn disables filler rules", w.snapshot().triggered)
        assertFalse(w.onTurnComplete("IN_PROGRESS", 5_000L).triggered)
        assertFalse(w.onTurnComplete("IN_PROGRESS", 6_000L).triggered)
        assertFalse(w.onTurnComplete("IN_PROGRESS", 7_000L).triggered)
    }

    @Test
    fun threeInProgressSegmentsWithoutToolCallTriggerRegardlessOfText() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        // 문구가 무엇이든 toolCall 0회 + IN_PROGRESS 3연속이면 발동(무료 티어 IN_PROGRESS 루프 버그 포획)
        assertFalse(w.onTurnComplete("IN_PROGRESS", 1_000L).triggered)
        assertFalse(w.onTurnComplete("IN_PROGRESS", 2_000L).triggered)
        val v = w.onTurnComplete("IN_PROGRESS", 3_000L)
        assertTrue(v.triggered)
        assertEquals(FillerLoopWatchdog.REASON_IN_PROGRESS_FILLERS, v.reason)
    }

    @Test
    fun idleOrMissingStatusTurnCompletesDoNotCountAsInProgress() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        assertFalse(w.onTurnComplete("IDLE", 1_000L).triggered)
        assertFalse(w.onTurnComplete("", 2_000L).triggered)
        assertFalse(w.onTurnComplete("REQUIRES_ACTION", 3_000L).triggered)
        assertFalse(w.snapshot().triggered)
    }

    @Test
    fun newUserTurnResetsWatchdogAndPreviousTriggers() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        feed(w, listOf("네 ", "잠시만요 ", "어 ", "그래요 ", "음 "))
        assertTrue(w.snapshot().triggered)
        w.onUserTurn(10_000L)
        val snap = w.snapshot()
        assertFalse(snap.triggered)
        assertEquals(0, snap.fillerTokens)
        assertEquals(0, snap.toolCalls)
    }

    @Test
    fun deltaSplitInsideFillerWordIsStillCounted() {
        val w = FillerLoopWatchdog()
        w.onUserTurn(0L)
        // "잠시만요" 가 "잠시" + "만요" 로 쪼개져 들어와도 토큰으로 인식해야 한다.
        val v = feed(w, listOf("네 ", "잠시", "만요 ", "어 ", "그래요 ", "음 "))
        assertTrue(v.triggered)
    }

    @Test
    fun tokenizerCountsFillerTokensAndLeftover() {
        val (tokens, leftover) = FillerLoopWatchdog.tokenizeFillers(FillerLoopWatchdog.normalize("네... 잠시만요... 어... 그래요... 음..."))
        assertEquals(5, tokens)
        assertEquals(0, leftover)
        val (t2, l2) = FillerLoopWatchdog.tokenizeFillers(FillerLoopWatchdog.normalize("인스타그램 열었어요"))
        assertTrue("real sentence must have mostly non-filler chars (tokens=$t2, leftover=$l2)", t2 <= 2)
        assertTrue("leftover should be well above the 6-char limit", l2 >= 7)
    }
}
