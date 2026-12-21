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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.sqrt

/**
 * v1.1.2: SpeechRecognizer 를 쓸 수 없을 때(기본 음성인식 서비스 없음·바인딩 실패 등)
 * AudioRecord 로 마이크 입력을 직접 감시해 "말소리가 들어오고 있다"는 사실만 알려 주는 초경량 감지기.
 *
 *  - 16kHz mono PCM 40ms 프레임의 RMS 가 임계값을 약 240ms 이상 넘으면 onSpeechDetected() 를 호출한다.
 *  - 텍스트 변환은 하지 않는다. 사용자에게 "음성인식 연결 실패 — 채팅으로 입력 가능" 상태에서
 *    마이크가 살아 있음을 보여 주고 채팅 입력으로 이어지게 하는 것이 목적이다.
 *
 *  v1.1.5: stop() 을 동기화했다.
 *   - 녹음 `stop()` 으로 블로킹 `rec.read()` 를 깨우고
 *   - `cancelAndJoin` 에 짧은 타임아웃(350ms)을 걸어 AudioRecord 가 마이크를 확실히 놓은 뒤 반환한다.
 *   → 곧바로 이어지는 `SpeechRecognizer.startListening()` 이 AudioRecord 와 마이크를 다투어
 *     `ERROR_AUDIO(3)` / `ERROR_RECOGNIZER_BUSY(8)` 로 실패하던 충돌을 막는다.
 *     (호출부는 stop() 뒤 250~300ms 여유를 더 두고 인식기를 시작한다)
 */
class VoiceActivityProbe(
    private val onSpeechDetected: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Volatile
    private var running = false

    /** v1.1.5: 블로킹 read 를 깨우기 위해 stop() 에서도 접근한다. */
    @Volatile
    private var record: AudioRecord? = null

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start() {
        if (running) return
        running = true
        job = scope.launch {
            var rec: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = maxOf(minBuf, FRAME_SAMPLES * 2 * 4)
                val created = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                rec = created
                record = created
                if (created.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "VoiceActivityProbe AudioRecord init failed (state=${created.state})")
                    return@launch
                }
                created.startRecording()
                val buf = ShortArray(FRAME_SAMPLES)
                val frameMs = FRAME_SAMPLES * 1000L / SAMPLE_RATE
                var loudMs = 0L
                var lastNotify = 0L
                while (isActive && running) {
                    val n = try {
                        created.read(buf, 0, buf.size)
                    } catch (t: Throwable) {
                        -1
                    }
                    if (n <= 0) {
                        if (!running) break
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
                    rec?.stop()
                } catch (_: Throwable) {
                }
                try {
                    rec?.release()
                } catch (_: Throwable) {
                }
                if (record === rec) record = null
            }
        }
    }

    /** v1.1.5: 동기화된 stop — 마이크를 놓을 때까지(최대 350ms) 기다린 뒤 반환한다. */
    fun stop() {
        running = false
        // 1) 블로킹 read() 를 깨운다.
        try {
            record?.stop()
        } catch (_: Throwable) {
        }
        val j = job
        job = null
        if (j != null) {
            try {
                j.cancel()
            } catch (_: Throwable) {
            }
            // 2) 코루틴이 finally 에서 release() 를 끝낼 때까지 짧게 기다린다.
            try {
                runBlocking {
                    withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) {
                        j.cancelAndJoin()
                    }
                }
            } catch (_: Throwable) {
            }
        }
        // 3) 타임아웃으로 아직 남아 있으면 여기서 확실히 놓는다.
        try {
            record?.release()
        } catch (_: Throwable) {
        }
        record = null
    }

    companion object {
        private const val TAG = "VoiceActivityProbe"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 640 // 40ms
        private const val SPEECH_RMS = 1400.0
        private const val SUSTAIN_MS = 240L
        private const val NOTIFY_INTERVAL_MS = 3500L

        /** v1.1.5: stop() 이 마이크 해제를 기다리는 최대 시간(ms). */
        private const val STOP_JOIN_TIMEOUT_MS = 350L
    }
}
