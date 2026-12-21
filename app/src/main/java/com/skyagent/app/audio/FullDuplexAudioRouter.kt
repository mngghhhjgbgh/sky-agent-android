package com.skyagent.app.audio

import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/**
 * 마이크 입력 라우터 (v1.1.1: 하드웨어 AEC + 소프트웨어 Self-Echo Suppression → v1.1.4 바지인 복원
 * → v1.2.3 프리롤·히스테리시스·적응형 에코 게이트).
 *
 *  - 평상시(AI 재생 중이 아니고 잔향 쿨다운도 끝난 뒤): AudioStreamer가 올려 준 마이크 20ms 프레임을
 *    게이팅·버퍼링 없이 그대로 실시간 전송한다. (지연 0)
 *  - 모델 발화 중(그리고 재생이 끝난 뒤 잔향 쿨다운 동안): [EchoGate] 가 에코 윈도우를 관리한다.
 *      · 게이트가 닫혀 있으면 프레임을 서버로 보내지 않고 최근 300ms 를 프리롤 링버퍼에 보관한다.
 *      · 사용자 발화가 에코 피크보다 확실히 크면(연속 2프레임) 게이트가 열리며 프리롤에 쌓여 있던
 *        조용한 구간(첫 음절 포함)을 먼저 내보낸다. (에코로 추정되는 큰 버퍼 프레임은 빼고 보낸다)
 *      · 말이 이어지는 동안에는 히스테리시스로 게이트를 유지해 말끝·작은 음절을 자르지 않는다.
 *      · 에코 피크에 비례해 열림 임계값이 자동으로 조절되므로, 하드웨어 AEC 가 실제로 동작하지
 *        않는 기기에서도 AI 목소리가 사용자 음성으로 오인식(자체 전사·거짓 바지인)되지 않는다.
 *  - 사용자가 말을 시작하면 음성이 즉시 서버로 전달되고, 서버가 interrupted:true를 보내면
 *    AudioPlayer.flush()로 재생이 즉시 멈춘다.
 *  - 통화 모드(AudioManager.MODE_IN_COMMUNICATION / USAGE_VOICE_COMMUNICATION)는 절대 쓰지 않는다.
 */
class FullDuplexAudioRouter(
    private val sendAudio: (ByteArray) -> Unit,
    /** AI 음성 재생 중인지 알려 주는 프로바이더 (AudioPlayer.isActive()). */
    private val isAiSpeaking: () -> Boolean = { false },
    /** 하드웨어 AEC가 실제로 켜져 있는지 (AudioStreamer.aecEnabled). 로그·진단용 참고값. */
    private val aecActive: () -> Boolean = { false },
    private val echoCooldownMs: Long = ECHO_COOLDOWN_MS,
    private val gate: EchoGate = EchoGate()
) {

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var lastSpeakingAt: Long = 0L

    @Volatile
    private var lastLogAt: Long = 0L

    private var inEchoWindow: Boolean = false
    private var windowStartAt: Long = 0L

    private var gatedFrames: Long = 0L
    private var passedDuringEcho: Long = 0L

    fun start() {
        running = true
        lastSpeakingAt = 0L
        inEchoWindow = false
        gate.endWindow()
    }

    fun stop() {
        running = false
        inEchoWindow = false
        gate.endWindow()
    }

    /** 새 WebSocket 세션(재연결) 시작 시 초기화. */
    fun resetForNewSession() {
        lastSpeakingAt = 0L
        inEchoWindow = false
        gatedFrames = 0L
        passedDuringEcho = 0L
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
        val now = SystemClock.uptimeMillis()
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
                gate.endWindow()
            }
            sendFrame(frame)
            return
        }

        if (!inEchoWindow) {
            inEchoWindow = true
            windowStartAt = now
            gate.beginWindow(speakingNow)
        }

        val wasOpen = gate.isOpen
        val rms = rmsOf(frame)
        val out = gate.onFrame(frame, rms)

        if (out.isEmpty()) {
            // 게이트 닫힘(또는 시작 유예): 이번 프레임은 보내지 않고 프리롤에 보관됐다.
            gatedFrames++
            logThrottled(now, "echo gate closed (buffering pre-roll=${gate.preRollSize} rms=${rms.toInt()} peak=${gate.echoPeakRms.toInt()})")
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
                    "aec=${aec}, windowMs=${now - windowStartAt}, passed=$passedDuringEcho"
            )
        }
    }

    private fun sendFrame(frame: ByteArray) {
        try {
            sendAudio(frame)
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
         * AI 발화 종료 후 잔향 쿨다운(ms). AudioTrack 에 남아 있는 마지막 버퍼(약 100~200ms)까지
         * 스피커로 나가는 동안의 에코를 막기 위해 150ms → 250ms 로 늘렸다. 쿨다운 중에 사용자가
         * 말을 시작해도 프리롤 링버퍼가 첫 음절을 보존해 바지인 지연은 늘지 않는다.
         */
        const val ECHO_COOLDOWN_MS = 250L
    }
}
