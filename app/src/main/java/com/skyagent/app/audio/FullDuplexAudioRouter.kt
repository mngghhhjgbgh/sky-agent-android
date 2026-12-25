package com.skyagent.app.audio

import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/**
 * 마이크 입력 라우터 (v1.1.1 하드웨어 AEC + 소프트웨어 Self-Echo Suppression → v1.1.4 바지인 복원
 * → v1.2.3 프리롤·히스테리시스·적응형 에코 게이트 → v1.2.6 업링크 정지 + audioStreamEnd
 * → v1.2.6(code 44) 스피커에서도 적응형 바지인 → v1.2.7(code 45) 연속 무음 유지·audioStreamEnd 오남용 제거
 * → v1.2.8-test(code 60) 발화 종료 자동 audioStreamEnd 중단 — 턴 종료는 서버 VAD 단일화).
 *
 *  - 평상시(AI 재생 중이 아니고 잔향 쿨다운도 끝난 뒤): AudioStreamer가 올려 준 마이크 20ms 프레임을
 *    게이팅·버퍼링 없이 그대로 실시간 전송한다. (지연 0) 이때 [EchoGate.onIdleFrame] 으로 학습한
 *    에코 피크를 빠르게 식힌다.
 *  - 모델 발화 중(그리고 재생이 끝난 뒤 잔향 쿨다운 250ms 동안): [EchoGate] 가 에코 윈도우를 관리한다.
 *      · v1.2.7 (code 45): 에코 윈도우 진입 시 realtimeInput.audioStreamEnd 를 보내지 않는다.
 *        audioStreamEnd 는 "마이크가 꺼져 오디오 스트림이 끝났다(서버가 캐시한 오디오를 즉시 확정하라)"는
 *        신호라, AI 가 말을 시작하는 순간 보내면 사용자가 끼어들던 발화의 앞부분이 서버에서 잘렸다.
 *      · v1.2.8-test (code 60): code 46~59 는 로컬 Hybrid VAD 로 380ms 무음마다 발화 종료용 audioStreamEnd 를
 *        자동 전송했는데, 공식 문서상 audioStreamEnd 는 서버 silenceDurationMs 를 우회해 즉시 턴을 확정한다.
 *        그래서 서버 VAD 를 700ms/LOW 로 늘려도 체감 컷오프는 380ms 로 고정돼 한국어 문장이 자주 토막났다.
 *        이제 발화 종료에는 보내지 않고(서버 VAD 단일화), 사용자가 음소거할 때만 서비스가 보낸다.
 *      · v1.2.7 (code 45): 게이트가 닫힌 동안에도 같은 길이의 **0 PCM 무음 프레임**을 계속 보낸다.
 *        프레임을 아예 버리면 서버 쪽 오디오 스트림에 구멍이 생기고, 끼어들기 첫 음절이 서버 VAD 에
 *        뚝뚝 끊겨 도착해 인식·바지인이 망가졌다. 무음은 정상 마이크 침묵과 같아 스트림이 매끄럽다.
 *      · 스피커에서도 hardMute 로 막지 않는다. 스피커는 열림 배수 1.20, 이어폰·헤드셋은 1.10 으로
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
    /** 내장 스피커/수화부 출력인지 — true면 게이트를 스피커 모드(열림 배수 1.12)로 둔다(A2DP·유선·BLE 헤드셋은 false → 1.05). */
    private val isSpeakerOutput: () -> Boolean = { true },
    /** v1.2.9-test (code 64): AI 재생 중인 PCM 의 최근 20ms RMS(재생 레퍼런스). AudioPlayer 가 공급한다. */
    private val playbackRmsProvider: () -> Double = { 0.0 },
    /** 테스트·진단용 쿨다운 고정값. 음수(기본)면 출력 경로별 스피커 150ms / 이어폰 60ms 를 자동 적용한다. */
    private val echoCooldownMs: Long = -1L,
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
    private var lastSpeaker: Boolean? = null

    /** 게이트가 닫혀 무음으로 대신 보낸 프레임 수. */
    private var gatedFrames: Long = 0L

    /** 게이트가 열려 실제로 통과시킨 프레임 수. */
    private var passedDuringEcho: Long = 0L

    /** 게이트 닫힘 구간에 보내는 0 PCM 무음 프레임(길이는 입력 프레임과 맞춘다). */
    private var silenceFrame: ByteArray = ByteArray(DEFAULT_FRAME_BYTES)

    fun start() {
        running = true
        lastSpeakingAt = 0L
        inEchoWindow = false
        lastSpeaker = null
        gate.reset()
        // v1.2.6(code 44): 스피커에서도 강제 차단하지 않는다.
        gate.setHardMute(false)
    }

    fun stop() {
        running = false
        inEchoWindow = false
        gate.endWindow()
    }

    /** 새 WebSocket 세션(재연결) 시작 시 초기화. 오디오 경로가 바뀔 수 있어 학습한 에코 피크도 버린다. */
    fun resetForNewSession() {
        lastSpeakingAt = 0L
        inEchoWindow = false
        lastSpeaker = null
        gatedFrames = 0L
        passedDuringEcho = 0L
        gate.reset()
    }

    /** 서버가 interrupted:true 를 보냈을 때 호출 — 재생이 즉시 멈추므로 에코 윈도우도 즉시 끝낸다. */
    fun onInterrupted() {
        lastSpeakingAt = 0L
        inEchoWindow = false
        gate.endWindow()
    }

    /** 서버가 모델 응답을 만들고 있음. (재생 여부는 isAiSpeaking 프로바이더로 판단) */
    fun onModelActivity() {
    }

    /** v1.2.8 (code 46): 서버 modelTurn 수신 — Hybrid VAD 대기 상태를 취소한다. (code 60: 자동 종료 중단으로 no-op) */
    fun onModelTurn() {
    }

    /** v1.2.8 (code 46): toolCall 수신 — Hybrid VAD 대기 상태를 취소한다. (code 60: 자동 종료 중단으로 no-op) */
    fun onToolCall() {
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
        val rms = rmsOf(frame)
        val speaker = try {
            isSpeakerOutput()
        } catch (_: Throwable) {
            true
        }
        // v1.2.9-test (code 64): 재생 레퍼런스(AI 출력의 최근 RMS)를 게이트에 전달한다.
        try {
            gate.onPlaybackFrame(playbackRmsProvider())
        } catch (_: Throwable) {
        }
        val speakingNow = try {
            isAiSpeaking()
        } catch (_: Throwable) {
            false
        }
        if (speakingNow) lastSpeakingAt = now
        val cooldown = when {
            echoCooldownMs >= 0L -> echoCooldownMs
            speaker -> ECHO_COOLDOWN_SPEAKER_MS
            else -> ECHO_COOLDOWN_HEADSET_MS
        }
        val echoWindow = speakingNow || (lastSpeakingAt > 0L && now - lastSpeakingAt < cooldown)

        if (!echoWindow) {
            if (inEchoWindow) {
                inEchoWindow = false
                gate.endWindow()
            }
            // v1.2.6(code 44): 평상시 프레임마다 학습한 에코 피크를 빠르게 식힌다.
            gate.onIdleFrame()
            sendFrame(frame)
            // v1.2.8-test (code 60): 발화 종료용 audioStreamEnd 자동 전송을 중단했다.
            //  서버 silenceDurationMs 를 우회해 턴을 즉시 확정하므로 서버 VAD(700ms/LOW)보다 먼저 발화를 끊었다.
            return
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

        val wasOpen = gate.isOpen
        val out = gate.onFrame(frame, rms)

        if (out.isEmpty()) {
            // 게이트 닫힘(또는 시작 유예): 프레임을 버리지 않고 같은 길이의 무음을 보내
            // 서버 오디오 스트림을 끊김 없이 유지한다(audioStreamEnd 오남용 제거와 짝).
            gatedFrames++
            sendSilence(frame.size)
            logThrottled(
                now,
                "echo gate closed — silence sent (speaker=$speaker pre-roll=${gate.preRollSize} rms=${rms.toInt()} " +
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
        } catch (_: Throwable) {
        }
    }

    /** v1.2.7 (code 45): 게이트가 닫힌 동안 보내는 0 PCM 무음 프레임. */
    private fun sendSilence(size: Int) {
        if (size <= 0) return
        if (silenceFrame.size != size) silenceFrame = ByteArray(size)
        sendFrame(silenceFrame)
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

        /** v1.2.7: 20ms 16kHz 16-bit mono 프레임 크기(320 samples × 2 bytes). */
        const val DEFAULT_FRAME_BYTES = 640

        /**
         * AI 발화 종료 후 잔향 쿨다운(ms) — 스피커 기준 v1.2.9-test: 250 → 150ms.
         * AudioPlayer.isActive() 가 유한한 재생 꼬리(playbackEndAtMs + HARDWARE_TAIL_MS)까지
         * 덮으므로, 그 뒤에 남는 잔향만 짧게 보호해 AI 발화 직후의 첫 대답이 잘리지 않게 한다.
         */
        const val ECHO_COOLDOWN_MS = 150L

        /** v1.2.9-test (code 64): 스피커 출력 쿨다운. */
        const val ECHO_COOLDOWN_SPEAKER_MS = ECHO_COOLDOWN_MS

        /** v1.2.9-test (code 64): 이어폰·헤드셋 출력 쿨다운(외부 출력은 잔향이 적어 더 짧다). */
        const val ECHO_COOLDOWN_HEADSET_MS = 60L
    }
}
