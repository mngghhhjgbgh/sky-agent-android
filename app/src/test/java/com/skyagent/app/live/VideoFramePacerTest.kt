package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7 (code 45): VideoFramePacer 단위 테스트.
 *  - 1 FPS 하드 쿨다운(1100ms)이 모든 프레임 종류에 걸리는지
 *  - 화면이 바뀌면 보내고, 그대로면 키프레임(8초) 전까지 건너뛰는지
 *  - 도구 직후(fresh)는 정기 프레임보다 우선하되 쿨다운 안에서는 건너뛰는지
 *  - 재연결/세션 재개(onNewSession + FORCE) 때 같은 화면이라도 다시 보내는지
 */
class VideoFramePacerTest {

    @Test
    fun firstFrameIsAlwaysSent() {
        val p = VideoFramePacer()
        val d = p.decide(VideoFramePacer.Kind.PERIODIC, 1_000L, 11L, changed = true)
        assertTrue(d.send)
        assertEquals("first", d.reason)
    }

    @Test
    fun rateLimitsEveryKindWithinMinInterval() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        for (kind in VideoFramePacer.Kind.values()) {
            val d = p.decide(kind, 1_000L + VideoFramePacer.MIN_INTERVAL_MS - 1L, 22L, changed = true)
            assertFalse("$kind must be rate limited inside 1s", d.send)
            assertEquals("rate_limited", d.reason)
        }
        val ok = p.decide(VideoFramePacer.Kind.PERIODIC, 1_000L + VideoFramePacer.MIN_INTERVAL_MS, 22L, changed = true)
        assertTrue(ok.send)
    }

    @Test
    fun changedFrameSendsPeriodicAndUnchangedSkipsBeforeKeyframeInterval() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        val changed = p.decide(VideoFramePacer.Kind.PERIODIC, 2_500L, 22L, changed = true)
        assertTrue(changed.send)
        assertEquals("changed", changed.reason)
        p.onSent(2_500L, 22L)

        val unchanged = p.decide(VideoFramePacer.Kind.PERIODIC, 4_000L, 22L, changed = false)
        assertFalse("identical screen must not be resent before keyframe interval", unchanged.send)
        assertEquals("unchanged", unchanged.reason)
    }

    @Test
    fun sameDigestIsSkippedEvenIfChangedFlagIsSet() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        // changed=true 라도 이미 서버에 보낸 digest 와 같으면(예: 억제 중 캡처된 변경) 다시 보내지 않는다.
        val d = p.decide(VideoFramePacer.Kind.PERIODIC, 3_000L, 11L, changed = true)
        assertFalse(d.send)
    }

    @Test
    fun unchangedScreenSendsKeyframeAfterInterval() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        val d = p.decide(
            VideoFramePacer.Kind.PERIODIC,
            1_000L + VideoFramePacer.KEYFRAME_INTERVAL_MS,
            11L,
            changed = false
        )
        assertTrue("static screen must be refreshed after keyframe interval", d.send)
        assertEquals("keyframe", d.reason)
    }

    @Test
    fun freshFrameWinsOverPeriodicButHonorsRateLimit() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        val limited = p.decide(VideoFramePacer.Kind.FRESH, 1_500L, 33L, changed = true)
        assertFalse(limited.send)
        val allowed = p.decide(VideoFramePacer.Kind.FRESH, 2_200L, 33L, changed = false)
        assertTrue(allowed.send)
        assertEquals("fresh", allowed.reason)
    }

    @Test
    fun newSessionForcesSameScreenResend() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        // 키프레임 주기(8초) 전이라 같은 화면은 다시 보내지 않는다.
        assertFalse(p.decide(VideoFramePacer.Kind.PERIODIC, 5_000L, 11L, changed = false).send)
        p.onNewSession()
        assertFalse(p.hasSentFrame())
        val d = p.decide(VideoFramePacer.Kind.FORCE, 9_000L, 11L, changed = false)
        assertTrue("after reconnect the same screen must be sent again", d.send)
        assertEquals("first", d.reason)
    }

    @Test
    fun forceAfterSomeSendsReportsReconnectAndStillHonorsRateLimit() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        assertEquals("rate_limited", p.decide(VideoFramePacer.Kind.FORCE, 1_200L, 11L, changed = false).reason)
        val d = p.decide(VideoFramePacer.Kind.FORCE, 3_000L, 11L, changed = false)
        assertTrue(d.send)
        assertEquals("reconnect", d.reason)
    }

    @Test
    fun rateLimitedNewScreenIsStillSentAfterCooldownEvenWhenChangedFlagIsFalse() {
        // v1.2.8-test (code 59): rate_limited 로 전송되지 못한 새 화면 B(22)는
        // 쿨다운이 끝난 뒤 '변경 없음(changed=false)' 판정이어도 마지막 '전송된' 다이제스트(11)와
        // 다르므로 즉시 전송해야 한다(예전엔 lastFrameDigest 덜어쓰기 버그로 키프레임 8초까지 막혔다).
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        val limited = p.decide(VideoFramePacer.Kind.PERIODIC, 1_500L, 22L, changed = true)
        assertFalse(limited.send)
        assertEquals("rate_limited", limited.reason)
        // 쿨다운 후 같은 화면 B — changed=false 로 와도 전송돼야 한다.
        val sent = p.decide(VideoFramePacer.Kind.PERIODIC, 2_200L, 22L, changed = false)
        assertTrue(sent.send)
        assertEquals("changed", sent.reason)
        p.onSent(2_200L, 22L)
        assertEquals(22L, p.lastSentDigestValue())
        // 이제 정말 같은 화면 B 는 키프레임 전까지 건너뛴다.
        assertFalse(p.decide(VideoFramePacer.Kind.PERIODIC, 3_500L, 22L, changed = false).send)
    }

    @Test
    fun concurrentDecideAndOnSentStayConsistent() {
        val p = VideoFramePacer()
        val threads = (1..4).map { t ->
            Thread {
                var now = 1_000L
                repeat(500) { i ->
                    val d = 100L * t + i
                    val dec = p.decide(VideoFramePacer.Kind.PERIODIC, now, d, true)
                    if (dec.send) p.onSent(now, d)
                    p.lastSentDigestValue()
                    p.hasSentFrame()
                    now += 250L
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(p.totalSentCount() >= 1L)
        assertEquals(p.lastSentDigestValue(), p.lastSentDigestValue())
    }

    @Test
    fun onSentOnlyCountsSuccessfulSends() {
        val p = VideoFramePacer()
        assertEquals(0L, p.totalSentCount())
        p.onSent(1_000L, 11L)
        assertEquals(1L, p.totalSentCount())
        assertEquals(11L, p.lastSentDigestValue())
        assertEquals(500L, p.msSinceLastSend(1_500L))
    }

    @Test
    fun constantsMatchDocumentedOneFpsLimit() {
        assertEquals(1_100L, VideoFramePacer.MIN_INTERVAL_MS)
        assertEquals(8_000L, VideoFramePacer.KEYFRAME_INTERVAL_MS)
        assertTrue(VideoFramePacer.MIN_INTERVAL_MS >= 1_000L)
    }

    @Test
    fun adaptiveIntervalCanBeRaisedThenRestoredToBaseline() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        p.setMinIntervalMs(1_650L)
        assertEquals(1_650L, p.minIntervalMs)
        // 1100ms 뒤에는 기준 간격이면 나갔겠지만 저하 모드(1650ms)에서는 아직 제한
        assertEquals("rate_limited", p.decide(VideoFramePacer.Kind.PERIODIC, 2_100L, 22L, changed = true).reason)
        assertTrue(p.decide(VideoFramePacer.Kind.PERIODIC, 2_650L, 22L, changed = true).send)
        // 망 회복 → 기준 1100ms 로 즉시 복귀
        p.resetMinIntervalMs()
        assertEquals(VideoFramePacer.MIN_INTERVAL_MS, p.minIntervalMs)
        p.setMinIntervalMs(50L)
        assertEquals("clamped to baseline minimum", VideoFramePacer.MIN_INTERVAL_MS, p.minIntervalMs)
    }
}
