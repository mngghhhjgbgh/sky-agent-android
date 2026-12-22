package com.skyagent.app.audio

/**
 * v1.2.8 (code 46): 조건부 Hybrid VAD — 로컬 RMS VAD 로 사용자 발화의 끝을 추정해
 * `realtimeInput.audioStreamEnd` 를 아래 4가지 안전 조건을 모두 만족할 때만 딱 1회 보내게 한다.
 * 순수 Kotlin(Android 의존성 없음) — JVM 단위 테스트(HybridVadControllerTest)로 검증한다.
 *
 *   1) 에코 윈도우(AI 발화·잔향) 중에는 절대 비활성: [onEchoWindow] 가 즉시 상태를 초기화하고,
 *      그 구간에서는 어떤 프레임도 이 판정기에 들어오지 않는다(라우터가 보장).
 *   2) 로컬 RMS VAD 로 최소 200ms(20ms 프레임 × [MIN_SPEECH_FRAMES] = 10프레임) 이상
 *      연속된 사용자 발화(RMS ≥ [DEFAULT_SPEECH_RMS])가 확인된 뒤에만 ARMED 상태가 된다.
 *   3) ARMED 뒤 무음(RMS < [DEFAULT_SPEECH_RMS])이 [SILENCE_TO_END_MS](380ms, 350~400 범위) 동안
 *      이어지면 `onMicFrame` 이 true 를 정확히 1회 돌려주고 IDLE 로 돌아간다(audioStreamEnd).
 *   4) modelTurn([onModelTurn]) 또는 toolCall([onToolCall]) 수신 시 대기 상태를 즉시 취소·리셋한다.
 *
 * 왜 필요한가: 서버 자동 VAD(silenceDurationMs=650)는 발화가 끝난 뒤에야 턴을 확정한다.
 * 사용자 발화가 200ms 이상 겹치지 않고 끝난 경우에만 audioStreamEnd 로 "지금 발화가 끝났다"를
 * 알려 턴 확정을 약 270ms 앞당긴다. AI 가 말하는 중이거나 짧은 소음에는 절대 보내지 않는다.
 */
class HybridVadController(
    private val speechRms: Double = DEFAULT_SPEECH_RMS,
    private val speechFramesNeeded: Int = MIN_SPEECH_FRAMES,
    private val silenceMsToEnd: Long = SILENCE_TO_END_MS
) {

    enum class State { IDLE, SPEECH_BUILDING, ARMED, SILENCE_COUNTING }

    var state: State = State.IDLE
        private set

    private var speechFrames: Int = 0
    private var silenceStartAtMs: Long = 0L
    private var firedCount: Long = 0L

    /** 지금까지 audioStreamEnd 를 요청한 횟수(진단·테스트용). */
    fun firedCount(): Long = firedCount

    /** 발화가 확인(ARMED)되어 끝 무음을 지켜보는 중인지. */
    fun isArmed(): Boolean = state == State.ARMED || state == State.SILENCE_COUNTING

    /** 조건 1: 에코 윈도우(AI 발화·잔향) 프레임 — 무조건 초기화하고 절대 발화하지 않는다. */
    fun onEchoWindow() {
        reset()
    }

    /** 조건 4: 서버 modelTurn 수신 — 대기 상태를 즉시 취소·리셋한다. */
    fun onModelTurn() {
        reset()
    }

    /** 조건 4: toolCall 수신 — 대기 상태를 즉시 취소·리셋한다. */
    fun onToolCall() {
        reset()
    }

    fun reset() {
        state = State.IDLE
        speechFrames = 0
        silenceStartAtMs = 0L
    }

    /**
     * 평상시(에코 윈도우 밖) 마이크 20ms 프레임 하나를 처리한다.
     * @param rms 이 프레임의 RMS 진폭(16-bit PCM)
     * @param nowMs 단조 시계(ms)
     * @return 이 프레임에서 `audioStreamEnd` 를 보내야 하면 true (발화 1회당 정확히 1회)
     */
    fun onMicFrame(rms: Double, nowMs: Long): Boolean {
        when (state) {
            State.IDLE -> {
                if (rms >= speechRms) {
                    speechFrames = 1
                    state = if (speechFrames >= speechFramesNeeded) State.ARMED else State.SPEECH_BUILDING
                } else {
                    speechFrames = 0
                }
                return false
            }

            State.SPEECH_BUILDING -> {
                if (rms >= speechRms) {
                    speechFrames += 1
                    if (speechFrames >= speechFramesNeeded) state = State.ARMED
                } else {
                    // 연속 200ms 를 채우지 못한 짧은 소음 — 발화로 치지 않는다.
                    state = State.IDLE
                    speechFrames = 0
                }
                return false
            }

            State.ARMED -> {
                if (rms < speechRms) {
                    state = State.SILENCE_COUNTING
                    silenceStartAtMs = nowMs
                }
                return false
            }

            State.SILENCE_COUNTING -> {
                if (rms >= speechRms) {
                    // 말이 이어지면 다시 발화 상태로 — 아직 끝이 아니다.
                    state = State.ARMED
                    silenceStartAtMs = 0L
                    return false
                }
                if (nowMs - silenceStartAtMs >= silenceMsToEnd) {
                    firedCount += 1L
                    state = State.IDLE
                    speechFrames = 0
                    silenceStartAtMs = 0L
                    return true
                }
                return false
            }
        }
    }

    companion object {
        /** 마이크 프레임 길이(ms) — AudioStreamer 20ms(320 samples). */
        const val FRAME_MS = 20L

        /** 발화 확인에 필요한 연속 프레임 수: 10프레임 = 200ms. */
        const val MIN_SPEECH_FRAMES = 10

        /** 최소 발화 길이(ms). */
        const val MIN_SPEECH_MS = FRAME_MS * MIN_SPEECH_FRAMES

        /** 발화가 끝난 뒤 audioStreamEnd 를 보내기까지의 무음 길이(ms) — 350~400 범위. */
        const val SILENCE_TO_END_MS = 380L

        /** 사용자 발화로 인정하는 최소 RMS(16-bit PCM). EchoGate.BASE_OPEN_RMS 와 같은 기준. */
        const val DEFAULT_SPEECH_RMS = 450.0
    }
}
