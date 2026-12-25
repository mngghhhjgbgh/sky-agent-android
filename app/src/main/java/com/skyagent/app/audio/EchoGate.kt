package com.skyagent.app.audio

/**
 * v1.2.6: 소프트웨어 에코 게이트 — 프리롤 링버퍼 + 히스테리시스 + 적응형(에코 피크 기반) 임계값.
 *
 * Gemini Live 는 서버 측 AEC 를 제공하지 않는다. 폰 스피커로 나온 Sky 의 목소리가 마이크로
 * 되돌아오면(에코) 서버가 그것을 사용자 발화로 오인식해 같은 말을 반복하거나 끊고 다시 말한다.
 * 하드웨어 AcousticEchoCanceler 는 VOICE_RECOGNITION 입력·USAGE_MEDIA 출력 조합에서 실제로
 * 에코 제거가 안 되는 기기가 많아 소프트웨어 게이트가 1차 방어다.
 *
 * v1.2.9-test (code 64) — "스피커로 AI 가 말할 때 끼어들기가 씹힌다" 대응:
 *  - **재생 레퍼런스 연동(far-end reference)**: [onPlaybackFrame] 으로 재생 중인 PCM 의 20ms RMS 를 받아
 *    최근 7프레임(140ms) 슬라이딩 피크를 추적한다. AI 발화 사이 틈새(피크 < [REF_GAP_RMS] 가 4프레임 이상)
 *    에서는 에코가 사실상 없다고 보고 열림 임계값을 최소 기준([baseOpen])으로 낮춘다 — AI 가 숨 쉬는 틈에
 *    사용자가 끼어들면 바로 열린다.
 *  - **순간 급상승(surge) 1프레임 열림**: 마이크 RMS 가 임계값×[SURGE_FACTOR] 이상으로 치솟고 직전 마이크보다
 *    커졌는데 재생 레퍼런스는 오히려 정체·하락이면 사용자 목소리로 보고 그 프레임에서 바로 연다.
 *  - 파라미터 재조정(스피커/이어폰 분리): 에코 피크 상한 3000/1200, 열림 배수 1.12/1.05, 최소 열림 420/350,
 *    윈도우 안 감쇠 0.94/프레임(약 200ms 반감 — 이전 0.985 는 너무 느려 AI 틈새에도 임계값이 높게 남았다),
 *    열림 연속 2프레임(40ms), 윈도우 시작 유예 6프레임(120ms) 유지.
 *  - 그 밖의 원칙 유지: 프리롤 300ms(첫 음절 보존·에코 추정 큰 프레임 제외), 닫힘 유예 15프레임,
 *    hardMute 는 라우터가 켜지 않음(기본 false), 에코 피크는 윈도우 사이에도 유지, 평상시 0.88/프레임 감쇠,
 *    녹음/재생 경로 변경·새 세션에서만 [reset].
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

    /** 최근 재생 레퍼런스(재생 중인 PCM 의 20ms RMS) 링버퍼 — 최대 [PLAYBACK_WINDOW_FRAMES]개. */
    private val playbackRing = ArrayDeque<Double>(PLAYBACK_WINDOW_FRAMES)

    /** 재생 레퍼런스를 한 번이라도 받았는지(테스트·구호출 호환: false 면 예전 임계값 공식 그대로). */
    private var playbackSeen: Boolean = false

    /** 재생 레퍼런스가 연속으로 조용한(<[REF_GAP_RMS]) 프레임 수. */
    private var playbackGapFrames: Int = 0

    /**
     * 이번 에코 윈도우에서 재생 레퍼런스가 한 번이라도 실제로 컸는지.
     * AudioPlayer 가 아직 소리를 쓰지 않았거나 레퍼런스 공급이 0 으로 끊긴 경우까지 "AI 틈새"로 오판해
     * 게이트를 항상 열어 두는 것을 막는다(그때는 예전처럼 피크 × 배수 규칙으로 동작).
     */
    private var playbackLoudInWindow: Boolean = false

    /** 직전 레퍼런스 피크(급상승 판정용). */
    private var lastPlaybackPeak: Double = 0.0

    /** 직전 마이크 RMS(급상승 판정용). */
    private var lastMicRms: Double = 0.0

    @Volatile
    private var hardMute: Boolean = false

    /** 강제 차단(선택). v1.2.6(code 44) 부터 라우터는 이 값을 true 로 켜지 않는다. */
    fun setHardMute(value: Boolean) {
        hardMute = value
    }

    /** v1.2.6(code 44): 스피커 출력이면 열림 배수를 1.12, 이어폰·헤드셋이면 1.05 로 둔다. */
    fun setSpeakerMode(value: Boolean) {
        speakerMode = value
        val cap = maxEchoPeak()
        if (echoPeak > cap) echoPeak = cap
    }

    /** 지금 게이트가 열려 프레임을 그대로 통과시키는 중인지. */
    val isOpen: Boolean get() = open

    /** 에코 윈도우 안인지. */
    val isInWindow: Boolean get() = inWindow

    /** 프리롤 링버퍼에 보관 중인 프레임 수. */
    val preRollSize: Int get() = preRoll.size

    /** 현재 추정한 에코 피크(RMS). */
    val echoPeakRms: Double get() = echoPeak

    /** 현재 모드의 최소 열림 임계값. */
    fun baseOpenThreshold(): Double = if (speakerMode) baseOpenRms else minOf(baseOpenRms, BASE_OPEN_RMS_HEADSET)

    /** 현재 모드의 에코 피크 상한. */
    private fun maxEchoPeak(): Double = if (speakerMode) maxEchoPeak else minOf(maxEchoPeak, MAX_ECHO_PEAK_HEADSET)

    /** 현재 적용되는 열림 배수(스피커 1.12 / 이어폰 1.05). */
    fun openFactor(): Double = if (speakerMode) openFactorSpeaker else openFactorHeadset

    /** 재생 레퍼런스 최근 140ms 슬라이딩 피크. */
    fun playbackPeakRecent(): Double = playbackRing.maxOrNull() ?: 0.0

    /** AI 틈새(이번 윈도우에서 소리가 있었다가 재생 레퍼런스가 한동안 조용)인지. */
    fun isPlaybackGap(): Boolean = playbackSeen && playbackLoudInWindow && playbackGapFrames >= REF_GAP_FRAMES

    /** 현재 적용될 열림 임계값(RMS). AI 틈새에서는 최소 기준까지 낮춘다. */
    fun openThresholdRms(): Double {
        val base = baseOpenThreshold()
        if (isPlaybackGap()) return base
        return maxOf(base, echoPeak * openFactor())
    }

    /** 현재 적용될 닫힘 임계값(RMS). */
    fun closeThresholdRms(): Double = maxOf(baseCloseRms, echoPeak * closeFactor)

    /** 열림 직전 프리롤에서 통과시킬 최대 RMS — 첫 음절은 살리고 에코로 추정되는 큰 프레임은 거른다. */
    fun preRollMaxRms(): Double = maxOf(baseOpenThreshold(), openThresholdRms() * preRollFraction)

    /**
     * v1.2.9-test (code 64): 재생 중인 PCM 청크의 RMS(20ms 기준)를 라우터가 20ms 마이크 프레임마다 넘긴다.
     * 최근 [PLAYBACK_WINDOW_FRAMES]프레임(140ms)의 피크로 스피커·마이크 음향 지연을 흡수한다.
     */
    fun onPlaybackFrame(playbackRms: Double) {
        val r = if (playbackRms.isNaN() || playbackRms < 0.0) 0.0 else playbackRms
        lastPlaybackPeak = playbackPeakRecent()
        playbackSeen = true
        if (playbackRing.size >= PLAYBACK_WINDOW_FRAMES) playbackRing.removeFirst()
        playbackRing.addLast(r)
        if (playbackPeakRecent() < REF_GAP_RMS) playbackGapFrames++ else playbackGapFrames = 0
        if (inWindow && playbackPeakRecent() >= REF_GAP_RMS) playbackLoudInWindow = true
    }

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
        playbackLoudInWindow = playbackPeakRecent() >= REF_GAP_RMS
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
        lastMicRms = 0.0
    }

    /** 새 세션 시작·오디오 경로 변경 시 학습한 에코 피크를 버린다. */
    fun reset() {
        endWindow()
        echoPeak = 0.0
        playbackRing.clear()
        playbackSeen = false
        playbackGapFrames = 0
        playbackLoudInWindow = false
        lastPlaybackPeak = 0.0
        lastMicRms = 0.0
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
        if (!inWindow) {
            lastMicRms = rms
            return listOf(frame)
        }

        // 0) 강제 차단(선택): 켜져 있으면 윈도우 동안 프레임을 절대 내보내지 않는다.
        if (hardMute) {
            learnEcho(rms)
            lastMicRms = rms
            return emptyList()
        }

        // 1) 시작 유예: 에코 레벨만 학습하고 프리롤에 보관한다.
        if (graceLeft > 0) {
            graceLeft--
            learnEcho(rms)
            remember(frame, rms)
            lastMicRms = rms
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
                lastMicRms = rms
                return emptyList()
            }
            lastMicRms = rms
            return listOf(frame)
        }

        // 3) 닫힌 상태: 열림 판정.
        val threshold = openThresholdRms()
        // 3a) v1.2.9-test (code 64): 순간 급상승(surge) — 사용자 목소리가 에코 위로 확 올라오는 첫 프레임.
        //  에코가 거의 없는 상태(echoPeak 낮음)에서는 일반 열림 규칙에 맡긴다.
        val playbackRising = playbackSeen && playbackPeakRecent() > lastPlaybackPeak * 1.05
        val surge = echoPeak > baseOpenThreshold() * 1.5 &&
            rms >= threshold * SURGE_FACTOR && rms > lastMicRms && !playbackRising
        if (surge) {
            aboveCount = 0
            candidateFrames.add(frame)
            lastMicRms = rms
            return openNow()
        }
        if (rms >= threshold) {
            aboveCount++
            candidateFrames.add(frame)
            if (aboveCount >= openConsecutive) {
                lastMicRms = rms
                return openNow()
            }
            lastMicRms = rms
            return emptyList()
        }

        aboveCount = 0
        candidateFrames.clear()
        // v1.2.9-test (code 64): AI 틈새(재생 레퍼런스 무음)에서 들리는 소리는 사용자 목소리일 수 있으니
        //  에코 기준치(echoPeak) 학습에 쓰지 않는다.
        if (!isPlaybackGap()) learnEcho(rms)
        remember(frame, rms)
        lastMicRms = rms
        return emptyList()
    }

    /** 게이트를 열고 조용한 프리롤 + 후보 프레임들을 순서대로 돌려준다. */
    private fun openNow(): List<ByteArray> {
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

    private fun learnEcho(rms: Double) {
        val decayed = echoPeak * decayPerFrame
        echoPeak = minOf(maxEchoPeak(), maxOf(decayed, rms))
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

        /** 게이트 열림에 필요한 연속 임계 초과 프레임 수 (v1.2.9-test: 3 → 2프레임 = 40ms). */
        const val OPEN_CONSECUTIVE_FRAMES = 2

        /** 게이트 유지(히스테리시스) 종료에 필요한 연속 무음 프레임 수 (15프레임 = 300ms). */
        const val CLOSE_HOLD_FRAMES = 15

        /** 스피커 모드 최소 열림 임계값 (16-bit PCM RMS, 약 -37 dBFS). v1.2.9-test: 450 → 420. */
        const val BASE_OPEN_RMS = 420.0

        /** 이어폰·헤드셋 최소 열림 임계값. v1.2.9-test: 450 → 350. */
        const val BASE_OPEN_RMS_HEADSET = 350.0

        /** 최소 닫힘 임계값 (히스테리시스 하한). */
        const val BASE_CLOSE_RMS = 300.0

        /** 스피커 출력일 때 최근 에코 피크 대비 열림 임계 배수. v1.2.9-test: 1.20 → 1.12. */
        const val OPEN_FACTOR_SPEAKER = 1.12

        /** 이어폰·헤드셋일 때 최근 에코 피크 대비 열림 임계 배수. v1.2.9-test: 1.10 → 1.05. */
        const val OPEN_FACTOR_HEADSET = 1.05

        /** (하위 호환) 기본 열림 배수 — 스피커 기준 값. */
        const val OPEN_FACTOR = OPEN_FACTOR_SPEAKER

        /** 최근 에코 피크 대비 닫힘 임계 배수. */
        const val CLOSE_FACTOR = 0.70

        /** 에코 피크 감쇠(프레임당, 윈도우 안) — v1.2.9-test: 0.985 → 0.94 (약 200ms 반감). */
        const val ECHO_PEAK_DECAY = 0.94

        /** 에코 피크 감쇠(프레임당, 윈도우 밖) — 1초에 약 0.0016배로 빠르게 식힌다. */
        const val ECHO_PEAK_IDLE_DECAY = 0.88

        /** 스피커 모드에서 학습하는 에코 피크의 상한. v1.2.9-test: 5000 → 3000. */
        const val MAX_ECHO_PEAK = 3000.0

        /** 이어폰·헤드셋 모드에서 학습하는 에코 피크의 상한. v1.2.9-test: 1200. */
        const val MAX_ECHO_PEAK_HEADSET = 1200.0

        /** 이 아래로 내려간 피크는 0 으로 정리한다. */
        const val ECHO_PEAK_FLOOR = 8.0

        /** 열림 직전 프리롤 배출 기준 = max(baseOpenRms, openThreshold × 이 비율). */
        const val PRE_ROLL_OPEN_FRACTION = 0.6

        /** 재생 레퍼런스 슬라이딩 창(프레임 수): 5프레임 = 100ms. */
        const val PLAYBACK_WINDOW_FRAMES = 5

        /** 재생 레퍼런스가 이 RMS 미만으로 [REF_GAP_FRAMES]프레임 이어지면 AI 틈새로 본다. */
        const val REF_GAP_RMS = 250.0

        /** AI 틈새로 인정하는 최소 연속 조용 프레임 수(2프레임 = 40ms). */
        const val REF_GAP_FRAMES = 2

        /** 순간 급상승 1프레임 열림 기준 배수. */
        const val SURGE_FACTOR = 1.35
    }
}
