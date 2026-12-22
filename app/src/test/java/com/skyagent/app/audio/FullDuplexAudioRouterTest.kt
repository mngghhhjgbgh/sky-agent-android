package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7: FullDuplexAudioRouter 단위 테스트.
 *  - AI 발화 종료 + 쿨다운(250ms) 후에는 모든 마이크 프레임이 지연·게이팅 없이 그대로 전송된다.
 *  - 스피커 출력일 때만 hardMute, A2DP/헤드셋에서는 적응형 EchoGate 바지인이 동작한다.
 */
class FullDuplexAudioRouterTest {

    private class Harness(
        var speaking: Boolean = false,
        var speaker: Boolean = true,
        var aec: Boolean = false
    ) {
        var now: Long = 10_000L
        var uplinkPaused: Int = 0
        val sent = ArrayList<ByteArray>()
        val gate = EchoGate()
        val router = FullDuplexAudioRouter(
            sendAudio = { sent.add(it) },
            isAiSpeaking = { speaking },
            aecActive = { aec },
            isSpeakerOutput = { speaker },
            onUplinkPaused = { uplinkPaused++ },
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

    @Test
    fun cooldownIs250Ms() {
        assertEquals(250L, FullDuplexAudioRouter.ECHO_COOLDOWN_MS)
    }

    @Test
    fun everyMicFramePassesUnmodifiedAfterCooldown() {
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = true
        h.now = 10_000L
        h.router.onAudioChunkFromMic(pcm(3000)) // 에코 윈도우 시작(스피커 hardMute)
        assertTrue(h.sent.isEmpty())
        h.speaking = false
        // 쿨다운이 끝나기 전까지는 에코 윈도우
        h.now += FullDuplexAudioRouter.ECHO_COOLDOWN_MS - 1L
        h.router.onAudioChunkFromMic(pcm(1200))
        assertTrue(h.sent.isEmpty())
        // 쿨다운 종료 후: 조용한 프레임도 큰 프레임도 전부 원본 그대로 전송
        h.now += 1L
        val frames = (0 until 50).map { i ->
            if (i % 2 == 0) pcm(80) else pcm(2400)
        }
        for (f in frames) h.router.onAudioChunkFromMic(f)
        assertEquals(frames.size, h.sent.size)
        for (i in frames.indices) assertSame(frames[i], h.sent[i])
    }

    @Test
    fun cooldownEndsExactly250MsAfterSpeech() {
        val h = Harness(speaker = false)
        h.router.start()
        h.speaking = true
        h.now = 1_000L
        h.router.onAudioChunkFromMic(pcm(300))
        h.speaking = false

        h.now = 1_249L // 249ms after last speaking frame → still echo window
        val before = pcm(300)
        h.router.onAudioChunkFromMic(before)
        assertFalse(h.sent.any { it === before })

        h.now = 1_250L // 250ms → cooldown over, frame passes untouched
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
        // 유예(10프레임 = 200ms) 동안 에코 피크 1000 학습
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(1000)) }
        assertTrue(h.sent.isEmpty())
        // 피크 1000 × 1.35 = 1350 보다 확실히 큰 발화가 연속 3프레임 오면 게이트가 열린다
        h.router.onAudioChunkFromMic(pcm(3000))
        assertTrue(h.sent.isEmpty())
        h.router.onAudioChunkFromMic(pcm(3000))
        assertTrue(h.sent.isEmpty())
        h.router.onAudioChunkFromMic(pcm(3000))
        assertTrue("adaptive gate should open for loud user speech", h.gate.isOpen)
        assertEquals(3, h.sent.size)
    }

    @Test
    fun builtinSpeakerUsesAdaptiveGateAndAllowsBargeIn() {
        // v1.2.6(code 44): 스피커에서도 hardMute 로 막지 않고 적응형 게이트로 끼어들기를 허용한다.
        val h = Harness(speaker = true)
        h.router.start()
        h.speaking = true
        h.now = 30_000L
        // 유예(6프레임) 동안 스피커 에코 1600 학습 → 스피커 열림 임계 1600 × 1.25 = 2000
        repeat(EchoGate.GRACE_FRAMES) { h.router.onAudioChunkFromMic(pcm(1600)) }
        assertTrue(h.sent.isEmpty())
        // 임계보다 작은 에코 수준 프레임은 계속 차단
        repeat(20) { h.router.onAudioChunkFromMic(pcm(1700)) }
        assertTrue("echo-level frames must stay gated on speaker", h.sent.isEmpty())
        assertFalse(h.gate.isOpen)
        assertTrue(h.gate.openThresholdRms() > 1700.0)
        // 큰 사용자 목소리가 연속 3프레임 오면 스피커에서도 게이트가 열려 서버로 전달된다.
        h.router.onAudioChunkFromMic(pcm(6000))
        h.router.onAudioChunkFromMic(pcm(6000))
        h.router.onAudioChunkFromMic(pcm(6000))
        assertTrue("speaker barge-in should open the adaptive gate", h.gate.isOpen)
        assertTrue(h.sent.isNotEmpty())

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

        assertEquals(1250.0, speakerThreshold, 0.01)
        assertEquals(1150.0, headsetThreshold, 0.01)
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
        // 이어폰을 꿀어 스피커 → 헤드셋으로 경로가 바뀜 (에코 피크를 버리고 새로 배운다)
        h.speaker = false
        h.now += 10L
        h.router.onAudioChunkFromMic(pcm(100))
        assertTrue(h.gate.echoPeakRms < 500.0)
    }

    @Test
    fun onUplinkPausedFiredOncePerWindowOnlyAfterEnoughAudio() {
        val h = Harness(speaker = false)
        h.router.start()
        h.speaking = false
        // 60ms(3프레임) 이상 보낸 뒤에만 audioStreamEnd 를 보낸다.
        repeat(FullDuplexAudioRouter.MIN_FRAMES_BEFORE_STREAM_END) {
            val f = pcm(200)
            h.router.onAudioChunkFromMic(f)
            assertSame(f, h.sent.last())
        }

        h.speaking = true
        h.router.onAudioChunkFromMic(pcm(900))
        h.router.onAudioChunkFromMic(pcm(900))
        assertEquals(1, h.uplinkPaused)
    }

    @Test
    fun singleShortFrameBeforeSpeechDoesNotSendAudioStreamEnd() {
        val h = Harness(speaker = false)
        h.router.start()
        h.speaking = false
        val first = pcm(200)
        h.router.onAudioChunkFromMic(first)
        assertSame(first, h.sent.last())
        // 20ms 한 프레임 직후 AI 가 말하기 시작: 너무 짧은 오디오 뒤의 audioStreamEnd 는 보내지 않는다.
        h.speaking = true
        h.router.onAudioChunkFromMic(pcm(900))
        assertEquals(0, h.uplinkPaused)
    }
}
