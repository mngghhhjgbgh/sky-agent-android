package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.6(code 44): 마이크 복구 정책 단위 테스트. */
class AudioRecoveryPolicyTest {

    @Test
    fun recoveryDelayGrowsAndIsCapped() {
        assertEquals(80L, AudioRecoveryPolicy.recoveryDelayMs(1))
        assertEquals(160L, AudioRecoveryPolicy.recoveryDelayMs(2))
        assertEquals(400L, AudioRecoveryPolicy.recoveryDelayMs(5))
        assertEquals(600L, AudioRecoveryPolicy.recoveryDelayMs(50))
        assertEquals(80L, AudioRecoveryPolicy.recoveryDelayMs(0))
    }

    @Test
    fun zeroReadsTriggerReopenAfterThreshold() {
        assertFalse(AudioRecoveryPolicy.shouldReopenAfterZeros(0))
        assertFalse(AudioRecoveryPolicy.shouldReopenAfterZeros(AudioRecoveryPolicy.ZERO_READ_REOPEN_AFTER - 1))
        assertTrue(AudioRecoveryPolicy.shouldReopenAfterZeros(AudioRecoveryPolicy.ZERO_READ_REOPEN_AFTER))
    }

    @Test
    fun attemptsIncrementOnFailureResetOnSuccessAndGiveUp() {
        assertEquals(1, AudioRecoveryPolicy.nextAttempt(0, reopenSucceeded = false))
        assertEquals(0, AudioRecoveryPolicy.nextAttempt(3, reopenSucceeded = true))
        assertFalse(AudioRecoveryPolicy.giveUp(AudioRecoveryPolicy.MAX_RECOVERY_ATTEMPTS - 1))
        assertTrue(AudioRecoveryPolicy.giveUp(AudioRecoveryPolicy.MAX_RECOVERY_ATTEMPTS))
    }

    @Test
    fun sourceOrderStartsWithRawThenVoiceRecognitionThenMic() {
        assertEquals(listOf("UNPROCESSED", "VOICE_RECOGNITION", "MIC", "DEFAULT"), AudioRecoveryPolicy.SOURCE_ORDER)
    }
}
