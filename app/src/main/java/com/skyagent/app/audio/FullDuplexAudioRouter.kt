package com.skyagent.app.audio

import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/**
 * 마이크 입력 라우터 (v1.1.1: 하드웨어 AEC + 소프트웨어 Self-Echo Suppression).
 *
 *  - 평상시: AudioStreamer가 올려 준 마이크 20ms 프레임을 게이팅·버퍼링 없이 그대로 실시간 전송한다.
 *  - 모델 발화 중(그리고 재생이 끝난 뒤 400ms 잔향 쿨다운 동안):
 *      폰 스피커로 나오는 AI 목소리가 마이크로 되돌아오는 에코 루프를 막기 위해
 *      소프트웨어 에코 게이트를 닫는다. 프레임 RMS가 임계값(ECHO_GATE_RMS_THRESHOLD) 미만이면
 *      0으로 채운 무음 PCM을 전송해(스트림 타이밍 유지) 서버 VAD가 자기 목소리를 듣지 않게 한다.
 *      사용자가 가까이서 크게 말하면(RMS ≥ 임계값) 그 프레임은 그대로 통과시켜 바지인(barge-in)이
 *      동작한다. 서버가 interrupted:true를 보내면 AudioPlayer.flush()로 재생이 멈추고 게이트가 열린다.
 *  - 통화 모드(AudioManager.MODE_IN_COMMUNICATION / USAGE_VOICE_COMMUNICATION)는 절대 쓰지 않는다.
 */
class FullDuplexAudioRouter(
    private val sendAudio: (ByteArray) -> Unit,
    /** AI 음성 재생 중인지 알려 주는 프로바이더 (AudioPlayer.isActive()). */
    private val isAiSpeaking: () -> Boolean = { false },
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
            val rms = rmsOf(frame)
            if (rms < ECHO_GATE_RMS_THRESHOLD) {
                // AI 목소리·스피커 잔향 구간: 무음 PCM을 보내 스트림 타이밍은 유지하고 서버 VAD에는 들리지 않게 한다.
                out = ByteArray(frame.size)
                gatedFrames++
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

        /** AI 발화 종료 후 잔향 에코를 막는 쿨다운(ms). */
        const val ECHO_COOLDOWN_MS = 400L

        /**
         * AI 발화 중 바지인으로 통과를 허용하는 사용자 음성 최소 RMS(16-bit 기준, 약 -24 dBFS).
         * 하드웨어 AEC를 거친 스피커 잔향은 보통 이보다 훨씬 낮고, 가까이서 말한 사용자 목소리는 이보다 크다.
         */
        const val ECHO_GATE_RMS_THRESHOLD = 2000.0
    }
}
