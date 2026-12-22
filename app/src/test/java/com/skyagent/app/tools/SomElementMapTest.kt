package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6 (code 47): SomElementMap 단위 테스트 (Set-of-Mark 번호표 · tap_id).
 *  - 클릭·입력 가능 요소에 1..N 번호를 우선순위 버킷 순으로 부여, 글자 요소는 제외
 *  - 최대 배지 24개, 중심 거리 3 이내 중복 제거, 비활성(disabled)·화면 밖 제외
 *  - 우선순위 버킷: ① 입력창·전송 → ② 상단 내비 → ③ 본문 → ④ 하단 라운드로빈
 *  - res_id 가 SomItem 에 보존된다(tap_id 전송 버튼 판정용)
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
        label: String = "item$index",
        action: String = "",
        resId: String = ""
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
        action = action,
        clickable = clickable,
        editable = editable,
        enabled = enabled,
        resId = resId
    )

    @Test
    fun assignsIdsByPriorityBuckets() {
        val map = SomElementMap()
        val ids = map.update(
            listOf(
                input(0, 500, 900, clickable = false, editable = true, type = "input"),   // ① 입력창
                input(1, 900, 900, clickable = true, type = "button"),                     // ④ 하단
                input(2, 200, 300, clickable = false, editable = false, type = "text"),   // 글자 → 제외
                input(3, 200, 400, clickable = true, type = "button")                     // ③ 본문
            ),
            1_000L
        )
        // ① 입력창이 1번, 그다음 라운드로빈(② 없음 → ③ 본문 → ④ 하단)으로 2·3번.
        assertEquals(1, ids[0])
        assertEquals(2, ids[3])
        assertEquals(3, ids[1])
        assertNull(ids[2])
        assertEquals(3, map.activeItems(1_000L).size)
        assertEquals("item3", map.resolve(2, 1_000L)?.label)
        assertEquals(2, map.idForElement(3))
        assertEquals(0, map.idForElement(2))
    }

    @Test
    fun spreadsBadgesAcrossTopBodyAndBottomZones() {
        val map = SomElementMap()
        val ids = map.update(
            listOf(
                input(0, 900, 100),                                        // ② 상단 뒤로/검색
                input(1, 500, 500),                                        // ③ 본문 버튼
                input(2, 100, 950),                                        // ④ 하단 탭
                input(3, 500, 760, editable = true, type = "input"),       // ① 입력창
                input(4, 950, 760, clickable = true, action = "send", resId = "row_thread_composer_button_send") // ① 전송
            ),
            2_000L
        )
        // ① 입력창 → ① 전송 → ② 상단 → ③ 본문 → ④ 하단
        assertEquals(1, ids[3])
        assertEquals(2, ids[4])
        assertEquals(3, ids[0])
        assertEquals(4, ids[1])
        assertEquals(5, ids[2])
        val send = map.resolve(2, 2_000L)
        assertNotNull(send)
        assertEquals("send", send?.action)
        assertEquals("row_thread_composer_button_send", send?.resId)
    }

    @Test
    fun capsBadgesAt24AndDedupesCloseCenters() {
        assertEquals(24, SomElementMap.MAX_BADGES)
        assertEquals(3, SomElementMap.DEDUPE_NORM)
        val map = SomElementMap()
        val inputs = ArrayList<SomElementMap.Input>()
        for (i in 0 until 40) {
            inputs.add(input(i, 100 + (i % 5) * 100, 100 + (i / 5) * 90))
        }
        val ids = map.update(inputs, 1_000L)
        assertEquals(SomElementMap.MAX_BADGES, map.activeItems(1_000L).size)
        assertEquals(SomElementMap.MAX_BADGES, ids.size)
        assertEquals(SomElementMap.MAX_BADGES, map.resolve(SomElementMap.MAX_BADGES, 1_000L)?.id)
        assertNull(map.resolve(SomElementMap.MAX_BADGES + 1, 1_000L))
        assertNull(map.resolve(0, 1_000L))

        // 중심 3 이내만 같은 요소로 본다(4 이상 떨어진 이웃 툴바 아이콘은 각각 번호를 받는다).
        val m2 = SomElementMap()
        val dupIds = m2.update(
            listOf(
                input(0, 500, 500),
                input(1, 502, 501),
                input(2, 506, 500)
            ),
            10L
        )
        assertEquals(1, dupIds[0])
        assertNull(dupIds[1])
        assertEquals(2, dupIds[2])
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
