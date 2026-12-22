package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7: AudioPlayer.isActive() 영구 잠금 회귀 방지 테스트.
 *
 * v1.2.6 까지는 `playbackHeadPosition < writtenFrames` 를 봤기 때문에 삼성 One UI 등에서
 * head position 이 멈추면 isActive() 가 영원히 true 로 굳어 마이크가 통째로 차단됐다.
 * 이제는 playbackEndAtMs(상한 MAX_TAIL_MS) + HARDWARE_TAIL_MS 의 유한한 시간 창만 본다.
 */
class PlaybackTailTrackerTest {

    @Test
    fun activeWindowEndsAfterPlaybackEndPlusHardwareTail() {
        val tracker = PlaybackTailTracker()
        val now = 10_000L
        // 960 bytes = 480 frames = 20 ms @ 24kHz
        tracker.onBytesWritten(960, now)
        assertEquals(20L, tracker.playbackEndAtMs - now)
        assertTrue(tracker.isActive(now, speaking = false, queueNotEmpty = false))
        assertTrue(
            tracker.isActive(now + 20L + AudioPlayer.HARDWARE_TAIL_MS - 1L, false, false)
        )
        // playbackHeadPosition 이 멈춰 있어도(트래커는 head position 을 보지 않는다) 창이 끝나면 반드시 false
        assertFalse(
            tracker.isActive(now + 20L + AudioPlayer.HARDWARE_TAIL_MS, false, false)
        )
    }

    @Test
    fun stuckPlaybackHeadCannotLockActiveForever() {
        val tracker = PlaybackTailTracker()
        val now = 5_000L
        // 비정상적으로 계속 써 넣어도 창은 now + MAX_TAIL_MS 를 넘지 않는다
        repeat(200) { tracker.onBytesWritten(4096, now) }
        assertEquals(now + AudioPlayer.MAX_TAIL_MS, tracker.playbackEndAtMs)
        assertTrue(
            tracker.isActive(
                now + AudioPlayer.MAX_TAIL_MS + AudioPlayer.HARDWARE_TAIL_MS - 1L,
                false,
                false
            )
        )
        assertFalse(
            tracker.isActive(
                now + AudioPlayer.MAX_TAIL_MS + AudioPlayer.HARDWARE_TAIL_MS,
                false,
                false
            )
        )
        // 훨씬 뒤에 다시 계속 써 넣어도 새 now 기준 MAX_TAIL_MS 상한이 지켜진다
        val later = 100_000L
        repeat(200) { tracker.onBytesWritten(4096, later) }
        assertEquals(later + AudioPlayer.MAX_TAIL_MS, tracker.playbackEndAtMs)
        assertFalse(
            tracker.isActive(
                later + AudioPlayer.MAX_TAIL_MS + AudioPlayer.HARDWARE_TAIL_MS,
                false,
                false
            )
        )
    }

    @Test
    fun speakingOrQueuedAudioKeepsActiveRegardlessOfClock() {
        val tracker = PlaybackTailTracker()
        assertFalse(tracker.isActive(100L, speaking = false, queueNotEmpty = false))
        assertTrue(tracker.isActive(100_000L, speaking = true, queueNotEmpty = false))
        assertTrue(tracker.isActive(100_000L, speaking = false, queueNotEmpty = true))
        assertEquals(0L, tracker.playbackEndAtMs)
    }

    @Test
    fun resetClearsPlaybackWindow() {
        val tracker = PlaybackTailTracker()
        tracker.onBytesWritten(4_800, 1_000L)
        assertTrue(tracker.isActive(1_000L, false, false))
        tracker.reset()
        assertEquals(0L, tracker.playbackEndAtMs)
        assertEquals(0L, tracker.writtenFrames)
        assertFalse(tracker.isActive(1_000L, false, false))
    }

    @Test
    fun hardwareTailIsAddedOnceNotCompoundedPerWrite() {
        val tracker = PlaybackTailTracker()
        tracker.onBytesWritten(960, 2_000L) // 20 ms
        tracker.onBytesWritten(960, 2_000L) // +20 ms = 40 ms
        assertEquals(2_040L, tracker.playbackEndAtMs)
        assertTrue(tracker.isActive(2_159L, false, false))
        assertFalse(tracker.isActive(2_160L, false, false))
    }
}
