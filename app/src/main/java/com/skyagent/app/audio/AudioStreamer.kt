package com.skyagent.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import android.util.Log
import kotlin.concurrent.thread

/**
 * AudioRecord(16kHz, MONO, PCM 16-bit)로 마이크를 읽어 정확히 20ms(640바이트) 조각으로 콜백한다.
 *
 * v1.0.2:
 *  - 통화 모드(MODE_IN_COMMUNICATION, VOICE_COMMUNICATION)를 완전히 제거하고
 *    VOICE_RECOGNITION(음성 인식용 입력, 통화 대역폭 제한 없음) → MIC 순으로 연다.
 *  - v1.1.1: AudioRecord.audioSessionId 에 하드웨어 AcousticEchoCanceler 를 명시적으로 붙이고 enabled=true 로 켠다.
 *  - v1.2.3: NoiseSuppressor 는 더 이상 붙이지 않는다. (CDD/AOSP: VOICE_RECOGNITION 에서 NS/AGC 금지)
 *  - read()가 부분만 돌려줘도 항상 640바이트(20ms) 단위로 맞춰 내보내 VAD 타이밍을 일정하게 유지한다.
 *  - v1.2.3: 버퍼를 320ms(FRAME_BYTES×16)로 넉넉히 잡아 GC·스케줄링 지연 중에도 PCM 이 유실(오버런)되지 않게 한다.
 *
 * v1.2.6(code 44) — "마이크 인식을 못할 때가 많다" 대응:
 *  - AudioSource 순서: UNPROCESSED(원음, 지원 기기에서만 초기화됨) → VOICE_RECOGNITION → MIC → DEFAULT.
 *    삼성 One UI 에서 VOICE_RECOGNITION 의 처리로 소리가 작게 잡히거나 초기화가 안 되는 경우 다음 소스로 넘어간다.
 *  - 읽기 루프가 read() 오류·예외에서 조용히 죽지 않는다: 백오프 후 AudioRecord 를 다시 열어 이어 간다.
 *    (AudioRecoveryPolicy — 연속 실패가 한도를 넘을 때만 로그를 남기고 종료)
 *  - read()==0 이 계속되면 바쁜 루프 대신 5ms 쉬고, 1초쯤 쌓이면 레코드를 다시 연다.
 *  - 마이크 스레드 우선순위 THREAD_PRIORITY_URGENT_AUDIO.
 *  - start() 마다 muted=false 로 초기화해 음소거 플래그가 남은 채 시작하지 않게 한다.
 *  - 전송 포맷: 16000Hz, mono, 16-bit little-endian PCM.
 */
class AudioStreamer(
    private val onAudioChunk: (ByteArray) -> Unit,
    /** v1.2.6(code 44): 마이크가 오류에서 복구돼 다시 열렸을 때 알림(진단·로그용). */
    private val onMicRestart: (String) -> Unit = {},
    /**
     * v1.2.7-test (code 52): 블루투스 헤드셋 마이크 라우팅 중인지(BluetoothMicRouter.isRouted).
     * true 면 VOICE_COMMUNICATION 을 1순위로 연다. 폰 마이크일 때는 VOICE_RECOGNITION 이 1순위다.
     */
    private val bluetoothMicActive: () -> Boolean = { false },
    /**
     * v1.2.8-test (code 59): reopen 재시도를 모두 소진해 마이크 읽기를 포기할 때 알림.
     * (code 58 까지는 스레드만 조용히 죽고 UI 에는 "듣는 중"이 계속 떠 있었다)
     */
    private val onMicStopped: (String) -> Unit = {}
) {

    @Volatile
    var muted: Boolean = false

    /** v1.2.7-test (code 52): 현재 블루투스 헤드셋 마이크 모드인지. */
    @Volatile
    private var bluetoothMic: Boolean = false

    /** v1.2.7-test (code 52): 라우팅이 바뀌어 AudioRecord 를 새 소스 순서로 다시 열어야 함. */
    @Volatile
    private var reopenRequested: Boolean = false

    /** v1.1.4: 하드웨어 AcousticEchoCanceler가 이 입력 세션에서 실제로 켜져 있는지. */
    @Volatile
    var aecEnabled: Boolean = false
        private set

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private var aec: AcousticEchoCanceler? = null

    /** v1.2.8-test (code 59): reopenRecord() 와 stop() 의 네이티브 리소스 해제를 직렬화한다. */
    private val recordLock = Any()

    /**
     * v1.2.7-test (code 52): 블루투스 이어폰 연결/해제로 마이크 라우팅이 바뀔 때 서비스가 호출한다.
     * 모드가 실제로 바뀌면 읽기 루프가 AudioRecord 를 새 소스 순서로 다시 연다(세션 중에도 자동 전환).
     */
    fun setBluetoothMicMode(enabled: Boolean, reopenIfChanged: Boolean = true) {
        val changed = bluetoothMic != enabled
        bluetoothMic = enabled
        if (changed && reopenIfChanged && running) reopenRequested = true
    }

    fun isBluetoothMicMode(): Boolean = bluetoothMic

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        // 음소거는 세션마다 새로 시작한다 — 이전 세션의 플래그가 남아 마이크가 묵묵부답이 되지 않게 한다.
        muted = false
        bluetoothMic = try {
            bluetoothMicActive()
        } catch (_: Throwable) {
            false
        }
        reopenRequested = false
        val rec = createRecord() ?: return false
        enableAudioEffects(rec)
        synchronized(recordLock) { record = rec }
        running = true
        try {
            rec.startRecording()
        } catch (t: Throwable) {
            Log.e(TAG, "startRecording failed", t)
            running = false
            synchronized(recordLock) {
                record = null
                try {
                    rec.release()
                } catch (_: Throwable) {
                }
            }
            return false
        }
        worker = thread(start = true, name = "SkyAudioInput", isDaemon = true) { loop(rec) }
        return true
    }

    /**
     * v1.2.6(code 44): AudioRecord 를 연다. UNPROCESSED(원음) → VOICE_RECOGNITION → MIC → DEFAULT 순으로
     * 지원되는 첫 소스를 쓴다. (UNPROCESSED 는 지원하지 않는 기기에서는 초기화에 실패해 자동으로 넘어간다)
     */
    @SuppressLint("MissingPermission")
    private fun createRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Invalid min buffer size: $minBuf")
            return null
        }
        // v1.2.3: 최소 320ms 버퍼 — 프레임 단위(20ms)로 읽으므로 지연은 그대로이고 오버런만 줄어든다.
        val bufferSize = maxOf(minBuf * 2, FRAME_BYTES * 16)

        // v1.2.7-test (code 52): 마이크 입력 소스 순서는 AudioSourcePolicy 가 정한다.
        //   블루투스 헤드셋 마이크 → VOICE_COMMUNICATION 1순위
        //   폰 마이크 → VOICE_RECOGNITION 1순위 (삼성 기기에서 UNPROCESSED 가 소리를 작게 잡던 문제 완화)
        val sources = AudioSourcePolicy.order(bluetoothMic).map { src ->
            when (src) {
                AudioSourcePolicy.Source.VOICE_COMMUNICATION -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                AudioSourcePolicy.Source.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
                AudioSourcePolicy.Source.MIC -> MediaRecorder.AudioSource.MIC
                AudioSourcePolicy.Source.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
                AudioSourcePolicy.Source.DEFAULT -> MediaRecorder.AudioSource.DEFAULT
            }
        }.toIntArray()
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
                    Log.i(
                        TAG,
                        "AudioRecord initialized (source=$source, rate=$SAMPLE_RATE, mono, 16-bit LE, buffer=$bufferSize bytes)"
                    )
                    return r
                } else {
                    r.release()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "AudioRecord init failed (source=$source)", t)
            }
        }
        Log.e(TAG, "AudioRecord init failed for every audio source")
        return null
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
        // v1.2.3: NoiseSuppressor 는 붙이지 않는다 (CDD/AOSP: VOICE_RECOGNITION 에서 NS/AGC 금지 —
        // 마찰음·파찰음·말끝 음절이 깎여 한국어 인식률을 떨어뜨리고, 기기에 따라 이중 처리된다).
        // AGC 도 켜지 않는다 — 서버가 레벨을 정규화하므로 작은 소리를 억지로 키우면 잡음까지 커진다.
    }

    /**
     * v1.2.6(code 44): 읽기 오류·0 읽기 누적으로 AudioRecord 를 다시 연다.
     * @return 다음 시도 횟수(성공 시 0), 포기해야 하면 -1.
     */
    private fun tryRecover(attempt: Int): Int {
        val nextAttemptNumber = attempt + 1
        sleepQuietly(AudioRecoveryPolicy.recoveryDelayMs(nextAttemptNumber))
        if (!running) return -1
        val reopened = reopenRecord()
        val next = AudioRecoveryPolicy.nextAttempt(attempt, reopened != null)
        if (reopened != null) {
            Log.i(TAG, "AudioRecord reopened after read error")
            try {
                onMicRestart("reopened")
            } catch (_: Throwable) {
            }
            return next
        }
        Log.e(TAG, "AudioRecord reopen failed (attempt=$next)")
        if (AudioRecoveryPolicy.giveUp(next)) {
            Log.e(TAG, "AudioRecord giving up after $next failed reopen attempts")
            // v1.2.8-test (code 59): 포기 시 running=false + 상위 콜백(마이크 먹통을 UI 에 알린다).
            running = false
            try {
                onMicStopped("give_up_after_$next")
            } catch (_: Throwable) {
            }
            return -1
        }
        return next
    }

    @SuppressLint("MissingPermission")
    private fun reopenRecord(): AudioRecord? {
        synchronized(recordLock) {
            try {
                aec?.enabled = false
                aec?.release()
            } catch (_: Throwable) {
            }
            aec = null
            aecEnabled = false
            val old = record
            try {
                old?.stop()
            } catch (_: Throwable) {
            }
            try {
                old?.release()
            } catch (_: Throwable) {
            }
            record = null
            if (!running) return null
            val fresh = createRecord() ?: return null
            enableAudioEffects(fresh)
            try {
                fresh.startRecording()
            } catch (t: Throwable) {
                Log.e(TAG, "startRecording failed on reopen", t)
                try {
                    fresh.release()
                } catch (_: Throwable) {
                }
                return null
            }
            record = fresh
            return fresh
        }
    }

    private fun sleepQuietly(ms: Long) {
        if (ms <= 0L) return
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private fun loop(initial: AudioRecord) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        // v1.2.8-test (code 59): rec 을 nullable 로 관리한다 — reopen 실패로 해제된 AudioRecord 를
        // 다시 읽어 네이티브 크래시·재시도 즉시 소진을 일으키지 않는다.
        var rec: AudioRecord? = initial
        val frame = ByteArray(FRAME_BYTES)
        var filled = 0
        var consecutiveFailures = 0
        var zeroReads = 0
        while (running) {
            // v1.2.7-test (code 52): 블루투스 이어폰 연결/해제로 마이크 모드가 바뀌면 새 소스 순서로 다시 연다.
            if (reopenRequested) {
                reopenRequested = false
                val reopened = reopenRecord()
                rec = reopened
                filled = 0
                zeroReads = 0
                if (reopened != null) {
                    consecutiveFailures = 0
                    Log.i(TAG, "AudioRecord reopened after route change (bluetoothMic=$bluetoothMic)")
                    try {
                        onMicRestart(if (bluetoothMic) "bt_route" else "phone_route")
                    } catch (_: Throwable) {
                    }
                    continue
                }
            }
            val current = rec
            if (current == null) {
                consecutiveFailures = tryRecover(consecutiveFailures)
                if (consecutiveFailures < 0) break
                rec = synchronized(recordLock) { record }
                filled = 0
                zeroReads = 0
                continue
            }
            val n = try {
                current.read(frame, filled, FRAME_BYTES - filled)
            } catch (t: Throwable) {
                Log.w(TAG, "read failed", t)
                READ_FAILED
            }
            if (n < 0) {
                Log.w(TAG, "AudioRecord.read error=$n (failures=$consecutiveFailures)")
                consecutiveFailures = tryRecover(consecutiveFailures)
                if (consecutiveFailures < 0) break
                // 해제된 객체를 재사용하지 않는다 — reopen 실패면 null → 다음 반복에서 백오프 후 재시도.
                rec = synchronized(recordLock) { record }
                filled = 0
                zeroReads = 0
                continue
            }
            if (n == 0) {
                // 오버런·일시정지 등: 바쁜 루프를 막고, 이어지면 레코드를 다시 연다.
                zeroReads++
                if (AudioRecoveryPolicy.shouldReopenAfterZeros(zeroReads)) {
                    Log.w(TAG, "AudioRecord returned 0 for $zeroReads reads — reopening")
                    consecutiveFailures = tryRecover(consecutiveFailures)
                    if (consecutiveFailures < 0) break
                    rec = synchronized(recordLock) { record }
                    filled = 0
                    zeroReads = 0
                    continue
                }
                sleepQuietly(AudioRecoveryPolicy.ZERO_READ_SLEEP_MS)
                continue
            }
            zeroReads = 0
            consecutiveFailures = 0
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
        // v1.2.8-test (code 59): running=false → record?.stop() → worker.interrupt() 순서로
        // 막혀 있는 read() 를 먼저 깨운 뒤 인터럽트한다. 해제는 join 뒤 recordLock 안에서 한다.
        running = false
        val rec = synchronized(recordLock) { record }
        try {
            rec?.stop()
        } catch (_: Throwable) {
        }
        try {
            worker?.interrupt()
        } catch (_: Throwable) {
        }
        try {
            worker?.join(600)
        } catch (_: Throwable) {
        }
        worker = null
        synchronized(recordLock) {
            val r = record
            record = null
            try {
                r?.stop()
            } catch (_: Throwable) {
            }
            try {
                r?.release()
            } catch (_: Throwable) {
            }
            try {
                aec?.enabled = false
                aec?.release()
            } catch (_: Throwable) {
            }
            aec = null
            aecEnabled = false
        }
    }

    companion object {
        private const val TAG = "SkyAudioInput"
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 320 // 20 ms
        const val FRAME_BYTES = FRAME_SAMPLES * 2

        /** read() 가 예외를 던졌을 때의 내부 표시값. */
        private const val READ_FAILED = Int.MIN_VALUE
    }
}
