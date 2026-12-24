package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 59): AudioTrack.write() 음수 반환 시 백오프(8ms 무한 스핀루프 방지) 테스트. */
class AudioWriteRecoveryTest {

    @Test
    fun backoffGrowsAndIsCapped() {
        assertEquals(0L, AudioWriteRecovery.backoffMs(-1))
        assertEquals(0L, AudioWriteRecovery.backoffMs(0))
        assertEquals(16L, AudioWriteRecovery.backoffMs(1))
        assertEquals(48L, AudioWriteRecovery.backoffMs(2))
        assertEquals(96L, AudioWriteRecovery.backoffMs(3))
        assertEquals(200L, AudioWriteRecovery.backoffMs(4))
        assertEquals(200L, AudioWriteRecovery.backoffMs(100))
        assertTrue(AudioWriteRecovery.backoffMs(1) > 8L)
    }
}
