package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 49): TapTargetSnap 단위 테스트.
 *  - 직접 tap(x, y) 미세 스냅: 안쪽 요소 우선 · 빈 여백→작은 버튼 1개만 스냅 · 모호하면 안 함 · 넓은 행 제외 · 키보드 제외
 *  - tap_id 라이브 이동 검사: res_id → 라벨 → 근접 매칭, 18 norm 초과 이동·사라짐은 거부
 *  - 진단 1줄 형식
 */
class TapTargetSnapTest {

    private val w = 1080
    private val h = 2400

    private fun cand(
        label: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        resId: String = "",
        clickable: Boolean = true,
        editable: Boolean = false,
        enabled: Boolean = true
    ) = TapTargetSnap.Candidate(
        label = label, resId = resId, left = left, top = top, right = right, bottom = bottom,
        clickable = clickable, editable = editable, enabled = enabled
    )

    private val send = cand("보내기", 960, 2200, 1060, 2300, resId = "composer_send")
    private val back = cand("뒤로", 0, 120, 110, 230, resId = "nav_back")
    private val listRow = cand("첫 번째 대화", 0, 600, 1080, 780, resId = "thread_row")

    @Test
    fun insideClickableReportsInnermostAndDoesNotSnap() {
        // 부모 행(넓음) 안에 작은 아이콘 버튼이 겹쳐 있으면 가장 작은 안쪽 요소를 대상으로 보고만 한다.
        val parent = cand("대화 행", 100, 1000, 900, 1200)
        val child = cand("좋아요", 780, 1040, 880, 1140)
        val res = TapTargetSnap.resolve(listOf(parent, child), 500f, 1090f, w, h)
        assertFalse(res.snapped)
        assertEquals("inside", res.reason)
        assertEquals("대화 행", res.target?.label)
        assertEquals(500f, res.x, 0.01f)
        assertEquals(1090f, res.y, 0.01f)
        val inner = TapTargetSnap.resolve(listOf(parent, child), 820f, 1090f, w, h)
        assertEquals("좋아요", inner.target?.label)
        assertFalse(inner.snapped)
    }

    @Test
    fun nearbySmallButtonSnapsToCenter() {
        // 버튼(top 2200) 바로 위 18px 빈 여백 → 버튼 중심(1010, 2250)으로 미세 스냅.
        // FHD+ 1080×2400 스냅 허용 거리 = 짧은 변×0.025 = 27px, 최대 이동 = ×0.09 = 97.2px.
        assertEquals(27f, TapTargetSnap.tolerancePx(w, h), 0.01f)
        assertEquals(97.2f, TapTargetSnap.maxShiftPx(w, h), 0.01f)
        assertEquals(36f, TapTargetSnap.tolerancePx(1440, 3200), 0.01f)
        assertEquals(18f, TapTargetSnap.tolerancePx(720, 1600), 0.01f)
        val res = TapTargetSnap.resolve(listOf(send, back, listRow), 1000f, 2182f, w, h)
        assertTrue(res.snapped)
        assertEquals("snapped", res.reason)
        assertEquals(1010f, res.x, 0.01f)
        assertEquals(2250f, res.y, 0.01f)
        assertEquals("composer_send", res.target?.resId)
        assertTrue(res.shiftPx <= TapTargetSnap.maxShiftPx(w, h))
    }

    @Test
    fun navBarAreaIsNeverSnapped() {
        // 하단 내비게이션 바 위 경계(예: 2320) 아래 탭은 시스템 버튼이므로 버튼이 가까워도 스냅하지 않는다.
        val res = TapTargetSnap.resolve(listOf(send), 1000f, 2182f, w, h, navBarTopPx = 2180)
        assertFalse(res.snapped)
        assertEquals("nav", res.reason)
        assertNull(res.target)
    }

    @Test
    fun ambiguousNeighborsDoNotSnap() {
        // 두 아이콘 사이 6px 틈: 양쪽 모두 허용 거리(27px) 안 → 모호하므로 스냅하지 않는다.
        val a = cand("좋아요", 700, 1500, 790, 1590)
        val b = cand("댓글", 802, 1500, 892, 1590)
        val res = TapTargetSnap.resolve(listOf(a, b), 796f, 1545f, w, h)
        assertFalse(res.snapped)
        assertEquals("ambiguous", res.reason)
        assertEquals(796f, res.x, 0.01f)
        assertEquals(1545f, res.y, 0.01f)
    }

    @Test
    fun largeRowIsNotSnapped() {
        // 넓은 리스트 행(top 600) 위 15px는 스냅 대상 크기(짧은 변×0.20=216px)를 넘으므로 스냅하지 않는다.
        assertFalse(TapTargetSnap.isSnapEligible(listRow, w, h))
        val res = TapTargetSnap.resolve(listOf(listRow), 500f, 585f, w, h)
        assertFalse(res.snapped)
        assertEquals("blank", res.reason)
        // 보고용으로 가장 가까운 요소는 알려 준다.
        assertEquals("thread_row", res.target?.resId)
    }

    @Test
    fun keyboardAreaIsNeverSnapped() {
        // 버튼이 키보드 경계 위에 있더라도, 탭이 키보드 영역(y >= imeTop)이면 절대 스냅하지 않는다.
        val res = TapTargetSnap.resolve(listOf(send), 1000f, 2182f, w, h, keyboardTopPx = 2150)
        assertFalse(res.snapped)
        assertEquals("ime", res.reason)
        assertNull(res.target)
        assertEquals(2182f, res.y, 0.01f)
    }

    @Test
    fun disabledAndDistantTargetsAreIgnored() {
        val disabled = cand("비활성", 960, 2200, 1060, 2300, enabled = false)
        val res = TapTargetSnap.resolve(listOf(disabled), 1000f, 2182f, w, h)
        assertFalse(res.snapped)
        val far = TapTargetSnap.resolve(listOf(send), 1000f, 2100f, w, h)
        assertFalse(far.snapped)
        // 24px 밖(100px 위)은 빈 화면 탭 그대로.
        assertEquals(2100f, far.y, 0.01f)
        assertNull(far.target)
    }

    @Test
    fun blankCanvasWithNoCandidatesStaysUnchanged() {
        val res = TapTargetSnap.resolve(emptyList(), 540f, 1200f, w, h)
        assertFalse(res.snapped)
        assertEquals("blank", res.reason)
        assertEquals(540f, res.x, 0.01f)
        assertEquals(1200f, res.y, 0.01f)
    }

    @Test
    fun liveMoveAcceptsSameElementWithinTolerance() {
        val live = listOf(
            TapTargetSnap.Live(
                label = "보내기", resId = "composer_send", centerX = 936, centerY = 937,
                left = 900, top = 900, right = 972, bottom = 974, clickable = true
            ),
            TapTargetSnap.Live(label = "뒤로", resId = "nav_back", centerX = 50, centerY = 72, clickable = true)
        )
        val v = TapTargetSnap.checkLiveMove("보내기", "composer_send", 930, 930, live)
        assertTrue(v.found)
        assertFalse(v.moved)
        assertEquals("res_id+label", v.matchBy)
        assertEquals(936, v.liveX)
        assertEquals(937, v.liveY)
    }

    @Test
    fun liveMoveRejectsMovedOrMissingElement() {
        // 같은 res_id 요소가 아래로 40 norm 이동 → 거부.
        val moved = listOf(
            TapTargetSnap.Live(label = "보내기", resId = "composer_send", centerX = 936, centerY = 978, clickable = true)
        )
        val v1 = TapTargetSnap.checkLiveMove("보내기", "composer_send", 930, 938, moved)
        assertTrue(v1.found)
        assertTrue(v1.moved)
        assertEquals(40, v1.dyNorm)
        // res_id 가 같아도 라벨이 다르면 리스트의 다른 행 → 다른 요소로 보고 거부.
        val otherRow = listOf(
            TapTargetSnap.Live(label = "다른 사람", resId = "row_inbox_container", centerX = 500, centerY = 500, clickable = true)
        )
        val v3 = TapTargetSnap.checkLiveMove("수연", "row_inbox_container", 500, 500, otherRow)
        assertFalse(v3.found)
        assertTrue(v3.moved)
        assertEquals("res_id_label_mismatch", v3.matchBy)
        // 작은 버튼(높이 40 norm)은 세로 이동 허용이 14 norm 으로 줄어든다.
        val small = listOf(
            TapTargetSnap.Live(
                label = "뒤로", resId = "nav_back", centerX = 930, centerY = 920,
                left = 880, top = 900, right = 980, bottom = 940, clickable = true
            )
        )
        val v4 = TapTargetSnap.checkLiveMove("뒤로", "nav_back", 930, 904, small)
        assertTrue(v4.found)
        assertTrue(v4.moved) // dy 16 > min(14, 40×0.35=14)
        // 박스 안에서 작게 움직인 경우(세로 10 norm ≤ 14)는 통과, 20 norm 은 거부.
        val boxed = listOf(
            TapTargetSnap.Live(
                label = "보내기", resId = "composer_send", centerX = 100, centerY = 100,
                left = 50, top = 50, right = 150, bottom = 150, clickable = true
            )
        )
        assertFalse(TapTargetSnap.checkLiveMove("보내기", "composer_send", 100, 110, boxed).moved)
        assertTrue(TapTargetSnap.checkLiveMove("보내기", "composer_send", 100, 120, boxed).moved)
        // 둘 다 없는 아이콘: 28 norm 근접 반경 밖이면 사라진 것 → 거부.
        val icon = TapTargetSnap.Candidate(label = "", resId = "", left = 0, top = 0, right = 10, bottom = 10, clickable = true)
        val v2 = TapTargetSnap.checkLiveMove("", "", 500, 500, emptyList())
        assertFalse(v2.found)
        assertTrue(v2.moved)
        assertEquals("none", v2.matchBy)
        assertTrue(TapTargetSnap.isSnapEligible(icon.copy(left = 0, top = 0, right = 100, bottom = 100), w, h))
    }

    @Test
    fun liveMoveMatchesByLabelOrProximity() {
        // res_id 가 없으면 라벨로 매칭.
        val byLabel = listOf(
            TapTargetSnap.Live(label = "전송", resId = "", centerX = 900, centerY = 900, clickable = true),
            TapTargetSnap.Live(label = "다른 버튼", resId = "", centerX = 100, centerY = 100, clickable = true)
        )
        val v1 = TapTargetSnap.checkLiveMove("전송", "", 902, 902, byLabel)
        assertTrue(v1.found)
        assertFalse(v1.moved)
        assertEquals("label", v1.matchBy)
        // 둘 다 없으면 28 norm 근접.
        val blank = listOf(TapTargetSnap.Live(label = "", resId = "", centerX = 512, centerY = 505, clickable = true))
        val v2 = TapTargetSnap.checkLiveMove("", "", 500, 500, blank)
        assertTrue(v2.found)
        assertFalse(v2.moved)
        assertEquals("proximity", v2.matchBy)
        // 라벨은 40자까지만 비교한다(스냅샷 라벨이 40자로 잘려 있다).
        val long = "아주 긴 버튼 이름 " + "가".repeat(60)
        val liveLong = listOf(TapTargetSnap.Live(label = long, resId = "", centerX = 500, centerY = 500, clickable = true))
        val v3 = TapTargetSnap.checkLiveMove(long.take(40), "", 500, 500, liveLong)
        assertTrue(v3.found)
        assertFalse(v3.moved)
        assertEquals("label", v3.matchBy)
    }

    @Test
    fun diagLineFormatsSnapAndMove() {
        assertEquals(
            "(420,810)→(436,816) 보내기(send) [snap]",
            TapTargetSnap.diagLine(420, 810, 436, 816, "보내기", "send", snapped = true, found = true)
        )
        assertEquals(
            "(500,500) → 뒤로 [snap]",
            TapTargetSnap.diagLine(500, 500, 500, 500, "뒤로", "", snapped = true, found = true)
        )
        assertEquals(
            "(300,300) → -",
            TapTargetSnap.diagLine(300, 300, 300, 300, "", "", snapped = false, found = false)
        )
    }
}
