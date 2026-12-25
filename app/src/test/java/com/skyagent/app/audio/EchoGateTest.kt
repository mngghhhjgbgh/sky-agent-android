package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EchoGate 단위 테스트.
 *
 * v1.2.9-test (code 65) 개정: 스피커 모드 자기 에코 차단 우선 재보강(재생 레퍼런스 창 18프레임/360ms,
 * 갭 판정 12프레임/240ms, 감쇠 0.98, 상한 12000, 열림 배수 1.45/1.08, 최소 열림 600/350, 연속 4프레임,
 * 스피커 모드 surge 비활성, 스피커 적응형 시작 유예 240~400ms, 재생 레퍼런스 대비 결합비 하한)을 검증한다.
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
        // 피크 ~886 × 1.08 ≈ 957 이상. 예전 v1.2.5 라면 피크가 0으로 리셋돼 600 이면 열렸다.
        repeat(10) { i ->
            val out = gate.onFrame(frame(100 + i), 600.0)
            assertTrue("frame $i must stay gated while peak persists", out.isEmpty())
        }
        assertFalse(gate.isOpen)
    }

    @Test
    fun gateOpensAfterFourConsecutiveFramesAboveThreshold() {
        // v1.2.9-test (code 65): 열림 연속 프레임 2 → 4(80ms).
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES - 1) { i ->
            assertTrue("frame $i stays gated", gate.onFrame(frame(1 + i), 1000.0).isEmpty())
            assertFalse(gate.isOpen)
        }
        val out = gate.onFrame(frame(10), 1000.0)
        assertTrue(gate.isOpen)
        assertEquals(EchoGate.OPEN_CONSECUTIVE_FRAMES, out.size)
        assertEquals(1, gate.onFrame(frame(11), 1000.0).size)
    }

    @Test
    fun openingFlushesOnlyQuietPreRollFrames() {
        val gate = EchoGate()
        gate.beginWindow(speakingNow = false)
        // 조용한 프레임(첫 음절) 몇 개를 프리롤에 보관
        repeat(4) { i -> assertTrue(gate.onFrame(frame(i), 120.0).isEmpty()) }
        // 에코로 추정되는 큰 프레임은 learnEcho 만 올리고 프리롤에 들어간 뒤 배출에서 빠져야 한다
        val out = ArrayList<ByteArray>()
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES) { i ->
            out.addAll(gate.onFrame(frame(10 + i), 1000.0))
        }
        assertTrue(gate.isOpen)
        // 열림: 조용한 프리롤 4개 + 후보 4개(열린 프레임들) = 8개
        assertEquals(4 + EchoGate.OPEN_CONSECUTIVE_FRAMES, out.size)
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
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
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
        // v1.2.9-test (code 65): 프레임당 0.98 — 50프레임(1초)이면 0.98^50 ≈ 0.36배.
        assertTrue("decay must be slow enough (1s ≈ 0.36x)", decayed < learned * 0.55 && decayed > learned * 0.30)
        assertTrue(gate.openThresholdRms() >= gate.baseOpenThreshold())
        gate.reset()
        assertEquals(0.0, gate.echoPeakRms, 0.0)
        assertEquals(EchoGate.ECHO_COUPLING_SEED, gate.echoCouplingRatio, 0.0001)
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
    fun speakerModeIsMoreConservativeThanHeadset() {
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
        assertTrue(EchoGate.OPEN_FACTOR_SPEAKER in 1.35..1.60)
        assertTrue(EchoGate.OPEN_FACTOR_HEADSET in 1.05..1.12)
        assertEquals(600.0, EchoGate.BASE_OPEN_RMS, 0.0)
        assertEquals(350.0, EchoGate.BASE_OPEN_RMS_HEADSET, 0.0)
    }

    @Test
    fun echoPeakCapPreventsEndlessThresholdRise() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 20000.0) }
        assertEquals(EchoGate.MAX_ECHO_PEAK, gate.echoPeakRms, 0.001)
        assertEquals(12000.0, EchoGate.MAX_ECHO_PEAK, 0.0)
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
        // 유예 동안 에코 피크 1000 학습 → 열림 임계 1080(이어폰 1.08), 프리롤 배출 기준 648
        repeat(EchoGate.GRACE_FRAMES) { gate.onFrame(frame(it), 1000.0) }
        // 첫 음절 급상승 구간: 500 은 최소 기준(350)보다 커서 버려지지 않고 첫 음절로 배출된다.
        repeat(3) { i -> assertTrue(gate.onFrame(frame(20 + i), 500.0).isEmpty()) }
        val out = ArrayList<ByteArray>()
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES) { i -> out.addAll(gate.onFrame(frame(30 + i), 2000.0)) }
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
        // hardMute 를 켜지 않았으므로 큰 사용자 발화가 연속 4프레임 오면 스피커에서도 게이트가 열린다.
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES - 1) { i ->
            assertTrue(gate.onFrame(frame(1 + i), 1000.0).isEmpty())
            assertFalse(gate.isOpen)
        }
        val out = gate.onFrame(frame(10), 1000.0)
        assertTrue(gate.isOpen)
        assertEquals(EchoGate.OPEN_CONSECUTIVE_FRAMES, out.size)
    }

    // ------------------------------------------------------------ v1.2.9-test (code 64/65): far-end 재생 레퍼런스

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
        // AI 가 계속 말하는 동안: 순수 에코(2200)는 임계값(≈2500×1.45=3625) 아래라 계속 닫혀 있다.
        repeat(10) { i ->
            gate.onPlaybackFrame(2500.0)
            val out = gate.onFrame(frame(50 + i), 2200.0)
            assertTrue("echo-level frame $i must stay gated", out.isEmpty())
        }
        assertFalse(gate.isOpen)
        // AI 발화 틈새: 재생 레퍼런스가 한동안 0 으로 떨어진다(창 360ms + 갭 240ms).
        repeat(EchoGate.PLAYBACK_WINDOW_FRAMES + EchoGate.REF_GAP_FRAMES + 1) { gate.onPlaybackFrame(0.0) }
        assertTrue("AI gap must be detected", gate.isPlaybackGap())
        assertTrue("threshold drops to base open in the gap", gate.openThresholdRms() <= EchoGate.BASE_OPEN_RMS)
        // 틈새에서 사용자 목소리(1100)가 들어오면 4프레임(80ms) 만에 열린다.
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES - 1) { i ->
            assertTrue(gate.onFrame(frame(200 + i), 1100.0).isEmpty())
            assertFalse(gate.isOpen)
        }
        val out = gate.onFrame(frame(204), 1100.0)
        assertTrue("user speech in the AI gap must open the gate", gate.isOpen)
        assertTrue(out.any { it[0] == 204.toByte() })
    }

    @Test
    fun speakerModeNeverOpensOnSingleFrameSurgeSpike() {
        // v1.2.9-test (code 65): 스피커 모드에서 순간 급상승(surge) 1프레임 열림은 비활성화한다.
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.SPEAKER_GRACE_MIN_FRAMES) {
            gate.onPlaybackFrame(2000.0)
            gate.onFrame(frame(it), 2000.0)
        }
        // 유예 종료 후: 낮은 프레임(1500 < 2000×1.45)은 닫힘 유지
        gate.onPlaybackFrame(2000.0)
        assertTrue(gate.onFrame(frame(100), 1500.0).isEmpty())
        // 임계(2000×1.45=2900)×1.35 를 훌쩍 넘는 1프레임 스파이크 — 스피커 모드에선 열리지 않는다.
        gate.onPlaybackFrame(2000.0)
        val spike = gate.onFrame(frame(101), 9000.0)
        assertFalse("single-frame spike must NOT open the gate in speaker mode", gate.isOpen)
        assertTrue(spike.isEmpty())
        // 같은 스파이크라도 연속 4프레임이면(사용자 목소리) 열린다.
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES - 2) { i ->
            gate.onPlaybackFrame(2000.0)
            assertTrue(gate.onFrame(frame(102 + i), 9000.0).isEmpty())
        }
        gate.onPlaybackFrame(2000.0)
        val opened = gate.onFrame(frame(105), 9000.0)
        assertTrue("sustained loud voice still opens in speaker mode", gate.isOpen)
        assertTrue(opened.isNotEmpty())
    }

    @Test
    fun headsetSurgeOpensOnFirstFrameWhenMicJumpsWhilePlaybackIsFlat() {
        // 이어폰·헤드셋 모드는 기존 급상승 1프레임 열림을 유지한다.
        val gate = EchoGate()
        gate.setSpeakerMode(false)
        gate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) {
            gate.onPlaybackFrame(2000.0)
            gate.onFrame(frame(it), 1000.0)
        }
        gate.onPlaybackFrame(2000.0)
        gate.onFrame(frame(10), 1000.0)
        gate.onPlaybackFrame(2000.0)
        val out = gate.onFrame(frame(11), 6000.0)
        assertTrue("headset surge should open on the first frame", gate.isOpen)
        assertTrue(out.any { it[0] == 11.toByte() })
    }

    @Test
    fun surgeDoesNotFireWhenPlaybackAlsoRises() {
        val gate = EchoGate()
        gate.setSpeakerMode(false)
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

    // ------------------------------------------------------------ v1.2.9-test (code 65): 스피커 자기 에코 루프 차단 시뮬레이션

    @Test
    fun speakerAdaptiveGraceWaitsForDelayedEchoAndCapsAt400Ms() {
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        // 배경 소음만 들리다가 10프레임(200ms) 뒤부터 에코 1200 이 도착한다.
        repeat(10) { i ->
            gate.onPlaybackFrame(1500.0)
            assertTrue(gate.onFrame(frame(i), 40.0).isEmpty())
        }
        // 에코가 도착하면 유예 중 학습하고, 최소 240ms + 에코 4프레임을 채운 뒤 유예가 끝난다.
        repeat(EchoGate.SPEAKER_ECHO_LEARN_FRAMES) { i ->
            gate.onPlaybackFrame(1500.0)
            assertTrue(gate.onFrame(frame(20 + i), 1200.0).isEmpty())
        }
        assertTrue("echo peak must be learned during extended grace", gate.echoPeakRms >= 1200.0)
        // 유예가 끝난 뒤 같은 에코(1200)는 임계(1200×1.45=1740 이상) 아래라 계속 닫혀 있다.
        repeat(12) { i ->
            gate.onPlaybackFrame(1500.0)
            assertTrue(gate.onFrame(frame(40 + i), 1200.0).isEmpty())
        }
        assertFalse(gate.isOpen)
        // 에코가 끝내 오지 않는 날카로운 소음 상황도 400ms 상한에서 유예가 끝난다.
        val g2 = EchoGate()
        g2.setSpeakerMode(true)
        g2.beginWindow(speakingNow = true)
        repeat(EchoGate.SPEAKER_GRACE_MAX_FRAMES + 2) { i -> g2.onFrame(frame(i), 40.0) }
        // 유예 상한 이후에는 최소 열림(600) 기준으로 사용자 목소리를 받는다.
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES - 1) { g2.onFrame(frame(60 + it), 1500.0) }
        assertFalse(g2.isOpen)
        g2.onFrame(frame(70), 1500.0)
        assertTrue(g2.isOpen)
    }

    @Test
    fun speakerEchoWith200msDelayAndWordGapsNeverOpensGate() {
        // 실제 스피커 재생: 20ms 단위 타임라인. 어절(말) 사이 60~120ms 틈새, 음량 변동, 200ms 음향 지연, 결합 0.75.
        val gate = EchoGate()
        gate.setSpeakerMode(true)

        val wordLevels = intArrayOf(1200, 1650, 900, 1900, 700, 1500, 1100, 1750, 800, 1400)
        val wordDurationsMs = intArrayOf(240, 360, 200, 320, 260, 300, 220, 280, 240, 320)
        val gapDurationsMs = intArrayOf(100, 80, 120, 60, 100, 80, 120, 60, 100, 120)
        val delayFrames = 10 // 200ms
        val coupling = 0.75

        // 재생 타임라인(프레임 단위 RMS) 구성
        val playback = ArrayList<Double>()
        for (w in wordLevels.indices) {
            repeat(wordDurationsMs[w] / 20) { playback.add(wordLevels[w].toDouble()) }
            repeat(gapDurationsMs[w] / 20) { playback.add(0.0) }
        }
        repeat(40) { playback.add(0.0) } // 발화 종료 후 800ms 여운

        val totalFrames = playback.size
        var firstPlayFrame = -1
        for (t in 0 until totalFrames) {
            val p = playback[t]
            // 재생 시작 첫 프레임에서 윈도우 시작(모델 발화 시작)
            if (firstPlayFrame < 0 && p > 0.0) {
                firstPlayFrame = t
                gate.beginWindow(speakingNow = true)
            }
            if (firstPlayFrame < 0) continue
            gate.onPlaybackFrame(p)
            val echoSource = if (t - delayFrames >= 0) playback[t - delayFrames] else 0.0
            val mic = if (echoSource > 0.0) echoSource * coupling + 30.0 else 30.0
            val out = gate.onFrame(frame(t), mic)
            assertFalse("gate must never open on its own echo (frame $t, mic=$mic)", gate.isOpen)
            assertTrue("no frame may leak while gated (frame $t)", out.isEmpty())
        }
        // 발화가 끝나고 한참 뒤(실제 사용자 차례)에는 조용한 배경에서 사용자 목소리가 열 수 있어야 한다.
        repeat(EchoGate.PLAYBACK_WINDOW_FRAMES + EchoGate.REF_GAP_FRAMES + 4) { gate.onPlaybackFrame(0.0) }
        // 윈도우 밖에서 idle 감쇠 후 새 윈도우(사용자 발화)를 가정하지 않고, 기존 윈도우에서 큰 목소리로 확인한다.
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES - 1) { gate.onFrame(frame(900 + it), 4000.0) }
        gate.onFrame(frame(999), 4000.0)
        assertTrue("real user speech must still open the gate", gate.isOpen)
    }

    @Test
    fun speakerColdStartLoudFirstSyllableNeverOpensGate() {
        // (악조건 1) 세션 첫 발화에서 큰 첫 음절(재생 6000 → 에코 4500)이 200ms 지연으로 도착
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        val delay = 10
        val playback = DoubleArray(120) { if (it < 40) 6000.0 else 0.0 }
        for (t in playback.indices) {
            gate.onPlaybackFrame(playback[t])
            val src = if (t - delay >= 0) playback[t - delay] else 0.0
            val mic = if (src > 0.0) src * 0.75 else 30.0
            val out = gate.onFrame(frame(t), mic)
            assertFalse("cold-start echo must never open the gate (t=$t)", gate.isOpen)
            assertTrue(out.isEmpty())
        }
    }

    @Test
    fun speakerEchoTailAfterPlaybackWriteEndsNeverOpensGate() {
        // (악조건 2) 재생이 끝난(쓰기 중단) 뒤 180~260ms 에 도착하는 출력 버퍼+잔향 꼬리
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        // 0~260ms 말함(1500), 쓰기 중단 후 버퍼 지연 + 음향 지연으로 에코가 360~460ms 에 도착
        val playback = DoubleArray(140) { if (it < 13) 1500.0 else 0.0 }
        for (t in playback.indices) {
            gate.onPlaybackFrame(playback[t])
            var mic = 30.0
            if (t in 13 until 40) mic = 1500.0 * 0.75 // 쓰기 중단 직후 버퍼+잔향 꼬리(260~800ms 구간)
            val out = gate.onFrame(frame(t), mic)
            assertFalse("echo tail must never open the gate (t=$t)", gate.isOpen)
            assertTrue(out.isEmpty())
        }
    }

    @Test
    fun highVolumeNoiseFloorEchoNeverOpensGate() {
        // (악조건 3) 배경 소음 RMS 350 + 고볼륨(재생 10000, 마이크 에코 7500)
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        val delay = 10
        val playback = DoubleArray(140) { if (it in 0 until 50) 10000.0 else 0.0 }
        for (t in playback.indices) {
            gate.onPlaybackFrame(playback[t])
            val src = if (t - delay >= 0) playback[t - delay] else 0.0
            val mic = if (src > 0.0) src * 0.75 else 350.0
            val out = gate.onFrame(frame(t), mic)
            assertFalse("high-volume echo must never open the gate (t=$t)", gate.isOpen)
            assertTrue(out.isEmpty())
        }
        assertTrue("loud echo must be learned up to a high cap", gate.echoPeakRms > 5000.0)
    }

    @Test
    fun echoCouplingScalesThresholdAboveLouderEcho() {
        // 결합비 하한: 에코 피크가 이전 말(작은 소리) 기준이어도, 재생이 커지면 임계가 비례해 올라간다.
        val gate = EchoGate()
        gate.setSpeakerMode(true)
        gate.beginWindow(speakingNow = true)
        // 첫 말: 재생 1000 → 에코 800(결합 0.8)
        repeat(14) {
            gate.onPlaybackFrame(1000.0)
            gate.onFrame(frame(it), if (it >= 2) 800.0 else 40.0)
        }
        // 두 번째 말이 갑자기 커짐: 재생 5000 → 에코 4000 (이전 에코 피크 800 의 1.45배 = 1160 보다 훨씬 큼)
        gate.onPlaybackFrame(5000.0)
        val threshold = gate.openThresholdRms()
        assertTrue("coupling floor should lift threshold above proportional echo (threshold=$threshold)", threshold >= 5000.0 * 0.8 * 1.2)
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES + 2) { i ->
            gate.onPlaybackFrame(5000.0)
            assertTrue(gate.onFrame(frame(100 + i), 4000.0).isEmpty())
        }
        assertFalse("louder echo word must stay gated via coupling floor", gate.isOpen)
    }
}
