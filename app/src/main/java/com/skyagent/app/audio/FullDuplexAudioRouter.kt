package com.skyagent.app.audio

import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/**
 * 마이크 입력 라우터 (v1.1.1: 하드웨어 AEC + 소프트웨어 Self-Echo Suppression → v1.1.4 바지인 복원).
 *
 *  - 평상시: AudioStreamer가 올려 준 마이크 20ms 프레임을 게이팅·버퍼링 없이 그대로 실시간 전송한다.
 *  - 모델 발화 중(그리고 재생이 끝난 뒤 잠깐의 잔향 쿨다운 동안):
 *      v1.1.1의 RMS 2000 게이트는 보통 크기 사용자 음성(RMS 400~1500)까지 무음으로 버려
 *      Gemini Live 서버의 바지인(START_OF_ACTIVITY_INTERRUPTS)이 동작하지 않았다.
 *      v1.1.4: 하드웨어 AcousticEchoCanceler가 켜져 있으면 게이트를 적용하지 않고
 *      모든 마이크 프레임을 그대로 보낸다. AEC가 없는 기기에서만 아주 낮은 RMS(< 350)만
 *      스피커 잔향으로 보고 무음 처리한다.
 *  - 사용자가 말을 시작하면 음성이 즉시 서버로 전달되고, 서버가 interrupted:true를 보내면
 *    AudioPlayer.flush()로 재생이 즉시 멈춘다.
 *  - 통화 모드(AudioManager.MODE_IN_COMMUNICATION / USAGE_VOICE_COMMUNICATION)는 절대 쓰지 않는다.
 */
class FullDuplexAudioRouter(
    private val sendAudio: (ByteArray) -> Unit,
    /** AI 음성 재생 중인지 알려 주는 프로바이더 (AudioPlayer.isActive()). */
    private val isAiSpeaking: () -> Boolean = { false },
    /** v1.1.4: 하드웨어 AEC가 실제로 켜져 있는지 (AudioStreamer.aecEnabled). */
    private val aecActive: () -> Boolean = { false },
    private val echoCooldownMs: Long = ECHO_COOLDOWN_MS
) {

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var lastSpeakingAt: Long = 0L

    @Volatile
    private var lastGateOpenLogAt: Long = 0L

    private var gatedFrames: Long = 0L
    private var passedDuringEcho: Long = 0L

    fun start() {
        running = true
        lastSpeakingAt = 0L
    }

    fun stop() {
        running = false
    }

    /** 새 WebSocket 세션(재연결) 시작 시 초기화. */
    fun resetForNewSession() {
        lastSpeakingAt = 0L
        gatedFrames = 0L
        passedDuringEcho = 0L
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
        var out = frame
        if (echoWindow) {
            val aecOn = try {
                aecActive()
            } catch (_: Throwable) {
                false
            }
            // v1.1.4: AEC가 켜져 있으면 게이트를 아예 적용하지 않아 모든 프레임을 그대로 보낸다.
            // AEC가 없을 때만 아주 낮은 잔향(350 미만)을 무음 처리한다.
            val threshold = if (aecOn) 0.0 else ECHO_GATE_RMS_THRESHOLD
            val rms = rmsOf(frame)
            if (rms < threshold) {
                // AI 목소리·스피커 잔향 구간: 무음 PCM을 보내 스트림 타이밍은 유지하고 서버 VAD에는 들리지 않게 한다.
                out = ByteArray(frame.size)
                gatedFrames++
            } else if (aecOn) {
                passedDuringEcho++
            } else {
                passedDuringEcho++
                if (now - lastGateOpenLogAt > 600L) {
                    lastGateOpenLogAt = now
                    Log.i(
                        TAG,
                        "echo gate open (user barge-in?) rms=${rms.toInt()} gated=$gatedFrames passed=$passedDuringEcho"
                    )
                }
            }
        }
        try {
            sendAudio(out)
        } catch (_: Throwable) {
        }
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

        /** AI 발화 종료 후 잔향 에코를 막는 쿨다운(ms). AEC가 켜져 있으면 게이트를 쓰지 않는다. */
        const val ECHO_COOLDOWN_MS = 150L

        /**
         * v1.1.4: AEC가 없는 기기에서만 잔향으로 보고 무음 처리하는 최소 RMS(16-bit 기준, 약 -39 dBFS).
         * v1.1.1의 2000은 보통 크기 사용자 음성(400~1500)까지 버려 바지인이 막혔다.
         */
        const val ECHO_GATE_RMS_THRESHOLD = 350.0
    }
}
