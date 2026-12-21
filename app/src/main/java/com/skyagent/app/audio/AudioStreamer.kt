package com.skyagent.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlin.concurrent.thread

/**
 * AudioRecord(16kHz, MONO, PCM 16-bit)로 마이크를 읽어 정확히 20ms(640바이트) 조각으로 콜백한다.
 *
 * v1.0.2:
 *  - 통화 모드(MODE_IN_COMMUNICATION, VOICE_COMMUNICATION)를 완전히 제거하고
 *    VOICE_RECOGNITION(음성 인식용 입력, 통화 대역폭 제한 없음) → MIC 순으로 연다.
 *    통화 경로의 협대역 뭉개짐·과도한 통화용 노이즈 억제가 사라져 한국어 인식이 깨끗해진다.
 *  - v1.1.1: AudioRecord.audioSessionId 에 하드웨어 AcousticEchoCanceler 와 NoiseSuppressor 를
 *    명시적으로 붙이고 enabled=true 로 켜, 폰 스피커 소리가 마이크로 되돌아오는 에코를 줄인다. (전화 UI 없이)
 *  - read()가 부분만 돌려줘도 항상 640바이트(20ms) 단위로 맞춰 내보내 VAD 타이밍을 일정하게 유지한다.
 *  - v1.0.7: 모델 발화 중에도 마이크 프레임을 게이팅·버퍼링 없이 그대로 실시간 전송한다.
 *  - 전송 포맷: 16000Hz, mono, 16-bit little-endian PCM.
 */
class AudioStreamer(
    private val onAudioChunk: (ByteArray) -> Unit
) {

    @Volatile
    var muted: Boolean = false

    /** v1.1.4: 하드웨어 AcousticEchoCanceler가 이 입력 세션에서 실제로 켜져 있는지. */
    @Volatile
    var aecEnabled: Boolean = false
        private set

    @Volatile
    private var running: Boolean = false

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private var aec: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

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
        val bufferSize = maxOf(minBuf * 2, FRAME_BYTES * 8)

        var created: AudioRecord? = null
        // VOICE_RECOGNITION: 통화 경로가 아닌 음성 인식 최적화 입력(통화 대역폭 제한 없음).
        // 지원하지 않는 기기에서는 MIC 순으로 폴백한다. VOICE_COMMUNICATION은 통화 모드로 보이므로 쓰지 않는다.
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
                    Log.i(
                        TAG,
                        "AudioRecord initialized (source=$source, rate=$SAMPLE_RATE, mono, 16-bit LE, buffer=$bufferSize bytes)"
                    )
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
        // 사용자 목소리가 에코에 묻히지 않게 한다. (전화 모드/통화 UI 없이 하드웨어 효과만 사용)
        enableAudioEffects(rec)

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

    private fun enableAudioEffects(rec: AudioRecord) {
        val sessionId = rec.audioSessionId
        Log.i(TAG, "AudioRecord sessionId=$sessionId")
        aecEnabled = false
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                val canceller = AcousticEchoCanceler.create(sessionId)
                if (canceller != null) {
                    canceller.enabled = true
                    aec = canceller
                    aecEnabled = canceller.enabled
                    Log.i(TAG, "AcousticEchoCanceler enabled=${canceller.enabled}")
                }
            } else {
                Log.i(TAG, "AcousticEchoCanceler not available on this device")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AEC setup failed", t)
            aecEnabled = false
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                val suppressor = NoiseSuppressor.create(sessionId)
                if (suppressor != null) {
                    suppressor.enabled = true
                    noiseSuppressor = suppressor
                    Log.i(TAG, "NoiseSuppressor enabled=${suppressor.enabled}")
                }
            } else {
                Log.i(TAG, "NoiseSuppressor not available on this device")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "NoiseSuppressor setup failed", t)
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
        aecEnabled = false
        try {
            noiseSuppressor?.enabled = false
            noiseSuppressor?.release()
        } catch (_: Throwable) {
        }
        noiseSuppressor = null
    }

    companion object {
        private const val TAG = "SkyAudioInput"
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 320 // 20 ms
        const val FRAME_BYTES = FRAME_SAMPLES * 2
    }
}
