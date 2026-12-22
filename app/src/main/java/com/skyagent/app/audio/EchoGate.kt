package com.skyagent.app.audio

/**
 * v1.2.6: 소프트웨어 에코 게이트 — 프리롤 링버퍼 + 히스테리시스 + 적응형(에코 피크 기반) 임계값.
 *
 * Gemini Live 는 서버 측 AEC 를 제공하지 않는다. 폰 스피커로 나온 Sky 의 목소리가 마이크로
 * 되돌아오면(에코) 서버가 그것을 사용자 발화로 오인식해 같은 말을 반복하거나 끊고 다시 말한다.
 * 하드웨어 AcousticEchoCanceler 는 VOICE_RECOGNITION 입력·USAGE_MEDIA 출력 조합에서 실제로
 * 에코 제거가 안 되는 기기가 많아 소프트웨어 게이트가 1차 방어다.
 *
 * v1.2.6(code 44) — "제미나이가 말할 때 말하면 거의 못 알아먹는다" 대응:
 *  - 스피커 출력에서도 [hardMute] 로 마이크를 100% 막지 않는다(라우터가 hardMute=false 로 둔다).
 *    스피커여도 적응형 게이트로 사용자 바지인(끼어들기)이 통과한다.
 *  - 스피커([setSpeakerMode] true)는 열림 배수 1.25, 이어폰·헤드셋은 1.15 로 조금 더 민감하게.
 *  - 에코 피크 감쇠: 에코 윈도우 안에서는 프레임당 0.985(1초 ≈ 0.47×)로 AI 음절 기복을 따라가고,
 *    윈도우 밖(평상시)에서는 [onIdleFrame] 으로 프레임당 0.88씩 빠르게 식힌다 —
 *    AI 가 큰 소리를 낸 뒤 조용히 말해도 임계값이 오래 높게 남아 발화를 삼키지 않는다.
 *  - 학습 피크 상한 [MAX_ECHO_PEAK] = 5000 — 실제 스피커 에코(수천 RMS)는 충분히 학습해 거짓 열림을 막되,
 *    상한 이상으로 치솟지는 않게 한다.
 *  - 열림 유예 [GRACE_FRAMES] = 6프레임(120ms) — 초반 에코 레벨만 학습하고 빨리 사용자 발화를 받는다.
 *  - 열림 직전 프리롤은 `RMS < max(baseOpenRms, openThreshold × 0.6)` 인 프레임(첫 음절)을 내보내고
 *    에코로 추정되는 큰 프레임은 거른다.
 *  - echoPeak 는 beginWindow/endWindow 마다 0으로 리셋하지 않는다(네트워크 지터로 윈도우가 재시작돼도
 *    학습값 유지). 새 세션·오디오 경로 변경에서만 [reset].
 */
class EchoGate(
    private val baseOpenRms: Double = BASE_OPEN_RMS,
    private val baseCloseRms: Double = BASE_CLOSE_RMS,
    private val preRollFrames: Int = PRE_ROLL_FRAMES,
    private val graceFrames: Int = GRACE_FRAMES,
    private val openConsecutive: Int = OPEN_CONSECUTIVE_FRAMES,
    private val closeHoldFrames: Int = CLOSE_HOLD_FRAMES,
    private val openFactorSpeaker: Double = OPEN_FACTOR_SPEAKER,
    private val openFactorHeadset: Double = OPEN_FACTOR_HEADSET,
    private val closeFactor: Double = CLOSE_FACTOR,
    private val decayPerFrame: Double = ECHO_PEAK_DECAY,
    private val idleDecayPerFrame: Double = ECHO_PEAK_IDLE_DECAY,
    private val maxEchoPeak: Double = MAX_ECHO_PEAK,
    private val preRollFraction: Double = PRE_ROLL_OPEN_FRACTION
) {

    private val preRoll = ArrayDeque<Pair<ByteArray, Double>>(preRollFrames + 1)
    private val candidateFrames = ArrayList<ByteArray>(openConsecutive)

    private var inWindow: Boolean = false
    private var open: Boolean = false
    private var aboveCount: Int = 0
    private var belowCount: Int = 0
    private var graceLeft: Int = 0
    private var echoPeak: Double = 0.0
    private var speakerMode: Boolean = false

    @Volatile
    private var hardMute: Boolean = false

    /** 강제 차단(선택). v1.2.6(code 44) 부터 라우터는 이 값을 true 로 켜지 않는다. */
    fun setHardMute(value: Boolean) {
        hardMute = value
    }

    /** v1.2.6(code 44): 스피커 출력이면 열림 배수를 1.25, 이어폰·헤드셋이면 1.15 로 둔다. */
    fun setSpeakerMode(value: Boolean) {
        speakerMode = value
    }

    /** 지금 게이트가 열려 프레임을 그대로 통과시키는 중인지. */
    val isOpen: Boolean get() = open

    /** 에코 윈도우 안인지. */
    val isInWindow: Boolean get() = inWindow

    /** 프리롤 링버퍼에 보관 중인 프레임 수. */
    val preRollSize: Int get() = preRoll.size

    /** 현재 추정한 에코 피크(RMS). */
    val echoPeakRms: Double get() = echoPeak

    /** 현재 적용되는 열림 배수(스피커 1.25 / 이어폰 1.15). */
    fun openFactor(): Double = if (speakerMode) openFactorSpeaker else openFactorHeadset

    /** 현재 적용될 열림 임계값(RMS). */
    fun openThresholdRms(): Double = maxOf(baseOpenRms, echoPeak * openFactor())

    /** 현재 적용될 닫힘 임계값(RMS). */
    fun closeThresholdRms(): Double = maxOf(baseCloseRms, echoPeak * closeFactor)

    /** 열림 직전 프리롤에서 통과시킬 최대 RMS — 첫 음절은 살리고 에코로 추정되는 큰 프레임은 거른다. */
    fun preRollMaxRms(): Double = maxOf(baseOpenRms, openThresholdRms() * preRollFraction)

    /**
     * 에코 윈도우에 들어갈 때 한 번 호출한다.
     * @param speakingNow 모델 오디오가 실제로 재생 중인 상태에서 윈도우가 시작됐는지.
     *                    재생 중이면 시작 직후 [graceFrames] 동안 에코 레벨을 학습한다.
     */
    fun beginWindow(speakingNow: Boolean) {
        if (inWindow) return
        inWindow = true
        open = false
        aboveCount = 0
        belowCount = 0
        // echoPeak 는 유지한다 (v1.2.6)
        preRoll.clear()
        candidateFrames.clear()
        graceLeft = if (speakingNow) graceFrames else 0
    }

    /** 에코 윈도우에서 벗어날 때 호출한다. 게이트를 닫고 보관 중이던 프리롤은 버린다. (echoPeak 는 유지) */
    fun endWindow() {
        if (!inWindow) return
        inWindow = false
        open = false
        aboveCount = 0
        belowCount = 0
        graceLeft = 0
        preRoll.clear()
        candidateFrames.clear()
    }

    /** 새 세션 시작·오디오 경로 변경 시 학습한 에코 피크를 버린다. */
    fun reset() {
        endWindow()
        echoPeak = 0.0
    }

    /**
     * v1.2.6(code 44): 에코 윈도우 밖(평상시) 마이크 프레임마다 라우터가 호출한다.
     * AI 발화가 끝난 뒤 학습한 에코 피크를 빠르게 식혀, 조용한 사용자 발화를 다시 받을 수 있게 한다.
     */
    fun onIdleFrame() {
        if (inWindow) return
        if (echoPeak <= 0.0) return
        echoPeak *= idleDecayPerFrame
        if (echoPeak < ECHO_PEAK_FLOOR) echoPeak = 0.0
    }

    /**
     * 에코 윈도우 안에서 마이크 20ms 프레임 하나를 처리한다.
     * @param frame 16-bit little-endian mono PCM 프레임 (서버로 보낼 원본)
     * @param rms   이 프레임의 RMS 진폭
     * @return 서버로 보내야 할 PCM 프레임들(오래된 순서). 비어 있으면 이번 프레임은 보내지 않는다.
     */
    fun onFrame(frame: ByteArray, rms: Double): List<ByteArray> {
        if (!inWindow) return listOf(frame)

        // 0) 강제 차단(선택): 켜져 있으면 윈도우 동안 프레임을 절대 내보내지 않는다.
        if (hardMute) {
            learnEcho(rms)
            return emptyList()
        }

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
                val limit = preRollMaxRms()
                while (preRoll.isNotEmpty()) {
                    val (buffered, bufferedRms) = preRoll.removeFirst()
                    // 에코로 추정되는 큰 버퍼 프레임은 내보내지 않는다 — 첫 음절이 될 조용한 프리롤만 보낸다.
                    if (bufferedRms < limit) out.add(buffered)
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

        /** 모델 발화 시작 직후 에코 레벨만 학습하는 유예: 6프레임 = 120ms (v1.2.6 code 44: 10 → 6). */
        const val GRACE_FRAMES = 6

        /** 게이트 열림에 필요한 연속 임계 초과 프레임 수 (3프레임 = 60ms). */
        const val OPEN_CONSECUTIVE_FRAMES = 3

        /** 게이트 유지(히스테리시스) 종료에 필요한 연속 무음 프레임 수 (15프레임 = 300ms). */
        const val CLOSE_HOLD_FRAMES = 15

        /** 최소 열림 임계값 (16-bit PCM RMS, 약 -37 dBFS). */
        const val BASE_OPEN_RMS = 450.0

        /** 최소 닫힘 임계값 (히스테리시스 하한, 약 -41 dBFS). */
        const val BASE_CLOSE_RMS = 300.0

        /** 스피커 출력일 때 최근 에코 피크 대비 열림 임계 배수. v1.2.7(code 45): 1.25 → 1.20. */
        const val OPEN_FACTOR_SPEAKER = 1.20

        /** 이어폰·헤드셋일 때 최근 에코 피크 대비 열림 임계 배수. v1.2.7(code 45): 1.15 → 1.10. */
        const val OPEN_FACTOR_HEADSET = 1.10

        /** (하위 호환) 기본 열림 배수 — 스피커 기준 값. */
        const val OPEN_FACTOR = OPEN_FACTOR_SPEAKER

        /** 최근 에코 피크 대비 닫힘 임계 배수. */
        const val CLOSE_FACTOR = 0.70

        /** 에코 피크 감쇠(프레임당, 윈도우 안) — 1초에 약 0.47배. */
        const val ECHO_PEAK_DECAY = 0.985

        /** 에코 피크 감쇠(프레임당, 윈도우 밖) — 1초에 약 0.0016배로 빠르게 식힌다. */
        const val ECHO_PEAK_IDLE_DECAY = 0.88

        /** 학습하는 에코 피크의 상한 — 실제 스피커 에코는 충분히 학습하되 과도하게 치솟지 않게. */
        const val MAX_ECHO_PEAK = 5000.0

        /** 이 아래로 내려간 피크는 0 으로 정리한다. */
        const val ECHO_PEAK_FLOOR = 8.0

        /** 열림 직전 프리롤 배출 기준 = max(baseOpenRms, openThreshold × 이 비율). */
        const val PRE_ROLL_OPEN_FRACTION = 0.6
    }
}
