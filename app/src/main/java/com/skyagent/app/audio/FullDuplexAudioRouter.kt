package com.skyagent.app.audio

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * 모델이 말하는 중에 들어온 사용자 마이크 입력을 잃지 않게 하는 오디오 라우터 (풀듀플렉스).
 *
 * 배경:
 *  - Live API의 activityHandling=NO_INTERRUPTION은 모델 발화를 끊지 않지만,
 *    서버가 모델 턴 생성 중에 받은 사용자 오디오를 다음 턴 입력으로 온전히 처리하지 않을 수 있다.
 *  - 그래서 클라이언트에서 직접 처리한다.
 *
 * 동작:
 *  1) 모델 턴 진행 중(서버 modelTurn 오디오/툴콜, 또는 AudioTrack 재생 중)에는 마이크 20ms 프레임을
 *     서버로 보내지 않고 로컬에 담아 둔다. 이때 로컬 VAD(RMS + 적응형 에코 바닥)로
 *     '사용자가 실제로 말한 구간'만 앞의 400ms 프리롤과 함께 utterance 버퍼에 담는다.
 *  2) 서버 turnComplete가 오고 AudioTrack 대기 큐까지 비면(짧은 여운 후) 담아 둔 사용자 발화를
 *     20ms 실시간 간격으로 서버에 이어서 보낸다. → 서버 자동 VAD가 깨끗한 새 사용자 턴으로 인식한다.
 *  3) 평상시(모델이 말하지 않을 때)에는 마이크 프레임을 그대로 실시간 전송한다.
 *
 * 이 방식이면 모델 말은 절대 끊지 않으면서도(NO_INTERRUPTION), 모델이 말하는 동안 사용자가 한 말이
 * 다음 턴으로 반드시 전달된다.
 */
class FullDuplexAudioRouter(
    private val sendAudio: (ByteArray) -> Unit,
    private val isPlaybackActive: () -> Boolean,
    private val onBufferedSpeechStateChanged: (Boolean) -> Unit = {}
) {

    private val outQueue = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var running: Boolean = false
    private var senderThread: Thread? = null

    @Volatile
    private var modelBusy: Boolean = false

    @Volatile
    private var lastBusyAt: Long = 0L

    private val micLock = Any()
    private val preRoll = ArrayDeque<ByteArray>()
    private val utterance = ArrayDeque<ByteArray>()
    private var gating: Boolean = false
    private var capturing: Boolean = false
    private var voicedRun: Int = 0
    private var noiseFloor: Double = INITIAL_NOISE_FLOOR
    private var lastSpeechAt: Long = 0L
    private var bufferedNotified: Boolean = false
    private var lastNoiseLogAt: Long = 0L

    fun start() {
        if (running) return
        running = true
        senderThread = Thread({ senderLoop() }, "SkyAudioSend").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        outQueue.clear()
        try {
            senderThread?.interrupt()
            senderThread?.join(300)
        } catch (_: Throwable) {
        }
        senderThread = null
        synchronized(micLock) {
            modelBusy = false
            lastBusyAt = 0L
            resetSpeechLocked()
            gating = false
            bufferedNotified = false
        }
    }

    /** 새 WebSocket 세션(재연결) 시작 시 이전 세션의 버퍼를 비운다. */
    fun resetForNewSession() {
        outQueue.clear()
        synchronized(micLock) {
            modelBusy = false
            lastBusyAt = 0L
            resetSpeechLocked()
            gating = false
            bufferedNotified = false
        }
    }

    /** 서버가 모델 응답(오디오·툴콜)을 만들고 있음. 이 동안 마이크 입력은 로컬에 버퍼링된다. */
    fun onModelActivity() {
        modelBusy = true
        lastBusyAt = SystemClock.elapsedRealtime()
    }

    /** 서버 turnComplete 수신. 재생 큐까지 비면 담아 둔 사용자 발화가 이어서 전송된다. */
    fun onTurnComplete() {
        modelBusy = false
        lastBusyAt = SystemClock.elapsedRealtime()
    }

    /** 사용자 음소거 등으로 대기 중인 프레임을 버려야 할 때. */
    fun clearPending() {
        outQueue.clear()
        synchronized(micLock) {
            resetSpeechLocked()
            bufferedNotified = false
        }
    }

    /** 모델 말 중에 담아 둔 사용자 발화가 있는지. */
    fun hasBufferedSpeech(): Boolean = synchronized(micLock) { utterance.isNotEmpty() }

    /** 마이크에서 올라온 20ms(640바이트) 프레임. AudioStreamer의 마이크 스레드에서 호출된다. */
    fun onAudioChunkFromMic(frame: ByteArray) {
        if (!running || frame.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        var notifyState: Boolean? = null
        var replayFrames = 0

        synchronized(micLock) {
            val playbackActive = try {
                isPlaybackActive()
            } catch (_: Throwable) {
                false
            }
            val busy = modelBusy || playbackActive
            if (busy) {
                lastBusyAt = now
                if (!gating) {
                    gating = true
                    resetSpeechLocked()
                }
                notifyState = trackSpeechLocked(frame, now)
            } else if (gating) {
                val gracePassed = now - lastBusyAt >= RELEASE_GRACE_MS
                if (!gracePassed) {
                    // turnComplete 직후 재생 버퍼의 마지막 여운을 기다리는 동안에도 계속 담는다.
                    notifyState = trackSpeechLocked(frame, now)
                } else {
                    // 게이트 해제: 담아 둔 사용자 발화를 새 턴 입력으로 내보낸다.
                    val frames: List<ByteArray>
                    if (capturing && utterance.isNotEmpty()) {
                        frames = utterance.toList()
                    } else {
                        frames = emptyList()
                    }
                    resetSpeechLocked()
                    gating = false
                    if (bufferedNotified) {
                        bufferedNotified = false
                        notifyState = false
                    }
                    for (f in frames) outQueue.offer(f)
                    outQueue.offer(frame)
                    replayFrames = frames.size
                    if (replayFrames > 0) {
                        Log.i(
                            TAG,
                            "Replaying ${replayFrames} buffered user frames (${replayFrames * FRAME_MS}ms) after model turn"
                        )
                    }
                }
            } else {
                outQueue.offer(frame)
            }
        }

        val ns = notifyState
        if (ns != null) {
            try {
                onBufferedSpeechStateChanged(ns)
            } catch (_: Throwable) {
            }
        }
    }

    /** gated 상태에서 프레임 하나를 로컬 VAD로 판정해 담는다. 반환값은 버퍼링 상태 변화(있으면). */
    private fun trackSpeechLocked(frame: ByteArray, now: Long): Boolean? {
        var stateChange: Boolean? = null
        val rms = rms(frame)
        val threshold = maxOf(ABS_SPEECH_RMS, noiseFloor * NOISE_MULTIPLIER)
        val voicedNow = rms >= threshold
        if (!voicedNow) {
            noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
        }
        voicedRun = if (voicedNow) voicedRun + 1 else maxOf(0, voicedRun - 1)

        if (!capturing) {
            preRoll.addLast(frame)
            while (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
            if (voicedRun >= SPEECH_TRIGGER_FRAMES) {
                capturing = true
                if (utterance.isNotEmpty()) {
                    // 앞선 발화와 구분되는 짧은 무음 간격을 넣는다.
                    repeat(SILENCE_GAP_FRAMES) { utterance.addLast(ByteArray(FRAME_BYTES)) }
                }
                utterance.addAll(preRoll)
                preRoll.clear()
                lastSpeechAt = now
                if (!bufferedNotified) {
                    bufferedNotified = true
                    stateChange = true
                }
                Log.i(
                    TAG,
                    "User speech buffered during model turn (rms=${rms.toInt()}, floor=${noiseFloor.toInt()}, threshold=${threshold.toInt()})"
                )
            }
        } else {
            utterance.addLast(frame)
            if (voicedNow) lastSpeechAt = now
            while (utterance.size > MAX_BUFFER_FRAMES) utterance.removeFirst()
            if (!voicedNow && now - lastSpeechAt >= IDLE_SEAL_MS) {
                // 발화가 끝난 것으로 보고 capturing만 닫는다. (버퍼는 유지)
                capturing = false
                voicedRun = 0
                preRoll.clear()
            }
        }

        // 진단 로그(1초에 한 번): 버퍼링 중일 때 게이트 입력 레벨을 남긴다.
        if (now - lastNoiseLogAt >= 1000L) {
            lastNoiseLogAt = now
            if (gating) {
                Log.d(
                    TAG,
                    "gate frame rms=${rms.toInt()} floor=${noiseFloor.toInt()} capturing=$capturing " +
                        "utterance=${utterance.size * FRAME_MS}ms"
                )
            }
        }
        return stateChange
    }

    private fun resetSpeechLocked() {
        preRoll.clear()
        utterance.clear()
        capturing = false
        voicedRun = 0
        lastSpeechAt = 0L
    }

    private fun rms(frame: ByteArray): Double {
        val samples = frame.size / 2
        if (samples <= 0) return 0.0
        var sum = 0.0
        var i = 0
        while (i < samples) {
            val lo = frame[i * 2].toInt() and 0xFF
            val hi = frame[i * 2 + 1].toInt()
            val s = (hi shl 8) or lo
            sum += s.toDouble() * s.toDouble()
            i++
        }
        return sqrt(sum / samples)
    }

    private fun senderLoop() {
        var nextSendAt = 0L
        while (running) {
            val frame: ByteArray? = try {
                outQueue.poll(50, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            }
            if (frame == null) {
                nextSendAt = 0L
                continue
            }
            val now = SystemClock.elapsedRealtime()
            if (nextSendAt == 0L) nextSendAt = now
            val waitMs = nextSendAt - now
            if (waitMs > 0) {
                try {
                    Thread.sleep(waitMs)
                } catch (_: InterruptedException) {
                    if (!running) break
                }
            }
            if (!running) break
            try {
                sendAudio(frame)
            } catch (_: Throwable) {
            }
            nextSendAt = maxOf(nextSendAt + FRAME_MS, SystemClock.elapsedRealtime())
        }
    }

    companion object {
        private const val TAG = "SkyAudioRouter"
        private const val FRAME_MS = 20L
        private const val FRAME_BYTES = 640
        private const val PRE_ROLL_FRAMES = 20        // 400ms
        private const val SILENCE_GAP_FRAMES = 25     // 500ms
        private const val SPEECH_TRIGGER_FRAMES = 4   // 80ms 연속
        private const val MAX_BUFFER_FRAMES = 1500    // 30초
        private const val IDLE_SEAL_MS = 1500L        // 1.5초 무음이면 발화 종료로 간주
        private const val RELEASE_GRACE_MS = 300L

        private const val ABS_SPEECH_RMS = 1100.0
        private const val NOISE_MULTIPLIER = 2.2
        private const val INITIAL_NOISE_FLOOR = 300.0
        private const val MIN_NOISE_FLOOR = 120.0
        private const val MAX_NOISE_FLOOR = 8000.0
    }
}
