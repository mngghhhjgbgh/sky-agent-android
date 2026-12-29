package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 77): 헛클릭 방지 회귀 테스트 — F2 상태 키 2단 분리(하드 키 + 내용 지문).
 *
 * 근본 원인:
 *  - code 48~76 은 tap_id 스냅샷 키에 활성 앱 전체 텍스트·bounds 해시를 묶어, 영상 시간·좋아요 숫자·커서·타이핑 표시 같은
 *    내용 변화만으로도 stale_som_id 가 반복됐다 → 모델이 tap(x,y) 로 도피해 엉뚱한 요소 탭.
 *  - 같은 winSummary 안의 인앱 탭 이동·채팅방 진입은 상단 구조 앵커로 감지한다.
 *  - 내용이 바뀐 화면에서는 라이브 대조를 strict 로: 익명 노드 거부, 반경 내 동일 의미 후보 2개 이상이면 거부.
 */
class MisclickGuardCode77Test {

    private fun live(
        label: String,
        resId: String = "",
        x: Int,
        y: Int,
        rowContext: String = "",
        zone: String = ""
    ) = TapTargetSnap.Live(
        label = label, resId = resId, centerX = x, centerY = y, clickable = true,
        zone = zone, rowContext = rowContext
    )

    // ------------------------------------------------------------ 각주 앵커(휘발성 숫자 무시 · 구조 변화 감지)

    @Test
    fun anchorLabelIgnoresVolatileNumbersButKeepsTitleWords() {
        assertEquals(SomStatePolicy.normalizeAnchorLabel("23:41"), SomStatePolicy.normalizeAnchorLabel("00:05"))
        assertEquals(SomStatePolicy.normalizeAnchorLabel("좋아요 34개"), SomStatePolicy.normalizeAnchorLabel("좋아요 35개"))
        assertEquals(SomStatePolicy.normalizeAnchorLabel("00:12"), SomStatePolicy.normalizeAnchorLabel("59:59"))
        // 타이틀 글자는 바뀌면 달라진다(인앱 탭 이동·채팅방 진입).
        assertFalse(
            SomStatePolicy.normalizeAnchorLabel("받은 편지함") == SomStatePolicy.normalizeAnchorLabel("보낸 편지함")
        )
        assertFalse(SomStatePolicy.normalizeAnchorLabel("Instagram") == SomStatePolicy.normalizeAnchorLabel("Reels"))
    }

    @Test
    fun topAnchorHashStableForSameStructureAndChangesOnTitleChange() {
        val feed = SomStatePolicy.topAnchorHash(listOf("23:41", "Instagram", "34", "Instagram", "팔로우"))
        val feedLater = SomStatePolicy.topAnchorHash(listOf("23:45", "Instagram", "99", "팔로우"))
        assertEquals("숫자만 변하면 같은 앵커", feed, feedLater)
        val chatRoom = SomStatePolicy.topAnchorHash(listOf("23:45", "수연", "팔로우"))
        assertFalse("채팅방 진입(타이틀 변경)은 다른 앵커", feed == chatRoom)
        assertEquals("none", SomStatePolicy.topAnchorHash(emptyList()))
        assertEquals("none", SomStatePolicy.topAnchorHash(listOf("23:41", "34")))
    }

    @Test
    fun hardStaleOnlyWhenStoredKeyDiffers() {
        assertFalse(SomStatePolicy.isHardStale("", "pkg|1|..."))
        assertFalse(SomStatePolicy.isHardStale("a|b", "a|b"))
        assertTrue(SomStatePolicy.isHardStale("a|b", "a|c"))
    }

    // ------------------------------------------------------------ 신선도 판정 매트릭스

    @Test
    fun freshnessMatrix() {
        assertEquals(SomStatePolicy.TapFreshness.STALE_HARD_KEY, SomStatePolicy.evaluateTapFreshness(false, false, true, false))
        assertEquals(SomStatePolicy.TapFreshness.STALE_MOVED, SomStatePolicy.evaluateTapFreshness(true, false, true, true))
        assertEquals(SomStatePolicy.TapFreshness.OK, SomStatePolicy.evaluateTapFreshness(true, false, true, false))
        // 내용이 바뀌었는데 라이브 대조를 못 했으면 거부(예전에는 스냅샷 중심을 그대로 눌렀다).
        assertEquals(SomStatePolicy.TapFreshness.STALE_CONTENT_UNVERIFIED, SomStatePolicy.evaluateTapFreshness(true, true, false, false))
        // 내용이 바뀌어도 라이브 대조가 통과하면 OK.
        assertEquals(SomStatePolicy.TapFreshness.OK, SomStatePolicy.evaluateTapFreshness(true, true, true, false))
        // 내용이 그대로면 라이브 스캔이 null 이어도 기존처럼 통과.
        assertEquals(SomStatePolicy.TapFreshness.OK, SomStatePolicy.evaluateTapFreshness(true, false, false, false))
    }

    // ------------------------------------------------------------ SomElementMap: 하드 키 vs 내용 키

    private fun input(index: Int, cx: Int, cy: Int, label: String = "btn$index") = SomElementMap.Input(
        elementIndex = index, centerX = cx, centerY = cy,
        rectLeft = cx - 40, rectTop = cy - 15, rectRight = cx + 40, rectBottom = cy + 15,
        label = label, action = "click", clickable = true, editable = false, enabled = true,
        type = "button", className = "", resId = "", sameKeyIndex = 0, sameKeyCount = 1,
        ordinal = "", rowContext = "", zone = ""
    )

    @Test
    fun somMapComparesHardKeyAndContentKeySeparately() {
        val m = SomElementMap()
        val now = 10_000L
        m.update(listOf(input(0, 500, 500)), now, stateKey = "com.instagram|1200|focus|77|ab12", contentKey = "111")
        assertTrue(m.stateMatches("com.instagram|1200|focus|77|ab12"))
        assertTrue("내용이 바뀌어도 하드 키가 같으면 stateMatches", m.stateMatches("com.instagram|1200|focus|77|ab12"))
        assertFalse("하드 키가 다르면 stale", m.stateMatches("com.instagram|1200|focus|77|cd34"))
        assertTrue(m.contentMatches("111"))
        assertFalse("내용 지문이 다르면 contentMatches=false(라이브 대조 strict)", m.contentMatches("222"))
        assertEquals("111", m.contentKey())
        // 내용 키를 저장하지 않은 기존 호출은 항상 일치(호환).
        m.update(listOf(input(0, 500, 500)), now + 100, stateKey = "h1")
        assertTrue(m.contentMatches("anything"))
        m.clear()
        assertNull("번호표를 비우면 resolve 는 null", m.resolve(1, now + 2_000L))
        assertTrue(m.contentMatches("anything"))
    }

    @Test
    fun sameHardKeyButContentChangedStillResolvesTapIdOnMap() {
        // 하드 키가 같으면 tap_id 자체는 살아 있다(내용 변화만으로 번호표를 통째로 버리지 않는다).
        val m = SomElementMap()
        m.update(listOf(input(0, 500, 500, "좋아요")), 1_000L, stateKey = "hard-1", contentKey = "c1")
        val resolved = m.resolve(1, 1_500L)
        assertNotNull(resolved)
        assertEquals("좋아요", resolved!!.label)
        assertTrue(m.stateMatches("hard-1"))
        assertFalse(m.contentMatches("c2"))
    }

    // ------------------------------------------------------------ TapTargetSnap.checkLiveMove strict

    @Test
    fun strictModeRejectsAnonymousNode() {
        val live = listOf(live("", "", x = 500, y = 500))
        val strict = TapTargetSnap.checkLiveMove("", "", 500, 500, live, strict = true)
        assertTrue(strict.moved)
        assertEquals("strict_anonymous", strict.matchBy)
        // 비엄격(내용 그대로)에서는 기존처럼 근접 매칭 허용.
        val normal = TapTargetSnap.checkLiveMove("", "", 500, 500, live, strict = false)
        assertFalse(normal.moved)
    }

    @Test
    fun strictModeRejectsAmbiguousRepeatedButtonsOnContentChange() {
        // 피드에 "좋아요" 버튼이 반경 안에 여러 개(같은 라벨·다른 행) — 내용이 바뀐 화면에서는 가까운 쪽을 찍지 않는다.
        val live = listOf(
            live("좋아요", "row_like", x = 900, y = 500, rowContext = "첫 번째 게시물"),
            live("좋아요", "row_like", x = 900, y = 520, rowContext = "두 번째 게시물")
        )
        val strict = TapTargetSnap.checkLiveMove(
            "좋아요", "row_like", 900, 510, live, prevRowContext = "", strict = true
        )
        assertTrue("strict ambiguous rejected", strict.moved)
        assertEquals("strict_ambiguous", strict.matchBy)
        // 행 맥락을 정확히 알면 모호성 해소 — 통과.
        val resolved = TapTargetSnap.checkLiveMove(
            "좋아요", "row_like", 900, 502, live, prevRowContext = "첫 번째 게시물", strict = true
        )
        assertFalse("exact row context resolves ambiguity", resolved.moved)
        assertEquals(500, resolved.liveY)
    }

    @Test
    fun strictModeAllowsUniqueVisibleElementAfterContentChange() {
        val live = listOf(
            live("보내기", "composer_send", x = 936, y = 937),
            live("뒤로", "nav_back", x = 50, y = 72)
        )
        val v = TapTargetSnap.checkLiveMove("보내기", "composer_send", 930, 930, live, strict = true)
        assertTrue(v.found)
        assertFalse(v.moved)
        // moving beyond tolerance is still rejected in strict mode.
        val far = TapTargetSnap.checkLiveMove("보내기", "composer_send", 100, 100, live, strict = true)
        assertTrue(far.moved)
    }

    // ------------------------------------------------------------ Gemini Round 2 P1: frameSyncKey·하단 탭/시트 앵커

    @Test
    fun frameSyncKeySeparatesScrollShiftFromNumberChanges() {
        val hard = "com.instagram.android|0|none|1|abc"
        val base = listOf("540,180", "936,400", "120,900")
        val sameAgain = listOf("540,180", "936,400", "120,900")
        val shifted = listOf("540,205", "936,430", "120,900")
        val k0 = SomStatePolicy.frameSyncKey(hard, SomStatePolicy.layoutHash(base))
        val k1 = SomStatePolicy.frameSyncKey(hard, SomStatePolicy.layoutHash(sameAgain))
        val k2 = SomStatePolicy.frameSyncKey(hard, SomStatePolicy.layoutHash(shifted))
        assertEquals("레이아웃이 같으면 frameSyncKey 같다(숫자·커서 변화 무시)", k0, k1)
        assertNotEquals("스크롤로 클릭 요소가 밀리면 frameSyncKey 가 달라진다", k0, k2)
        assertEquals("24px 격자 양자화", "1,1", SomStatePolicy.quantizePoint(30, 40))
        assertEquals("none", SomStatePolicy.layoutHash(emptyList()))
    }

    @Test
    fun anchorHashSeparatesBottomTabSelectionAndSheetFromTopOnlyChanges() {
        val base = SomStatePolicy.topAnchorHash(listOf("Instagram", "검색", "~:홈", "~:게시물", "~s:프로필"))
        val tabSwitched = SomStatePolicy.topAnchorHash(listOf("Instagram", "검색", "~s:홈", "~:게시물", "~:프로필"))
        val sheetOpened = SomStatePolicy.topAnchorHash(listOf("Instagram", "검색", "~:홈", "~:게시물", "~s:프로필", "#sheet"))
        assertNotEquals(base, tabSwitched)
        assertNotEquals(base, sheetOpened)
        assertEquals(base, SomStatePolicy.topAnchorHash(listOf("Instagram", "검색", "~:홈", "~:게시물", "~s:프로필")))
    }
}
