package com.skyagent.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 51): UiReadPolicy 일반 한/영 별칭·icon_hint 확장 테스트.
 *  - 특정 앱 하드코딩이 아니라 일반 UI 라벨 별칭(디엠/DM/Direct/inbox/메시지 등)으로
 *    tap_text("디엠") 이 "DM"·"Direct"·res_id 를 찾게 한다.
 */
class UiReadPolicyAliasTest {

    @Test
    fun dmIconHintCoversCommonResIds() {
        for (id in listOf("direct_tab", "tab_direct", "action_bar_inbox_button", "inbox_button", "dm_button", "messages_entry", "chat_button")) {
            assertEquals("[$id]", "dm", UiReadPolicy.iconHint(id))
        }
        // 전송 버튼의 send 가 최우선(메시지 보내기 아이콘은 send).
        assertEquals("send", UiReadPolicy.iconHint("message_send_button"))
    }

    @Test
    fun repostIsSeparatedFromShare() {
        assertEquals("repost", UiReadPolicy.iconHint("repost_button"))
        assertEquals("repost", UiReadPolicy.iconHint("row_retweet_icon"))
        assertEquals("share", UiReadPolicy.iconHint("share_button"))
        assertEquals("share", UiReadPolicy.iconHint("forward_button"))
        assertEquals("share", UiReadPolicy.iconHint("share_forward_sheet"))
    }

    @Test
    fun newSideEffectIconHintsAreMapped() {
        assertEquals("save", UiReadPolicy.iconHint("save_button"))
        assertEquals("save", UiReadPolicy.iconHint("bookmark_toggle"))
        assertEquals("delete", UiReadPolicy.iconHint("delete_button"))
        assertEquals("delete", UiReadPolicy.iconHint("row_trash_icon"))
        assertEquals("follow", UiReadPolicy.iconHint("follow_button"))
        assertEquals("follow", UiReadPolicy.iconHint("profile_subscribe_btn"))
        assertEquals("comment", UiReadPolicy.iconHint("comment_button"))
        assertEquals("block", UiReadPolicy.iconHint("report_button"))
    }

    @Test
    fun queryVariantsExpandCommonUiSynonyms() {
        val dm = UiReadPolicy.queryVariants("디엠")
        assertTrue(dm.contains("디엠"))
        assertTrue(dm.contains("dm"))
        assertTrue(dm.contains("direct"))
        assertTrue(dm.contains("inbox"))
        assertTrue(dm.contains("메시지"))
        assertTrue(dm.contains("message"))

        val search = UiReadPolicy.queryVariants("검색")
        assertTrue(search.contains("search"))
        assertTrue(search.contains("찾기"))

        // 별칭 그룹에 없는 일반 단어는 자기 자신만 돌려준다.
        assertEquals(listOf("냥뇽녕냥"), UiReadPolicy.queryVariants("냥뇽녕냥"))
        assertEquals(emptyList<String>(), UiReadPolicy.queryVariants("   "))
        // 1글자라도 그룹에 정확히 있으면(홈) 확장한다.
        assertTrue(UiReadPolicy.queryVariants("홈").contains("home"))
    }

    @Test
    fun aliasDoesNotCrossUnrelatedGroups() {
        val like = UiReadPolicy.queryVariants("좋아요")
        assertTrue(like.contains("like"))
        assertFalse(like.contains("repost"))
        assertFalse(like.contains("share"))
        val save = UiReadPolicy.queryVariants("저장")
        assertTrue(save.contains("save"))
        assertTrue(save.contains("북마크"))
        assertFalse(save.contains("delete"))
    }
}
