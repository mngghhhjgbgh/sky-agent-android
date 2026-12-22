package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6: EchoGate 단위 테스트 — 에코 피크 유지(리셋 제거), 스피커 강제 차단(hardMute),
 * 연속 3프레임 열림 조건, 조용한 프리롤만 배출, 히스테리시스 닫힘을 검증한다.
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
        // 피크 1000 × 1.35 = 1350 근처. 예전 v1.2.5 라면 피크가 0으로 리셋돼 500 이면 열렸다.
        repeat(10) { i ->
            val out = gate.onFrame(frame(100 + i), 600.0)
            assertTrue("frame $i must stay gated while peak persists", out.isEmpty())
        }
        assertFalse(gate.isOpen)
    }

    @Test
    fun gateOpensAfterThreeConsecutiveFramesAboveThreshold() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        assertTrue(gate.onFrame(frame(1), 1000.0).isEmpty())
        assertTrue(gate.onFrame(frame(2), 1000.0).isEmpty())
        assertFalse(gate.isOpen)
        val out = gate.onFrame(frame(3), 1000.0)
        assertTrue(gate.isOpen)
        assertEquals(3, out.size)
    }

    @Test
    fun openingFlushesOnlyQuietPreRollFrames() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        // 조용한 프레임(첫 음절) 몇 개를 프리롤에 보관
        repeat(4) { i -> assertTrue(gate.onFrame(frame(i), 120.0).isEmpty()) }
        // 에코로 추정되는 큰 프레임은 learnEcho 만 올리고 프리롤에 들어간 뒤 배출에서 빠져야 한다
        // 먼저 3프레임 미만으로 큰 프레임을 하나 보내고(열림 직전), 그 다음 연속 3 프레임으로 연다.
        val out = ArrayList<ByteArray>()
        out.addAll(gate.onFrame(frame(10), 1000.0))
        out.addAll(gate.onFrame(frame(11), 1000.0))
        out.addAll(gate.onFrame(frame(12), 1000.0))
        // 열림: 조용한 프리롤 4개 + 큰 후보 3개 = 7개 (큰 프리롤은 없음)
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
        // 학습은 계속되어 피크가 올라간다
        assertTrue(gate.echoPeakRms > 4000.0)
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
        // v1.2.6(code 44): 프레임당 0.985 — 1초에 약 0.47배.
        assertTrue("decay must be moderate (1s ≈ 0.47x)", decayed > learned * 0.40 && decayed < learned * 0.55)
        assertTrue(gate.openThresholdRms() >= EchoGate.BASE_OPEN_RMS)
        gate.reset()
        assertEquals(0.0, gate.echoPeakRms, 0.0)
        assertFalse(gate.isInWindow)
    }

    @Test
    fun idleFramesOutsideWindowDecayEchoPeakFast() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 2000.0) }
        gate.endWindow()
        val learned = gate.echoPeakRms
        assertTrue(learned > 1500.0)
        // 250ms(=12프레임) 만에 0.216배로 식어 조용한 사용자 발화(450 이상)가 다시 통과할 수 있다.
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
        // v1.2.7 (code 45): 바지인을 더 쉽게 허용하도록 스피커 1.20 · 이어폰 1.10.
        assertTrue(EchoGate.OPEN_FACTOR_SPEAKER in 1.15..1.25)
        assertTrue(EchoGate.OPEN_FACTOR_HEADSET in 1.05..1.15)
    }

    @Test
    fun echoPeakCapPreventsEndlessThresholdRise() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 20000.0) }
        assertEquals(EchoGate.MAX_ECHO_PEAK, gate.echoPeakRms, 0.001)
        gate.setSpeakerMode(true)
        assertEquals(EchoGate.MAX_ECHO_PEAK * EchoGate.OPEN_FACTOR_SPEAKER, gate.openThresholdRms(), 0.01)
    }

    @Test
    fun openingFlushesSoftOnsetAboveBaseOpenRms() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = true)
        // 유예 동안 에코 피크 1000 학습 → 열림 임계 1100(이어폰 1.10), 프리롤 배출 기준 660
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        // 첫 음절 급상승 구간: 600 은 기존 기준(450)보다 커서 버려졌지만 이제 첫 음절로 배출된다.
        repeat(3) { i -> assertTrue(gate.onFrame(frame(20 + i), 600.0).isEmpty()) }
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
        // hardMute 를 켜지 않았으므로 큰 사용자 발화 3프레임이면 스피커에서도 게이트가 열린다.
        assertTrue(gate.onFrame(frame(1), 1000.0).isEmpty())
        assertTrue(gate.onFrame(frame(2), 1000.0).isEmpty())
        val out = gate.onFrame(frame(3), 1000.0)
        assertTrue(gate.isOpen)
        assertEquals(3, out.size)
    }
}
