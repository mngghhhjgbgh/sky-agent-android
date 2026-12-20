package com.skyagent.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Gemini Live가 보내는 24kHz 16-bit mono PCM을 실시간으로 재생한다.
 * flush()는 서버 interrupted:true 또는 세션 종료 시에만 호출되며, 대기 큐와 AudioTrack 버퍼를 비운다.
 *
 * v1.0.1(재빌드):
 *  - AudioAttributes를 USAGE_VOICE_COMMUNICATION/CONTENT_TYPE_SPEECH로 맞춘다.
 *    (서비스의 AudioManager.MODE_IN_COMMUNICATION·VOICE_COMMUNICATION 마이크와 같은 통신 오디오 경로를 써서
 *     하드웨어 AEC가 스피커 출력을 정확한 기준 신호로 제거하고, 재생 중에도 마이크가 살아 있게 한다.)
 *  - isActive(): 재생 중이거나 재생 대기 큐가 남아 있는지 알려준다. (모델 발화 중 마이크 버퍼링 해제 판단용)
 */
class AudioPlayer {

    @Volatile
    private var track: AudioTrack? = null

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var speaking: Boolean = false

    @Volatile
    private var generation: Long = 0

    private val queue = LinkedBlockingQueue<ByteArray>()
    private var worker: Thread? = null

    fun start(): Boolean {
        if (running) return true
        val minBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid AudioTrack min buffer size: $minBuf")
            return false
        }
        val bufferSize = maxOf(minBuf * 2, 4800)
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "AudioTrack build failed", t)
            return false
        }
        track = t
        running = true
        try {
            t.play()
        } catch (e: Throwable) {
            Log.e(TAG, "AudioTrack play failed", e)
            running = false
            t.release()
            track = null
            return false
        }
        worker = Thread({ loop(t) }, "SkyAudioOut").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun isSpeaking(): Boolean = speaking

    /** 재생 중이거나 아직 재생하지 못한 대기 오디오가 있는지. */
    fun isActive(): Boolean = speaking || queue.isNotEmpty()

    fun enqueue(pcm: ByteArray) {
        if (!running || pcm.isEmpty()) return
        queue.offer(pcm)
    }

    private fun loop(t: AudioTrack) {
        while (running) {
            val data = try {
                queue.poll(40, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            }
            if (data == null) {
                speaking = false
                continue
            }
            speaking = true
            val myGen = generation
            var offset = 0
            while (running && generation == myGen && offset < data.size) {
                val len = minOf(4096, data.size - offset)
                val written = try {
                    t.write(data, offset, len, AudioTrack.WRITE_NON_BLOCKING)
                } catch (e: Throwable) {
                    Log.w(TAG, "write failed", e)
                    break
                }
                if (written > 0) {
                    offset += written
                } else {
                    try {
                        Thread.sleep(8)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
    }

    /**
     * 서버가 interrupted:true를 보내거나 세션을 종료할 때만 호출한다.
     * (v1.0.1: 로컬 마이크 음성 감지로는 이 함수를 호출하지 않는다 — 모델 발화 중에도 계속 재생/듣기)
     * 대기 중인 오디오와 재생 버퍼를 즉시 비운다. (pause → flush → play)
     */
    fun flush() {
        generation++
        queue.clear()
        speaking = false
        val t = track ?: return
        try {
            t.pause()
            t.flush()
            if (running) t.play()
        } catch (e: Throwable) {
            Log.w(TAG, "flush failed", e)
        }
    }

    fun stop() {
        running = false
        speaking = false
        generation++
        queue.clear()
        try {
            worker?.join(400)
        } catch (_: Throwable) {
        }
        worker = null
        val t = track
        track = null
        try {
            t?.pause()
            t?.flush()
            t?.release()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "SkyAudioOut"
        const val OUTPUT_SAMPLE_RATE = 24000
    }
}
