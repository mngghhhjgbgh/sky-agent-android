package com.skyagent.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * v1.1.2: SpeechRecognizer 를 쓸 수 없을 때(기본 음성인식 서비스 없음·바인딩 실패 등)
 * AudioRecord 로 마이크 입력을 직접 감시해 "말소리가 들어오고 있다"는 사실만 알려 주는 초경량 감지기.
 *
 *  - 16kHz mono PCM 40ms 프레임의 RMS 가 임계값을 약 240ms 이상 넘으면 onSpeechDetected() 를 호출한다.
 *  - 텍스트 변환은 하지 않는다. 사용자에게 "음성인식 연결 실패 — 채팅으로 입력 가능" 상태에서
 *    마이크가 살아 있음을 보여 주고 채팅 입력으로 이어지게 하는 것이 목적이다.
 *  - AudioRecord 점유 중에는 SpeechRecognizer 가 마이크를 쓸 수 없으므로, 재시도 직전에는 반드시 stop() 한다.
 */
class VoiceActivityProbe(
    private val onSpeechDetected: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Volatile
    private var running = false

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        job = scope.launch {
            var record: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = maxOf(minBuf, FRAME_SAMPLES * 2 * 4)
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                record = rec
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "VoiceActivityProbe AudioRecord init failed (state=${rec.state})")
                    return@launch
                }
                rec.startRecording()
                val buf = ShortArray(FRAME_SAMPLES)
                val frameMs = FRAME_SAMPLES * 1000L / SAMPLE_RATE
                var loudMs = 0L
                var lastNotify = 0L
                while (isActive && running) {
                    val n = try {
                        rec.read(buf, 0, buf.size)
                    } catch (t: Throwable) {
                        -1
                    }
                    if (n <= 0) {
                        delay(20L)
                        continue
                    }
                    var sum = 0.0
                    for (i in 0 until n) {
                        val v = buf[i].toDouble()
                        sum += v * v
                    }
                    val rms = sqrt(sum / n)
                    if (rms > SPEECH_RMS) loudMs += frameMs else loudMs = (loudMs - frameMs).coerceAtLeast(0L)
                    if (loudMs >= SUSTAIN_MS) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNotify >= NOTIFY_INTERVAL_MS) {
                            lastNotify = now
                            try {
                                onSpeechDetected()
                            } catch (_: Throwable) {
                            }
                        }
                        loudMs = 0L
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "VoiceActivityProbe failed: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                try {
                    record?.stop()
                } catch (_: Throwable) {
                }
                try {
                    record?.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            job?.cancel()
        } catch (_: Throwable) {
        }
        job = null
    }

    companion object {
        private const val TAG = "VoiceActivityProbe"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 640 // 40ms
        private const val SPEECH_RMS = 1400.0
        private const val SUSTAIN_MS = 240L
        private const val NOTIFY_INTERVAL_MS = 3500L
    }
}
