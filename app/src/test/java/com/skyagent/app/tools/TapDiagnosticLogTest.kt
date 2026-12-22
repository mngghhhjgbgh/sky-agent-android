package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2.7-test (code 50): TapDiagnosticLog 링 버퍼 테스트. */
class TapDiagnosticLogTest {

    @Test
    fun keepsOnlyLastCapacityEntriesInOrder() {
        val log = TapDiagnosticLog(3)
        for (i in 1..5) log.add(1_000L * i, "line $i")
        assertEquals(3, log.size())
        val e = log.entries()
        assertEquals(listOf(3L, 4L, 5L), e.map { it.seq })
        assertEquals(listOf("line 3", "line 4", "line 5"), e.map { it.line })
    }

    @Test
    fun formatIncludesHeaderAndEachLineWithSeqAndTime() {
        val log = TapDiagnosticLog(10)
        log.add(0L, "tap ok (500,500)->(500,500)")
        val text = log.format("HEADER")
        assertTrue(text.startsWith("HEADER\n"))
        assertTrue(text.contains("#1 "))
        assertTrue(text.contains("tap ok (500,500)->(500,500)"))
    }

    @Test
    fun emptyLogShowsPlaceholder() {
        val log = TapDiagnosticLog()
        assertEquals("(no tap log yet)", log.format())
        assertEquals("H\n(no tap log yet)", log.format("H"))
    }

    @Test
    fun newlinesAreSanitizedAndClearEmptiesBuffer() {
        val log = TapDiagnosticLog(5)
        val e = log.add(10L, "line1\nline2\r\nline3")
        assertFalse(e.line.contains('\n'))
        assertEquals("line1 line2  line3", e.line)
        log.clear()
        assertEquals(0, log.size())
    }

    @Test
    fun defaultCapacityIsTen() {
        assertEquals(10, TapDiagnosticLog.DEFAULT_CAPACITY)
        val log = TapDiagnosticLog()
        for (i in 1..12) log.add(i.toLong(), "e$i")
        assertEquals(10, log.size())
        assertEquals("e3", log.entries().first().line)
        assertEquals("e12", log.entries().last().line)
    }
}
