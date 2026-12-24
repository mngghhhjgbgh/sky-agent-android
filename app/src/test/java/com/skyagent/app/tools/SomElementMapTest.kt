package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 48): SomElementMap 단위 테스트 (Set-of-Mark 번호표 · tap_id).
 *  - 클릭·입력 가능 요소에 번호 부여, 글자 요소는 제외
 *  - 최대 배지 20개, 중심 거리 14 이내 또는 IoU 0.7 이상 중복 제거, 비활성(disabled)·화면 밖 제외
 *  - 우선순위 버킷(① 입력창·전송 → ② 상단 → ③ 본문 → ④ 하단)**선택** 후, 최종 번호는 위→아래(같은 행은 왼→오른쪽) 읽기 순서
 *  - res_id 가 SomItem 에 보존된다(tap_id 전송 버튼 판정용)
 *  - 화면 상태 키(stateKey)·리비전(som_rev) 추적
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
    fun assignsIdsByPrioritySelectionThenReadingOrder() {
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
        // 선택: 입력창 → 본문 → 하단. 번호는 읽기 순서(위→아래, 같은 행 왼→오른쪽).
        assertEquals(1, ids[3])   // (200,400)
        assertEquals(2, ids[0])   // (500,900) — 같은 행 왼쪽
        assertEquals(3, ids[1])   // (900,900) — 같은 행 오른쪽
        assertNull(ids[2])
        assertEquals(3, map.activeItems(1_000L).size)
        assertEquals("item3", map.resolve(1, 1_000L)?.label)
        assertEquals(2, map.idForElement(0))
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
        // 선택은 ①입력창·전송 → ②상단 → ③본문 → ④하단이지만, 번호는 읽기 순서로 매긴다.
        assertEquals(1, ids[0])   // top (900,100)
        assertEquals(2, ids[1])   // body (500,500)
        assertEquals(3, ids[3])   // composer row (500,760) — 왼쪽(입력창)
        assertEquals(4, ids[4])   // composer row (950,760) — 오른쪽(전송)
        assertEquals(5, ids[2])   // bottom (100,950)
        val send = map.resolve(4, 2_000L)
        assertNotNull(send)
        assertEquals("send", send?.action)
        assertEquals("row_thread_composer_button_send", send?.resId)
    }

    @Test
    fun capsBadgesAt20AndDedupesCloseCenters() {
        assertEquals(20, SomElementMap.MAX_BADGES)
        assertEquals(14, SomElementMap.DEDUPE_NORM)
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

        // 중심 거리 14(0~1000) 이내만 같은 요소로 본다 — 15 이상 떨어진 이웃 버튼은 각각 번호를 받는다.
        val m2 = SomElementMap()
        val dupIds = m2.update(
            listOf(
                input(0, 500, 500),
                input(1, 510, 508),   // dx=10, dy=8 → 중복
                input(2, 530, 530)    // dx=30, dy=30 → 별개
            ),
            10L
        )
        assertEquals(1, dupIds[0])
        assertNull(dupIds[1])
        assertEquals(2, dupIds[2])
    }

    @Test
    fun dedupesOverlappingParentChildBoxesByIou() {
        // 큰 래퍼(중심 500,500)와 안쪽 버튼(중심 475,475): 중심은 멀지만 IoU 0.77 → 같은 요소로 본다.
        val wrapper = SomElementMap.Input(
            elementIndex = 0, centerX = 500, centerY = 500,
            rectLeft = 300, rectTop = 300, rectRight = 700, rectBottom = 700, type = "button", clickable = true
        )
        val inner = SomElementMap.Input(
            elementIndex = 1, centerX = 475, centerY = 475,
            rectLeft = 300, rectTop = 300, rectRight = 650, rectBottom = 650, type = "button", clickable = true
        )
        val map = SomElementMap()
        val ids = map.update(listOf(wrapper, inner), 50L)
        assertEquals(1, ids.size)
        assertEquals(1, ids[0])
        assertNull(ids[1])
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
    fun stateKeyAndRevisionTrackSnapshots() {
        val map = SomElementMap()
        assertEquals(0L, map.revision())
        assertTrue(map.stateMatches("anything")) // 키가 없으면 항상 허용
        map.update(listOf(input(0, 500, 500)), 1_000L, stateKey = "pkg|ime=-1|focus|111")
        assertEquals(1L, map.revision())
        assertTrue(map.stateMatches("pkg|ime=-1|focus|111"))
        assertFalse(map.stateMatches("pkg|ime=1500|focus|222")) // 키보드가 올라오거나 화면이 바뀜
        map.update(listOf(input(0, 500, 500)), 1_100L, stateKey = "pkg|ime=-1|focus|222")
        assertEquals(2L, map.revision())
        map.clear()
        assertEquals("", map.stateKey())
        assertNull(map.resolve(1, 1_100L))
        assertEquals(2L, map.revision()) // clear 로 리비전은 줄지 않는다
    }

    @Test
    fun rejectsExpiredAndUnknownIds() {
        // v1.2.7-test (code 49): 기본 번호표 TTL 20초 → 10초(화면 전환 뒤 구 번호 재사용 방지).
        assertEquals(10_000L, SomElementMap.DEFAULT_TTL_MS)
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

    @Test
    fun preservesDuplicateDisambiguationMetadataOnSomItem() {
        // v1.2.7-test (code 52): zone·row_context·같은 키 순번이 tap_id 번호표에 보존된다.
        val map = SomElementMap()
        val ids = map.update(
            listOf(
                SomElementMap.Input(
                    elementIndex = 0, centerX = 900, centerY = 300, rectLeft = 820, rectTop = 280,
                    rectRight = 980, rectBottom = 320, label = "팔로우", type = "button", clickable = true,
                    resId = "row_follow", zone = "body", rowContext = "lee", sameKeyIndex = 1,
                    sameKeyCount = 2, ordinal = "#1 of 2"
                ),
                SomElementMap.Input(
                    elementIndex = 1, centerX = 900, centerY = 600, rectLeft = 820, rectTop = 580,
                    rectRight = 980, rectBottom = 620, label = "팔로우", type = "button", clickable = true,
                    resId = "row_follow", zone = "body", rowContext = "park", sameKeyIndex = 2,
                    sameKeyCount = 2, ordinal = "#2 of 2"
                )
            ),
            1_000L
        )
        val first = map.resolve(ids[0]!!, 1_000L)!!
        val second = map.resolve(ids[1]!!, 1_000L)!!
        assertEquals("body", first.zone)
        assertEquals("lee", first.rowContext)
        assertEquals("#1 of 2", first.ordinal)
        assertEquals(1, first.sameKeyIndex)
        assertEquals(2, first.sameKeyCount)
        assertEquals("park", second.rowContext)
        assertEquals("#2 of 2", second.ordinal)
        assertEquals(2, second.sameKeyCount)
    }

    // ---------------------------------------------------------------- v1.2.8-test (code 58)

    @Test
    fun matchesLiveKeepsOnlyStableBadges() {
        val map = SomElementMap()
        val ids = map.update(
            listOf(
                input(0, 500, 900, label = "보내기", resId = "send_btn"),
                input(1, 200, 300, label = "검색", resId = "search_btn")
            ),
            1_000L
        )
        val send = map.resolve(ids[0]!!, 1_000L)!!
        val search = map.resolve(ids[1]!!, 1_000L)!!
        // 중심 ±24 + 같은 res_id/라벨 → 유지
        assertTrue(SomElementMap.matchesLive(send, 510, 908, "보내기", "send_btn"))
        // 24 넘게 움직임 → 버림
        assertFalse(SomElementMap.matchesLive(send, 540, 900, "보내기", "send_btn"))
        // 같은 위치지만 다른 res_id → 버림
        assertFalse(SomElementMap.matchesLive(send, 500, 900, "보내기", "other_btn"))
        // res_id 가 비어 있으면 라벨로 비교
        assertTrue(SomElementMap.matchesLive(search, 205, 305, "검색", ""))
        assertFalse(SomElementMap.matchesLive(search, 205, 305, "설정", ""))
        // 둘 다 라벨이 비면 중심만으로 판정
        val noname = SomElementMap.Input(elementIndex = 9, centerX = 800, centerY = 800, rectLeft = 760, rectTop = 780, rectRight = 840, rectBottom = 820, label = "", type = "button", clickable = true)
        val m2 = SomElementMap()
        val id2 = m2.update(listOf(noname), 10L)[9]!!
        val item2 = m2.resolve(id2, 10L)!!
        assertTrue(SomElementMap.matchesLive(item2, 810, 805, "", ""))
        assertFalse(SomElementMap.matchesLive(item2, 810, 840, "", ""))
    }
}
