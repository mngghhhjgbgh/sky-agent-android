package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 67): 연속 오버레이 모션 엔진 · 캡처 HUD 숨김 참조 카운트 정책 단위 테스트.
 *
 * 사용자 제보: "주변 파티클이 깜빡거리는 현상" — 원인은
 *  ① API 33 캡처 때마다 8개 글로우 창을 alpha 0 으로 껐다 켜는 setCaptureHidden
 *  ② active 전환마다 ValueAnimator 를 cancel 하고 위상 0 부터 다시 시작(글로우 알파 급강하)
 *  ③ 45ms 스로틀·코너 셰이더 재할당·인디케이터 위상 리셋
 * 이 파일은 그 수정의 순수 Kotlin 부분(ContinuousOverlayMotionEngine · CaptureOverlayHidePolicy)을 검증한다.
 */
class OverlayCode67Test {

    @Test
    fun captureHidePolicyGlowIsNeverHidden_andDepthRefCounts() {
        val p = CaptureOverlayHidePolicy()
        assertFalse(p.isGlowHidden())
        assertFalse(p.isHudHidden())
        // 중첩 begin 2회: 첫 호출만 전이(true), 두 번째는 소유권 없음(false)
        assertTrue(p.beginHudHide())
        assertFalse(p.beginHudHide())
        assertTrue(p.isHudHidden())
        assertFalse("글로우는 어떤 상태에서도 숨기지 않는다", p.isGlowHidden())
        // end 1회 → 아직 숨김 유지(소유자 1명 남음)
        assertFalse(p.endHudHide())
        assertTrue(p.isHudHidden())
        // 마지막 end → 복원 전이
        assertTrue(p.endHudHide())
        assertFalse(p.isHudHidden())
        assertFalse(p.isGlowHidden())
        // 과호출 언더플로우 방어
        assertFalse(p.endHudHide())
        assertFalse(p.isHudHidden())
    }

    @Test
    fun motionEngineHasNoPhaseJumpOnActiveToggle() {
        val e = ContinuousOverlayMotionEngine()
        // 16ms 씩 5초 대기 상태로 진행
        var t = 0L
        var last = e.step(t, active = false, indicatorPeriodMs = 1600f)
        assertEquals(0f, last.flowPhase, 1e-6f)
        repeat(300) {
            t += 16L
            last = e.step(t, active = false, indicatorPeriodMs = 1600f)
        }
        val beforeAlpha = last.alpha
        val beforeFlow = last.flowPhase
        // active=false → true 전환 직후 프레임: 알파가 0 근처로 떨어지지 않고 연속이다.
        t += 16L
        val firstActive = e.step(t, active = true, indicatorPeriodMs = 1600f)
        assertTrue("alpha must stay continuous on toggle: $beforeAlpha -> ${firstActive.alpha}",
            kotlin.math.abs(firstActive.alpha - beforeAlpha) < 0.08f)
        assertTrue("activeBlend rises gradually", firstActive.activeBlend > 0f && firstActive.activeBlend < 0.2f)
        // 유체 위상은 단조 증가(리셋 없음) — 16ms 동안 0.002 정도 증가
        val flowDelta = ((firstActive.flowPhase - beforeFlow) + 1f) % 1f
        assertEquals(16f / OverlayMotionPolicy.FLOW_PERIOD_MS, flowDelta, 1e-4f)
        // 잠시 후 active 상태로 alpha 범위가 올라간다.
        repeat(60) {
            t += 16L
            last = e.step(t, active = true, indicatorPeriodMs = 1600f)
        }
        assertTrue("activeBlend approaches 1", last.activeBlend > 0.8f)
        assertTrue("active alpha stays in active range", last.alpha >= OverlayMotionPolicy.ALPHA_ACTIVE_LO - 0.01f)
        // true → false 전환도 연속.
        val beforeOff = last.alpha
        t += 16L
        val firstOff = e.step(t, active = false, indicatorPeriodMs = 1600f)
        assertTrue("alpha must stay continuous when going idle", kotlin.math.abs(firstOff.alpha - beforeOff) < 0.08f)
        // 인디케이터 위상도 16ms 동안 연속 증가
        val indDelta = ((firstOff.indicatorPhase - last.indicatorPhase) + 1f) % 1f
        assertEquals(16f / 1600f, indDelta, 1e-4f)
    }

    @Test
    fun pulseDecaysExponentiallyWithoutCancellingPhase() {
        val e = ContinuousOverlayMotionEngine()
        var t = 0L
        e.step(t, active = true, indicatorPeriodMs = 900f)
        repeat(30) { t += 16L; e.step(t, active = true, indicatorPeriodMs = 900f) }
        val base = e.step(t, active = true, indicatorPeriodMs = 900f)
        e.triggerPulse(1f)
        t += 16L
        val pulsed = e.step(t, active = true, indicatorPeriodMs = 900f)
        assertTrue("pulse adds brightness", pulsed.alpha > base.alpha)
        // flowPhase·indicatorPhase 는 펄스 때문에 0으로 리셋되지 않고 계속 증가한다.
        val flowDelta = ((pulsed.flowPhase - base.flowPhase) + 1f) % 1f
        assertEquals(16f / OverlayMotionPolicy.FLOW_PERIOD_MS, flowDelta, 1e-4f)
        // 중복 펄스는 max 로 합쳐진다(감소하지 않음).
        e.triggerPulse(0.5f)
        assertTrue(e.flashLevel() >= 0.9f)
        // 260ms 상수로 지수 감쇠
        repeat(20) { t += 16L; e.step(t, active = true, indicatorPeriodMs = 900f) }
        assertTrue("flash decays", e.flashLevel() < 0.5f)
        repeat(100) { t += 16L; e.step(t, active = true, indicatorPeriodMs = 900f) }
        assertTrue("flash eventually idle", e.isFlashIdle())
    }

    @Test
    fun stepClampsLargeDtSoReturningFromScreenOffDoesNotJump() {
        val e = ContinuousOverlayMotionEngine()
        e.step(0L, active = true, indicatorPeriodMs = 1000f)
        val before = e.step(16L, active = true, indicatorPeriodMs = 1000f)
        // 화면 꺼짐 복귀로 10초 간격이 들어와도 dt 는 100ms 로 제한된다.
        val after = e.step(10_016L, active = true, indicatorPeriodMs = 1000f)
        val flowDelta = ((after.flowPhase - before.flowPhase) + 1f) % 1f
        assertTrue("flow delta clamped", flowDelta <= 100f / OverlayMotionPolicy.FLOW_PERIOD_MS + 1e-4f)
    }

    @Test
    fun motionConstantsMatchDesignedRanges() {
        assertEquals(3600f, OverlayMotionPolicy.IDLE_PERIOD_MS, 1e-3f)
        assertEquals(1050f, OverlayMotionPolicy.ACTIVE_PERIOD_MS, 1e-3f)
        assertEquals(8000f, OverlayMotionPolicy.FLOW_PERIOD_MS, 1e-3f)
        assertEquals(40L, OverlayMotionPolicy.CAPTURE_HUD_HIDE_SETTLE_MS)
        assertTrue(OverlayMotionPolicy.ALPHA_IDLE_LO < OverlayMotionPolicy.ALPHA_ACTIVE_LO)
        assertTrue(OverlayMotionPolicy.ALPHA_IDLE_HI < OverlayMotionPolicy.ALPHA_ACTIVE_HI)
        assertTrue(OverlayMotionPolicy.FRAME_MIN_INTERVAL_ACTIVE_MS < OverlayMotionPolicy.FRAME_MIN_INTERVAL_IDLE_MS)
    }
}
