package com.skyagent.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Gemini Live가 보내는 24kHz 16-bit mono PCM을 실시간으로 재생한다.
 * flush()가 호출되면 대기 큐와 AudioTrack 버퍼를 즉시 비워 barge-in을 처리한다.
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
                        .setUsage(AudioAttributes.USAGE_MEDIA)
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

    fun enqueue(pcm: ByteArray) {
        if (!running || pcm.isEmpty()) return
        queue.offer(pcm)
    }

    private fun loop(t: AudioTrack) {
        while (running) {
            val data = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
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

    /** barge-in: 대기 중인 오디오와 재생 버퍼를 즉시 비운다. (pause → flush → play) */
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
