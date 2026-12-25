package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7 (code 45): FullDuplexAudioRouter 단위 테스트.
 *  - AI 발화 종료 + 쿨다운(250ms) 후에는 모든 마이크 프레임이 지연·게이팅 없이 그대로 전송된다.
 *  - 에코 윈도우에서 게이트가 닫혀 있어도 프레임을 버리지 않고 같은 길이의 0 PCM 무음을 보낸다.
 *  - 스피커(열림 배수 1.20)·이어폰(1.10) 모두 적응형 게이트로 바지인이 열린다.
 */
class FullDuplexAudioRouterTest {

    private class Harness(
        var speaking: Boolean = false,
        var speaker: Boolean = true,
        var aec: Boolean = false,
        var playbackRms: Double = 0.0
    ) {
        var now: Long = 10_000L
        val sent = ArrayList<ByteArray>()
        val gate = EchoGate()
        val router = FullDuplexAudioRouter(
            sendAudio = { sent.add(it) },
            isAiSpeaking = { speaking },
            aecActive = { aec },
            isSpeakerOutput = { speaker },
            playbackRmsProvider = { playbackRms },
            gate = gate,
            clock = { now }
        )
    }

    /** 20ms(320 sample) 16-bit LE mono PCM 프레임. RMS ≈ amplitude. */
    private fun pcm(amplitude: Int, samples: Int = 320): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = if (i % 2 == 0) amplitude else -amplitude
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun isSilence(frame: ByteArray): Boolean = frame.all { it == 0.toByte() }

    @Test
    fun cooldownIs150MsSpeakerAnd60MsHeadset() {
        // v1.2.9-test (code 64): 스피커 250→150ms, 이어폰·헤드셋 60ms.
        assertEquals(150L, FullDuplexAudioRouter.ECHO_COOLDOWN_MS)
        assertEquals(150L, FullDuplexAudioRouter.ECHO_COOLDOWN_SPEAKER_MS)
        assertEquals(60L, FullDuplexAudioRouter.ECHO_COOLDOWN_HEADSET_MS)
    }

    @Test
    fun everyMicFramePassesUnmodifiedAfterCooldown() {
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = true
        h.now = 10_000L
        h.router.onAudioChunkFromMic(pcm(3000)) // 에코 윈도우 시작
        // 게이트가 닫혀 있으므로 원본 대신 무음이 나간다 — 프레임 자체를 버리지 않는다.
        assertEquals(1, h.sent.size)
        assertTrue("gated frame must be replaced by zero silence", isSilence(h.sent[0]))
        assertEquals(640, h.sent[0].size)

        h.speaking = false
        // 쿨다운이 끝나기 전까지는 에코 윈도우 — 역시 무음만 나간다.
        h.now += FullDuplexAudioRouter.ECHO_COOLDOWN_MS - 1L
        h.router.onAudioChunkFromMic(pcm(1200))
        assertTrue(isSilence(h.sent.last()))

        // 쿨다운 종료 후: 조용한 프레임도 큰 프레임도 전부 원본 그대로 전송
        h.now += 1L
        val before = h.sent.size
        val frames = (0 until 50).map { i ->
            if (i % 2 == 0) pcm(80) else pcm(2400)
        }
        for (f in frames) h.router.onAudioChunkFromMic(f)
        assertEquals(frames.size, h.sent.size - before)
        for (i in frames.indices) assertSame(frames[i], h.sent[before + i])
    }

    @Test
    fun headsetCooldownEndsExactly60MsAfterSpeech() {
        val h = Harness(speaker = false)
        h.router.start()
        h.speaking = true
        h.now = 1_000L
        h.router.onAudioChunkFromMic(pcm(300))
        h.speaking = false

        h.now = 1_059L // 59ms after last speaking frame → still echo window
        val before = pcm(300)
        h.router.onAudioChunkFromMic(before)
        assertFalse("mic frame must not pass during cooldown", h.sent.any { it === before })

        h.now = 1_060L // 60ms → cooldown over, frame passes untouched
        val after = pcm(300)
        h.router.onAudioChunkFromMic(after)
        assertSame(after, h.sent.last())
    }

    @Test
    fun a2dpHeadsetUsesAdaptiveGateNotHardMute() {
        val h = Harness(speaker = false)
        h.router.start()
        h.speaking = true
        h.now = 20_000L
        // 유예(6프레임 = 120ms) 동안 에코 피크 1000 학습
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(1000)) }
        assertTrue(h.sent.all { isSilence(it) })
        // 피크 1000 × 1.08 = 1080 보다 확실히 큰 발화가 연속 4프레임(80ms) 오면 게이트가 열린다(v1.2.9 code 65)
        val before = h.sent.size
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES) { h.router.onAudioChunkFromMic(pcm(3000)) }
        assertTrue("adaptive gate should open for loud user speech", h.gate.isOpen)
        val passed = h.sent.drop(before).filter { !isSilence(it) }
        assertEquals(EchoGate.OPEN_CONSECUTIVE_FRAMES, passed.size)
    }

    @Test
    fun scoAndBleHeadsetOutputsKeepAdaptiveBargeInWithoutHardMute() {
        // v1.2.7-test (code 52): SCO/BLE 헤드셋 마이크로 자동 라우팅된 세션에서도 출력은 외부 장치로 분류돼
        // (speaker=false) hardMute 없이 적응형 에코 게이트 + 바지인이 유지된다.
        val h = Harness(speaker = false)
        h.router.start()
        h.speaking = true
        h.now = 40_000L
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(600)) }
        assertTrue(h.sent.all { isSilence(it) })
        val before = h.sent.size
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES) { h.router.onAudioChunkFromMic(pcm(2000)) }
        assertTrue("adaptive gate should open with headset output", h.gate.isOpen)
        assertEquals(EchoGate.OPEN_CONSECUTIVE_FRAMES, h.sent.drop(before).count { !isSilence(it) })
    }

    @Test
    fun builtinSpeakerUsesAdaptiveGateAndAllowsBargeIn() {
        // v1.2.6(code 44): 스피커에서도 hardMute 로 막지 않고 적응형 게이트로 끼어들기를 허용한다.
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = true
        h.now = 30_000L
        // 스피커 모드 유예(최소 240ms, code 65) 동안 에코 1600 학습 → 스피커 열림 임계 1600 × 1.45 = 2320
        repeat(EchoGate.SPEAKER_GRACE_MIN_FRAMES) { h.router.onAudioChunkFromMic(pcm(1600)) }
        assertTrue(h.sent.all { isSilence(it) })
        // 임계보다 작은 에코 수준 프레임은 계속 차단(무음으로 대체)
        repeat(20) { h.router.onAudioChunkFromMic(pcm(1700)) }
        assertTrue("echo-level frames must stay gated on speaker", h.sent.all { isSilence(it) })
        assertFalse(h.gate.isOpen)
        assertTrue(h.gate.openThresholdRms() > 1700.0)
        // 큰 사용자 목소리가 연속 4프레임(80ms) 오면 스피커에서도 게이트가 열려 서버로 전달된다.
        val before = h.sent.size
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES) { h.router.onAudioChunkFromMic(pcm(6000)) }
        assertTrue("speaker barge-in should open the adaptive gate", h.gate.isOpen)
        assertTrue(h.sent.drop(before).any { !isSilence(it) })

        // AI 발화가 끝나고 쿨다운이 지나면 모든 프레임이 그대로 통과한다.
        h.speaking = false
        h.now += FullDuplexAudioRouter.ECHO_COOLDOWN_MS
        val f = pcm(600)
        h.router.onAudioChunkFromMic(f)
        assertSame(f, h.sent.last())
    }

    @Test
    fun speakerThresholdIsHigherThanHeadsetThreshold() {
        val speakerGate = EchoGate()
        speakerGate.setSpeakerMode(true)
        speakerGate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { speakerGate.onFrame(pcm(16), 1000.0) }
        val speakerThreshold = speakerGate.openThresholdRms()

        val headsetGate = EchoGate()
        headsetGate.setSpeakerMode(false)
        headsetGate.beginWindow(speakingNow = true)
        repeat(EchoGate.GRACE_FRAMES) { headsetGate.onFrame(pcm(16), 1000.0) }
        val headsetThreshold = headsetGate.openThresholdRms()

        assertEquals(1000.0 * EchoGate.OPEN_FACTOR_SPEAKER, speakerThreshold, 0.01)
        assertEquals(1000.0 * EchoGate.OPEN_FACTOR_HEADSET, headsetThreshold, 0.01)
        assertTrue(speakerThreshold > headsetThreshold)
    }

    @Test
    fun idleMicFramesAfterCooldownDecayLearnedEchoPeak() {
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = true
        h.now = 40_000L
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(2500)) }
        val learned = h.gate.echoPeakRms
        assertTrue(learned > 2000.0)
        h.speaking = false
        h.now += FullDuplexAudioRouter.ECHO_COOLDOWN_MS
        // 쿨다운 뒤 평상시 프레임 20개(400ms): 라우터가 onIdleFrame 을 불러 피크가 빠르게 식는다.
        repeat(20) { h.router.onAudioChunkFromMic(pcm(100)) }
        assertTrue("idle decay should lower learned peak quickly", h.gate.echoPeakRms < learned * 0.15)
    }

    @Test
    fun outputRouteChangeResetsLearnedEchoPeak() {
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = true
        h.now = 50_000L
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(2500)) }
        assertTrue(h.gate.echoPeakRms > 2000.0)
        // 이어폰을 꽂아 스피커 → 헤드셋으로 경로가 바뀜 (에코 피크를 버리고 새로 배운다)
        h.speaker = false
        h.now += 10L
        h.router.onAudioChunkFromMic(pcm(100))
        assertTrue(h.gate.echoPeakRms < 500.0)
    }

    @Test
    fun echoWindowContinuouslySendsSameLengthFramesWithoutDropping() {
        // v1.2.7 (code 45): 게이트가 닫혀도 서버 오디오 스트림이 끊기지 않게 같은 길이의 무음을 계속 보낸다.
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = true
        h.now = 60_000L
        repeat(50) { i ->
            val f = pcm(800, samples = if (i % 2 == 0) 320 else 160)
            h.router.onAudioChunkFromMic(f)
        }
        assertEquals(50, h.sent.size)
        assertTrue(h.sent.all { isSilence(it) })
        assertEquals(640, h.sent[0].size)
        assertEquals(320, h.sent[1].size)
        // 마지막 프레임은 계속 조용한 에코 학습 상태여야 한다.
        assertFalse(h.gate.isOpen)
    }

    @Test
    fun zeroFramesAreSentWhenGateIsClosedDuringGrace() {
        val h = Harness(speaker = false)
        h.router.start()
        h.speaking = true
        h.now = 70_000L
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(4321)) }
        assertEquals(EchoGate.GRACE_FRAMES, h.sent.size)
        assertTrue(h.sent.all { isSilence(it) })
    }

    @Test
    fun microphoneFramesAreForwardedThroughTheWholeTurnWithoutAudioStreamEnd() {
        // v1.2.8-test (code 60): 발화 종료용 audioStreamEnd 자동 전송을 중단했다(서버 VAD 단일화).
        // 평상시 200ms 연속 발화 + 2초 넘는 무음이 이어져도 라우터는 마이크 프레임을 그대로 전달할 뿐
        // audioStreamEnd 를 보내지 않는다(서버 silenceDurationMs 700ms/LOW 가 턴을 끝낸다).
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = false
        h.now = 100_000L
        repeat(HybridVadController.MIN_SPEECH_FRAMES) {
            h.router.onAudioChunkFromMic(pcm(2000))
            h.now += 20L
        }
        repeat(120) {
            h.router.onAudioChunkFromMic(pcm(0))
            h.now += 20L
        }
        // 모든 프레임(발화 10 + 무음 120 = 130개)이 변형 없이 그대로 전달된다 —
        // HybridVadController 를 호출하던 시절에도 전송은 그대로였고, 이제 streamEnd 신호도 없다.
        val total = HybridVadController.MIN_SPEECH_FRAMES + 120
        assertEquals(total, h.sent.size)
        assertTrue(h.sent[0].any { it != 0.toByte() })
        assertTrue(isSilence(h.sent[total - 1]))
        // 라우터에는 audioStreamEnd 콜백 자체가 없다(컴파일 타임 보장) — 재연결·인터럽트·모델턴 호출은 no-op 이어야 한다.
        h.router.onModelTurn()
        h.router.onToolCall()
        h.router.onTurnComplete()
        h.router.onInterrupted()
        assertEquals(total, h.sent.size)
    }

    @Test
    fun playbackReferenceGapLetsUserBargeInThroughRouter() {
        // v1.2.9-test (code 64): AI 재생 레퍼런스가 잠시 0 이면 라우터가 게이트에 그 사실을 넘겨
        //  스피커에서도 사용자 발화가 바로 통과한다.
        val h = Harness(speaker = true, playbackRms = 2500.0)
        h.router.start()
        h.speaking = true
        h.now = 80_000L
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(2500)) }
        repeat(8) { h.router.onAudioChunkFromMic(pcm(2200)) }
        assertFalse("echo-level frames stay gated", h.gate.isOpen)
        // AI 발화 틈새: 재생 레퍼런스 0
        h.playbackRms = 0.0
        repeat(EchoGate.PLAYBACK_WINDOW_FRAMES + EchoGate.REF_GAP_FRAMES + 1) { h.router.onAudioChunkFromMic(pcm(0)) }
        assertTrue("gap must be detected", h.gate.isPlaybackGap())
        val before = h.sent.size
        repeat(EchoGate.OPEN_CONSECUTIVE_FRAMES - 1) { h.router.onAudioChunkFromMic(pcm(1100)) }
        assertFalse("needs OPEN_CONSECUTIVE_FRAMES consecutive frames", h.gate.isOpen)
        h.router.onAudioChunkFromMic(pcm(1100))
        assertTrue("user speech in the gap opens the gate", h.gate.isOpen)
        assertTrue(h.sent.drop(before).any { !isSilence(it) })
    }
}
