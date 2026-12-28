package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 75): "또 화면을 실시간으로 인식안하는거같고" — 화면 프레임 재전송·백로그 게이트 회귀 테스트.
 *
 * 원인(코드 74):
 *  - 페이서 1 FPS 하드 쿨다운(1100ms)에 걸린 프레임을 버리고 재전송 예약이 없었다(창 캡처 틱 1100ms 와 격자 충돌).
 *  - 256KB 고정 백로그 게이트 < 576×1280 JPEG80 base64(107~333KB) → 정상망에서도 자가 드롭.
 *  - AdaptiveNetworkPolicy enterBacklogBytes 300_000 → 단발 큰 프레임 1장으로 THROTTLED.
 *
 * 수정(Gemini Round 1):
 *  - VideoFramePacer.Decision.retryAfterMs = 남은 쿨다운 + 30ms 마진.
 *  - PendingVideoFrame 슬롯(TTL 1800ms · rate_limited 1회 · socket 250ms×2 · FORCE 우선순위 유지).
 *  - GeminiLiveClient.maxVideoBacklogLimit = min(900KB, max(512KB, payload*2 + 128KB)).
 */
class VideoResendCode75Test {

    // ── VideoFramePacer.retryAfterMs ────────────────────────────────────────────

    @Test
    fun rateLimitedDecisionCarriesRetryAfterWithMargin() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        // 1100-150 = 950ms 경과 → 남은 150ms + 마진 30ms = 180ms
        val d = p.decide(VideoFramePacer.Kind.PERIODIC, 1_000L + VideoFramePacer.MIN_INTERVAL_MS - 150L, 22L, true)
        assertFalse(d.send)
        assertEquals("rate_limited", d.reason)
        assertEquals(150L + VideoFramePacer.RETRY_MARGIN_MS, d.retryAfterMs)
        assertEquals(30L, VideoFramePacer.RETRY_MARGIN_MS)
    }

    @Test
    fun forceFrameIsAlsoRateLimitedButGetsRetryDelay() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        val d = p.decide(VideoFramePacer.Kind.FORCE, 1_500L, 33L, true)
        assertFalse("FORCE 도 1 FPS 하드 쿨다운은 지킨다", d.send)
        assertEquals("rate_limited", d.reason)
        assertEquals(VideoFramePacer.MIN_INTERVAL_MS - 500L + VideoFramePacer.RETRY_MARGIN_MS, d.retryAfterMs)
        // 쿨다운이 지나면 FORCE 는 같은 digest 여도 반드시 나간다(재연결 직후 화면 보장).
        val ok = p.decide(VideoFramePacer.Kind.FORCE, 1_000L + VideoFramePacer.MIN_INTERVAL_MS + 30L, 11L, false)
        assertTrue(ok.send)
        assertEquals(0L, ok.retryAfterMs)
    }

    @Test
    fun unchangedDecisionHasNoRetry() {
        val p = VideoFramePacer()
        p.onSent(1_000L, 11L)
        val d = p.decide(VideoFramePacer.Kind.PERIODIC, 1_000L + VideoFramePacer.MIN_INTERVAL_MS + 100L, 11L, false)
        assertFalse(d.send)
        assertEquals("unchanged", d.reason)
        assertEquals(0L, d.retryAfterMs)
    }

    @Test
    fun nonRateLimitedSendDecisionsHaveZeroRetry() {
        val p = VideoFramePacer()
        val first = p.decide(VideoFramePacer.Kind.PERIODIC, 10L, 5L, true)
        assertTrue(first.send)
        assertEquals("first", first.reason)
        assertEquals(0L, first.retryAfterMs)
    }

    // ── PendingVideoFrame 슬롯 ─────────────────────────────────────────────────

    @Test
    fun slotHoldsLatestFrameAndExpiresAfterTtl() {
        val slot = PendingVideoFrame()
        assertEquals(1_800L, PendingVideoFrame.TTL_MS)
        slot.offer(byteArrayOf(1, 2, 3), 576, 1280, 100L, false, 10_000L)
        val f = slot.peek(10_000L + 1_799L)
        assertNotNull(f)
        assertEquals(100L, f!!.digest)
        // TTL 1800ms 초과 → 폐기(null)
        assertNull(slot.peek(10_000L + 1_801L))
        assertFalse(slot.hasPending())
    }

    @Test
    fun newDigestReplacesSlotAndResetsRetryCounters() {
        val slot = PendingVideoFrame()
        slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 10_000L)
        assertTrue(slot.canRetryRateLimited()) // 100L: rateRetries 0→1
        assertFalse("rate_limited 은 같은 프레임 1회만 재예약", slot.canRetryRateLimited()) // 1→max → clear
        assertFalse(slot.hasPending())

        // 새 프레임은 새 카운터·새 보관 시각
        val f2 = slot.offer(byteArrayOf(2), 576, 1280, 200L, false, 12_000L)
        assertEquals(0, f2.rateRetries)
        assertEquals(12_000L, f2.queuedAtMs)
        assertTrue(slot.canRetryRateLimited())
    }

    @Test
    fun sameDigestKeepsOriginalQueuedTimeAndCounters() {
        val slot = PendingVideoFrame()
        slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 10_000L)
        val again = slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 10_400L)
        assertEquals("정적 화면이 TTL 을 무한 연장하지 않는다", 10_000L, again.queuedAtMs)
        // 11_800ms 경과 → TTL 만료
        assertNull(slot.peek(10_000L + 1_801L))
    }

    @Test
    fun forceFlagIsPreservedWhenMerged() {
        val slot = PendingVideoFrame()
        slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 10_000L)
        val forced = slot.offer(byteArrayOf(1), 576, 1280, 100L, true, 10_300L)
        assertTrue("FORCE 우선순위 보존", forced.force)
        assertEquals("FORCE 는 보관 시각을 새로 잡는다", 10_300L, forced.queuedAtMs)
        assertEquals(0, forced.rateRetries)
        // Gemini Round 2 P0(스티키 FORCE): FORCE 보관 뒤 같은 화면의 정기 프레임이 와도
        //  force 우선순위는 유지되고, queuedAtMs·재시도 카운터는 절대 리셋되지 않는다(TTL·재시도 상한 무력화 방지).
        assertTrue(slot.canRetrySocket()) // socketRetries 0→1
        val afterPeriodic = slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 10_900L)
        assertTrue("FORCE flag survives later periodic capture of the same screen", afterPeriodic.force)
        assertEquals("sticky FORCE keeps original queuedAtMs", 10_300L, afterPeriodic.queuedAtMs)
        assertEquals("sticky FORCE keeps socketRetries", 1, afterPeriodic.socketRetries)
        assertNull("TTL 은 원래 보관 시각 기준 — 10_300+1_801 에 만료", slot.peek(10_300L + 1_801L))
        // 들어오는 쪽이 FORCE 이면 새로 잡는다.
        slot.offer(byteArrayOf(2), 576, 1280, 200L, false, 12_000L)
        slot.canRetrySocket()
        val incomingForce = slot.offer(byteArrayOf(2), 576, 1280, 200L, true, 12_300L)
        assertEquals(12_300L, incomingForce.queuedAtMs)
        assertEquals(0, incomingForce.socketRetries)
        slot.clear()
        assertFalse(slot.hasPending())
    }

    @Test
    fun socketRetryIsCappedAtTwoAttemptsEvery250ms() {
        val slot = PendingVideoFrame()
        assertEquals(250L, PendingVideoFrame.SOCKET_RETRY_DELAY_MS)
        assertEquals(2, PendingVideoFrame.MAX_SOCKET_RETRIES)
        slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 10_000L)
        assertEquals(250L, slot.socketRetryDelay())
        assertTrue(slot.canRetrySocket()) // 0→1
        assertTrue(slot.canRetrySocket()) // 1→2
        assertFalse("세 번째 실패는 버린다", slot.canRetrySocket())
        assertFalse(slot.hasPending())
    }

    @Test
    fun seqAdvancesOnOfferAndClear() {
        val slot = PendingVideoFrame()
        val s0 = slot.seq()
        slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 1_000L)
        assertTrue(slot.seq() > s0)
        val s1 = slot.seq()
        slot.clear()
        assertTrue(slot.seq() > s1)
        val s2 = slot.seq()
        slot.clear()
        assertEquals("이미 빈 슬롯 clear 는 seq 를 올리지 않는다", s2, slot.seq())
    }

    @Test
    fun clearIfSeqOnlyClearsWhenGenerationMatches() {
        val slot = PendingVideoFrame()
        assertFalse("빈 슬롯은 false", slot.clearIfSeq(slot.seq()))
        slot.offer(byteArrayOf(1), 576, 1280, 100L, false, 10_000L)
        val oldSeq = slot.seq()
        // 같은 seq 는 비운다
        assertTrue(slot.clearIfSeq(oldSeq))
        assertFalse(slot.hasPending())
        // 전송 도중 새 프레임이 들어와 seq 가 바뀌면(ABA) 낡은 seq 로는 지워지지 않는다
        slot.offer(byteArrayOf(2), 576, 1280, 200L, false, 11_000L)
        val seqAtSendStart = slot.seq()
        slot.offer(byteArrayOf(3), 576, 1280, 300L, true, 11_200L) // 새 FORCE
        assertFalse("stale seq must not wipe newer frame", slot.clearIfSeq(seqAtSendStart))
        assertEquals(300L, slot.peek(11_200L)!!.digest)
        assertTrue(slot.clearIfSeq(slot.seq()))
        assertFalse(slot.hasPending())
    }

    // ── GeminiLiveClient 백로그 게이트 ─────────────────────────────────────────

    @Test
    fun singleLargeFrameIsNoLongerSelfDropped() {
        // 576×1280 JPEG80 base64 한 장 ~333KB
        val payload = 333_000L
        val limit = GeminiLiveClient.maxVideoBacklogLimit(payload)
        assertEquals(payload * 2 + GeminiLiveClient.VIDEO_BACKLOG_HEADROOM_BYTES, limit) // 794_000
        // 빈 큐 + 333KB → 통과 (예전 256KB 고정 게이트에서는 불가능)
        assertTrue(0L + payload <= limit)
        // 직전 1장이 아직 나가는 중(queue 300KB) + 새 333KB = 633KB ≤ 794KB → 통과
        assertTrue(300_000L + payload <= limit)
        // 2장 적체(queue 500KB) + 333KB = 833KB > 794KB → 거절
        assertFalse(500_000L + payload <= limit)
    }

    @Test
    fun backlogLimitFloor512KbAndHardCap900Kb() {
        assertEquals(512L * 1024L, GeminiLiveClient.MAX_WS_BACKLOG_BYTES)
        assertEquals(900_000L, GeminiLiveClient.MAX_VIDEO_BACKLOG_HARD_CAP_BYTES)
        // 작은 payload → 바닥 512KB
        assertEquals(524_288L, GeminiLiveClient.maxVideoBacklogLimit(100_000L))
        assertEquals(524_288L, GeminiLiveClient.maxVideoBacklogLimit(0L))
        // 큰 payload → 하드 캡 900KB (OkHttp 16MB 의 ≈5.6% — 느린 망 음성 HoL 보호)
        assertEquals(900_000L, GeminiLiveClient.maxVideoBacklogLimit(500_000L))
        // 900KB 초과 적체는 언제나 거절
        assertFalse(800_000L + 100_001L <= GeminiLiveClient.maxVideoBacklogLimit(100_000L))
    }

    // ── AdaptiveNetworkPolicy 임계값 ────────────────────────────────────────────

    @Test
    fun singleLargeFrameSpikeDoesNotEnterThrottled() {
        val p = AdaptiveNetworkPolicy()
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, p.onSample(350_000L, 50L))
        assertEquals("400KB 이하는 적체로 보지 않는다", AdaptiveNetworkPolicy.Mode.NORMAL, p.onSample(400_000L, 50L))
        assertEquals("연속 두 번도 400KB 는 기준 유지", AdaptiveNetworkPolicy.Mode.NORMAL, p.onSample(400_000L, 50L))
        assertEquals(AdaptiveNetworkPolicy.BASELINE, p.params())
    }

    @Test
    fun twoConsecutiveSamplesOver600KbEnterThrottled() {
        val p = AdaptiveNetworkPolicy()
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, p.onSample(620_000L, 50L))
        assertEquals(AdaptiveNetworkPolicy.Mode.THROTTLED, p.onSample(620_000L, 50L))
        assertEquals(AdaptiveNetworkPolicy.THROTTLED, p.params())
    }
}
