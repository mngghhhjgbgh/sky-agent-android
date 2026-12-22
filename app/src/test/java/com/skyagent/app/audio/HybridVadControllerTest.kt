package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8 (code 46): HybridVadController 단위 테스트 — 조건부 audioStreamEnd 의 4가지 안전 조건.
 *  1) 에코 윈도우 중 절대 비활성
 *  2) 최소 200ms(10프레임) 연속 사용자 발화 뒤에만 ARMED
 *  3) 이후 350~400ms(380ms) 무음이 이어지면 정확히 1회 발화
 *  4) modelTurn·toolCall 수신 시 즉시 대기 상태 취소·리셋
 */
class HybridVadControllerTest {

    private val speech = 2000.0
    private val silence = 0.0

    /** 20ms 프레임을 [frames] 개 넣고 마지막 프레임의 반환값을 돌려준다. 시각은 20ms씩 증가. */
    private fun feed(c: HybridVadController, rms: Double, frames: Int, startMs: Long): Pair<Long, Boolean> {
        var t = startMs
        var fired = false
        repeat(frames) {
            fired = c.onMicFrame(rms, t) || fired
            t += HybridVadController.FRAME_MS
        }
        return t to fired
    }

    @Test
    fun constantsAreInSafeRange() {
        assertEquals(10, HybridVadController.MIN_SPEECH_FRAMES)
        assertEquals(200L, HybridVadController.MIN_SPEECH_MS)
        assertTrue(HybridVadController.SILENCE_TO_END_MS in 350L..400L)
        assertEquals(380L, HybridVadController.SILENCE_TO_END_MS)
        assertEquals(450.0, HybridVadController.DEFAULT_SPEECH_RMS, 0.01)
    }

    @Test
    fun firesExactlyOnceAfterSpeechAndSilence() {
        val c = HybridVadController()
        var t = 1_000L
        // 10프레임(200ms) 연속 발화 → ARMED, 아직 발화 없음
        val speechRun = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES, t)
        t = speechRun.first
        assertFalse(speechRun.second)
        assertTrue(c.isArmed())
        assertEquals(0L, c.firedCount())

        // 첫 무음 프레임부터 380ms 가 차는 순간(20프레임째) 딱 1회 true
        var fires = 0
        repeat(19) {
            if (c.onMicFrame(silence, t)) fires++
            t += HybridVadController.FRAME_MS
        }
        assertEquals(0, fires)
        assertTrue(c.state == HybridVadController.State.SILENCE_COUNTING)
        if (c.onMicFrame(silence, t)) fires++
        t += HybridVadController.FRAME_MS
        assertEquals(1, fires)
        assertEquals(1L, c.firedCount())
        assertEquals(HybridVadController.State.IDLE, c.state)

        // 이후 계속 무음이어도 다시 보내지 않는다(IDLE 에서는 새 발화 200ms 가 필요).
        repeat(60) {
            if (c.onMicFrame(silence, t)) fires++
            t += HybridVadController.FRAME_MS
        }
        assertEquals(1, fires)
        assertEquals(1L, c.firedCount())
    }

    @Test
    fun shortSpeechDoesNotArm() {
        val c = HybridVadController()
        var t = 5_000L
        // 9프레임(180ms)은 최소 200ms 미만 → 발화로 인정하지 않는다.
        val short = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES - 1, t)
        t = short.first
        assertFalse(short.second)
        assertFalse(c.isArmed())
        val quiet = feed(c, silence, 40, t)
        assertFalse(quiet.second)
        assertEquals(0L, c.firedCount())
        // 소음이 중간에 끊긴 경우(연속 200ms 아님)도 발화가 아니다.
        t = feed(c, speech, 5, quiet.first).first
        t = feed(c, silence, 1, t).first
        val rest = feed(c, speech, 5, t)
        assertFalse(rest.second)
        assertFalse(c.isArmed())
    }

    @Test
    fun resumedSpeechCancelsSilenceCount() {
        val c = HybridVadController()
        var t = 10_000L
        t = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES, t).first
        // 300ms 무음까지 갔다가(아직 380ms 미만) 다시 말하면 취소되고 ARMED 로 돌아간다.
        t = feed(c, silence, 15, t).first
        assertTrue(c.state == HybridVadController.State.SILENCE_COUNTING)
        assertTrue(c.isArmed())
        val resumed = feed(c, speech, 1, t)
        t = resumed.first
        assertEquals(HybridVadController.State.ARMED, c.state)
        assertEquals(0L, c.firedCount())
        // 이제 새로 20프레임 무음이 차야 1회 발화
        val end = feed(c, silence, 20, t)
        assertTrue(end.second)
        assertEquals(1L, c.firedCount())
    }

    @Test
    fun echoWindowNeverFiresAndResetsState() {
        val c = HybridVadController()
        var t = 20_000L
        t = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES, t).first
        t = feed(c, silence, 5, t).first
        // 에코 윈도우 진입 → 즉시 초기화, 이후 무음이 이어져도 audioStreamEnd 를 내지 않는다.
        c.onEchoWindow()
        assertEquals(HybridVadController.State.IDLE, c.state)
        val res1 = feed(c, silence, 40, t)
        assertFalse(res1.second)
        assertEquals(0L, c.firedCount())
        assertFalse(c.isArmed())

        // 라우터가 에코 윈도우 프레임마다 onEchoWindow() 를 부르는 상황을 재현:
        // 발화 200ms + 무음 400ms 가 반복돼도 에코 윈도우 안에서는 절대 발화하지 않는다.
        var e = 30_000L
        repeat(60) { i ->
            c.onEchoWindow()
            val step = feed(c, if (i < 10) speech else silence, 1, e)
            e = step.first
            assertFalse("must never fire inside echo window (frame $i)", step.second)
        }
        assertEquals(0L, c.firedCount())
        assertFalse(c.isArmed())
    }

    @Test
    fun modelTurnCancelsWaitingState() {
        val c = HybridVadController()
        var t = 30_000L
        t = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES, t).first
        t = feed(c, silence, 10, t).first
        assertTrue(c.isArmed())
        c.onModelTurn()
        assertEquals(HybridVadController.State.IDLE, c.state)
        val rest = feed(c, silence, 40, t)
        assertFalse(rest.second)
        assertEquals(0L, c.firedCount())
    }

    @Test
    fun toolCallCancelsWaitingState() {
        val c = HybridVadController()
        var t = 40_000L
        t = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES, t).first
        assertTrue(c.isArmed())
        c.onToolCall()
        assertEquals(HybridVadController.State.IDLE, c.state)
        val rest = feed(c, silence, 40, t)
        assertFalse(rest.second)
        assertEquals(0L, c.firedCount())
    }

    @Test
    fun secondUtteranceCanFireAgain() {
        val c = HybridVadController()
        var t = 50_000L
        t = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES, t).first
        val first = feed(c, silence, 20, t)
        t = first.first
        assertTrue(first.second)
        assertEquals(1L, c.firedCount())
        // 두 번째 발화도 같은 규칙(200ms 발화 + 380ms 무음)으로 1회 더 발화한다.
        t = feed(c, speech, HybridVadController.MIN_SPEECH_FRAMES, t).first
        val second = feed(c, silence, 20, t)
        assertTrue(second.second)
        assertEquals(2L, c.firedCount())
    }
}
