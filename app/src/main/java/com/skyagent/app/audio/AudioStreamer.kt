package com.skyagent.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * AudioRecord(16kHz, MONO, PCM 16-bit)로 마이크를 읽어 20ms 조각으로 콜백한다.
 * 간단한 RMS 기반 음성 활동 감지 값을 함께 알려 로컬 barge-in에 쓴다.
 */
class AudioStreamer(
    private val onAudioChunk: (ByteArray) -> Unit,
    private val onVoiceActivity: (Boolean) -> Unit
) {

    @Volatile
    var muted: Boolean = false

    @Volatile
    private var running: Boolean = false

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private var aec: AcousticEchoCanceler? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid min buffer size: $minBuf")
            return false
        }
        val bufferSize = maxOf(minBuf * 2, FRAME_BYTES * 4)

        var created: AudioRecord? = null
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            try {
                val r = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    created = r
                    break
                } else {
                    r.release()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "AudioRecord init failed (source=$source)", t)
            }
        }
        val rec = created ?: return false

        // 스피커로 나가는 모델 음성이 마이크로 되돌아오는 것을 줄여 로컬 barge-in 오작동을 줄인다.
        tryEnableAec(rec)

        record = rec
        running = true
        try {
            rec.startRecording()
        } catch (t: Throwable) {
            Log.e(TAG, "startRecording failed", t)
            running = false
            rec.release()
            record = null
            return false
        }
        worker = thread(start = true, name = "SkyAudioInput", isDaemon = true) { loop(rec) }
        return true
    }

    private fun tryEnableAec(rec: AudioRecord) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                val canceller = AcousticEchoCanceler.create(rec.audioSessionId)
                if (canceller != null) {
                    canceller.enabled = true
                    aec = canceller
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AEC unavailable", t)
        }
    }

    private fun loop(rec: AudioRecord) {
        val chunk = ByteArray(FRAME_BYTES)
        var voicedFrames = 0
        var lastActive = false
        while (running) {
            val n = try {
                rec.read(chunk, 0, chunk.size)
            } catch (t: Throwable) {
                Log.w(TAG, "read failed", t)
                break
            }
            if (n <= 0) continue

            val samples = n / 2
            var sum = 0.0
            for (i in 0 until samples) {
                val lo = chunk[i * 2].toInt() and 0xFF
                val hi = chunk[i * 2 + 1].toInt()
                val s = (hi shl 8) or lo
                sum += s.toDouble() * s.toDouble()
            }
            val rms = if (samples > 0) sqrt(sum / samples) else 0.0
            if (rms > VOICE_RMS_THRESHOLD) voicedFrames++ else voicedFrames = maxOf(0, voicedFrames - 1)
            val active = voicedFrames >= BARGE_IN_FRAMES
            if (active != lastActive) {
                lastActive = active
                try {
                    onVoiceActivity(active)
                } catch (_: Throwable) {
                }
            }

            if (!muted) {
                val out = if (n == chunk.size) chunk.copyOf() else chunk.copyOf(n)
                try {
                    onAudioChunk(out)
                } catch (_: Throwable) {
                }
            }
        }
        if (lastActive) {
            try {
                onVoiceActivity(false)
            } catch (_: Throwable) {
            }
        }
    }

    fun stop() {
        running = false
        try {
            worker?.join(600)
        } catch (_: Throwable) {
        }
        worker = null
        val rec = record
        record = null
        try {
            rec?.stop()
        } catch (_: Throwable) {
        }
        try {
            rec?.release()
        } catch (_: Throwable) {
        }
        try {
            aec?.enabled = false
            aec?.release()
        } catch (_: Throwable) {
        }
        aec = null
    }

    companion object {
        private const val TAG = "SkyAudioInput"
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 320 // 20 ms
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val VOICE_RMS_THRESHOLD = 7000.0
        private const val BARGE_IN_FRAMES = 5 // 100 ms 연속
    }
}
