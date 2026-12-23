package com.skyagent.app.live

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * v1.2.8-test (code 53): Gemini Live WebSocket 우선순위 송신 큐 — 순수 Kotlin(JVM 단위 테스트 가능).
 *
 * 문제: 기존에는 오디오 PCM(20ms)과 화면 JPEG(수백 KB base64)가 같은 OkHttp WebSocket 송신 버퍼에
 * 그대로 쌓여, 큰 JPEG 메시지 뒤에 오디오가 줄을 서서 서버 VAD·음성 인식이 늦어졌다.
 *
 * 해결:
 *  - 오디오는 FIFO 큐(상한 [maxAudioQueue], 넘치면 가장 오래된 것부터 버려 지연을 유지)에 넣는다.
 *  - 비디오는 **최신 1장 슬롯**만 둔다. 새 프레임이 오면 아직 안 나간 이전 프레임은 버린다(구형 프레임 드롭).
 *  - [take] 는 항상 오디오를 먼저 꺼낸다. 오디오가 없을 때만 비디오 최신 프레임을 꺼낸다.
 *  - 비디오가 실제로 꺼내질 때까지 기다린 시간을 [onVideoSent] 로 기록해 적응형 네트워크 정책이 쓴다.
 */
class PrioritySendQueue(
    private val maxAudioQueue: Int = 64,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {

    enum class Kind { AUDIO, VIDEO }

    class Entry internal constructor(
        val payload: String,
        val kind: Kind,
        val bytes: Int,
        val enqueuedAtMs: Long,
        val seq: Long
    )

    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val audioQueue = ArrayDeque<Entry>()
    private var videoSlot: Entry? = null
    private var closed = false
    private var seqCounter = 0L

    var droppedVideoFrames: Long = 0L
        private set
    var droppedAudioFrames: Long = 0L
        private set
    var lastVideoWaitMs: Long = 0L
        private set

    fun offerAudio(payload: String): Boolean {
        if (payload.isEmpty()) return false
        lock.withLock {
            if (closed) return false
            while (audioQueue.size >= maxAudioQueue) {
                audioQueue.removeFirst()
                droppedAudioFrames++
            }
            audioQueue.addLast(Entry(payload, Kind.AUDIO, payload.length, nowMs(), ++seqCounter))
            available.signal()
            return true
        }
    }

    /** 최신 프레임 1장만 유지한다. 아직 못 나간 이전 프레임은 드롭된다. */
    fun offerVideo(payload: String): Boolean {
        if (payload.isEmpty()) return false
        lock.withLock {
            if (closed) return false
            if (videoSlot != null) droppedVideoFrames++
            videoSlot = Entry(payload, Kind.VIDEO, payload.length, nowMs(), ++seqCounter)
            available.signal()
            return true
        }
    }

    /** 오디오가 있으면 오디오를, 없으면 비디오 최신 프레임을 꺼낸다. 큐가 닫히면 null. */
    fun take(): Entry? {
        lock.withLock {
            while (true) {
                if (closed) return null
                val e = popLocked()
                if (e != null) {
                    // take 직후 비디오 대기 시간을 계산해 둔다.
                    if (e.kind == Kind.VIDEO) lastVideoWaitMs = (nowMs() - e.enqueuedAtMs).coerceAtLeast(0L)
                    return e
                }
                try {
                    available.await()
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
        return null
    }

    /** 블로킹 없이 하나 꺼낸다(단위 테스트·진단용). */
    fun poll(): Entry? = lock.withLock {
        val e = popLocked()
        if (e != null && e.kind == Kind.VIDEO) {
            lastVideoWaitMs = (nowMs() - e.enqueuedAtMs).coerceAtLeast(0L)
        }
        e
    }

    private fun popLocked(): Entry? {
        val a = audioQueue.removeFirstOrNull()
        if (a != null) return a
        val v = videoSlot
        if (v != null) {
            videoSlot = null
            return v
        }
        return null
    }

    /** 비디오 프레임을 실제로 보낸 뒤 호출 — 대기 시간을 갱신하고 반환한다. */
    fun onVideoSent(entry: Entry): Long {
        val waited = (nowMs() - entry.enqueuedAtMs).coerceAtLeast(0L)
        lock.withLock { lastVideoWaitMs = waited }
        return waited
    }

    fun clear() = lock.withLock {
        audioQueue.clear()
        videoSlot = null
    }

    fun close() = lock.withLock {
        closed = true
        audioQueue.clear()
        videoSlot = null
        available.signalAll()
    }

    fun pendingAudioCount(): Int = lock.withLock { audioQueue.size }

    fun hasPendingVideo(): Boolean = lock.withLock { videoSlot != null }

    fun pendingBytes(): Long = lock.withLock {
        var total = 0L
        for (e in audioQueue) total += e.bytes
        videoSlot?.let { total += it.bytes }
        total
    }

    fun isClosed(): Boolean = lock.withLock { closed }
}
