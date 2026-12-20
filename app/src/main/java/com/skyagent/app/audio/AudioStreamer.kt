package com.skyagent.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import kotlin.concurrent.thread

/**
 * AudioRecord(16kHz, MONO, PCM 16-bit)로 마이크를 읽어 정확히 20ms(640바이트) 조각으로 콜백한다.
 *
 * v1.0.1(재빌드):
 *  - 서비스가 AudioManager.MODE_IN_COMMUNICATION + 스피커(통신 장치) 라우팅을 함께 맞춰,
 *    VOICE_COMMUNICATION 입력 + AcousticEchoCanceler(하드웨어 AEC)가 모델 음성 재생 중에도
 *    사용자 목소리를 지우지 않고 풀듀플렉스로 돌아가게 한다.
 *  - read()가 부분만 돌려줘도 항상 640바이트(20ms) 단위로 맞춰 내보내 리플레이·VAD 타이밍을 일정하게 유지한다.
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
        val frame = ByteArray(FRAME_BYTES)
        var filled = 0
        while (running) {
            val n = try {
                rec.read(frame, filled, FRAME_BYTES - filled)
            } catch (t: Throwable) {
                Log.w(TAG, "read failed", t)
                break
            }
            if (n < 0) {
                Log.w(TAG, "AudioRecord.read error=$n")
                break
            }
            if (n == 0) continue
            filled += n
            if (filled < FRAME_BYTES) continue
            filled = 0
            if (!muted) {
                val out = frame.copyOf()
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
