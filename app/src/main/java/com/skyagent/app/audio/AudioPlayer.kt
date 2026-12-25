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

    /** v1.2.8-test (code 59): write() 와 flush()/stop()/트랙 재생성을 직렬화한다. */
    private val trackLock = Any()

    /**
     * v1.2.9-test (code 64): 에코 게이트용 재생 레퍼런스 — 쓰기 타임라인 위의 (재생 종료 예상 시각, RMS) 구간.
     * 라우터가 20ms 마이크 프레임마다 [recentPlaybackRms]를 읽어 EchoGate 에 넘긴다(게이트 판정 전용, 재생은 건드리지 않는다).
     */
    private data class RefSegment(val endAtMs: Long, val rms: Double)
    private val refSegments = ArrayDeque<RefSegment>()
    private val refLock = Any()

    /** 재생 타임라인 기준 최근 [windowMs] 안에 걸린 구간들의 최대 RMS(없으면 0). */
    fun recentPlaybackRms(windowMs: Long = REF_WINDOW_MS): Double {
        val now = SystemClock.elapsedRealtime()
        val cutoff = now - windowMs
        synchronized(refLock) {
            while (refSegments.isNotEmpty() && refSegments.first().endAtMs < cutoff) refSegments.removeFirst()
            var max = 0.0
            for (s in refSegments) if (s.rms > max) max = s.rms
            return max
        }
    }

    private fun recordPlaybackRef(data: ByteArray, offset: Int, len: Int) {
        val end = minOf(data.size, offset + len)
        var sum = 0.0
        var n = 0
        var i = offset
        while (i + 1 < end) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt()
            val s = (hi shl 8) or lo
            sum += s.toDouble() * s.toDouble()
            n++
            i += 2
        }
        if (n <= 0) return
        val rms = kotlin.math.sqrt(sum / n)
        val durMs = n * 1000L / OUTPUT_SAMPLE_RATE
        val now = SystemClock.elapsedRealtime()
        synchronized(refLock) {
            val base = maxOf(now, refSegments.lastOrNull()?.endAtMs ?: 0L)
            refSegments.addLast(RefSegment(base + durMs, rms))
            while (refSegments.size > MAX_REF_SEGMENTS) refSegments.removeFirst()
        }
    }

    private fun clearPlaybackRef() {
        synchronized(refLock) { refSegments.clear() }
    }

    fun start(): Boolean {
        if (running) return true
        val t = synchronized(trackLock) { buildTrack() } ?: return false
        track = t
        running = true
        worker = Thread({ loop() }, "SkyAudioOut").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /** 새 AudioTrack(24kHz 16-bit mono stream) 을 만들어 play() 까지 마친다. 실패하면 null. */
    private fun buildTrack(): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid AudioTrack min buffer size: $minBuf")
            return null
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
        } catch (e: Throwable) {
            Log.e(TAG, "AudioTrack build failed", e)
            return null
        }
        try {
            t.play()
        } catch (e: Throwable) {
            Log.e(TAG, "AudioTrack play failed", e)
            try {
                t.release()
            } catch (_: Throwable) {
            }
            return null
        }
        return t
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

    private fun loop() {
        var consecutiveErrors = 0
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
                val written = synchronized(trackLock) {
                    val t = track
                    if (t == null) {
                        AudioTrack.ERROR_INVALID_OPERATION
                    } else {
                        try {
                            t.write(data, offset, len, AudioTrack.WRITE_NON_BLOCKING)
                        } catch (e: Throwable) {
                            Log.w(TAG, "write failed", e)
                            AudioTrack.ERROR_INVALID_OPERATION
                        }
                    }
                }
                if (written > 0) {
                    recordPlaybackRef(data, offset, written)
                    offset += written
                    consecutiveErrors = 0
                    onBytesWritten(written)
                } else if (written == 0) {
                    // 버퍼가 가득 찬 정상 상태 — 잠시 쉬었다 다시 쓴다.
                    try {
                        Thread.sleep(8)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else {
                    // v1.2.8-test (code 59): ERROR_DEAD_OBJECT(-6) 등 음수 반환에서 8ms 무한 스핀루프에
                    // 빠져 speaking=true 가 영구 유지되던 버그 수정 — 백오프 후 AudioTrack 을 재생성한다.
                    Log.w(TAG, "AudioTrack write error=$written — recreating track")
                    consecutiveErrors++
                    val backoff = AudioWriteRecovery.backoffMs(consecutiveErrors)
                    try {
                        Thread.sleep(backoff)
                    } catch (_: InterruptedException) {
                        break
                    }
                    // v1.2.8-test (code 60): recreateTrackLocked 는 trackLock 보유를 전제한다 — flush()/stop() 과
                    // 경합하지 않게 락 안에서 호출한다.
                    if (running && generation == myGen) {
                        synchronized(trackLock) {
                            if (running && generation == myGen) recreateTrackLocked()
                        }
                    }
                    // 이 조각의 나머지는 버리고 다음 조각부터 새 트랙으로 쓴다.
                    break
                }
            }
            // v1.2.7: 써 넣기가 끝났고 큐도 비었으면 다음 poll(40ms)을 기다리지 않고 즉시
            // speaking 을 내린다. 남은 소리 구간은 playbackEndAtMs 창이 덮는다.
            if (queue.isEmpty()) speaking = false
        }
    }

    /** 트랙을 안전하게 닫고 새 AudioTrack 으로 교체한다(trackLock 보유 상태). */
    private fun recreateTrackLocked() {
        val old = track
        track = null
        try {
            old?.pause()
            old?.flush()
            old?.release()
        } catch (_: Throwable) {
        }
        val fresh = buildTrack()
        if (fresh != null) {
            track = fresh
            Log.i(TAG, "AudioTrack recreated")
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
        clearPlaybackRef()
        synchronized(trackLock) {
            val t = track ?: return
            try {
                t.pause()
                t.flush()
                if (running) t.play()
            } catch (e: Throwable) {
                Log.w(TAG, "flush failed", e)
            }
        }
    }

    fun stop() {
        running = false
        speaking = false
        generation++
        tail.reset()
        clearPlaybackRef()
        queue.clear()
        try {
            worker?.interrupt()
            worker?.join(400)
        } catch (_: Throwable) {
        }
        worker = null
        synchronized(trackLock) {
            val t = track
            track = null
            try {
                t?.pause()
                t?.flush()
                t?.release()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "SkyAudioOut"
        const val OUTPUT_SAMPLE_RATE = 24000

        /** v1.2.7: 비정상 누적으로 재생 창이 무한히 길어지지 않게 하는 상한(ms). */
        const val MAX_TAIL_MS = 3000L

        /** AudioTrack 내부 버퍼·출력 지연을 덮는 짧은 꼬리(ms). 판정 시 한 번만 더한다. */
        const val HARDWARE_TAIL_MS = 120L

        /** v1.2.9-test (code 64): 재생 레퍼런스 슬라이딩 창(ms) — 7×20ms. */
        const val REF_WINDOW_MS = 140L

        /** 재생 레퍼런스 구간 보관 상한. */
        const val MAX_REF_SEGMENTS = 32
    }
}

/**
 * v1.2.8-test (code 59): AudioTrack.write() 가 음수(ERROR_DEAD_OBJECT 등)를 반환했을 때의
 * 재생성 백오프 — 8ms 무한 스핀루프에 빠지지 않고 점점 간격을 늘린다(최대 200ms).
 */
object AudioWriteRecovery {
    fun backoffMs(consecutiveErrors: Int): Long = when {
        consecutiveErrors <= 0 -> 0L
        consecutiveErrors == 1 -> 16L
        consecutiveErrors == 2 -> 48L
        consecutiveErrors == 3 -> 96L
        else -> 200L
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
