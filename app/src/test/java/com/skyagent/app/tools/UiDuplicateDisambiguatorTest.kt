package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 52): UiDuplicateDisambiguator 단위 테스트.
 *  - zone(상단바·하단바·좌우 레일·본문·대화상자/시트) 분류
 *  - 같은 res_id·라벨·icon_hint 버튼이 3개 행에 있을 때 같은 키 그룹 순번(1/3, 2/3, 3/3)
 *  - 상단바·본문·하단바의 같은 아이콘 구분(zone)
 *  - tap_text 모호성: 서로 다른 버튼 2개 이상 + 비슷한 점수 → ambiguous_target, 명확한 승자/단일 → 즉시 탭
 *  - 겹치는 래퍼·내부 텍스트(같은 버튼)는 하나로 합친다
 */
class UiDuplicateDisambiguatorTest {

    private fun item(
        resId: String = "row_action_button",
        label: String = "팔로우",
        iconHint: String = "",
        cx: Int = 900,
        cy: Int = 500,
        zone: String = UiDuplicateDisambiguator.ZONE_BODY,
        rowContext: String = ""
    ) = UiDuplicateDisambiguator.Item(resId, label, iconHint, cx, cy, zone, rowContext)

    private fun tm(
        index: Int,
        label: String,
        score: Int,
        l: Int, t: Int, r: Int, b: Int,
        resId: String = "",
        clickable: Boolean = true,
        windowIndex: Int = -1
    ) = UiDuplicateDisambiguator.TextMatch(
        index = index, label = label, resId = resId, score = score, clickable = clickable,
        left = l, top = t, right = r, bottom = b,
        centerX = (l + r) / 2, centerY = (t + b) / 2, windowIndex = windowIndex
    )

    // ------------------------------------------------------------ zone

    @Test
    fun zoneClassifiesTopBottomRailsBodyAndSheet() {
        assertEquals(UiDuplicateDisambiguator.ZONE_TOP_BAR, UiDuplicateDisambiguator.zoneOf(430, 30, 570, 110))
        assertEquals(UiDuplicateDisambiguator.ZONE_BOTTOM_BAR, UiDuplicateDisambiguator.zoneOf(60, 900, 240, 980))
        assertEquals(UiDuplicateDisambiguator.ZONE_LEFT_RAIL, UiDuplicateDisambiguator.zoneOf(20, 480, 100, 560))
        assertEquals(UiDuplicateDisambiguator.ZONE_RIGHT_RAIL, UiDuplicateDisambiguator.zoneOf(900, 480, 980, 560))
        assertEquals(UiDuplicateDisambiguator.ZONE_BODY, UiDuplicateDisambiguator.zoneOf(820, 480, 940, 560))
        // 대화상자·바텀시트·SYSTEM 창은 위치와 무관하게 sheet_or_dialog.
        assertEquals(
            UiDuplicateDisambiguator.ZONE_SHEET,
            UiDuplicateDisambiguator.zoneOf(430, 30, 570, 110, modalWindow = true)
        )
        assertEquals(
            UiDuplicateDisambiguator.ZONE_SHEET,
            UiDuplicateDisambiguator.zoneOf(820, 480, 940, 560, modalWindow = true)
        )
    }

    // ------------------------------------------------------------ 같은 모양 키 그룹 순번

    @Test
    fun sameLikeButtonInThreeFeedRowsGetsOrdinalInReadingOrder() {
        // 입력 순서를 섞어도 읽기 순서(위→아래)로 1/3, 2/3, 3/3 이 매겨진다.
        val metas = UiDuplicateDisambiguator.annotate(
            listOf(
                item(cx = 900, cy = 700, rowContext = "kim"),
                item(cx = 900, cy = 300, rowContext = "lee"),
                item(cx = 900, cy = 500, rowContext = "park")
            )
        )
        assertEquals(3, metas[0].sameKeyIndex)
        assertEquals(3, metas[0].sameKeyCount)
        assertEquals("#3 of 3", metas[0].ordinal)
        assertEquals("팔로우", metas[0].duplicateGroup)
        assertEquals(1, metas[1].sameKeyIndex)
        assertEquals("#1 of 3", metas[1].ordinal)
        assertEquals(2, metas[2].sameKeyIndex)
        assertEquals("#2 of 3", metas[2].ordinal)
        assertTrue(metas.all { it.duplicate })
        assertEquals(listOf("kim", "lee", "park"), metas.map { it.rowContext })
    }

    @Test
    fun sameIconInTopBarBodyBottomBarAreDistinguishedByZone() {
        // 같은 res_id·아이콘 버튼이 상단바·본문·하단바에 하나씩 — zone 이 다르고 그룹 순번도 붙는다.
        val metas = UiDuplicateDisambiguator.annotate(
            listOf(
                item(resId = "action_more", label = "", iconHint = "more", cx = 940, cy = 500, zone = "body"),
                item(resId = "action_more", label = "", iconHint = "more", cx = 940, cy = 90, zone = "top_bar"),
                item(resId = "action_more", label = "", iconHint = "more", cx = 880, cy = 940, zone = "bottom_bar")
            )
        )
        assertEquals("body", metas[0].zone)
        assertEquals("top_bar", metas[1].zone)
        assertEquals("bottom_bar", metas[2].zone)
        // 읽기 순서: 상단바(1) → 본문(2) → 하단바(3)
        assertEquals(1, metas[1].sameKeyIndex)
        assertEquals(2, metas[0].sameKeyIndex)
        assertEquals(3, metas[2].sameKeyIndex)
        assertEquals("more", metas[0].duplicateGroup)
        assertEquals(3, metas[0].sameKeyCount)
    }

    @Test
    fun uniqueButtonsAreNotMarkedDuplicate() {
        val metas = UiDuplicateDisambiguator.annotate(
            listOf(
                item(resId = "composer_send", label = "보내기", iconHint = "send", cx = 940, cy = 930, zone = "bottom_bar"),
                item(resId = "nav_back", label = "뒤로", iconHint = "back", cx = 60, cy = 80, zone = "top_bar")
            )
        )
        assertEquals(1, metas[0].sameKeyCount)
        assertEquals(0, metas[0].sameKeyIndex)
        assertEquals("", metas[0].ordinal)
        assertEquals("", metas[0].duplicateGroup)
        assertFalse(metas[0].duplicate)
        assertFalse(metas[1].duplicate)
    }

    @Test
    fun differentResIdOrLabelIsNotGroupedEvenInSameRow() {
        val metas = UiDuplicateDisambiguator.annotate(
            listOf(
                item(resId = "like_button", label = "좋아요", cx = 820, cy = 500),
                item(resId = "comment_button", label = "댓글", cx = 900, cy = 500),
                item(resId = "like_button", label = "좋아요", cx = 820, cy = 505)
            )
        )
        assertTrue(metas[0].duplicate)
        assertTrue(metas[2].duplicate)
        assertFalse(metas[1].duplicate)
        assertEquals(2, metas[0].sameKeyCount)
        // 같은 행(cy 차이 5)은 왼→오른쪽: x 820(1), x 820(2)?? → 같은 x 면 입력 순서대로 1, 2
        assertEquals(setOf(1, 2), setOf(metas[0].sameKeyIndex, metas[2].sameKeyIndex))
    }

    @Test
    fun emptyKeysAreNeverGrouped() {
        val metas = UiDuplicateDisambiguator.annotate(
            listOf(
                item(resId = "", label = "", iconHint = "", cx = 100, cy = 100),
                item(resId = "", label = "", iconHint = "", cx = 100, cy = 300)
            )
        )
        assertFalse(metas[0].duplicate)
        assertFalse(metas[1].duplicate)
        assertEquals(0, metas[0].sameKeyIndex)
    }

    @Test
    fun rowContextAndZoneCompatibility() {
        assertTrue(UiDuplicateDisambiguator.rowContextCompatible("", "엄마"))
        assertTrue(UiDuplicateDisambiguator.rowContextCompatible("엄마", " 엄마 "))
        assertTrue(UiDuplicateDisambiguator.rowContextCompatible("좋아요 12", "좋아요 14"))
        assertFalse(UiDuplicateDisambiguator.rowContextCompatible("엄마", "아빠"))
        assertTrue(UiDuplicateDisambiguator.zoneCompatible("", "body"))
        assertTrue(UiDuplicateDisambiguator.zoneCompatible("top_bar", "TOP_BAR"))
        assertFalse(UiDuplicateDisambiguator.zoneCompatible("top_bar", "body"))
        assertEquals("엄마", UiDuplicateDisambiguator.pickByRowContext(listOf("아빠", "엄마"), "엄마") { it })
        assertNull(UiDuplicateDisambiguator.pickByRowContext(listOf("아빠", "형"), "엄마") { it })
    }

    // ------------------------------------------------------------ tap_text 모호성

    @Test
    fun identicalFollowButtonsInThreeRowsAreAmbiguous() {
        val matches = listOf(
            tm(0, "팔로우", 100, 800, 250, 950, 310, resId = "row_follow"),
            tm(1, "팔로우", 100, 800, 550, 950, 610, resId = "row_follow"),
            tm(2, "팔로우", 100, 800, 850, 950, 910, resId = "row_follow")
        )
        val amb = UiDuplicateDisambiguator.ambiguity(matches)
        assertTrue(amb.ambiguous)
        assertEquals(3, amb.distinctCount)
        assertEquals(100, amb.topScore)
        assertEquals(100, amb.secondScore)
        // 읽기 순서(위→아래)로 후보가 정렬된다.
        assertEquals(listOf(250, 550, 850), amb.distinct.map { it.top })
    }

    @Test
    fun clearWinnerIsNotAmbiguous() {
        // 버튼 라벨 정확 일치(100) vs 입력창 placeholder 부분 일치(60) → 명확한 승자.
        val matches = listOf(
            tm(0, "보내기", 100, 880, 900, 980, 980, resId = "composer_send"),
            tm(1, "메시지 보내기", 60, 100, 950, 700, 990, resId = "", clickable = false)
        )
        val amb = UiDuplicateDisambiguator.ambiguity(matches)
        assertFalse(amb.ambiguous)
        assertEquals(2, amb.distinctCount)
        assertEquals(0, amb.distinct[0].index)
    }

    @Test
    fun singleMatchIsNeverAmbiguous() {
        val amb = UiDuplicateDisambiguator.ambiguity(
            listOf(tm(0, "검색", 100, 900, 80, 980, 140, resId = "action_search"))
        )
        assertFalse(amb.ambiguous)
        assertEquals(1, amb.distinctCount)
    }

    @Test
    fun nestedTextInsideSameButtonIsOneTargetNotAmbiguous() {
        // 래퍼(클릭 가능)와 그 안의 텍스트가 둘 다 매칭돼도 같은 버튼(겹침) → 후보 1개.
        val wrapper = tm(0, "팔로우", 100, 800, 400, 960, 460, resId = "row_follow", clickable = true)
        val inner = tm(1, "팔로우", 100, 815, 410, 945, 450, resId = "", clickable = true)
        val amb = UiDuplicateDisambiguator.ambiguity(listOf(wrapper, inner))
        assertFalse(amb.ambiguous)
        assertEquals(1, amb.distinctCount)
    }

    @Test
    fun sameLabelInDifferentZonesIsAmbiguous() {
        val top = tm(0, "메시지", 100, 860, 60, 960, 120, resId = "tab_inbox")
        val body = tm(1, "메시지", 100, 100, 900, 400, 960, resId = "composer_button")
        val amb = UiDuplicateDisambiguator.ambiguity(listOf(top, body))
        assertTrue(amb.ambiguous)
        assertEquals(2, amb.distinctCount)
        // 같은 라벨·다른 res_id → 같은 키 그룹은 아니다(구분 신호는 zone·row_context).
        val metas = UiDuplicateDisambiguator.annotate(
            listOf(
                item(resId = "tab_inbox", label = "메시지", cx = 910, cy = 90, zone = "top_bar"),
                item(resId = "composer_button", label = "메시지", cx = 250, cy = 930, zone = "body")
            )
        )
        assertFalse(metas[0].duplicate)
        assertEquals("top_bar", metas[0].zone)
        assertEquals("body", metas[1].zone)
    }

    @Test
    fun sameLabelInDifferentWindowsIsNotMerged() {
        val a = tm(0, "확인", 100, 400, 500, 600, 560, resId = "dialog_ok", windowIndex = 5)
        val b = tm(1, "확인", 100, 400, 500, 600, 560, resId = "dialog_ok", windowIndex = 7)
        val amb = UiDuplicateDisambiguator.ambiguity(listOf(a, b))
        assertTrue(amb.ambiguous)
        assertEquals(2, amb.distinctCount)
    }

    @Test
    fun ambiguousTargetCandidatesCarryZoneRowContextAndOrdinal() {
        val matches = listOf(
            tm(0, "삭제", 100, 820, 250, 960, 310, resId = "row_delete"),
            tm(1, "삭제", 100, 820, 550, 960, 610, resId = "row_delete")
        )
        val amb = UiDuplicateDisambiguator.ambiguity(matches)
        assertTrue(amb.ambiguous)
        val items = amb.distinct.map { d ->
            UiDuplicateDisambiguator.Item(
                resId = d.resId, label = d.label, iconHint = "", centerX = d.centerX, centerY = d.centerY,
                zone = "body", rowContext = if (d.index == 0) "첫 댓글" else "둘째 댓글"
            )
        }
        val metas = UiDuplicateDisambiguator.annotate(items)
        assertEquals("#1 of 2", metas[0].ordinal)
        assertEquals("#2 of 2", metas[1].ordinal)
        assertEquals("둘째 댓글", metas[1].rowContext)
        val desc = UiDuplicateDisambiguator.describe(amb.distinct[1], metas[1].zone, metas[1].rowContext, metas[1].ordinal)
        assertTrue(desc.contains("삭제"))
        assertTrue(desc.contains("둘째 댓글"))
        assertTrue(desc.contains("body"))
        assertTrue(desc.contains("#2 of 2"))
    }

    @Test
    fun rowContextSelectionsPickTheRightDuplicate() {
        val metas = UiDuplicateDisambiguator.annotate(
            listOf(
                item(cx = 900, cy = 300, rowContext = "엄마"),
                item(cx = 900, cy = 600, rowContext = "친구")
            )
        )
        assertNotNull(metas[0].ordinal)
        assertEquals(1, metas[0].sameKeyIndex)
        assertEquals(2, metas[1].sameKeyIndex)
        assertEquals(
            550,
            UiDuplicateDisambiguator.distinctMatches(
                listOf(
                    tm(0, "삭제", 100, 800, 250, 950, 310, resId = "row_delete"),
                    tm(1, "삭제", 100, 800, 550, 950, 610, resId = "row_delete")
                )
            )[1].top
        )
    }

    // ------------------------------------------------------------ v1.2.9-test (code 67): 완전 동률만 모호

    @Test
    fun differentLabelsWithSmallScoreGapPickTopOneDirectly() {
        // 점수 차 2~4여도 라벨이 다르면 1위를 바로 실행한다(불필요한 되묻기 제거).
        val matches = listOf(
            tm(0, "보내기", 100, 880, 900, 980, 980, resId = "composer_send"),
            tm(1, "메시지 보내기", 98, 100, 950, 700, 990, resId = "row_send", clickable = false)
        )
        val amb = UiDuplicateDisambiguator.ambiguity(matches)
        assertFalse(amb.ambiguous)
        assertEquals(0, amb.distinct[0].index)
    }

    @Test
    fun sameLabelWithScoreGapTwoPicksTopOneDirectly() {
        val matches = listOf(
            tm(0, "삭제", 100, 820, 250, 960, 310, resId = "row_delete"),
            tm(1, "삭제", 98, 820, 550, 960, 610, resId = "row_delete")
        )
        val amb = UiDuplicateDisambiguator.ambiguity(matches)
        assertFalse("차이 2 + 같은 라벨 = 1위 실행", amb.ambiguous)
    }

    @Test
    fun sameLabelExactTieWithinOnePointIsAmbiguous() {
        val matches = listOf(
            tm(0, "삭제", 100, 820, 250, 960, 310, resId = "row_delete"),
            tm(1, "삭제", 99, 820, 550, 960, 610, resId = "row_delete")
        )
        val amb = UiDuplicateDisambiguator.ambiguity(matches)
        assertTrue("동일 라벨 + 점수차 ≤ 1 = ambiguous", amb.ambiguous)
        assertEquals(1, UiDuplicateDisambiguator.AMBIGUITY_SCORE_MARGIN)
    }
}
