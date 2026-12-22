package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7 (code 45): ScreenSettlePolicy 단위 테스트.
 *  - 도구별 최소/최대 대기 규격
 *  - revision 이 연속 STABLE_CHECKS 회 그대로일 때만(그리고 최소 대기 뒤에만) '자리 잡음' 판정
 */
class ScreenSettlePolicyTest {

    @Test
    fun specsCoverMainTools() {
        val open = ScreenSettlePolicy.specFor("open_app")
        assertEquals(500L, open.minMs)
        assertEquals(2000L, open.maxMs)

        val tap = ScreenSettlePolicy.specFor("tap")
        assertEquals(250L, tap.minMs)
        assertEquals(1200L, tap.maxMs)

        val swipe = ScreenSettlePolicy.specFor("swipe")
        assertEquals(900L, swipe.maxMs)

        val typeOnly = ScreenSettlePolicy.specFor("input_text", submit = false)
        val submit = ScreenSettlePolicy.specFor("input_text", submit = true)
        assertEquals(250L, typeOnly.minMs)
        assertEquals(900L, typeOnly.maxMs)
        assertEquals(350L, submit.minMs)
        assertEquals(1500L, submit.maxMs)

        val draw = ScreenSettlePolicy.specFor("draw_path")
        assertEquals(120L, draw.minMs)
        assertEquals(600L, draw.maxMs)

        val wait = ScreenSettlePolicy.specFor("wait", waitMs = 1234L)
        assertEquals(1234L, wait.minMs)
        assertEquals(1234L, wait.maxMs)
        assertEquals(0L, wait.pollMs)
        assertEquals(0, wait.stableChecks)

        assertFalse(ScreenSettlePolicy.specFor("get_ui_tree").enabled)
        assertFalse(ScreenSettlePolicy.specFor("highlight_screen").enabled)
        assertEquals("type_text alias", 1500L, ScreenSettlePolicy.specFor("type_text", submit = true).maxMs)
    }

    @Test
    fun waitSpecIsAlwaysSettledAfterDelay() {
        val wait = ScreenSettlePolicy.specFor("wait", waitMs = 500L)
        // pollMs/stableChecks 가 0인 wait 는 호출자가 delay(max) 만 하고 끝낸다.
        assertTrue(ScreenSettlePolicy.isSettled(wait, 0L, emptyList()))
    }

    @Test
    fun notSettledBeforeMinWait() {
        val spec = ScreenSettlePolicy.specFor("tap")
        assertFalse(ScreenSettlePolicy.isSettled(spec, 100L, listOf(5L, 5L)))
    }

    @Test
    fun notSettledWithoutEnoughSamples() {
        val spec = ScreenSettlePolicy.specFor("tap")
        assertFalse(ScreenSettlePolicy.isSettled(spec, 400L, listOf(5L)))
        assertFalse(ScreenSettlePolicy.isSettled(spec, 400L, emptyList()))
    }

    @Test
    fun settledWhenLastSamplesAreStable() {
        val spec = ScreenSettlePolicy.specFor("tap")
        // 중간에 화면이 바뀌었어도 마지막 2회가 같으면 자리 잡은 것.
        assertTrue(ScreenSettlePolicy.isSettled(spec, 550L, listOf(4L, 5L, 5L)))
        assertFalse(ScreenSettlePolicy.isSettled(spec, 550L, listOf(4L, 5L, 6L)))
    }
}
