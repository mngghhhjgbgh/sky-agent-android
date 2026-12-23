package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 50): TapTargetSnap 단위 테스트.
 *  - 직접 tap(x, y): 자동 스냅 제거 · 빈 여백+근접 작은 버튼이면 blocked(needs_confirm/ambiguous) · force 로 통과 · 키보드/내비바/큰 행 예외
 *  - tap_id 라이브 이동 검사: res_id+label → res_id → label → (무라벨만) className+14 norm 근접, 이동·사라짐 거부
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
        className: String = "",
        clickable: Boolean = true,
        editable: Boolean = false,
        enabled: Boolean = true
    ) = TapTargetSnap.Candidate(
        label = label, resId = resId, className = className, left = left, top = top, right = right, bottom = bottom,
        clickable = clickable, editable = editable, enabled = enabled
    )

    private val send = cand("보내기", 960, 2200, 1060, 2300, resId = "composer_send")
    private val back = cand("뒤로", 0, 120, 110, 230, resId = "nav_back")
    private val listRow = cand("첫 번째 대화", 0, 600, 1080, 780, resId = "thread_row")

    @Test
    fun insideClickableReportsInnermostAndDoesNotBlock() {
        val parent = cand("대화 행", 100, 1000, 900, 1200)
        val child = cand("좋아요", 780, 1040, 880, 1140)
        val res = TapTargetSnap.resolve(listOf(parent, child), 500f, 1090f, w, h)
        assertFalse(res.blocked)
        assertEquals("inside", res.reason)
        assertEquals("대화 행", res.target?.label)
        assertEquals(500f, res.x, 0.01f)
        assertEquals(1090f, res.y, 0.01f)
        val inner = TapTargetSnap.resolve(listOf(parent, child), 820f, 1090f, w, h)
        assertEquals("좋아요", inner.target?.label)
        assertFalse(inner.blocked)
    }

    @Test
    fun nearbySmallButtonBlocksWithoutMovingTheTap() {
        // 버튼(top 2200) 바로 위 18px 빈 여백 → 누르지 않고 blocked(needs_confirm) + 제안만 한다.
        // FHD+ 1080×2400 허용 거리 = 짧은 변×0.02 = 21.6px.
        assertEquals(21.6f, TapTargetSnap.tolerancePx(w, h), 0.01f)
        assertEquals(28f, TapTargetSnap.tolerancePx(1440, 3200), 0.01f)
        assertEquals(14.4f, TapTargetSnap.tolerancePx(720, 1600), 0.01f)
        val res = TapTargetSnap.resolve(listOf(send, back, listRow), 1000f, 2182f, w, h)
        assertTrue(res.blocked)
        assertEquals("needs_confirm", res.reason)
        // 좌표는 절대 옮기지 않는다(자동 스냅 제거).
        assertEquals(1000f, res.x, 0.01f)
        assertEquals(2182f, res.y, 0.01f)
        assertFalse(res.snapped)
        assertEquals("composer_send", res.suggested?.resId)
        assertEquals(1010f, res.suggested?.centerX ?: 0f, 0.01f)
        assertEquals(2250f, res.suggested?.centerY ?: 0f, 0.01f)
        assertEquals("composer_send", res.target?.resId)
    }

    @Test
    fun forceTapsTheBlankPointEvenNextToAButton() {
        val res = TapTargetSnap.resolve(listOf(send, back, listRow), 1000f, 2182f, w, h, force = true)
        assertFalse(res.blocked)
        assertEquals("force", res.reason)
        assertEquals(1000f, res.x, 0.01f)
        assertEquals(2182f, res.y, 0.01f)
        assertEquals("composer_send", res.target?.resId)
    }

    @Test
    fun ambiguousNeighborsBlock() {
        // 두 아이콘 사이 6px 틈: 양쪽 모두 허용 거리(21.6px) 안 → 모호하므로 누르지 않고 blocked.
        val a = cand("좋아요", 700, 1500, 790, 1590)
        val b = cand("댓글", 802, 1500, 892, 1590)
        val res = TapTargetSnap.resolve(listOf(a, b), 796f, 1545f, w, h)
        assertTrue(res.blocked)
        assertEquals("ambiguous", res.reason)
        assertEquals(796f, res.x, 0.01f)
        assertEquals(1545f, res.y, 0.01f)
    }

    @Test
    fun largeRowIsNotBlocked() {
        // 넓은 리스트 행(top 600) 위 15px는 "작은 버튼" 크기(짧은 변×0.20=216px)를 넘으므로 막지 않는다.
        assertFalse(TapTargetSnap.isSnapEligible(listRow, w, h))
        val res = TapTargetSnap.resolve(listOf(listRow), 500f, 585f, w, h)
        assertFalse(res.blocked)
        assertEquals("blank", res.reason)
        assertEquals("thread_row", res.target?.resId)
    }

    @Test
    fun keyboardAndNavBarAreNeverBlocked() {
        val ime = TapTargetSnap.resolve(listOf(send), 1000f, 2182f, w, h, keyboardTopPx = 2150)
        assertFalse(ime.blocked)
        assertEquals("ime", ime.reason)
        assertNull(ime.target)
        val nav = TapTargetSnap.resolve(listOf(send), 1000f, 2182f, w, h, navBarTopPx = 2180)
        assertFalse(nav.blocked)
        assertEquals("nav", nav.reason)
        assertNull(nav.target)
    }

    @Test
    fun disabledAndDistantTargetsAreIgnored() {
        val disabled = cand("비활성", 960, 2200, 1060, 2300, enabled = false)
        val res = TapTargetSnap.resolve(listOf(disabled), 1000f, 2182f, w, h)
        assertFalse(res.blocked)
        val far = TapTargetSnap.resolve(listOf(send), 1000f, 2100f, w, h)
        assertFalse(far.blocked)
        assertEquals("blank", far.reason)
        assertEquals(2100f, far.y, 0.01f)
        assertNull(far.target)
    }

    @Test
    fun blankCanvasWithNoCandidatesStaysUnchanged() {
        val res = TapTargetSnap.resolve(emptyList(), 540f, 1200f, w, h)
        assertFalse(res.blocked)
        assertEquals("blank", res.reason)
        assertEquals(540f, res.x, 0.01f)
        assertEquals(1200f, res.y, 0.01f)
    }

    @Test
    fun unlabeledSmallButtonBlocksToo() {
        // code 49 는 무라벨 후보를 빼서 "정확히 1개" 착시가 있었다 — 이제는 무라벨 작은 버튼도 확인 대상이다.
        val blankIcon = cand("", 700, 2100, 800, 2200, resId = "")
        val other = cand("보내기", 1000, 2250, 1080, 2330, resId = "send")
        val res = TapTargetSnap.resolve(listOf(blankIcon, other), 820f, 2150f, w, h)
        assertTrue(res.blocked)
        assertEquals("needs_confirm", res.reason)
        assertEquals(700, res.suggested?.left)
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
        val moved = listOf(
            TapTargetSnap.Live(label = "보내기", resId = "composer_send", centerX = 936, centerY = 978, clickable = true)
        )
        val v1 = TapTargetSnap.checkLiveMove("보내기", "composer_send", 930, 938, moved)
        assertTrue(v1.found)
        assertTrue(v1.moved)
        assertEquals(40, v1.dyNorm)
        val otherRow = listOf(
            TapTargetSnap.Live(label = "다른 사람", resId = "row_inbox_container", centerX = 500, centerY = 500, clickable = true)
        )
        val v3 = TapTargetSnap.checkLiveMove("수연", "row_inbox_container", 500, 500, otherRow)
        assertFalse(v3.found)
        assertTrue(v3.moved)
        assertEquals("res_id_label_mismatch", v3.matchBy)
        val small = listOf(
            TapTargetSnap.Live(
                label = "뒤로", resId = "nav_back", centerX = 930, centerY = 920,
                left = 880, top = 900, right = 980, bottom = 940, clickable = true
            )
        )
        val v4 = TapTargetSnap.checkLiveMove("뒤로", "nav_back", 930, 904, small)
        assertTrue(v4.found)
        assertTrue(v4.moved) // dy 16 > min(14, 40×0.35=14)
        val boxed = listOf(
            TapTargetSnap.Live(
                label = "보내기", resId = "composer_send", centerX = 100, centerY = 100,
                left = 50, top = 50, right = 150, bottom = 150, clickable = true
            )
        )
        assertFalse(TapTargetSnap.checkLiveMove("보내기", "composer_send", 100, 110, boxed).moved)
        assertTrue(TapTargetSnap.checkLiveMove("보내기", "composer_send", 100, 120, boxed).moved)
        val v2 = TapTargetSnap.checkLiveMove("", "", 500, 500, emptyList())
        assertFalse(v2.found)
        assertTrue(v2.moved)
        assertEquals("none", v2.matchBy)
        val icon = TapTargetSnap.Candidate(label = "", resId = "", left = 0, top = 0, right = 100, bottom = 100, clickable = true)
        assertTrue(TapTargetSnap.isSnapEligible(icon, w, h))
    }

    @Test
    fun liveMoveMatchesByLabelOrClassBoundProximity() {
        // res_id 가 없으면 라벨로 매칭.
        val byLabel = listOf(
            TapTargetSnap.Live(label = "전송", resId = "", centerX = 900, centerY = 900, clickable = true),
            TapTargetSnap.Live(label = "다른 버튼", resId = "", centerX = 100, centerY = 100, clickable = true)
        )
        val v1 = TapTargetSnap.checkLiveMove("전송", "", 902, 902, byLabel)
        assertTrue(v1.found)
        assertFalse(v1.moved)
        assertEquals("label", v1.matchBy)
        // 둘 다 없으면 14 norm 근접만(28 norm 무조건 폴백 제거). 12+5=13 norm 은 통과, 20+10=22 norm 은 사라진 것.
        val blank = listOf(TapTargetSnap.Live(label = "", resId = "", centerX = 520, centerY = 510, clickable = true))
        val far = TapTargetSnap.checkLiveMove("", "", 500, 500, blank)
        assertFalse(far.found)
        assertTrue(far.moved)
        val near = listOf(TapTargetSnap.Live(label = "", resId = "", centerX = 510, centerY = 503, clickable = true))
        val v2 = TapTargetSnap.checkLiveMove("", "", 500, 500, near)
        assertTrue(v2.found)
        assertFalse(v2.moved)
        assertEquals("proximity", v2.matchBy)
        // className 이 있으면 같은 className 일 때만 근접 허용.
        val clsLive = listOf(
            TapTargetSnap.Live(label = "", resId = "", className = "ImageView", centerX = 505, centerY = 502, clickable = true)
        )
        val okCls = TapTargetSnap.checkLiveMove("", "", 500, 500, clsLive, prevClassName = "ImageView")
        assertTrue(okCls.found)
        assertEquals("class+proximity", okCls.matchBy)
        val wrongCls = TapTargetSnap.checkLiveMove("", "", 500, 500, clsLive, prevClassName = "TextView")
        assertFalse(wrongCls.found)
        assertTrue(wrongCls.moved)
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

    @Test
    fun duplicateButtonsInDifferentRowsAreNotConfusedByLiveMoveCheck() {
        // v1.2.7-test (code 52): 피드에 "팔로우" 버튼이 세 행 있고, 스크롤로 한 행 밀려 스냅샷 위치에 다른 행의 팔로우가 들어왔다.
        fun live(y: Int, ctx: String) = TapTargetSnap.Live(
            label = "팔로우", resId = "row_follow", centerX = 900, centerY = y,
            left = 820, top = y - 20, right = 980, bottom = y + 20, clickable = true, enabled = true,
            zone = "body", rowContext = ctx
        )
        val pool = listOf(live(300, "lee"), live(500, "park"), live(700, "kim"))
        // 스냅샷 행(park, y=500)이 그대로 있으면 통과 + 행 맥락 일치 보고.
        val ok = TapTargetSnap.checkLiveMove(
            "팔로우", "row_follow", 900, 500, pool, prevRowContext = "park", prevZone = "body"
        )
        assertTrue(ok.found)
        assertFalse(ok.moved)
        assertEquals("res_id+label+row", ok.matchBy)
        assertEquals(500, ok.liveY)
        // park 행이 사라지고 다른 행들만 남았는데 스냅샷 위치에 같은 모양 버튼이 여전히 "park" 라고 적혀 있으면
        // 근접성만으로는 같은 버튼으로 착각하지만, row_context 가 다르면 다른 행으로 거부한다.
        val shifted = listOf(live(500, "kim"), live(300, "lee"))
        val v = TapTargetSnap.checkLiveMove(
            "팔로우", "row_follow", 900, 500, shifted, prevRowContext = "park", prevZone = "body"
        )
        assertTrue(v.found)
        assertTrue(v.moved)
        assertEquals("row_context_mismatch", v.matchBy)
        // 행 맥락을 모르면 예전처럼 res_id+label 근접으로 판정한다.
        val legacy = TapTargetSnap.checkLiveMove("팔로우", "row_follow", 900, 500, shifted)
        assertTrue(legacy.found)
        assertFalse(legacy.moved)
        assertEquals("res_id+label", legacy.matchBy)
        // 같은 행 맥락인데 영역(zone)이 다르면 다른 요소로 본다.
        val otherZone = listOf(live(500, "park").copy(zone = "bottom_bar"))
        val vZone = TapTargetSnap.checkLiveMove(
            "팔로우", "row_follow", 900, 500, otherZone, prevRowContext = "park", prevZone = "body"
        )
        assertTrue(vZone.moved)
        assertEquals("row_context_mismatch", vZone.matchBy)
    }
}
