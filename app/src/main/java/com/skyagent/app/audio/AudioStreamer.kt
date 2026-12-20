package com.skyagent.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import kotlin.concurrent.thread

/**
 * AudioRecord(16kHz, MONO, PCM 16-bit)로 마이크를 읽어 20ms 조각으로 콜백한다.
 *
 * v1.0.1: 모델이 말하는 중에도 마이크 스트림을 계속 열어 두고 사용자의 말을 함께 듣는다.
 *  - 로컬 RMS 기반 강제 중단(barge-in) 로직은 제거했다.
 *  - 스피커 에코가 사용자 말로 오인되지 않도록 VOICE_COMMUNICATION 입력 소스 + AcousticEchoCanceler를 우선 사용한다.
 */
class AudioStreamer(
    private val onAudioChunk: (ByteArray) -> Unit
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
        // VOICE_COMMUNICATION: 스피커 에코·주변 소음 억제 DSP가 기본 적용되는 입력 소스.
        // 지원하지 않는 기기에서는 VOICE_RECOGNITION → MIC 순으로 폴백한다.
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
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
                    Log.i(TAG, "AudioRecord initialized (source=$source)")
                    break
                } else {
                    r.release()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "AudioRecord init failed (source=$source)", t)
            }
        }
        val rec = created ?: return false

        // 스피커로 나가는 모델 음성이 마이크로 되돌아오는 것을 줄여, 모델이 말하는 중에도
        // 사용자 목소리가 에코에 묻히지 않게 한다.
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
                    Log.i(TAG, "AcousticEchoCanceler enabled")
                }
            } else {
                Log.i(TAG, "AcousticEchoCanceler not available on this device")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AEC unavailable", t)
        }
    }

    private fun loop(rec: AudioRecord) {
        val chunk = ByteArray(FRAME_BYTES)
        while (running) {
            val n = try {
                rec.read(chunk, 0, chunk.size)
            } catch (t: Throwable) {
                Log.w(TAG, "read failed", t)
                break
            }
            if (n <= 0) continue
            if (!muted) {
                val out = if (n == chunk.size) chunk.copyOf() else chunk.copyOf(n)
                try {
                    onAudioChunk(out)
                } catch (_: Throwable) {
                }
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
    }
}
