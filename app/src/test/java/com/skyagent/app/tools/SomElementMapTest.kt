package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8 (code 46): SomElementMap 단위 테스트 (Set-of-Mark 번호표 · tap_id).
 *  - 클릭·입력 가능 요소에 1..N 번호를 순서대로 부여, 글자 요소는 제외
 *  - 최대 배지 수 제한, 같은 중심 중복 제거, 비활성(disabled)·화면 밖 제외
 *  - 만료(ttl)된 id·없는 id 는 null → ToolExecutor 가 ok=false, executed_now=false 로 응답
 */
class SomElementMapTest {

    private fun input(
        index: Int,
        cx: Int,
        cy: Int,
        clickable: Boolean = true,
        editable: Boolean = false,
        type: String = "button",
        enabled: Boolean = true,
        label: String = "item$index"
    ) = SomElementMap.Input(
        elementIndex = index,
        centerX = cx,
        centerY = cy,
        rectLeft = (cx - 40).coerceAtLeast(0),
        rectTop = (cy - 15).coerceAtLeast(0),
        rectRight = (cx + 40).coerceAtMost(1000),
        rectBottom = (cy + 15).coerceAtMost(1000),
        label = label,
        type = type,
        action = "",
        clickable = clickable,
        editable = editable,
        enabled = enabled
    )

    @Test
    fun assignsIdsToInteractiveElementsInOrder() {
        val map = SomElementMap()
        val ids = map.update(
            listOf(
                input(0, 500, 900, clickable = false, editable = true, type = "input"),
                input(1, 900, 900, clickable = true, type = "button"),
                input(2, 200, 300, clickable = false, editable = false, type = "text"),
                input(3, 200, 400, clickable = true, type = "button")
            ),
            1_000L
        )
        assertEquals(1, ids[0])
        assertEquals(2, ids[1])
        assertNull(ids[2])
        assertEquals(3, ids[3])
        assertEquals(3, map.activeItems(1_000L).size)
        assertEquals("item1", map.resolve(2, 1_000L)?.label)
        assertEquals(2, map.idForElement(1))
        assertEquals(0, map.idForElement(2))
    }

    @Test
    fun capsBadgesAndDedupesSameCenter() {
        val map = SomElementMap()
        val inputs = ArrayList<SomElementMap.Input>()
        for (i in 0 until 20) {
            inputs.add(input(i, 100 + (i % 5) * 100, 200 + (i / 5) * 100))
        }
        // 같은 중심(101,201)은 100,200 과 8 이내 → 중복 제거
        inputs.add(input(20, 101, 201))
        val ids = map.update(inputs, 1_000L)
        assertEquals(SomElementMap.MAX_BADGES, map.activeItems(1_000L).size)
        assertEquals(SomElementMap.MAX_BADGES, ids.size)
        assertNull(ids[20])
        assertNull(map.resolve(0, 1_000L))
        assertEquals(SomElementMap.MAX_BADGES, map.resolve(SomElementMap.MAX_BADGES, 1_000L)?.id)
        assertNull(map.resolve(SomElementMap.MAX_BADGES + 1, 1_000L))
    }

    @Test
    fun skipsDisabledAndOffScreenElements() {
        val map = SomElementMap()
        val ids = map.update(
            listOf(
                input(0, 500, 500, enabled = false),
                input(1, 1200, 500),
                input(2, 500, 600, clickable = true)
            ),
            2_000L
        )
        assertNull(ids[0])
        assertNull(ids[1])
        assertEquals(1, ids[2])
        assertEquals(1, map.activeItems(2_000L).size)
    }

    @Test
    fun rejectsExpiredAndUnknownIds() {
        val map = SomElementMap(ttlMs = 5_000L)
        map.update(listOf(input(0, 500, 500)), 10_000L)
        assertEquals(1, map.resolve(1, 10_000L)?.id)
        assertEquals(1, map.resolve(1, 15_000L)?.id)
        assertNull(map.resolve(1, 15_001L))
        assertTrue(map.activeItems(15_001L).isEmpty())
        assertNull(map.resolve(0, 10_000L))
        assertNull(map.resolve(-3, 10_000L))
        assertNull(map.resolve(2, 10_000L))
    }

    @Test
    fun emptyUpdateClearsPreviousBadges() {
        val map = SomElementMap()
        map.update(listOf(input(0, 500, 500)), 1_000L)
        assertEquals(1, map.resolve(1, 1_000L)?.id)
        map.update(emptyList(), 1_100L)
        assertNull(map.resolve(1, 1_100L))
        assertTrue(map.activeItems(1_100L).isEmpty())
        map.update(listOf(input(0, 500, 500)), 1_200L)
        map.clear()
        assertNull(map.resolve(1, 1_200L))
    }
}
