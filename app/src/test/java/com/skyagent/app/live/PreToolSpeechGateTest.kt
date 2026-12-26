package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 71): PreToolSpeechGate 단위 테스트 — "행동 먼저, 말은 나중".
 *  - 행동 요청 턴: toolCall 전 사전 예고(오디오·전사)는 HOLDING 후 toolCall 도착 시 0바이트 폐기.
 *  - 최종 1문장: toolCall 없이 turnComplete(IDLE) → 누적분 1회 플러시.
 *  - 다단계 재장전: toolResponse 뒤 ARMED 복귀(종결 시각 답변 도구 뒤에는 BYPASS).
 *  - 타임아웃(1100ms)·용량 상한(96,000B) 탈출, 비행동·관찰 턴 무지연, IN_PROGRESS 유지, 취소·인터럽트 폐기.
 */
class PreToolSpeechGateTest {

    private fun gate() = PreToolSpeechGate()

    @Test
    fun actionTurnPreToolSpeechIsDroppedWhenTheToolCallArrives() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.State.ARMED, g.state)

        val t1 = g.feedTranscript("인스타그램 열어볼게요. ", 1_000L)
        assertEquals(PreToolSpeechGate.Feed.HELD, t1)
        assertEquals(PreToolSpeechGate.State.HOLDING, g.state)
        val t2 = g.feedAudio(byteArrayOf(1, 2, 3, 4), 1_010L)
        assertEquals(PreToolSpeechGate.Feed.HELD, t2)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedAudio(byteArrayOf(5, 6), 1_020L))

        // toolCall 도착 → 버퍼 통째로 폐기, 아직 턴 진행 중이므로 ARMED 복귀.
        val dropped = g.onToolCall(1_100L)
        assertEquals(6, dropped.pcmBytes)
        assertEquals("인스타그램 열어볼게요. ".length, dropped.transcriptChars)
        assertEquals("보류 시간 진단값(1000→1100)", 100L, dropped.holdMs)
        assertEquals(1, g.droppedSegments)
        assertEquals(6L, g.droppedPcmBytesTotal)
        assertNull("dropped speech must never be flushed later", g.drainFlush())
        assertEquals(PreToolSpeechGate.State.ARMED, g.state)
        assertFalse(g.isHolding)
    }

    @Test
    fun finalSentenceIsFlushedOnceAtTurnCompleteWhenNoToolCallFollows() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)

        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("보냈어요.", 100L))
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedAudio(byteArrayOf(9, 9, 9), 110L))
        assertNull("not flushed before turn end", g.drainFlush())

        g.onTurnCompleteIdle()
        val f = g.drainFlush()
        assertNotNull(f)
        assertEquals("보냈어요.", f!!.transcript)
        assertEquals(3, f.pcmBytes)
        assertEquals(1, g.flushedSegments)
        assertEquals(PreToolSpeechGate.State.BYPASS, g.state)
        assertNull("flush only once", g.drainFlush())
        // 턴이 끝났으니 다음 출력은 그대로 통과한다.
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedTranscript("또 뭐야", 500L))
    }

    @Test
    fun multiStepTurnRearmsAfterEachToolResponseAndOnlyFinalSpeechPlays() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)

        // 1단계: 예고 → toolCall → 폐기
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("인스타 열어볼게요.", 100L))
        g.onToolCall(200L)
        assertNull(g.drainFlush())
        g.armAfterToolResponse(terminalVisual = false)
        assertEquals(PreToolSpeechGate.State.ARMED, g.state)

        // 2단계: 중간 중계 → toolCall → 폐기
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("디엠 찾을게요.", 300L))
        g.onToolCall(400L)
        assertEquals("인스타 열어볼게요.".length.toLong() + "디엠 찾을게요.".length.toLong(), g.droppedTranscriptCharsTotal)
        assertNull(g.drainFlush())
        g.armAfterToolResponse(terminalVisual = false)

        // 최종: toolCall 없이 IDLE → 플러시
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("보냈어요.", 500L))
        g.onTurnCompleteIdle()
        val f = g.drainFlush()
        assertNotNull(f)
        assertEquals("보냈어요.", f!!.transcript)
        assertEquals(2, g.droppedSegments)
        assertEquals(1, g.flushedSegments)
    }

    @Test
    fun terminalVisualToolResponseBypassesTheGateForItsExplanation() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("표시할게요.", 100L))
        g.onToolCall(200L)
        g.armAfterToolResponse(terminalVisual = true)
        assertEquals(PreToolSpeechGate.State.BYPASS, g.state)
        // highlight_screen 뒤의 설명 발화는 그대로 통과한다.
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedTranscript("여기 있어요.", 300L))
        g.onTurnCompleteIdle()
        assertNull(g.drainFlush())
        assertTrue(PreToolSpeechGate.isTerminalVisualTool("highlight_screen"))
        assertTrue(PreToolSpeechGate.isTerminalVisualTool("draw_shape"))
        assertTrue(PreToolSpeechGate.isTerminalVisualTool("draw_path"))
        // Round 2 P2-4: clear_highlights 는 "표시 지우고 인스타 열어줘"처럼 중간 단계로 쓰이므로 종결 도구가 아니다.
        assertFalse(PreToolSpeechGate.isTerminalVisualTool("clear_highlights"))
        assertFalse(PreToolSpeechGate.isTerminalVisualTool("tap"))
        assertFalse(PreToolSpeechGate.isTerminalVisualTool("get_screen_elements"))
    }

    @Test
    fun awaitingUserAnswerAfterToolResponseOpensTheGateForTheAllowlistedQuestion() {
        // Round 2 P1-4: clarify_required / SIDE_EFFECT_NOT_REQUESTED 뒤 AWAITING_* 상태면
        // 허용된 1회 확인 질문이 1.1초 보류로 유실되지 않게 BYPASS 로 전이한다.
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("누구한테 보낼지 찾아볼게요.", 100L))
        g.onToolCall(200L)
        g.armAfterToolResponse(terminalVisual = false, awaitingUserAnswer = true)
        assertEquals(PreToolSpeechGate.State.BYPASS, g.state)
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedTranscript("누구에게 보낼까요?", 300L))
        g.onTurnCompleteIdle(400L)
        assertNull("question was passed through, nothing to flush", g.drainFlush())
    }

    @Test
    fun holdEpochAdvancesOnEveryHoldEntryAndExit() {
        // Round 2 P1-1: 서비스 1100ms 타이머는 예약 시점의 holdEpoch 와 비교해 낡은 콜백을 무시한다.
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        val afterBegin = g.holdEpoch
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("열어볼게요.", 100L))
        val inHold = g.holdEpoch
        assertTrue("HOLDING 진입 시 증가", inHold > afterBegin)
        g.onToolCall(200L)
        val afterDrop = g.holdEpoch
        assertTrue("폐기(ARMED 복귀) 시 증가", afterDrop > inHold)
        g.armAfterToolResponse(terminalVisual = false)
        assertTrue("재장전 시 증가", g.holdEpoch > afterDrop)
        val beforeCancel = g.holdEpoch
        g.cancel()
        assertTrue("취소 시 증가", g.holdEpoch > beforeCancel)
    }

    @Test
    fun wallClockTimeoutReleasesTheHoldAndPassesThrough() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("설명을 길게 하면", 1_000L))
        g.poll(1_000L + PreToolSpeechGate.HOLD_TIMEOUT_MS - 1L)
        assertNull("must not flush before the timeout", g.drainFlush())
        assertEquals(PreToolSpeechGate.State.HOLDING, g.state)

        g.poll(1_000L + PreToolSpeechGate.HOLD_TIMEOUT_MS)
        val f = g.drainFlush()
        assertNotNull(f)
        assertEquals("설명을 길게 하면", f!!.transcript)
        assertEquals(1, g.timeoutFlushes)
        assertEquals(PreToolSpeechGate.State.PASS_THROUGH, g.state)
        // 같은 세그먼트의 나머지는 지연 없이 통과한다.
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedTranscript(" 계속", 2_200L))
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedAudio(byteArrayOf(1), 2_210L))
    }

    @Test
    fun pcmCapacityCapReleasesTheHoldToProtectMemory() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        val chunk = ByteArray(32_000)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedAudio(chunk, 0L))
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedAudio(chunk, 10L))
        assertNull(g.drainFlush())
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedAudio(chunk, 20L)) // 96,000B 도달
        val f = g.drainFlush()
        assertNotNull(f)
        assertEquals(96_000, f!!.pcmBytes)
        assertEquals(1, g.capacityFlushes)
        assertEquals(PreToolSpeechGate.State.PASS_THROUGH, g.state)
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedAudio(byteArrayOf(1), 30L))
    }

    @Test
    fun nonActionAndObserveTurnsPassThroughWithZeroDelay() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(false)
        assertEquals(PreToolSpeechGate.State.BYPASS, g.state)
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedTranscript("지금 화면에는 인스타 피드가 보여요.", 100L))
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedAudio(byteArrayOf(1, 2), 110L))
        assertNull(g.drainFlush())
        assertEquals(0, g.flushedSegments)
        assertEquals(0, g.droppedSegments)
    }

    @Test
    fun eligibilityIsIgnoredOnceModelOutputHasStarted() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("열어볼게요.", 100L))
        // 모델 출력이 시작된 뒤의 발화 갱신(늦게 쌓인 사용자 전사 델타 등)은 판정을 바꾸지 않는다.
        g.updateEligibility(false)
        assertTrue(g.eligible)
        assertEquals(PreToolSpeechGate.State.HOLDING, g.state)
        g.onToolCall(200L)
        assertEquals(1, g.droppedSegments)
    }

    @Test
    fun inProgressSegmentsKeepHoldingWithoutResettingTheTimeout() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("잠시만요", 0L))
        g.onTurnCompleteInProgress()
        assertEquals(PreToolSpeechGate.State.HOLDING, g.state)
        assertNull(g.drainFlush())
        // IN_PROGRESS 가 타이머를 리셋하지 않으므로 상한 시각에 그대로 풀린다.
        g.poll(PreToolSpeechGate.HOLD_TIMEOUT_MS)
        assertNotNull(g.drainFlush())
        assertEquals(1, g.timeoutFlushes)
    }

    @Test
    fun interruptOrCancelDropsEverythingWithNoGhostAudio() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("열어볼게요.", 0L))
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedAudio(byteArrayOf(1, 2, 3), 10L))
        g.cancel()
        assertEquals(PreToolSpeechGate.State.BYPASS, g.state)
        assertFalse(g.eligible)
        assertNull(g.drainFlush())
        g.onTurnCompleteIdle()
        assertNull("cancelled buffer must never surface", g.drainFlush())
        assertEquals(0, g.flushedSegments)
    }

    @Test
    fun lateToolCallAfterPassThroughReArmsForTheNextSegment() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("길게 설명", 0L))
        g.poll(PreToolSpeechGate.HOLD_TIMEOUT_MS)
        assertNotNull(g.drainFlush())
        assertEquals(PreToolSpeechGate.State.PASS_THROUGH, g.state)
        // 1.1초 상한으로 풀린 뒤 뒤늦게 toolCall 이 와도 다음 세그먼트를 위해 ARMED 로 돌아간다.
        val dropped = g.onToolCall(1_200L)
        assertTrue(dropped.isEmpty)
        assertEquals(PreToolSpeechGate.State.ARMED, g.state)
        g.armAfterToolResponse(terminalVisual = false)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("누를게요", 1_300L))
        g.onToolCall(1_400L)
        assertEquals(1, g.droppedSegments)
    }

    @Test
    fun newUserTurnResetsThePreviousHold() {
        val g = gate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("이전 턴 예고", 0L))
        g.beginUserTurn()
        assertNull(g.drainFlush())
        assertEquals(PreToolSpeechGate.State.BYPASS, g.state)
        assertFalse(g.eligible)
        // 새 턴은 다시 판정한다.
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.State.ARMED, g.state)
    }

    @Test
    fun actionRequestTurnClassification() {
        // 행동 요청(강한 실행 동사) — 게이트 대상
        assertTrue(PreToolSpeechGate.isActionRequestTurn("인스타그램 열어줘", "", true))
        assertTrue(PreToolSpeechGate.isActionRequestTurn("유튜브에서 고양이 검색해줘", "EXECUTING", true))
        // 순수 화면 읽기 질문(OBSERVE_ONLY) — 대상 아님
        assertFalse(PreToolSpeechGate.isActionRequestTurn("이 화면 뭐야?", "", true))
        // 확인 질문·승인 대기 중 — 대상 아님
        assertFalse(PreToolSpeechGate.isActionRequestTurn("인스타그램 열어줘", "AWAITING_CLARIFY", true))
        assertFalse(PreToolSpeechGate.isActionRequestTurn("인스타그램 열어줘", "AWAITING_CONFIRM", true))
        // WebRTC(네이티브 오디오 트랙) — 항상 아님
        assertFalse(PreToolSpeechGate.isActionRequestTurn("인스타그램 열어줘", "", false))
        // 빈 발화 — 아님
        assertFalse(PreToolSpeechGate.isActionRequestTurn("   ", "", true))
    }
}
