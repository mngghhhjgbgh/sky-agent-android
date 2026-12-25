package com.skyagent.app.audio

/**
 * v1.2.6: 소프트웨어 에코 게이트 — 프리롤 링버퍼 + 히스테리시스 + 적응형(에코 피크 기반) 임계값.
 *
 * Gemini Live 는 서버 측 AEC 를 제공하지 않는다. 폰 스피커로 나온 Sky 의 목소리가 마이크로
 * 되돌아오면(에코) 서버가 그것을 사용자 발화로 오인식해 같은 말을 반복하거나 끊고 다시 말한다.
 * 하드웨어 AcousticEchoCanceler 는 VOICE_RECOGNITION 입력·USAGE_MEDIA 출력 조합에서 실제로
 * 에코 제거가 안 되는 기기가 많아 소프트웨어 게이트가 1차 방어다.
 *
 * v1.2.9-test (code 64) — far-end 재생 레퍼런스(틈새에서 임계 하향·1프레임 급상승)와 완화 수치
 * (상한 3000/1200, 배수 1.12/1.05, 최소 420/350, 감쇠 0.94, 2프레임, 레퍼런스 창 5프레임, 갭 2프레임)를
 * 도입했으나, 스피커에서 자기 에코가 게이트를 뚫고 들어가 `네... 잠시만요...` 무한 반복이 발생했다.
 *
 * v1.2.9-test (code 65) — 스피커 모드 자기 에코 차단 최우선으로 재보강:
 *  - 재생 레퍼런스 창 [PLAYBACK_WINDOW_FRAMES] 5 → 18프레임(360ms): 스피커→마이크 음향 지연(100~250ms)과
 *    잔향 꼬리를 덮는다. 어절 사이 60~120ms 틈새로는 절대 틈새(gap)로 판정되지 않는다.
 *  - 틈새 판정 [REF_GAP_FRAMES] 2 → 12프레임(240ms), 에코 피크 감쇠 0.94 → 0.98/프레임,
 *    스피커 상한 3000 → 12000(고볼륨 근접 포화 방지), 열림 배수 스피커 1.12 → 1.45 / 이어폰 1.08,
 *    최소 열림 420 → 600(이어폰 350 유지), 열림 연속 2 → 4프레임(80ms).
 *  - 순간 급상승(surge) 1프레임 열림은 **스피커 모드에서 비활성화**(이어폰 모드만 유지) — 에코 파열음 스파이크 차단.
 *  - 스피커 모드 적응형 시작 유예: 재생 시작 직후 최소 240ms([SPEAKER_GRACE_MIN_FRAMES])는 에코 학습을 위해
 *    무조건 블랭킹하고, 에코가 아직 안 닿았으면(마이크 RMS < [REF_GAP_RMS]) 최대 400ms([SPEAKER_GRACE_MAX_FRAMES])까지
 *    유예를 연장하다가 에코를 [SPEAKER_ECHO_LEARN_FRAMES]프레임 학습한 뒤 연다.
 *  - 재생 레퍼런스 대비 결합비(coupling): 마이크 에코 RMS / 최근 재생 피크의 비를 시드 0.80 에서 추정해
 *    열림 임계 하한을 `playbackPeakRecent × coupling × openFactor` 로 둔다 — 모델이 갑자기 큰 소리를 내도
 *    에코가 임계를 뚫지 못한다(상승은 빠르게, 하락은 느리게 갱신, [ECHO_COUPLING_MIN]..[ECHO_COUPLING_MAX] 클램프).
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
    private var graceElapsed: Int = 0
    private var graceEchoFrames: Int = 0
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

    /** v1.2.9-test (code 65): 재생 레퍼런스 대비 마이크 에코 결합비 추정. */
    private var echoCoupling: Double = ECHO_COUPLING_SEED

    @Volatile
    private var hardMute: Boolean = false

    /** 강제 차단(선택). v1.2.6(code 44) 부터 라우터는 이 값을 true 로 켜지 않는다. */
    fun setHardMute(value: Boolean) {
        hardMute = value
    }

    /** v1.2.9-test (code 65): 스피커 출력이면 열림 배수를 1.45, 이어폰·헤드셋이면 1.08 로 둔다. */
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

    /** v1.2.9-test (code 65): 현재 추정한 재생 레퍼런스 대비 에코 결합비(진단·테스트용). */
    val echoCouplingRatio: Double get() = echoCoupling

    /** 현재 모드의 최소 열림 임계값. */
    fun baseOpenThreshold(): Double = if (speakerMode) baseOpenRms else minOf(baseOpenRms, BASE_OPEN_RMS_HEADSET)

    /** 현재 모드의 에코 피크 상한. */
    private fun maxEchoPeak(): Double = if (speakerMode) maxEchoPeak else minOf(maxEchoPeak, MAX_ECHO_PEAK_HEADSET)

    /** 현재 적용되는 열림 배수(스피커 1.45 / 이어폰 1.08). */
    fun openFactor(): Double = if (speakerMode) openFactorSpeaker else openFactorHeadset

    /** 재생 레퍼런스 최근 360ms 슬라이딩 피크. */
    fun playbackPeakRecent(): Double = playbackRing.maxOrNull() ?: 0.0

    /** AI 틈새(이번 윈도우에서 소리가 있었다가 재생 레퍼런스가 한동안 조용)인지. */
    fun isPlaybackGap(): Boolean = playbackSeen && playbackLoudInWindow && playbackGapFrames >= REF_GAP_FRAMES

    /** 현재 적용될 열림 임계값(RMS). AI 틈새에서는 최소 기준까지 낮춘다. */
    fun openThresholdRms(): Double {
        val base = baseOpenThreshold()
        if (isPlaybackGap()) return base
        var t = maxOf(base, echoPeak * openFactor())
        if (playbackSeen) {
            val pb = playbackPeakRecent()
            if (pb > 0.0) t = maxOf(t, pb * echoCoupling * openFactor())
        }
        return t
    }

    /** 현재 적용될 닫힘 임계값(RMS). */
    fun closeThresholdRms(): Double = maxOf(baseCloseRms, echoPeak * closeFactor)

    /** 열림 직전 프리롤에서 통과시킬 최대 RMS — 첫 음절은 살리고 에코로 추정되는 큰 프레임은 거른다. */
    fun preRollMaxRms(): Double = maxOf(baseOpenThreshold(), openThresholdRms() * preRollFraction)

    /**
     * v1.2.9-test (code 64/65): 재생 중인 PCM 청크의 RMS(20ms 기준)를 라우터가 20ms 마이크 프레임마다 넘긴다.
     * 최근 [PLAYBACK_WINDOW_FRAMES]프레임(360ms)의 피크로 스피커·마이크 음향 지연을 흡수한다.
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
     *                    재생 중이면 시작 직후 유예 동안 에코 레벨을 학습한다.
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
        graceElapsed = 0
        graceEchoFrames = 0
        graceLeft = if (speakingNow) {
            if (speakerMode) maxOf(graceFrames, SPEAKER_GRACE_MIN_FRAMES) else graceFrames
        } else {
            0
        }
    }

    /** 에코 윈도우에서 벗어날 때 호출한다. 게이트를 닫고 보관 중이던 프리롤은 버린다. (echoPeak 는 유지) */
    fun endWindow() {
        if (!inWindow) return
        inWindow = false
        open = false
        aboveCount = 0
        belowCount = 0
        graceLeft = 0
        graceElapsed = 0
        graceEchoFrames = 0
        preRoll.clear()
        candidateFrames.clear()
        lastMicRms = 0.0
    }

    /** 새 세션 시작·오디오 경로 변경 시 학습한 에코 피크·결합비를 버린다. */
    fun reset() {
        endWindow()
        echoPeak = 0.0
        echoCoupling = ECHO_COUPLING_SEED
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
            graceElapsed++
            if (rms >= REF_GAP_RMS) graceEchoFrames++
            learnEcho(rms)
            remember(frame, rms)
            lastMicRms = rms
            if (speakerMode) {
                // v1.2.9-test (code 65): 스피커 모드는 최소 240ms 를 무조건 블랭킹하고, 에코가 아직 마이크에
                //  닿지 않았으면 최대 400ms 까지 유예를 연장하다가 에코를 SPEAKER_ECHO_LEARN_FRAMES 프레임 학습한 뒤 연다.
                val learnedEnough = graceElapsed >= SPEAKER_GRACE_MIN_FRAMES &&
                    graceEchoFrames >= SPEAKER_ECHO_LEARN_FRAMES
                val capped = graceElapsed >= SPEAKER_GRACE_MAX_FRAMES
                if (!learnedEnough && !capped) {
                    graceLeft = 1
                } else {
                    graceLeft = 0
                }
            }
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
        // 3a) v1.2.9-test (code 65): 순간 급상승(surge) 1프레임 열림은 이어폰·헤드셋 모드에서만 쓴다.
        //  스피커 모드에서는 파열음·실내 공진 스파이크로 게이트가 즉시 열릴 수 있어 비활성화한다.
        val playbackRising = playbackSeen && playbackPeakRecent() > lastPlaybackPeak * 1.05
        val surge = !speakerMode &&
            echoPeak > baseOpenThreshold() * 1.5 &&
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
        // v1.2.9-test (code 65): 재생 레퍼런스 대비 결합비(coupling) 추정.
        //  분모는 음향 지연을 흡수하는 최근 재생 피크(360ms)를 쓴다. 재생이 충분히 클 때만 갱신하고,
        //  상승(누수 위험)은 빠르게, 하락(바지인 오탐 위험)은 느리게 따라간다.
        if (playbackSeen && rms >= REF_GAP_RMS) {
            val pb = playbackPeakRecent()
            if (pb >= ECHO_COUPLING_MIN_PLAYBACK_RMS) {
                val ratio = (rms / pb).coerceIn(ECHO_COUPLING_MIN, ECHO_COUPLING_MAX)
                val alpha = if (ratio > echoCoupling) 0.5 else 0.05
                echoCoupling = (echoCoupling + (ratio - echoCoupling) * alpha)
                    .coerceIn(ECHO_COUPLING_MIN, ECHO_COUPLING_MAX)
            }
        }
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

        /** 이어폰·헤드셋 모드에서 모델 발화 시작 직후 에코 레벨만 학습하는 유예: 6프레임 = 120ms. */
        const val GRACE_FRAMES = 6

        /** v1.2.9-test (code 65): 스피커 모드 최소 블랭킹 유예: 12프레임 = 240ms. */
        const val SPEAKER_GRACE_MIN_FRAMES = 12

        /** v1.2.9-test (code 65): 스피커 모드 유예 상한(에코 도착 대기 포함): 20프레임 = 400ms. */
        const val SPEAKER_GRACE_MAX_FRAMES = 20

        /** v1.2.9-test (code 65): 스피커 모드에서 에코가 도착한 뒤 더 학습할 프레임 수. */
        const val SPEAKER_ECHO_LEARN_FRAMES = 4

        /** 게이트 열림에 필요한 연속 임계 초과 프레임 수 (v1.2.9-test code 65: 2 → 4프레임 = 80ms). */
        const val OPEN_CONSECUTIVE_FRAMES = 4

        /** 게이트 유지(히스테리시스) 종료에 필요한 연속 무음 프레임 수 (15프레임 = 300ms). */
        const val CLOSE_HOLD_FRAMES = 15

        /** 스피커 모드 최소 열림 임계값 (16-bit PCM RMS). v1.2.9-test code 65: 420 → 600. */
        const val BASE_OPEN_RMS = 600.0

        /** 이어폰·헤드셋 최소 열림 임계값. */
        const val BASE_OPEN_RMS_HEADSET = 350.0

        /** 최소 닫힘 임계값 (히스테리시스 하한). */
        const val BASE_CLOSE_RMS = 300.0

        /** 스피커 출력일 때 최근 에코 피크 대비 열림 임계 배수. v1.2.9-test code 65: 1.12 → 1.45. */
        const val OPEN_FACTOR_SPEAKER = 1.45

        /** 이어폰·헤드셋일 때 최근 에코 피크 대비 열림 임계 배수. code 65: 1.05 → 1.08. */
        const val OPEN_FACTOR_HEADSET = 1.08

        /** (하위 호환) 기본 열림 배수 — 스피커 기준 값. */
        const val OPEN_FACTOR = OPEN_FACTOR_SPEAKER

        /** 최근 에코 피크 대비 닫힘 임계 배수. */
        const val CLOSE_FACTOR = 0.70

        /** 에코 피크 감쇠(프레임당, 윈도우 안) — v1.2.9-test code 65: 0.94 → 0.98. */
        const val ECHO_PEAK_DECAY = 0.98

        /** 에코 피크 감쇠(프레임당, 윈도우 밖) — 1초에 약 0.0016배로 빠르게 식힌다. */
        const val ECHO_PEAK_IDLE_DECAY = 0.88

        /** 스피커 모드에서 학습하는 에코 피크의 상한. v1.2.9-test code 65: 3000 → 12000. */
        const val MAX_ECHO_PEAK = 12000.0

        /** 이어폰·헤드셋 모드에서 학습하는 에코 피크의 상한. */
        const val MAX_ECHO_PEAK_HEADSET = 1200.0

        /** 이 아래로 내려간 피크는 0 으로 정리한다. */
        const val ECHO_PEAK_FLOOR = 8.0

        /** 열림 직전 프리롤 배출 기준 = max(baseOpenRms, openThreshold × 이 비율). */
        const val PRE_ROLL_OPEN_FRACTION = 0.6

        /** 재생 레퍼런스 슬라이딩 창(프레임 수): 18프레임 = 360ms. */
        const val PLAYBACK_WINDOW_FRAMES = 18

        /** 재생 레퍼런스가 이 RMS 미만으로 [REF_GAP_FRAMES]프레임 이어지면 AI 틈새로 본다. */
        const val REF_GAP_RMS = 250.0

        /** AI 틈새로 인정하는 최소 연속 조용 프레임 수(12프레임 = 240ms). */
        const val REF_GAP_FRAMES = 12

        /** 순간 급상승 1프레임 열림 기준 배수(이어폰·헤드셋 전용). */
        const val SURGE_FACTOR = 1.35

        /** v1.2.9-test (code 65): 에코 결합비 초기 시드(재생 RMS 대비 마이크 에코 RMS 비). */
        const val ECHO_COUPLING_SEED = 0.80

        /** v1.2.9-test (code 65): 결합비 하한. */
        const val ECHO_COUPLING_MIN = 0.35

        /** v1.2.9-test (code 65): 결합비 상한. */
        const val ECHO_COUPLING_MAX = 1.8

        /** v1.2.9-test (code 65): 결합비를 학습할 최소 재생 피크(RMS). */
        const val ECHO_COUPLING_MIN_PLAYBACK_RMS = 800.0
    }
}
