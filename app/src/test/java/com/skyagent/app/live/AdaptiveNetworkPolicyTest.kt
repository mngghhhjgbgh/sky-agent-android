package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.8-test (code 53): 적응형 네트워크 모드(기준 화질 유지 + 적체 시에만 일시 저하) 테스트. */
class AdaptiveNetworkPolicyTest {

    @Test
    fun baselineIs960Jpeg70Medium1100ms() {
        val p = AdaptiveNetworkPolicy.BASELINE
        assertEquals(960, p.maxLongSide)
        assertEquals(70, p.jpegQuality)
        assertEquals(1100L, p.videoIntervalMs)
        assertEquals("MEDIA_RESOLUTION_MEDIUM", p.mediaResolution)
        val policy = AdaptiveNetworkPolicy()
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.mode)
        assertEquals(AdaptiveNetworkPolicy.BASELINE, policy.params())
        assertTrue(policy.networkLabel().contains("960px/JPEG70"))
        assertTrue(policy.networkLabel().contains("MEDIUM"))
    }

    @Test
    fun fastNetworkSamplesNeverThrottle() {
        val policy = AdaptiveNetworkPolicy()
        repeat(20) {
            assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.onSample(20_000L, 40L))
        }
        assertEquals(AdaptiveNetworkPolicy.BASELINE, policy.params())
    }

    @Test
    fun singleCongestedSampleDoesNotThrottleButTwoInARowDo() {
        val policy = AdaptiveNetworkPolicy()
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.onSample(400_000L, 900L))
        assertEquals("한 번은 아직 기준 유지", AdaptiveNetworkPolicy.BASELINE, policy.params())
        assertEquals(AdaptiveNetworkPolicy.Mode.THROTTLED, policy.onSample(400_000L, 900L))
        assertEquals(AdaptiveNetworkPolicy.THROTTLED, policy.params())
        // 픽셀 크기·MEDIA_RESOLUTION_MEDIUM 유지, 품질·간격만 낮춘다
        assertEquals(960, policy.params().maxLongSide)
        assertEquals("MEDIA_RESOLUTION_MEDIUM", policy.params().mediaResolution)
        assertTrue(policy.params().jpegQuality < 70)
        assertTrue(policy.params().videoIntervalMs > 1100L)
        assertTrue(policy.networkLabel().contains("throttled"))
    }

    @Test
    fun waitOnlyCongestionAlsoTriggersThrottle() {
        val policy = AdaptiveNetworkPolicy()
        policy.onSample(0L, 800L)
        assertEquals(AdaptiveNetworkPolicy.Mode.THROTTLED, policy.onSample(0L, 800L))
    }

    @Test
    fun recoveryRestoresBaselineAfterTwoClearSamples() {
        val policy = AdaptiveNetworkPolicy()
        policy.onSample(500_000L, 1000L)
        policy.onSample(500_000L, 1000L)
        assertEquals(AdaptiveNetworkPolicy.Mode.THROTTLED, policy.mode)
        // 한 번 맑아져도 아직 복귀 안 함
        assertEquals(AdaptiveNetworkPolicy.Mode.THROTTLED, policy.onSample(10_000L, 20L))
        // 두 번 연속 맑으면 즉시 기준값 960/70/1100/MEDIUM 복귀
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.onSample(10_000L, 20L))
        assertEquals(960, policy.params().maxLongSide)
        assertEquals(70, policy.params().jpegQuality)
        assertEquals(1100L, policy.params().videoIntervalMs)
        assertEquals("MEDIA_RESOLUTION_MEDIUM", policy.params().mediaResolution)
    }

    @Test
    fun intermittentCongestionDoesNotEnterThrottledWithoutTwoInARow() {
        val policy = AdaptiveNetworkPolicy()
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.onSample(400_000L, 0L))
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.onSample(1_000L, 10L))
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.onSample(400_000L, 0L))
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.mode)
    }

    @Test
    fun resetReturnsToBaseline() {
        val policy = AdaptiveNetworkPolicy()
        policy.onSample(1_000_000L, 2_000L)
        policy.onSample(1_000_000L, 2_000L)
        assertEquals(AdaptiveNetworkPolicy.Mode.THROTTLED, policy.mode)
        policy.reset()
        assertEquals(AdaptiveNetworkPolicy.Mode.NORMAL, policy.mode)
        assertEquals(AdaptiveNetworkPolicy.BASELINE, policy.params())
    }
}
