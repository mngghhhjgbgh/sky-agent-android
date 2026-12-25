package com.skyagent.app.overlay

import kotlin.math.roundToLong

/**
 * v1.2.8-test (code 62): 하단 바(배지·정지 버튼·인라인 채팅) 전환 애니메이션의 순수 정책.
 *
 * 사용자 피드백(2026-12-25): "하단 바에 애니메이션 추가해서 부드럽게해줘".
 * 옵시디언 다크(#09090B/#121215/#1A1A1F, 보더 #27272A, 텍스트 #F4F4F5/#A1A1AA, 라이브 블루 #3B82F6) 톤에
 * 맞춘 짧고 과하지 않은 FastOutSlowIn 계열 모션. 모든 지속시간은 [durationFor] 로
 * 시스템 애니메이션 배율/ValueAnimator.areAnimatorsEnabled() 를 존중해 0 이 될 수 있다.
 */
object OverlayMotionPolicy {

    /** 배지 등장: 아래에서 10dp 올라오며 0.94 → 1.0 스케일 + 페이드 인. */
    const val SHOW_MS = 260L
    /** 배지 퇴장: 170ms 로 빠르게 내려가며 페이드 아웃. */
    const val HIDE_MS = 170L
    const val SHOW_SLIDE_DP = 10f
    const val SHOW_START_SCALE = 0.94f

    /** 상태 라벨 교체: 옛 문구 70ms 아웃(위로 3dp) → 새 문구 150ms 인(아래 3dp 에서 올라옴). */
    const val LABEL_OUT_MS = 70L
    const val LABEL_IN_MS = 150L
    const val LABEL_SLIDE_DP = 3f

    /** 배지 문구 길이가 바뀔 때 알약 창 폭을 부드럽게 보간하는 시간. (code 70: 전환별 타임라인은 badgeLabelTimeline) */
    const val LABEL_WIDTH_MS = 190L

    // ---------------------------------------------------------------- v1.2.9-test (code 70): 배지 라벨 전환 타임라인
    // "글 바뀔 때 어색" 근본 원인 수정:
    //  - 아웃 70ms 뒤 교체 순간 글자가 비며, 폭 보간(190ms)이 인페이드(150ms)보다 느려 긴 문구가 창 폭 부족으로 잘렸다.
    //  - 이제 **폭이 먼저 자라고**(쿼틱 감속, t=0 시작) 새 글자는 폭이 94% 준비된 뒤에만 페이드 인한다(잘림 0).
    //  - 줄어들 때는 옛 글자가 빠져나간 뒤(아웃 종료)부터 줄여 짧은 새 글자만 보이게 한다.
    //  - 숫자/카운터만 바뀌는 경미한 변경은 슬라이드 없는 짧은 전환(95~110ms).
    /** 새 문구가 더 길 때(늘어날 때) 폭 보간 시간. t=0부터 시작한다. */
    const val LABEL_GROW_MS = 120L
    /** 새 문구가 더 짧을 때(줄어들 때) 폭 보간 시간. 아웃 종료 후 시작한다. */
    const val LABEL_SHRINK_MS = 120L
    /** 늘어날 때 새 글자 페이드 인을 시작하기 전에 확보해야 하는 폭 진행률. */
    const val LABEL_WIDTH_READY = 0.94f
    const val LABEL_MINOR_OUT_MS = 40L
    const val LABEL_MINOR_WIDTH_MS = 70L
    const val LABEL_MINOR_IN_MS = 55L
    const val LABEL_MINOR_SLIDE_DP = 2f
    /** 전환이 막 시작된 뒤 이 시간 안에 연속 도착한 문구는 마지막 것만 보여 준다(leading-edge 즉시 시작 + 짧은 병합). */
    const val LABEL_COALESCE_MS = 45L
    /** 옛 글자 아웃 종료 전에 새 글자 인을 시작하는 겹침(ms) — 두 글자가 모두 alpha 0 인 빈 배지 깜빡임 방지. */
    const val LABEL_CROSSFADE_OVERLAP_MS = 20L
    /** 경미한 변경(minor)에서의 아웃→인 겹침(ms). */
    const val LABEL_MINOR_OVERLAP_MS = 15L
    private val COUNTER_REGEX = Regex("\\d+/\\d+")

    /** 배지 라벨 전환 타임라인(ms·dp). growing=새 문구가 더 길다, minor=숫자/카운터만 변경. */
    data class BadgeLabelTimeline(
        val outMs: Long,
        val widthDelayMs: Long,
        val widthMs: Long,
        val inStartMs: Long,
        val inMs: Long,
        val totalMs: Long,
        val slideDp: Float,
        val growing: Boolean,
        val minor: Boolean
    )

    /** 한 프레임의 라벨 전환 상태(순수 값). */
    data class BadgeLabelFrame(
        val outAlpha: Float,
        val outSlideDp: Float,
        val inAlpha: Float,
        val inSlideDp: Float,
        val widthProgress: Float,
        val widthDone: Boolean,
        val inStarted: Boolean
    )

    /** 쿼틱 감속(1-(1-p)^4) 이 [threshold] 에 도달하는 정규화 시간(0..1). */
    fun quarticOutReadyTime(threshold: Float): Float {
        val t = threshold.coerceIn(0f, 0.9999f)
        return 1f - Math.pow((1.0 - t).toDouble(), 0.25).toFloat()
    }

    fun cubicOut(p: Float): Float {
        val q = 1f - p.coerceIn(0f, 1f)
        return 1f - q * q * q
    }

    fun quarticOut(p: Float): Float {
        val q = 1f - p.coerceIn(0f, 1f)
        val q2 = q * q
        return 1f - q2 * q2
    }

    /** 숫자 스텝(2/4→3/4) 또는 같은 접두사 + " · n/m" 카운터만 바뀌는 경미한 변경인가. */
    fun isMinorLabelUpdate(oldText: String, newText: String): Boolean {
        if (oldText.isEmpty() || newText.isEmpty()) return false
        if (differsOnlyInDigits(oldText, newText)) return true
        return isCounterSuffix(oldText, newText) || isCounterSuffix(newText, oldText)
    }

    private fun isCounterSuffix(short: String, long: String): Boolean {
        if (!long.startsWith(short)) return false
        val rest = long.substring(short.length)
        if (!rest.startsWith(" · ")) return false
        return rest.substring(3).matches(COUNTER_REGEX)
    }

    /**
     * 전환 타임라인 계산 (code 70 Round 2 수정: outMs 이중 합산으로 생기던 63ms 빈 배지 깜빡임 제거).
     *  - growing: 폭은 t=0부터 자라고(쿼틱 감속, 94% 도달 ≈ 61ms). 새 글자 인은 "폭 준비 시각"과
     *    "아웃 종료 − 겹침(20ms)" 중 늦은 쪽에서 시작한다(= 61ms, 옛 글자와 약 9ms 자연 겹침, 빈 공백 0). 총 ≈211ms.
     *  - shrinking: 인은 아웃 종료 − 20ms(= 50ms)에 시작, 폭은 아웃 종료(70ms)부터 120ms 줄어든다. 총 200ms.
     *  - minor: 슬라이드 2dp·짧은 전환, 겹침 15ms. 총 ≤ 120ms.
     */
    fun badgeLabelTimeline(growing: Boolean, minor: Boolean): BadgeLabelTimeline {
        if (minor) {
            val out = LABEL_MINOR_OUT_MS
            val wms = LABEL_MINOR_WIDTH_MS
            val widthDelay = if (growing) 0L else out
            val inStart = (out - LABEL_MINOR_OVERLAP_MS).coerceAtLeast(0L)
            val total = maxOf(out, widthDelay + wms, inStart + LABEL_MINOR_IN_MS)
            return BadgeLabelTimeline(out, widthDelay, wms, inStart, LABEL_MINOR_IN_MS, total, LABEL_MINOR_SLIDE_DP, growing, true)
        }
        val out = LABEL_OUT_MS
        val wms = if (growing) LABEL_GROW_MS else LABEL_SHRINK_MS
        val widthDelay = if (growing) 0L else out
        val overlapStart = (out - LABEL_CROSSFADE_OVERLAP_MS).coerceAtLeast(0L)
        val inStart = if (growing) {
            val readyMs = (wms * quarticOutReadyTime(LABEL_WIDTH_READY)).roundToLong()
            maxOf(overlapStart, readyMs)
        } else {
            overlapStart
        }
        val total = maxOf(out, widthDelay + wms, inStart + LABEL_IN_MS)
        return BadgeLabelTimeline(out, widthDelay, wms, inStart, LABEL_IN_MS, total, LABEL_SLIDE_DP, growing, false)
    }

    /**
     * [elapsedMs] 시점의 프레임.
     *  - outAlpha/outSlideDp: 옛 글자(시작값 [outStartAlpha]/[outStartTransDp] 에서 이어받음 → −slideDp).
     *  - inAlpha/inSlideDp: 새 글자(0→1, +slideDp→0). inStartMs 이전에는 항상 alpha 0.
     *  - widthProgress: pill 폭 보간 0..1(늘어날 때 쿼틱 감속, 줄어들 때 큐빅 감속).
     */
    fun badgeLabelFrame(
        elapsedMs: Float,
        timeline: BadgeLabelTimeline,
        outStartAlpha: Float = 1f,
        outStartTransDp: Float = 0f
    ): BadgeLabelFrame {
        val t = elapsedMs.coerceAtLeast(0f)
        val outP = if (timeline.outMs > 0L) (t / timeline.outMs).coerceIn(0f, 1f) else 1f
        val outQ = 1f - outP
        val outAlpha = outStartAlpha.coerceIn(0f, 1f) * outQ * outQ
        val outEase = 1f - outQ * outQ * outQ
        val outSlide = outStartTransDp + (-timeline.slideDp - outStartTransDp) * outEase
        val widthP = when {
            t <= timeline.widthDelayMs -> 0f
            timeline.widthMs <= 0L -> 1f
            else -> ((t - timeline.widthDelayMs) / timeline.widthMs).coerceIn(0f, 1f)
        }
        val widthProgress = if (timeline.growing) quarticOut(widthP) else cubicOut(widthP)
        val inP = when {
            t <= timeline.inStartMs -> 0f
            timeline.inMs <= 0L -> 1f
            else -> ((t - timeline.inStartMs) / timeline.inMs).coerceIn(0f, 1f)
        }
        val inEased = cubicOut(inP)
        return BadgeLabelFrame(
            outAlpha = outAlpha.coerceIn(0f, 1f),
            outSlideDp = outSlide,
            inAlpha = if (t <= timeline.inStartMs) 0f else inEased.coerceIn(0f, 1f),
            inSlideDp = timeline.slideDp * (1f - inEased),
            widthProgress = widthProgress,
            widthDone = widthP >= 1f,
            inStarted = t > timeline.inStartMs
        )
    }

    /** 정지 버튼(■)·구분선 등장/퇴장: 폭 0↔30dp + 알파 + 0.8↔1.0 스케일. */
    const val STOP_IN_MS = 190L
    const val STOP_OUT_MS = 130L
    const val STOP_START_SCALE = 0.80f

    /** 버튼 터치 프레스 피드백: 누르면 0.96, 떼면 1.0. */
    const val PRESS_SCALE = 0.96f
    const val PRESS_IN_MS = 90L
    const val PRESS_OUT_MS = 130L

    /** 인라인 채팅 펼침/접힘 (기존 값 유지). */
    const val EXPAND_MS = 300L
    const val COLLAPSE_MS = 230L

    /** 시스템 애니메이션 OFF(배율 0)이거나 ValueAnimator.areAnimatorsEnabled()==false 이면 즉시 전환. */
    fun durationFor(baseMs: Long, animationsEnabled: Boolean): Long =
        if (animationsEnabled) baseMs.coerceAtLeast(0L) else 0L

    /**
     * 스프링 없이도 '부드러운 감속'을 내는 FastOutSlowIn 곡선(cubic-bezier(0.4, 0, 0.2, 1)).
     * Android ViewAnimationUtils 의 PathInterpolator 와 같은 제어점.
     */
    const val EASE_X1 = 0.4f
    const val EASE_Y1 = 0.0f
    const val EASE_X2 = 0.2f
    const val EASE_Y2 = 1.0f

    /** 펼침 애니메이션의 감속 곡선(cubic-bezier(0.22, 1, 0.36, 1)). */
    const val EXPAND_X1 = 0.22f
    const val EXPAND_Y1 = 1.0f
    const val EXPAND_X2 = 0.36f
    const val EXPAND_Y2 = 1.0f

    private val DIGITS = Regex("\\d+")

    /**
     * 두 문구가 숫자만 다른가(예: "누르는 중 · 2/4" ↔ "누르는 중 · 3/4").
     * 그렇다면 슬라이드 없이 짧은 크로스페이드만 해 배지가 차분하게 유지된다.
     */
    fun differsOnlyInDigits(oldText: String, newText: String): Boolean {
        if (oldText == newText) return false
        return oldText.replace(DIGITS, "#") == newText.replace(DIGITS, "#")
    }

    // ---------------------------------------------------------------- v1.2.9-test (code 67): 연속 오버레이 모션

    /** 대기(듣는 중) 호흡 주기(ms) — 기존 glowBreathAnimator 값 유지. */
    const val IDLE_PERIOD_MS = 3600f
    /** 활동(생각·실행·말하기) 호흡 주기(ms) — 기존 값 유지. */
    const val ACTIVE_PERIOD_MS = 1050f
    /** 유체 색 흐름 한 바퀴 주기(ms). */
    const val FLOW_PERIOD_MS = 8000f
    /** active 불리언 전환을 알파 범위로 부드럽게 보간하는 지수 평활 시상수(ms). */
    const val BLEND_TAU_MS = 280f
    /** 탭 펄스(flash) 감쇠 시상수(ms). */
    const val FLASH_TAU_MS = 260f
    /** 대기 상태 알파 범위(lo..hi). */
    const val ALPHA_IDLE_LO = 0.46f
    const val ALPHA_IDLE_HI = 0.80f
    /** 활동 상태 알파 범위(lo..hi). */
    const val ALPHA_ACTIVE_LO = 0.66f
    const val ALPHA_ACTIVE_HI = 1.00f
    /** 펄스 1.0 일 때 추가 알파. */
    const val FLASH_ADD = 0.16f
    /** Choreographer 프레임 최소 간격 — 활동 시 60fps, 대기 시 30fps 자동 강등. */
    const val FRAME_MIN_INTERVAL_ACTIVE_MS = 15L
    const val FRAME_MIN_INTERVAL_IDLE_MS = 32L
    /** ActivityIndicatorView 모드 전환 크로스페이드(ms). */
    const val INDICATOR_MODE_CROSSFADE_MS = 150f
    /** API 33 캡처 시 HUD(배지·자막·커서) 숨김 후 합성 여유 대기(ms). (code 66: 70ms 고정 → 40ms) */
    const val CAPTURE_HUD_HIDE_SETTLE_MS = 40L
    /** 캡처 중 글로우 감쇠 배율(1.0 = 끄지 않음; 실기기에서 간섭이 보일 때만 낮춘다). */
    const val CAPTURE_GLOW_DIM_FACTOR = 1.0f
}

/** v1.2.9-test (code 67): 한 프레임에 8개 글로우 창과 배지 인디케이터에 뿌리는 값. */
data class OverlayMotionFrame(
    val alpha: Float,
    val flowPhase: Float,
    val activeBlend: Float,
    val indicatorPhase: Float
)

/**
 * v1.2.9-test (code 67): 단조 시계 기반 연속 위상 적분 엔진(순수 Kotlin, Android 의존 0).
 *
 * 기존의 glowBreathAnimator·glowFlashAnimator·glowFlowAnimator 는 active 상태가 바뀔 때마다
 * cancel() 후 0f 부터 다시 시작해서 글로우 알파가 급강하·급상승(깜빡임)했다.
 * 이 엔진은:
 *  - active 전환을 취소 없이 EMA(activeBlend)로 보간하고,
 *  - 호흡 주기(idle 3600ms ↔ active 1050ms)를 보간한 뒤 위상을 연속 적분(절대 0으로 리셋하지 않음),
 *  - 탭 펄스는 flashLevel = max(flash, strength) 후 지수 감쇠(취소 없음),
 *  - 유체 흐름·인디케이터 위상도 같은 dt 로 적분해 8개 창과 배지가 같은 프레임에 동기화된다.
 */
class ContinuousOverlayMotionEngine(
    private val idlePeriodMs: Float = OverlayMotionPolicy.IDLE_PERIOD_MS,
    private val activePeriodMs: Float = OverlayMotionPolicy.ACTIVE_PERIOD_MS,
    private val flowPeriodMs: Float = OverlayMotionPolicy.FLOW_PERIOD_MS,
    private val blendTauMs: Float = OverlayMotionPolicy.BLEND_TAU_MS,
    private val flashTauMs: Float = OverlayMotionPolicy.FLASH_TAU_MS
) {
    private var lastNowMs: Long = Long.MIN_VALUE
    private var activeBlend: Float = 0f
    private var breathRad: Float = 0f
    private var flowPhase: Float = 0f
    private var indicatorPhase: Float = 0f
    private var flashLevel: Float = 0f

    /** 프레임 루프가 멈췄다 다시 시작할 때 dt 가 점프하지 않게 시계만 초기화한다(위상은 유지). */
    fun resetClock() {
        lastNowMs = Long.MIN_VALUE
    }

    /** 탭/커서 펄스 — 기존 flash 를 끊지 않고 최댓값으로 합친다. */
    fun triggerPulse(strength: Float) {
        flashLevel = maxOf(flashLevel, strength.coerceIn(0f, 1f))
    }

    fun flashLevel(): Float = flashLevel

    fun activeBlendValue(): Float = activeBlend

    fun isFlashIdle(): Boolean = flashLevel <= 0.001f

    /**
     * 한 프레임 진행. [nowMs] 는 단조 증가(Choreographer frameTimeNanos/1_000_000)여야 한다.
     * dt 는 0..100ms 로 제한해 앱 전환·화면 꺼짐 복귀에서 위상이 튀지 않게 한다.
     */
    fun step(nowMs: Long, active: Boolean, indicatorPeriodMs: Float): OverlayMotionFrame {
        val dtMs = if (lastNowMs == Long.MIN_VALUE) 0f else (nowMs - lastNowMs).coerceIn(0L, 100L).toFloat()
        lastNowMs = nowMs
        if (dtMs > 0f) {
            val targetBlend = if (active) 1f else 0f
            val k = 1f - kotlin.math.exp(-dtMs / blendTauMs)
            activeBlend += (targetBlend - activeBlend) * k
            val curPeriod = (idlePeriodMs + (activePeriodMs - idlePeriodMs) * activeBlend).coerceAtLeast(200f)
            breathRad = (breathRad + (dtMs / curPeriod) * TWO_PI) % TWO_PI
            flowPhase = (flowPhase + dtMs / flowPeriodMs) % 1f
            indicatorPhase = (indicatorPhase + dtMs / indicatorPeriodMs.coerceAtLeast(300f)) % 1f
            flashLevel *= kotlin.math.exp(-dtMs / flashTauMs)
            if (flashLevel < 0.002f) flashLevel = 0f
        }
        val breath01 = 0.5f - 0.5f * kotlin.math.cos(breathRad)
        val lo = OverlayMotionPolicy.ALPHA_IDLE_LO + (OverlayMotionPolicy.ALPHA_ACTIVE_LO - OverlayMotionPolicy.ALPHA_IDLE_LO) * activeBlend
        val hi = OverlayMotionPolicy.ALPHA_IDLE_HI + (OverlayMotionPolicy.ALPHA_ACTIVE_HI - OverlayMotionPolicy.ALPHA_IDLE_HI) * activeBlend
        val alpha = (lo + (hi - lo) * breath01 + flashLevel * OverlayMotionPolicy.FLASH_ADD).coerceIn(0f, 1f)
        return OverlayMotionFrame(alpha, flowPhase, activeBlend, indicatorPhase)
    }

    companion object {
        private const val TWO_PI = 6.2831855f
    }
}

/**
 * v1.2.9-test (code 67): API 33 MediaProjection 캡처 숨김 정책(순수 Kotlin).
 *
 *  - 캡처를 가리는 HUD 계층(배지·자막·커서·페이딩 잉크)만 숨긴다. **8개 글로우 창은 숨기지 않는다**
 *    (16dp 반투명 테두리는 화면 인식에 영향이 거의 없고, 숨겼다 켰다 하면 도구 호출마다 테두리가
 *    스트로브처럼 깜빡여 사용자가 "주변 파티클 깜빡임"으로 느꼈다).
 *  - 중첩 캡처(도구 캡처 + 재확인 캡처)는 참조 카운트로 관리해 먼저 끝난 호출이 HUD 를 조기에 복원하거나
 *    예외로 숨김 상태가 고착되지 않게 한다.
 */
class CaptureOverlayHidePolicy {
    private val depth = java.util.concurrent.atomic.AtomicInteger(0)

    /** 숨김 시작. 이 호출이 0→1 전이(실제 숨김 필요)를 일으킨 경우에만 true — 그 호출이 endHudHide() 책임을 진다. */
    fun beginHudHide(): Boolean = depth.getAndIncrement() == 0

    /** 숨김 해제. 이 호출이 마지막(1→0 전이)인 경우에만 true — 그때 HUD 를 복원한다. 과호출은 false. */
    fun endHudHide(): Boolean {
        while (true) {
            val cur = depth.get()
            if (cur <= 0) return false
            val next = cur - 1
            if (depth.compareAndSet(cur, next)) return next == 0
        }
    }

    fun isHudHidden(): Boolean = depth.get() > 0

    /** 글로우 창은 캡처 때도절대 숨기지 않는다. */
    fun isGlowHidden(): Boolean = false

    fun reset() {
        depth.set(0)
    }
}

/**
 * v1.2.9-test (code 67, Round 3 리뷰 반영): CornerGlowView 의 셰이더→뷰 선형 사상(순수 Kotlin).
 *
 * 셰이더 공간 x = 둘레 좌표 u [px], 뷰 좌표 P(f) = start + chord·f (f=0..1).
 *  u(f) = pStart + pDelta·f - phase·cycleLen
 *  ⇒ P(u) = start + (chord / pDelta)·(u - pStart + phase·cycleLen)
 * 행렬의 2열을 직교 벡터로 채워 **항상 가역**(det = a² + b² > 0)으로 만든다(Round 3: 특이 행렬로
 * Skia 가 빈 셰이더를 그리던 버그 수정). LinearGradient(0..cycleLen, x축)은 v 축에 불변이라
 * 직교 열은 색 투영에 영향을 주지 않는다.
 */
object GlowShaderMath {
    /** Android Matrix.setValues 순서(3x3 row-major). [out] 을 재사용해 할당 0. */
    fun shaderToView(
        startX: Float, startY: Float, endX: Float, endY: Float,
        pStart: Float, pDelta: Float, phase: Float, cycleLen: Float,
        out: FloatArray = FloatArray(9)
    ): FloatArray {
        val chordX = endX - startX
        val chordY = endY - startY
        val chordLen = kotlin.math.hypot(chordX.toDouble(), chordY.toDouble())
        if (chordLen < 1.5 || kotlin.math.abs(pDelta) < 1e-4f) {
            out[0] = 1f; out[1] = 0f; out[2] = 0f
            out[3] = 0f; out[4] = 1f; out[5] = 0f
            out[6] = 0f; out[7] = 0f; out[8] = 1f
            return out
        }
        val a = chordX / pDelta
        val b = chordY / pDelta
        val offset = phase * cycleLen - pStart
        out[0] = a
        out[1] = -b
        out[2] = startX + a * offset
        out[3] = b
        out[4] = a
        out[5] = startY + b * offset
        out[6] = 0f
        out[7] = 0f
        out[8] = 1f
        return out
    }

    /** 3x3 affine 행렬의 역행렬(테스트·검증용). 특이하면 null. */
    fun invert(m: FloatArray): FloatArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val det = a * e - b * d
        if (kotlin.math.abs(det) < 1e-9f) return null
        val inv = FloatArray(9)
        inv[0] = e / det
        inv[1] = -b / det
        inv[2] = (b * f - c * e) / det
        inv[3] = -d / det
        inv[4] = a / det
        inv[5] = (c * d - a * f) / det
        inv[6] = 0f
        inv[7] = 0f
        inv[8] = 1f
        return inv
    }
}
