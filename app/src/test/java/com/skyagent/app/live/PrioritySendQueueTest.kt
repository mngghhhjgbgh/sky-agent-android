package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 53): 오디오 우선·최신 비디오 1장 우선순위 송신 큐 테스트. */
class PrioritySendQueueTest {

    @Test
    fun audioIsAlwaysDequeuedBeforeVideo() {
        val q = PrioritySendQueue(nowMs = { 1000L })
        assertTrue(q.offerVideo("V1"))
        assertTrue(q.offerAudio("A1"))
        assertTrue(q.offerAudio("A2"))
        assertEquals("A1", q.take()?.payload)
        assertEquals("A2", q.take()?.payload)
        assertEquals("V1", q.take()?.payload)
        assertNull(q.poll())
    }

    @Test
    fun onlyLatestVideoFrameSurvives() {
        val q = PrioritySendQueue(nowMs = { 1000L })
        assertTrue(q.offerVideo("V1"))
        assertTrue(q.offerVideo("V2"))
        assertTrue(q.offerVideo("V3"))
        assertEquals(2L, q.droppedVideoFrames)
        assertEquals("V3", q.take()?.payload)
        assertNull(q.poll())
    }

    @Test
    fun videoReplacedWhileAudioKeepsFlow() {
        val q = PrioritySendQueue(nowMs = { 1000L })
        q.offerVideo("V1")
        q.offerAudio("A1")
        q.offerVideo("V2") // still latest-only replacement
        assertEquals(1L, q.droppedVideoFrames)
        assertEquals("A1", q.take()?.payload)
        assertEquals("V2", q.take()?.payload)
    }

    @Test
    fun audioQueueIsBoundedAndDropsOldest() {
        val q = PrioritySendQueue(maxAudioQueue = 3, nowMs = { 500L })
        q.offerAudio("A1")
        q.offerAudio("A2")
        q.offerAudio("A3")
        q.offerAudio("A4")
        assertEquals(1L, q.droppedAudioFrames)
        assertEquals(3, q.pendingAudioCount())
        assertEquals("A2", q.take()?.payload)
        assertEquals("A3", q.take()?.payload)
        assertEquals("A4", q.take()?.payload)
    }

    @Test
    fun videoWaitTimeIsMeasuredFromEnqueueToDequeue() {
        var now = 1000L
        val q = PrioritySendQueue(nowMs = { now })
        q.offerVideo("V1")
        now = 1900L
        val e = q.take()
        assertEquals("V1", e?.payload)
        assertEquals(900L, q.lastVideoWaitMs)
    }

    @Test
    fun pendingBytesCountsAudioAndVideo() {
        val q = PrioritySendQueue(nowMs = { 0L })
        q.offerAudio("12345")
        q.offerVideo("1234567890")
        assertEquals(15L, q.pendingBytes())
    }

    @Test
    fun closeReturnsNullAndRejectsNewItems() {
        val q = PrioritySendQueue(nowMs = { 0L })
        q.offerAudio("A1")
        q.close()
        assertTrue(q.isClosed())
        assertNull(q.take())
        assertNull(q.poll())
        assertFalse(q.offerAudio("A2"))
        assertFalse(q.offerVideo("V2"))
    }

    @Test
    fun emptyPayloadsAreRejected() {
        val q = PrioritySendQueue(nowMs = { 0L })
        assertFalse(q.offerAudio(""))
        assertFalse(q.offerVideo(""))
    }
}
