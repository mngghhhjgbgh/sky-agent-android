package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EchoGate 단위 테스트.
 *
 * v1.2.9-test (code 64) 개정: 파라미터 재조정(스피커/이어폰 분리 상한 3000/1200 · 배수 1.12/1.05 ·
 * 최소 열림 420/350 · 감쇠 0.94/프레임 · 열림 연속 2프레임)과 far-end 재생 레퍼런스
 * (AI 틈새에서 임계값 하락 · 순간 급상승 1프레임 열림)를 검증한다.
 */
class EchoGateTest {

    private fun frame(tag: Int): ByteArray = byteArrayOf(tag.toByte(), (tag shr 8).toByte())

    @Test
    fun echoFramesBelowThresholdStayGatedAndAreNotForwarded() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        repeat(20) { i ->
            val out = gate.onFrame(frame(i), 300.0)
            assertTrue("frame $i should be gated", out.isEmpty())
        }
        assertFalse(gate.isOpen)
        assertTrue(gate.preRollSize <= EchoGate.PRE_ROLL_FRAMES)
    }

    @Test
    fun echoPeakPersistsAcrossWindowsWithoutResetting() {
        val gate = EchoGate()
        // 첫 윈도우: 유예 동안 스피커 에코 RMS 1000 을 학습
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        gate.endWindow()
        assertTrue(gate.echoPeakRms > 900.0)

        // 두 번째 윈도우(네트워크 지터로 윈도우가 재시작된 상황): 시작 즉시 echoPeak 가 유지돼야 한다.
        gate.beginWindow(speakingNow = true)
        assertTrue("echoPeak must survive beginWindow", gate.echoPeakRms > 900.0)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 60.0) }
        // 피크 ~700 이상 × 1.05 ≈ 740 이상. 예전 v1.2.5 라면 피크가 0으로 리셋돼 600 이면 열렸다.
        repeat(10) { i ->
            val out = gate.onFrame(frame(100 + i), 600.0)
            assertTrue("frame $i must stay gated while peak persists", out.isEmpty())
        }
        assertFalse(gate.isOpen)
    }

    @Test
    fun gateOpensAfterTwoConsecutiveFramesAboveThreshold() {
        // v1.2.9-test (code 64): 열림 연속 프레임 3 → 2(40ms).
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        assertTrue(gate.onFrame(frame(1), 1000.0).isEmpty())
        assertFalse(gate.isOpen)
        val out = gate.onFrame(frame(2), 1000.0)
        assertTrue(gate.isOpen)
        assertEquals(2, out.size)
        assertEquals(1, gate.onFrame(frame(3), 1000.0).size)
    }

    @Test
    fun openingFlushesOnlyQuietPreRollFrames() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        // 조용한 프레임(첫 음절) 몇 개를 프리롤에 보관
        repeat(4) { i -> assertTrue(gate.onFrame(frame(i), 120.0).isEmpty()) }
        // 에코로 추정되는 큰 프레임은 learnEcho 만 올리고 프리롤에 들어간 뒤 배출에서 빠져야 한다
        // v1.2.9-test: 연속 2프레임으로 열린다.
        val out = ArrayList<ByteArray>()
        out.addAll(gate.onFrame(frame(10), 1000.0))
        out.addAll(gate.onFrame(frame(11), 1000.0))
        out.addAll(gate.onFrame(frame(12), 1000.0))
        // 열림: 조용한 프리롤 4개 + 큰 후보 2개(열린 프레임) + 그 다음 통과 1개 = 7개
        assertEquals(7, out.size)
        // 첫 4개는 조용한 프레임 태그
        assertEquals(listOf<Byte>(0.toByte(), 1.toByte(), 2.toByte(), 3.toByte()), out.take(4).map { it[0] })
    }

    @Test
    fun hardMuteBlocksEveryFrameDuringWindow() {
        val gate = EchoGate()
        gate.setHardMute(true)
        gate.beginWindow(speakingNow = true)
        repeat(30) { i ->
            val out = gate.onFrame(frame(i), 5000.0)
            assertTrue("hardMute frame $i must be dropped", out.isEmpty())
        }
        assertFalse(gate.isOpen)
        // 학습은 계속되어 피크가 모드 상한까지 올라간다(기본 이어폰 모드 상한 1200).
        assertEquals(EchoGate.MAX_ECHO_PEAK_HEADSET, gate.echoPeakRms, 0.001)
        // 윈도우 밖에서는 그대로 통과
        gate.endWindow()
        assertEquals(1, gate.onFrame(frame(99), 5000.0).size)
    }

    @Test
    fun gateClosesAfterHoldFramesBelowCloseThreshold() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        repeat(3) { gate.onFrame(frame(it), 1000.0) }
        assertTrue(gate.isOpen)
        // 열린 상태에서 큰 프레임은 통과
        assertEquals(1, gate.onFrame(frame(50), 1000.0).size)
        // 닫힘 임계(300) 아래 프레임이 15개 연속이면 닫힌다
        repeat(EchoGate.CLOSE_HOLD_FRAMES - 1) { i ->
            assertEquals(1, gate.onFrame(frame(60 + i), 100.0).size)
        }
        assertTrue(gate.isOpen)
        val closing = gate.onFrame(frame(99), 100.0)
        assertTrue(closing.isEmpty())
        assertFalse(gate.isOpen)
    }

    @Test
    fun echoPeakDecaysDuringQuietFramesAndResetClearsIt() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        val learned = gate.echoPeakRms
        repeat(50) { gate.onFrame(frame(it), 50.0) }
        val decayed = gate.echoPeakRms
        assertTrue("peak should decay", decayed < learned)
        // v1.2.9-test (code 64): 프레임당 0.94 — 약 200ms 반감(50프레임 1초면 0.94^50 ≈ 0.045배).
        assertTrue("decay must be fast enough (1s ≈ 0.045x)", decayed < learned * 0.10 && decayed > learned * 0.01)
        assertTrue(gate.openThresholdRms() >= gate.baseOpenThreshold())
        gate.reset()
        assertEquals(0.0, gate.echoPeakRms, 0.0)
        assertFalse(gate.isInWindow)
    }

    @Test
    fun idleFramesOutsideWindowDecayEchoPeakFast() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 2000.0) }
        gate.endWindow()
        val learned = gate.echoPeakRms
        assertTrue(learned > 1500.0)
        // 250ms(=12프레임) 만에 0.216배로 식어 조용한 사용자 발화가 다시 통과할 수 있다.
        repeat(12) { gate.onIdleFrame() }
        assertTrue(gate.echoPeakRms < learned * 0.30)
        // 더 오래 지나면 바닥값 아래로 내려가 0 으로 정리된다.
        repeat(80) { gate.onIdleFrame() }
        assertEquals(0.0, gate.echoPeakRms, 0.0)
        // 윈도우 안에서는 onIdleFrame 이 피크를 건드리지 않는다.
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        val inWindow = gate.echoPeakRms
        gate.onIdleFrame()
        assertEquals(inWindow, gate.echoPeakRms, 0.0)
    }

    @Test
    fun speakerModeIsSlightlyMoreConservativeThanHeadset() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        gate.setSpeakerMode(false)
        val headset = gate.openThresholdRms()
        gate.setSpeakerMode(true)
        val speaker = gate.openThresholdRms()
        assertEquals(1000.0 * EchoGate.OPEN_FACTOR_HEADSET, headset, 0.01)
        assertEquals(1000.0 * EchoGate.OPEN_FACTOR_SPEAKER, speaker, 0.01)
        assertTrue(speaker > headset)
        // v1.2.9-test (code 64): 바지인을 더 쉽게 허용하도록 스피커 1.12 · 이어폰 1.05.
        assertTrue(EchoGate.OPEN_FACTOR_SPEAKER in 1.08..1.15)
        assertTrue(EchoGate.OPEN_FACTOR_HEADSET in 1.02..1.10)
        assertEquals(420.0, EchoGate.BASE_OPEN_RMS, 0.0)
        assertEquals(350.0, EchoGate.BASE_OPEN_RMS_HEADSET, 0.0)
    }

    @Test
    fun echoPeakCapPreventsEndlessThresholdRise() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 20000.0) }
        assertEquals(EchoGate.MAX_ECHO_PEAK, gate.echoPeakRms, 0.001)
        assertEquals(3000.0, EchoGate.MAX_ECHO_PEAK, 0.0)
        assertEquals(EchoGate.MAX_ECHO_PEAK * EchoGate.OPEN_FACTOR_SPEAKER, gate.openThresholdRms(), 0.01)
        // 이어폰 모드 상한은 1200 으로 더 낮다.
        gate.setSpeakerMode(false)
        assertTrue(gate.echoPeakRms <= EchoGate.MAX_ECHO_PEAK_HEADSET)
        assertEquals(1200.0, EchoGate.MAX_ECHO_PEAK_HEADSET, 0.0)
    }

    @Test
    fun openingFlushesSoftOnsetAboveBaseOpenRms() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = true)
        // 유예 동안 에코 피크 1000 학습 → 열림 임계 1050(이어폰 1.05), 프리롤 배출 기준 630
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        // 첫 음절 급상승 구간: 500 은 최소 기준(350)보다 커서 버려지지 않고 첫 음절로 배출된다.
        repeat(3) { i -> assertTrue(gate.onFrame(frame(20 + i), 500.0).isEmpty()) }
        val out = ArrayList<ByteArray>()
        repeat(3) { i -> out.addAll(gate.onFrame(frame(30 + i), 2000.0)) }
        assertTrue(gate.isOpen)
        assertTrue("soft onset frames should be flushed with the opened gate", out.any { it[0] == 20.toByte() })
        assertTrue(out.any { it[0] == 21.toByte() })
        assertTrue(out.any { it[0] == 22.toByte() })
        // 유예 동안의 큰 에코 프레임(1000)은 배출되지 않는다.
        assertFalse(out.any { it[0] == 0.toByte() })
    }

    @Test
    fun hardMuteDefaultsOffAndSpeakerUsesAdaptiveGate() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = false)
        // hardMute 를 켜지 않았으므로 큰 사용자 발화 2프레임이면 스피커에서도 게이트가 열린다.
        assertTrue(gate.onFrame(frame(1), 1000.0).isEmpty())
        val out = gate.onFrame(frame(2), 1000.0)
        assertTrue(gate.isOpen)
        assertEquals(2, out.size)
    }

    // ------------------------------------------------------------ v1.2.9-test (code 64): far-end 재생 레퍼런스

    @Test
    fun playbackReferenceGapLowersThresholdAndLetsUserBargeIn() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        // 유예 동안 재생 2500 / 마이크 에코 2500 학습
        repeat(EchoGate.GRACE_FRAMES) {
            gate.onPlaybackFrame(2500.0)
            gate.onFrame(frame(it), 2500.0)
        }
        // AI 가 계속 말하는 동안: 순수 에코(2200)는 임계값(≈2500×1.12=2800) 아래라 계속 닫혀 있다.
        repeat(10) { i ->
            gate.onPlaybackFrame(2500.0)
            val out = gate.onFrame(frame(50 + i), 2200.0)
            assertTrue("echo-level frame $i must stay gated", out.isEmpty())
        }
        assertFalse(gate.isOpen)
        // AI 발화 틈새: 재생 레퍼런스가 잠시 0 으로 떨어진다(100ms 창 + 40ms).
        repeat(EchoGate.PLAYBACK_WINDOW_FRAMES + EchoGate.REF_GAP_FRAMES + 1) { gate.onPlaybackFrame(0.0) }
        assertTrue("AI gap must be detected", gate.isPlaybackGap())
        assertTrue("threshold drops to base open in the gap", gate.openThresholdRms() <= EchoGate.BASE_OPEN_RMS)
        // 틈새에서 사용자 목소리(1100)가 들어오면 2프레임(40ms) 만에 열린다.
        assertTrue(gate.onFrame(frame(200), 1100.0).isEmpty())
        val out = gate.onFrame(frame(201), 1100.0)
        assertTrue("user speech in the AI gap must open the gate", gate.isOpen)
        assertTrue(out.any { it[0] == 201.toByte() })
    }

    @Test
    fun surgeOpensOnFirstFrameWhenMicJumpsWhilePlaybackIsFlat() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) {
            gate.onPlaybackFrame(2000.0)
            gate.onFrame(frame(it), 2000.0)
        }
        // 재생은 그대로(2000)인데 마이크만 5000 으로 확 뛰었다 → 사용자 목소리로 보고 1프레임에 연다.
        gate.onPlaybackFrame(2000.0)
        assertTrue(gate.onFrame(frame(10), 1500.0).isEmpty())
        gate.onPlaybackFrame(2000.0)
        val out = gate.onFrame(frame(11), 5000.0)
        assertTrue("surge should open on the first frame", gate.isOpen)
        assertTrue(out.any { it[0] == 11.toByte() })
    }

    @Test
    fun surgeDoesNotFireWhenPlaybackAlsoRises() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) {
            gate.onPlaybackFrame(2000.0)
            gate.onFrame(frame(it), 2000.0)
        }
        // 재생 레퍼런스가 함께 올라가는 구간(에코가 커지는 순간)에는 급상승 1프레임 열림을 쓰지 않는다.
        gate.onPlaybackFrame(5000.0)
        val out = gate.onFrame(frame(10), 5000.0)
        assertFalse("rising playback must not trigger surge", gate.isOpen)
        assertTrue(out.isEmpty())
    }

    @Test
    fun withoutPlaybackReferenceBehaviourFallsBackToEchoPeakRule() {
        // 재생 레퍼런스를 한 번도 받지 않은 호출(테스트·구경로)은 예전처럼 피크 × 배수로만 판단한다.
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        assertFalse(gate.isPlaybackGap())
        assertEquals(1000.0 * EchoGate.OPEN_FACTOR_SPEAKER, gate.openThresholdRms(), 0.01)
    }

    @Test
    fun zeroPlaybackReferenceThroughoutWindowNeverCountsAsGap() {
        // 레퍼런스 공급이 0 으로 끊긴 경우까지 AI 틈새로 오판해 게이트를 항상 열어 두면 안 된다.
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) {
            gate.onPlaybackFrame(0.0)
            gate.onFrame(frame(it), 1000.0)
        }
        repeat(10) { i ->
            gate.onPlaybackFrame(0.0)
            assertTrue("echo-level frame $i must stay gated", gate.onFrame(frame(50 + i), 800.0).isEmpty())
        }
        assertFalse(gate.isPlaybackGap())
        assertTrue(gate.openThresholdRms() > 800.0)
    }
}
