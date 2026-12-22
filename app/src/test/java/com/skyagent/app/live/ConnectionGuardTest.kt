package com.skyagent.app.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.6: WebSocket 세대(generation) 가드 단위 테스트. */
class ConnectionGuardTest {

    @Test
    fun onlyLatestGenerationIsCurrent() {
        val g = ConnectionGuard()
        val first = g.open()
        assertTrue(g.isCurrent(first))
        val second = g.open()
        assertTrue(g.isCurrent(second))
        assertFalse(g.isCurrent(first))
    }

    @Test
    fun invalidateRejectsCurrentGeneration() {
        val g = ConnectionGuard()
        val gen = g.open()
        g.invalidate()
        assertFalse(g.isCurrent(gen))
    }

    @Test
    fun reopenAfterInvalidateGetsNewGeneration() {
        val g = ConnectionGuard()
        val a = g.open()
        g.invalidate()
        val b = g.open()
        assertTrue(g.isCurrent(b))
        assertFalse(g.isCurrent(a))
        assertTrue(b > a)
    }
}
