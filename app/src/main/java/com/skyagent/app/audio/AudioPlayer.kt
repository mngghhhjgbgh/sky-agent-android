package com.skyagent.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Gemini Live가 보내는 24kHz 16-bit mono PCM을 실시간으로 재생한다.
 * flush()는 사용자 끼어들기로 서버가 interrupted:true를 보낸 경우(바지인)와 세션 종료 시 호출되며,
 * 대기 큐와 AudioTrack 버퍼를 즉시 비운다.
 *
 * v1.0.2:
 *  - AudioAttributes를 USAGE_MEDIA / CONTENT_TYPE_SPEECH로 재생한다.
 *    통화 오디오(USAGE_VOICE_COMMUNICATION)나 AudioManager.MODE_IN_COMMUNICATION을 전혀 쓰지 않으므로
 *    시스템이 '전화 통화 중'으로 표시하지 않고, 통화 대역폭(협대역) 제한도 없다.
 *  - isActive(): 재생 중이거나 재생 대기 큐가 남아 있는지 알려준다. (오버레이 글로우 상태 판단용)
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

    /** v1.2.6: AudioTrack 에 실제로 써 넣은 프레임 수와 마지막 소리 종료 예상 시각(단조 ms). */
    @Volatile
    private var writtenFrames: Long = 0L

    @Volatile
    private var playbackEndAtMs: Long = 0L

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

    /**
     * v1.2.6: 재생 중이거나 아직 재생하지 못한 대기 오디오, 또는 AudioTrack 내부 버퍼에 남아
     * 실제로 소리가 나고 있을 때까지 true. (v1.2.5 까지는 queue 가 비면 바로 false 가 되어
     * AudioTrack 버퍼의 80~160ms 소리가 에코 윈도우 밖으로 빠졌다.)
     */
    fun isActive(): Boolean {
        if (speaking || queue.isNotEmpty()) return true
        val now = SystemClock.elapsedRealtime()
        if (now < playbackEndAtMs) return true
        val t = track ?: return false
        return try {
            val played = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            writtenFrames > 0L && played < writtenFrames
        } catch (_: Throwable) {
            false
        }
    }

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
                    onBytesWritten(written)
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

    /** v1.2.6: 써 넣은 PCM 바이트 수로 실제 재생 종료 예상 시각과 재생 프레임 수를 갱신한다. */
    private fun onBytesWritten(bytes: Int) {
        if (bytes <= 0) return
        val frames = (bytes / 2).toLong()
        val now = SystemClock.elapsedRealtime()
        writtenFrames += frames
        val base = if (playbackEndAtMs > now) playbackEndAtMs else now
        playbackEndAtMs = base + frames * 1000L / OUTPUT_SAMPLE_RATE
    }

    /**
     * 서버가 interrupted:true(사용자 발화 시작에 의한 바지인)를 보내거나 세션을 종료할 때 호출한다.
     * 대기 중인 오디오와 재생 버퍼를 즉시 비운다. (pause → flush → play)
     */
    fun flush() {
        generation++
        queue.clear()
        speaking = false
        writtenFrames = 0L
        playbackEndAtMs = 0L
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
        writtenFrames = 0L
        playbackEndAtMs = 0L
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
