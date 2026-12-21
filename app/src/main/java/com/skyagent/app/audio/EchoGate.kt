package com.skyagent.app.audio

/**
 * v1.2.3: 소프트웨어 에코 게이트 — 프리롤 링버퍼 + 히스테리시스 + 적응형(에코 피크 기반) 임계값.
 *
 * Gemini Live 는 서버 측 자동 VAD 로 사용자 발화의 시작/끝을 판단한다. 폰 스피커로 나온
 * Sky 의 목소리가 마이크로 되돌아오면(에코) 서버가 그것을 사용자 발화로 오인식해 잘못된
 * 자막·거짓 바지인이 생긴다. 하드웨어 AcousticEchoCanceler 는 VOICE_RECOGNITION 입력에서
 * 실제로는 연결되지 않는 기기가 많아(효과 객체 생성·enabled 성공이 에코 제거를 보장하지 않음)
 * 소프트웨어 게이트가 필요하다.
 *
 * 이 게이트는 AI 재생 중(에코 윈도우 = 모델 발화 중 + 잔향 쿨다운)에만 동작한다.
 *  - 게이트 닫힘: 마이크 프레임을 서버로 보내지 않고 최근 [preRollFrames](300ms) 를 링버퍼에 보관한다.
 *    (v1.1.4 처럼 0으로 채운 무음을 보내지 않는다 — 서버는 에코를 아예 듣지 못한다)
 *  - 모델 발화가 시작된 직후 [graceFrames](160ms) 동안은 에코 레벨만 학습하고 게이트를 열지 않는다.
 *  - 게이트 열림: RMS 가 max(기본 열림 임계값, 최근 에코 피크 × [openFactor]) 이상인 프레임이
 *    [openConsecutive]개(40ms) 연속 오면, 링버퍼에 쌓여 있던 "조용한" 프레임(첫 음절 포함)을 오래된
 *    순서로 먼저 내보내고 이어서 임계를 넘은 프레임들을 내보낸다. → v1.1.4 게이트가 말 첫 음절을
 *    잘라 먹던 문제를 없앤다.
 *    단, 버퍼에서 RMS 가 [baseOpenRms] 이상인 큰 프레임(에코로 추정)은 내보내지 않는다 —
 *    프리롤을 통째로 보내면 AI 목소리 마지막 300ms 가 다시 서버로 들어가 자기 발화를 스스로
 *    인식(자체 전사)할 수 있기 때문이다.
 *  - 게이트 유지(히스테리시스): RMS 가 닫힘 임계값(기본값 또는 에코 피크 × [closeFactor]) 아래로
 *    [closeHoldFrames](300ms) 연속 내려갈 때까지 프레임을 그대로 통과시킨다. → 말끝·작은 음절을
 *    중간에 끊지 않는다.
 *  - 에코 피크는 게이트가 닫힌 상태의 프레임에서만 갱신한다(사용자 발화로 추정되는 프레임은 제외).
 *    느리게 감쇠([decayPerFrame]/프레임)하므로 AI 목소리의 음절 기복에도 스스로 적응한다.
 */
class EchoGate(
    private val baseOpenRms: Double = BASE_OPEN_RMS,
    private val baseCloseRms: Double = BASE_CLOSE_RMS,
    private val preRollFrames: Int = PRE_ROLL_FRAMES,
    private val graceFrames: Int = GRACE_FRAMES,
    private val openConsecutive: Int = OPEN_CONSECUTIVE_FRAMES,
    private val closeHoldFrames: Int = CLOSE_HOLD_FRAMES,
    private val openFactor: Double = OPEN_FACTOR,
    private val closeFactor: Double = CLOSE_FACTOR,
    private val decayPerFrame: Double = ECHO_PEAK_DECAY,
    private val maxEchoPeak: Double = MAX_ECHO_PEAK
) {

    private val preRoll = ArrayDeque<Pair<ByteArray, Double>>(preRollFrames + 1)
    private val candidateFrames = ArrayList<ByteArray>(openConsecutive)

    private var inWindow: Boolean = false
    private var open: Boolean = false
    private var aboveCount: Int = 0
    private var belowCount: Int = 0
    private var graceLeft: Int = 0
    private var echoPeak: Double = 0.0

    /** 지금 게이트가 열려 프레임을 그대로 통과시키는 중인지. */
    val isOpen: Boolean get() = open

    /** 에코 윈도우 안인지. */
    val isInWindow: Boolean get() = inWindow

    /** 프리롤 링버퍼에 보관 중인 프레임 수. */
    val preRollSize: Int get() = preRoll.size

    /** 현재 추정한 에코 피크(RMS). */
    val echoPeakRms: Double get() = echoPeak

    /** 현재 적용될 열림 임계값(RMS). */
    fun openThresholdRms(): Double = maxOf(baseOpenRms, echoPeak * openFactor)

    /** 현재 적용될 닫힘 임계값(RMS). */
    fun closeThresholdRms(): Double = maxOf(baseCloseRms, echoPeak * closeFactor)

    /**
     * 에코 윈도우에 들어갈 때(또는 세션이 새로 시작될 때) 한 번 호출한다.
     * @param speakingNow 모델 오디오가 실제로 재생 중인 상태에서 윈도우가 시작됐는지.
     *                    재생 중이면 시작 직후 [graceFrames] 동안 에코 레벨을 학습한다.
     */
    fun beginWindow(speakingNow: Boolean) {
        if (inWindow) return
        inWindow = true
        open = false
        aboveCount = 0
        belowCount = 0
        echoPeak = 0.0
        preRoll.clear()
        candidateFrames.clear()
        graceLeft = if (speakingNow) graceFrames else 0
    }

    /** 에코 윈도우에서 벗어날 때 호출한다. 게이트를 닫고 보관 중이던 프리롤은 버린다. */
    fun endWindow() {
        if (!inWindow) return
        inWindow = false
        open = false
        aboveCount = 0
        belowCount = 0
        graceLeft = 0
        echoPeak = 0.0
        preRoll.clear()
        candidateFrames.clear()
    }

    /**
     * 에코 윈도우 안에서 마이크 20ms 프레임 하나를 처리한다.
     * @param frame 16-bit little-endian mono PCM 프레임 (서버로 보낼 원본)
     * @param rms   이 프레임의 RMS 진폭
     * @return 서버로 보내야 할 PCM 프레임들(오래된 순서). 비어 있으면 이번 프레임은 보내지 않는다.
     */
    fun onFrame(frame: ByteArray, rms: Double): List<ByteArray> {
        if (!inWindow) return listOf(frame)

        // 1) 시작 유예: 에코 레벨만 학습하고 프리롤에 보관한다.
        if (graceLeft > 0) {
            graceLeft--
            learnEcho(rms)
            remember(frame, rms)
            return emptyList()
        }

        // 2) 열린 상태: 통과 + 히스테리시스로 닫힘 판정.
        if (open) {
            val closeRms = closeThresholdRms()
            if (rms < closeRms) belowCount++ else belowCount = 0
            if (belowCount >= closeHoldFrames) {
                open = false
                aboveCount = 0
                belowCount = 0
                candidateFrames.clear()
                remember(frame, rms)
                return emptyList()
            }
            return listOf(frame)
        }

        // 3) 닫힌 상태: 열림 판정.
        val openRms = openThresholdRms()
        if (rms >= openRms) {
            aboveCount++
            candidateFrames.add(frame)
            if (aboveCount >= openConsecutive) {
                open = true
                aboveCount = 0
                belowCount = 0
                val out = ArrayList<ByteArray>(preRoll.size + candidateFrames.size)
                while (preRoll.isNotEmpty()) {
                    val (buffered, bufferedRms) = preRoll.removeFirst()
                    // 에코로 추정되는 큰 버퍼 프레임은 내보내지 않는다 — 조용한 프리롤만 보낸다.
                    if (bufferedRms < baseOpenRms) out.add(buffered)
                }
                out.addAll(candidateFrames)
                candidateFrames.clear()
                return out
            }
            return emptyList()
        }

        aboveCount = 0
        candidateFrames.clear()
        learnEcho(rms)
        remember(frame, rms)
        return emptyList()
    }

    private fun learnEcho(rms: Double) {
        val decayed = echoPeak * decayPerFrame
        echoPeak = minOf(maxEchoPeak, maxOf(decayed, rms))
    }

    private fun remember(frame: ByteArray, rms: Double) {
        if (preRollFrames <= 0) return
        while (preRoll.size >= preRollFrames) preRoll.removeFirst()
        preRoll.addLast(frame to rms)
    }

    companion object {
        const val FRAME_MS = 20

        /** 첫 음절 보존용 프리롤 길이: 15프레임 = 300ms. */
        const val PRE_ROLL_FRAMES = 15

        /** 모델 발화 시작 직후 에코 레벨만 학습하는 유예: 8프레임 = 160ms. */
        const val GRACE_FRAMES = 8

        /** 게이트 열림에 필요한 연속 임계 초과 프레임 수 (2프레임 = 40ms). */
        const val OPEN_CONSECUTIVE_FRAMES = 2

        /** 게이트 유지(히스테리시스) 종료에 필요한 연속 무음 프레임 수 (15프레임 = 300ms). */
        const val CLOSE_HOLD_FRAMES = 15

        /** 최소 열림 임계값 (16-bit PCM RMS, 약 -39 dBFS). 매우 조용한 잔향·환경음은 막는다. */
        const val BASE_OPEN_RMS = 350.0

        /** 최소 닫힘 임계값 (히스테리시스 하한, 약 -43 dBFS). */
        const val BASE_CLOSE_RMS = 240.0

        /** 최근 에코 피크 대비 열림 임계 배수 — 자기 목소리(에코)보다 확실히 큰 발화만 바지인으로 통과. */
        const val OPEN_FACTOR = 1.30

        /** 최근 에코 피크 대비 닫힘 임계 배수. */
        const val CLOSE_FACTOR = 0.70

        /** 에코 피크 감쇠(프레임당) — 1초에 약 0.6배로 천천히 줄어 AI 음절 기복을 따라간다. */
        const val ECHO_PEAK_DECAY = 0.99

        const val MAX_ECHO_PEAK = 6000.0
    }
}
