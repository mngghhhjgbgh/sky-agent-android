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

    /**
     * v1.2.7: 재생 종료 예상 시각을 유한한 시간 창으로만 추적한다.
     * v1.2.6 까지 쓰던 `playbackHeadPosition < writtenFrames` 조건은 삼성 One UI 등에서
     * 언더런·대기·지연 시 head position 이 writtenFrames 를 영원히 따라오지 못해
     * isActive() 가 true 로 굳어 마이크를 통째로 차단했다. 이제는 써 넣은 PCM 길이로
     * 계산하되 [MAX_TAIL_MS] 상한을 둔 playbackEndAtMs + [HARDWARE_TAIL_MS] 만 본다.
     */
    private val tail = PlaybackTailTracker()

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
     * 재생 중이거나 아직 재생하지 못한 대기 오디오가 있거나, 써 넣은 PCM 이 재생을 마칠
     * 때까지(유한 시간 창) true. 이 창은 [PlaybackTailTracker.MAX_TAIL_MS] 로 상한이 있어
     * AudioTrack 상태와 무관하게 반드시 false 로 풀린다 — 영구 잠금이 없다.
     */
    fun isActive(): Boolean {
        return tail.isActive(
            now = SystemClock.elapsedRealtime(),
            speaking = speaking,
            queueNotEmpty = queue.isNotEmpty()
        )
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
            // v1.2.7: 써 넣기가 끝났고 큐도 비었으면 다음 poll(40ms)을 기다리지 않고 즉시
            // speaking 을 내린다. 남은 소리 구간은 playbackEndAtMs 창이 덮는다.
            if (queue.isEmpty()) speaking = false
        }
    }

    /** v1.2.7: 써 넣은 PCM 바이트 수로 재생 종료 예상 시각을 갱신한다(상한 있음). */
    private fun onBytesWritten(bytes: Int) {
        tail.onBytesWritten(bytes, SystemClock.elapsedRealtime())
    }

    /**
     * 서버가 interrupted:true(사용자 발화 시작에 의한 바지인)를 보내거나 세션을 종료할 때 호출한다.
     * 대기 중인 오디오와 재생 버퍼를 즉시 비운다. (pause → flush → play)
     */
    fun flush() {
        generation++
        queue.clear()
        speaking = false
        tail.reset()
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
        tail.reset()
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

        /** v1.2.7: 비정상 누적으로 재생 창이 무한히 길어지지 않게 하는 상한(ms). */
        const val MAX_TAIL_MS = 3000L

        /** AudioTrack 내부 버퍼·출력 지연을 덮는 짧은 꼬리(ms). 판정 시 한 번만 더한다. */
        const val HARDWARE_TAIL_MS = 120L
    }
}

/**
 * v1.2.7: AI 음성 재생의 꼬리 구간을 유한한 시간 창으로 추적하는 순수 로직.
 *
 * - 써 넣은 PCM 바이트 수로 playbackEndAtMs 를 계산하되 `now + MAX_TAIL_MS` 를 넘지 않게
 *   상한을 둔다.
 * - speaking 이 false 이고 대기 큐가 비었고 `now >= playbackEndAtMs + HARDWARE_TAIL_MS` 이면
 *   반드시 false — AudioTrack 의 playbackHeadPosition 이 멈춰 있어도 영구 잠금이 없다.
 */
class PlaybackTailTracker(
    private val maxTailMs: Long = AudioPlayer.MAX_TAIL_MS,
    private val hardwareTailMs: Long = AudioPlayer.HARDWARE_TAIL_MS,
    private val sampleRate: Int = AudioPlayer.OUTPUT_SAMPLE_RATE
) {

    @Volatile
    var writtenFrames: Long = 0L
        private set

    @Volatile
    var playbackEndAtMs: Long = 0L
        private set

    /** 써 넣은 바이트 수(16-bit mono PCM)로 재생 종료 예상 시각을 갱신한다. */
    fun onBytesWritten(bytes: Int, now: Long) {
        if (bytes <= 0) return
        val frames = (bytes / 2).toLong()
        writtenFrames += frames
        val pcmMs = frames * 1000L / sampleRate
        val base = if (playbackEndAtMs > now) playbackEndAtMs else now
        playbackEndAtMs = minOf(base + pcmMs, now + maxTailMs)
    }

    /** 지금 재생 중(또는 곧 끝날 소리가 남아) 있는지. 유한 시간 창이라 반드시 false 로 풀린다. */
    fun isActive(now: Long, speaking: Boolean, queueNotEmpty: Boolean): Boolean {
        if (speaking || queueNotEmpty) return true
        if (playbackEndAtMs <= 0L) return false
        return now < playbackEndAtMs + hardwareTailMs
    }

    /** flush()/stop() 시 호출: 추적 상태를 모두 비운다. */
    fun reset() {
        writtenFrames = 0L
        playbackEndAtMs = 0L
    }
}
