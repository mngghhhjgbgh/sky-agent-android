package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 70): 하단 배지 라벨 전환 타임라인 — "글 바뀔 때 어색" 수정 계약.
 *  - 늘어날 때: 폭이 t=0부터 먼저 자라고(쿼틱 감속), 새 글자 페이드 인은 폭 진행률 94% 이후에만 시작 → 잘림 0.
 *  - 줄어들 때: 옛 글자 아웃(70ms)이 끝난 뒤 폭이 줄기 시작하고, 새 글자는 아웃 종료 시점부터 페이드 인.
 *  - 두 글자 alpha 는 서로 겹치지 않게 이어지고(아웃 끝 = 0, 인 시작 = 0, 끝 = 1), 슬라이드는 3dp 이하.
 *  - 숫자/카운터만 바뀌면 슬라이드 2dp 의 짧은 전환.
 *  - 진행 중 취소 시 현재 alpha·translation 에서 이어받아 점프가 없다.
 */
class OverlayMotionPolicyCode70Test {

    @Test
    fun growingTimelineWaitsForWidthBeforeNewTextAppears() {
        val tl = OverlayMotionPolicy.badgeLabelTimeline(growing = true, minor = false)
        assertEquals(OverlayMotionPolicy.LABEL_OUT_MS, tl.outMs)
        assertEquals(0L, tl.widthDelayMs)
        assertEquals(OverlayMotionPolicy.LABEL_GROW_MS, tl.widthMs)
        // Round 2 수정: outMs 이중 합산 제거 — 폭 준비 시각(≈61ms)부터 인 시작, 아웃 종료(70ms)와 짧게 겹치고 빈 공백 0
        val readyMs = Math.round(OverlayMotionPolicy.LABEL_GROW_MS * OverlayMotionPolicy.quarticOutReadyTime(OverlayMotionPolicy.LABEL_WIDTH_READY))
        assertTrue("inStart ${tl.inStartMs} readyMs $readyMs", tl.inStartMs >= readyMs - 1L && tl.inStartMs <= tl.outMs)
        assertTrue("overlap ${tl.outMs - tl.inStartMs}", tl.outMs - tl.inStartMs in 0L..OverlayMotionPolicy.LABEL_CROSSFADE_OVERLAP_MS)
        assertEquals(tl.inStartMs + OverlayMotionPolicy.LABEL_IN_MS, tl.totalMs)
        val start = OverlayMotionPolicy.badgeLabelFrame(0f, tl)
        assertEquals(1f, start.outAlpha, 1e-4f)
        assertEquals(0f, start.outSlideDp, 1e-4f)
        assertEquals(0f, start.inAlpha, 1e-4f)
        assertEquals(0f, start.widthProgress, 1e-4f)
        assertEquals(tl.slideDp, start.inSlideDp, 1e-4f)
        // 인 시작 시점: 폭이 이미 94% 이상 준비돼 있어야 한다
        val atInStart = OverlayMotionPolicy.badgeLabelFrame(tl.inStartMs.toFloat(), tl)
        assertTrue("width ${atInStart.widthProgress}", atInStart.widthProgress >= OverlayMotionPolicy.LABEL_WIDTH_READY - 1e-3f)
        assertEquals(0f, atInStart.inAlpha, 1e-4f)
        // 아웃 종료 시점: 옛 글자 0, 새 글자는 이미 진입 중(공백 없음), 폭은 94% 이상
        val atOutEnd = OverlayMotionPolicy.badgeLabelFrame(tl.outMs.toFloat(), tl)
        assertEquals(0f, atOutEnd.outAlpha, 1e-4f)
        assertTrue("inAlpha at outEnd ${atOutEnd.inAlpha}", atOutEnd.inAlpha > 0.05f)
        assertTrue(atOutEnd.widthProgress >= OverlayMotionPolicy.LABEL_WIDTH_READY)
        // 끝: 완전히 새 글자, 폭 100%
        val end = OverlayMotionPolicy.badgeLabelFrame(tl.totalMs.toFloat(), tl)
        assertEquals(0f, end.outAlpha, 1e-4f)
        assertEquals(1f, end.inAlpha, 1e-4f)
        assertEquals(1f, end.widthProgress, 1e-4f)
        assertEquals(0f, end.inSlideDp, 1e-4f)
        assertTrue(end.widthDone)
        assertTrue(end.inStarted)
    }

    @Test
    fun shrinkingTimelineFadesOldTextBeforeShrinking() {
        val tl = OverlayMotionPolicy.badgeLabelTimeline(growing = false, minor = false)
        assertEquals(OverlayMotionPolicy.LABEL_OUT_MS, tl.outMs)
        assertEquals(OverlayMotionPolicy.LABEL_OUT_MS, tl.widthDelayMs)
        assertEquals(OverlayMotionPolicy.LABEL_OUT_MS - OverlayMotionPolicy.LABEL_CROSSFADE_OVERLAP_MS, tl.inStartMs)
        assertEquals(tl.inStartMs + OverlayMotionPolicy.LABEL_IN_MS, tl.totalMs)
        assertEquals(0f, OverlayMotionPolicy.badgeLabelFrame(tl.inStartMs.toFloat(), tl).widthProgress, 1e-4f)
        // 아웃 중에는 폭이 그대로(옛 글자가 잘리지 않는다) + 새 글자는 아웃 종료 전에 이미 진입 시작
        assertEquals(0f, OverlayMotionPolicy.badgeLabelFrame(tl.outMs.toFloat(), tl).widthProgress, 1e-4f)
        assertTrue(OverlayMotionPolicy.badgeLabelFrame(tl.outMs.toFloat(), tl).inAlpha > 0.2f)
        val end = OverlayMotionPolicy.badgeLabelFrame(tl.totalMs.toFloat(), tl)
        assertEquals(1f, end.widthProgress, 1e-4f)
        assertEquals(1f, end.inAlpha, 1e-4f)
        assertEquals(0f, end.outAlpha, 1e-4f)
    }

    @Test
    fun noDeadGapWhereBothLabelsAreInvisible() {
        for (growing in listOf(true, false)) {
            val tl = OverlayMotionPolicy.badgeLabelTimeline(growing = growing, minor = false)
            var t = 0f
            while (t <= tl.totalMs) {
                val f = OverlayMotionPolicy.badgeLabelFrame(t, tl)
                assertTrue("dead gap growing=$growing at $t (out=${f.outAlpha}, in=${f.inAlpha})", maxOf(f.outAlpha, f.inAlpha) > 0.01f)
                t += 2f
            }
        }
    }

    @Test
    fun framesAreMonotonicAndContinuous() {
        val tl = OverlayMotionPolicy.badgeLabelTimeline(growing = true, minor = false)
        var prevOut = 1f
        var prevIn = 0f
        var prevW = 0f
        var t = 0f
        while (t <= tl.totalMs) {
            val f = OverlayMotionPolicy.badgeLabelFrame(t, tl)
            assertTrue("out monotonic at $t", f.outAlpha <= prevOut + 1e-4f)
            assertTrue("in monotonic at $t", f.inAlpha >= prevIn - 1e-4f)
            assertTrue("width monotonic at $t", f.widthProgress >= prevW - 1e-4f)
            // 아웃과 인이 동시에 진하게 겹치지 않는다
            assertFalse("overlap at $t", f.outAlpha > 0.25f && f.inAlpha > 0.25f)
            prevOut = f.outAlpha; prevIn = f.inAlpha; prevW = f.widthProgress
            t += 5f
        }
    }

    @Test
    fun retargetFromMidTransitionStartsAtGivenState() {
        val tl = OverlayMotionPolicy.badgeLabelTimeline(growing = false, minor = false)
        val f0 = OverlayMotionPolicy.badgeLabelFrame(0f, tl, outStartAlpha = 0.42f, outStartTransDp = 1.5f)
        assertEquals(0.42f, f0.outAlpha, 1e-4f)
        assertEquals(1.5f, f0.outSlideDp, 1e-4f)
        // 시작 alpha 가 낮으면 아웃은 금방 0 에 닿는다
        val mid = OverlayMotionPolicy.badgeLabelFrame(tl.outMs / 2f, tl, outStartAlpha = 0.42f, outStartTransDp = 1.5f)
        assertTrue(mid.outAlpha < 0.42f * 0.3f)
    }

    @Test
    fun minorUpdatesUseShortSlideLightTransition() {
        assertTrue(OverlayMotionPolicy.isMinorLabelUpdate("누르는 중 · 2/4", "누르는 중 · 3/4"))
        assertTrue(OverlayMotionPolicy.isMinorLabelUpdate("누르는 중", "누르는 중 · 1/4"))
        assertTrue(OverlayMotionPolicy.isMinorLabelUpdate("누르는 중 · 1/4", "누르는 중"))
        assertTrue(OverlayMotionPolicy.isMinorLabelUpdate("Tapping", "Tapping · 2/3"))
        assertFalse(OverlayMotionPolicy.isMinorLabelUpdate("연결 중", "Gemini가 사용 중"))
        assertFalse(OverlayMotionPolicy.isMinorLabelUpdate("누르는 중 · 1/4", "입력하는 중 · 2/4"))
        assertFalse(OverlayMotionPolicy.isMinorLabelUpdate("", "2/4"))
        val tl = OverlayMotionPolicy.badgeLabelTimeline(growing = true, minor = true)
        assertEquals(OverlayMotionPolicy.LABEL_MINOR_SLIDE_DP, tl.slideDp, 1e-4f)
        assertTrue(tl.totalMs <= 120L)
        assertTrue(tl.inStartMs < tl.outMs)
    }

    @Test
    fun quarticReadyTimeIsEarlyEnoughForQuarticOut() {
        val frac = OverlayMotionPolicy.quarticOutReadyTime(OverlayMotionPolicy.LABEL_WIDTH_READY)
        assertTrue("frac $frac", frac in 0.2f..0.6f)
        assertEquals(OverlayMotionPolicy.LABEL_WIDTH_READY, OverlayMotionPolicy.quarticOut(frac), 2e-3f)
        assertEquals(0f, OverlayMotionPolicy.quarticOut(0f), 1e-5f)
        assertEquals(1f, OverlayMotionPolicy.quarticOut(1f), 1e-5f)
        assertEquals(0f, OverlayMotionPolicy.cubicOut(0f), 1e-5f)
        assertEquals(1f, OverlayMotionPolicy.cubicOut(1f), 1e-5f)
    }
}
