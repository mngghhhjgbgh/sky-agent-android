package com.skyagent.app.audio

import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/**
 * 마이크 입력 라우터 (v1.1.1 하드웨어 AEC + 소프트웨어 Self-Echo Suppression → v1.1.4 바지인 복원
 * → v1.2.3 프리롤·히스테리시스·적응형 에코 게이트 → v1.2.6 업링크 정지 + audioStreamEnd
 * → v1.2.6(code 44) 스피커에서도 적응형 바지인).
 *
 *  - 평상시(AI 재생 중이 아니고 잔향 쿨다운도 끝난 뒤): AudioStreamer가 올려 준 마이크 20ms 프레임을
 *    게이팅·버퍼링 없이 그대로 실시간 전송한다. (지연 0) 이때 [EchoGate.onIdleFrame] 으로 학습한
 *    에코 피크를 빠르게 식힌다.
 *  - 모델 발화 중(그리고 재생이 끝난 뒤 잔향 쿨다운 250ms 동안): [EchoGate] 가 에코 윈도우를 관리한다.
 *      · 에코 윈도우에 들어가면 서버 VAD 의 미완료 발화 버퍼를 정리하도록 [onUplinkPaused] 로
 *        `realtimeInput.audioStreamEnd` 를 한 번 보낸다. (직전에 실제 오디오를 [MIN_FRAMES_BEFORE_STREAM_END]
 *        프레임 이상 보낸 경우에만 — 짧은 공백마다 audioStreamEnd 가 나가 VAD 가 발화 시작을 자르지 않게)
 *      · v1.2.6(code 44): 스피커 출력이어도 hardMute 로 막지 않는다. "제미나이가 말할 때 말하면
 *        거의 못 알아먹는다"는 피드백에 따라 스피커에서도 적응형 게이트로 사용자 바지인을 허용한다.
 *        스피커는 [EchoGate.setSpeakerMode] true(열림 배수 1.25), 이어폰·헤드셋은 1.15 로
 *        스피커 쪽만 조금 더 보수적으로 동작한다.
 *      · 오디오 출력 경로가 바뀌면(이어폰↔스피커) 학습한 에코 피크를 버린다(gate.reset).
 *      · 게이트가 열려 사용자 발화 프레임이 서버로 전달되면 서버 VAD 가 발화를 감지해 interrupted:true 를
 *        보내고 재생이 멈춘다(진짜 바지인). 오탐으로 AI 말이 끊기지 않도록 로컬에서 임의로 재생을
 *        자르지는 않는다.
 *  - 서버가 interrupted:true 를 보내면 [onInterrupted] 로 에코 윈도우를 즉시 끝내고(재생 flush 직후)
 *    사용자의 새 발화를 지연 없이 통과시킨다.
 *  - 통화 모드(AudioManager.MODE_IN_COMMUNICATION / USAGE_VOICE_COMMUNICATION)는 절대 쓰지 않는다.
 */
class FullDuplexAudioRouter(
    private val sendAudio: (ByteArray) -> Unit,
    /** AI 음성 재생 중인지 알려 주는 프로바이더 (AudioPlayer.isActive()). */
    private val isAiSpeaking: () -> Boolean = { false },
    /** 하드웨어 AEC가 실제로 켜져 있는지 (AudioStreamer.aecEnabled). 로그·진단용 참고값. */
    private val aecActive: () -> Boolean = { false },
    /** 내장 스피커/수화부 출력인지 — true면 게이트를 스피커 모드(열림 배수 1.25)로 둔다(A2DP·유선·BLE 헤드셋은 false → 1.15). */
    private val isSpeakerOutput: () -> Boolean = { true },
    /** 에코 윈도우 진입으로 업링크 오디오가 멈출 때 한 번 호출(서비스가 audioStreamEnd 전송). */
    private val onUplinkPaused: () -> Unit = {},
    private val echoCooldownMs: Long = ECHO_COOLDOWN_MS,
    private val gate: EchoGate = EchoGate(),
    /** v1.2.7: 단위 테스트에서 시각을 주입할 수 있는 단조 시계(기본 uptimeMillis). */
    private val clock: () -> Long = { SystemClock.uptimeMillis() }
) {

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var lastSpeakingAt: Long = 0L

    @Volatile
    private var lastLogAt: Long = 0L

    private var inEchoWindow: Boolean = false
    private var windowStartAt: Long = 0L
    private var uplinkPausedNotified: Boolean = false
    private var sentAudioSinceLastEnd: Boolean = false
    private var sentFramesSinceLastEnd: Int = 0
    private var lastSpeaker: Boolean? = null

    private var gatedFrames: Long = 0L
    private var passedDuringEcho: Long = 0L

    fun start() {
        running = true
        lastSpeakingAt = 0L
        inEchoWindow = false
        uplinkPausedNotified = false
        sentAudioSinceLastEnd = false
        sentFramesSinceLastEnd = 0
        lastSpeaker = null
        gate.reset()
        // v1.2.6(code 44): 스피커에서도 강제 차단하지 않는다.
        gate.setHardMute(false)
    }

    fun stop() {
        running = false
        inEchoWindow = false
        uplinkPausedNotified = false
        gate.endWindow()
    }

    /** 새 WebSocket 세션(재연결) 시작 시 초기화. 오디오 경로가 바뀔 수 있어 학습한 에코 피크도 버린다. */
    fun resetForNewSession() {
        lastSpeakingAt = 0L
        inEchoWindow = false
        uplinkPausedNotified = false
        sentAudioSinceLastEnd = false
        sentFramesSinceLastEnd = 0
        lastSpeaker = null
        gatedFrames = 0L
        passedDuringEcho = 0L
        gate.reset()
    }

    /** 서버가 interrupted:true 를 보냈을 때 호출 — 재생이 즉시 멈추므로 에코 윈도우도 즉시 끝낸다. */
    fun onInterrupted() {
        lastSpeakingAt = 0L
        inEchoWindow = false
        uplinkPausedNotified = false
        gate.endWindow()
    }

    /** 서버가 모델 응답을 만들고 있음. (재생 여부는 isAiSpeaking 프로바이더로 판단) */
    fun onModelActivity() {
    }

    /** 서버 turnComplete 수신. 재생이 끝난 뒤 쿨다운이 지나야 게이트가 열린다. */
    fun onTurnComplete() {
    }

    /** 사용자 음소거 등으로 비울 대기 프레임이 없다. */
    fun clearPending() {
    }

    /** 바지인 모드에서는 모델 발화 중 버퍼링하지 않으므로 항상 false. */
    fun hasBufferedSpeech(): Boolean = false

    /** 마이크에서 올라온 20ms(640바이트) 프레임. AudioStreamer의 마이크 스레드에서 호출된다. */
    fun onAudioChunkFromMic(frame: ByteArray) {
        if (!running || frame.isEmpty()) return
        val now = clock()
        val speakingNow = try {
            isAiSpeaking()
        } catch (_: Throwable) {
            false
        }
        if (speakingNow) lastSpeakingAt = now
        val echoWindow = speakingNow || (lastSpeakingAt > 0L && now - lastSpeakingAt < echoCooldownMs)

        if (!echoWindow) {
            if (inEchoWindow) {
                inEchoWindow = false
                uplinkPausedNotified = false
                gate.endWindow()
            }
            // v1.2.6(code 44): 평상시 프레임마다 학습한 에코 피크를 빠르게 식힌다.
            gate.onIdleFrame()
            sendFrame(frame)
            return
        }

        val speaker = try {
            isSpeakerOutput()
        } catch (_: Throwable) {
            true
        }

        if (lastSpeaker != null && lastSpeaker != speaker) {
            // v1.2.6(code 44): 오디오 출력 경로가 바뀌었으면(이어폰↔스피커) 학습한 에코 피크를 버린다.
            gate.reset()
            if (inEchoWindow) {
                gate.setSpeakerMode(speaker)
                gate.beginWindow(speakingNow)
            }
        }
        lastSpeaker = speaker

        if (!inEchoWindow) {
            inEchoWindow = true
            windowStartAt = now
            gate.setSpeakerMode(speaker)
            gate.setHardMute(false)
            gate.beginWindow(speakingNow)
        } else {
            gate.setSpeakerMode(speaker)
        }

        // 에코 윈도우에 들어가 업링크가 끊기는 첫 프레임에서, 직전에 실제 오디오를 충분히 보낸 경우에만
        // 서버 VAD 버퍼를 한 번 flush(audioStreamEnd)한다 — 중복·짧은 공백마다의 audioStreamEnd 를 막는다.
        if (!uplinkPausedNotified) {
            uplinkPausedNotified = true
            if (sentAudioSinceLastEnd && sentFramesSinceLastEnd >= MIN_FRAMES_BEFORE_STREAM_END) {
                sentAudioSinceLastEnd = false
                sentFramesSinceLastEnd = 0
                try {
                    onUplinkPaused()
                } catch (_: Throwable) {
                }
            } else {
                sentAudioSinceLastEnd = false
                sentFramesSinceLastEnd = 0
            }
        }

        val wasOpen = gate.isOpen
        val rms = rmsOf(frame)
        val out = gate.onFrame(frame, rms)

        if (out.isEmpty()) {
            // 게이트 닫힘(또는 시작 유예): 이번 프레임은 보내지 않는다.
            gatedFrames++
            logThrottled(
                now,
                "echo gate closed (speaker=$speaker pre-roll=${gate.preRollSize} rms=${rms.toInt()} " +
                    "peak=${gate.echoPeakRms.toInt()} openThreshold=${gate.openThresholdRms().toInt()})"
            )
            return
        }

        for (f in out) sendFrame(f)
        passedDuringEcho += out.size
        if (!wasOpen && gate.isOpen) {
            val aec = try {
                aecActive()
            } catch (_: Throwable) {
                false
            }
            Log.i(
                TAG,
                "echo gate open: flushed ${out.size} frame(s) (pre-roll + live), rms=${rms.toInt()}, " +
                    "peak=${gate.echoPeakRms.toInt()}, openThreshold=${gate.openThresholdRms().toInt()}, " +
                    "aec=$aec, speaker=$speaker, windowMs=${now - windowStartAt}, passed=$passedDuringEcho"
            )
        }
    }

    private fun sendFrame(frame: ByteArray) {
        try {
            sendAudio(frame)
            sentAudioSinceLastEnd = true
            sentFramesSinceLastEnd++
        } catch (_: Throwable) {
        }
    }

    private fun logThrottled(now: Long, message: String) {
        if (now - lastLogAt < 1000L) return
        lastLogAt = now
        Log.i(TAG, message)
    }

    /** 16-bit little-endian PCM 프레임의 RMS(진폭). */
    private fun rmsOf(pcm16le: ByteArray): Double {
        val samples = pcm16le.size / 2
        if (samples <= 0) return 0.0
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm16le.size) {
            val lo = pcm16le[i].toInt() and 0xFF
            val hi = pcm16le[i + 1].toInt()
            val s = (hi shl 8) or lo
            sum += s.toDouble() * s.toDouble()
            i += 2
        }
        return sqrt(sum / samples)
    }

    companion object {
        private const val TAG = "SkyAudioRouter"

        /**
         * AI 발화 종료 후 잔향 쿨다운(ms). v1.2.7: 400 → 250ms.
         * AudioPlayer.isActive() 가 유한한 재생 꼬리(playbackEndAtMs + HARDWARE_TAIL_MS)까지
         * 덮으므로, 그 뒤에 남는 잔향만 짧게 보호해 AI 발화 직후의 첫 대답이 잘리지 않게 한다.
         */
        const val ECHO_COOLDOWN_MS = 250L

        /**
         * v1.2.6(code 44): audioStreamEnd 를 보내기 전에 직전 에코 윈도우 밖에서 보낸 최소 프레임 수(60ms).
         * 너무 짧은 오디오 뒤에 audioStreamEnd 를 보내면 서버 VAD 가 사용자 발화 시작을 잘라 버릴 수 있다.
         */
        const val MIN_FRAMES_BEFORE_STREAM_END = 3
    }
}
