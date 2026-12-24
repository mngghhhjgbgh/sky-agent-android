package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 62): 그리기 의도(DRAW) 큐 보강 회귀 테스트.
 *  - "동그라미 쳐줘", "밑줄 쳐줘" 가 INPUT_CUES("쳐줘")와 겹쳐 INPUT_TEXT 로 오분류되어
 *    draw_path/draw_shape 가 차단되던 문제(제미나이 Round 5 지적)를 고친다.
 *  - 반대로 "글자 쳐줘", "검색어 입력해" 같은 실제 타이핑은 INPUT_TEXT 로 남는다.
 */
class ActionScopeGuardDrawCueTest {

    @Test
    fun circleAndUnderlineKoreanDrawRequestsAreAllowsDraw() {
        for (u in listOf(
            "화면에 그림 그려줘",
            "여기 동그라미 그려줘",
            "동그라미 쳐줘",
            "밑줄 쳐줘",
            "여기서 저기로 화살표 그려줘",
            "화살표로 가리켜줘",
            "하트 그려줘",
            "draw a circle on the screen",
            "sketch a star please"
        )) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] intent DRAW", ActionScopeGuard.Intent.DRAW, p.intent)
            assertTrue("[$u] allowsDraw", p.allowsDraw)
            assertNull(
                "[$u] draw_path allowed",
                ActionScopeGuard.violationForTool(p, "draw_path", null)
            )
            assertNull(
                "[$u] draw_shape allowed",
                ActionScopeGuard.violationForTool(p, "draw_shape", null)
            )
            // 그리기 전용 턴에서 탭·스와이프는 추측으로 막는다.
            assertNotNull(ActionScopeGuard.violationForTool(p, "tap", null))
            assertNotNull(ActionScopeGuard.violationForTool(p, "swipe", null))
        }
    }

    @Test
    fun typingWordsWithTypeVerbStillClassifyAsInputText() {
        for (u in listOf("화면에 글자 쳐줘", "검색어를 입력해줘", "여기에 이름 써줘", "type hello")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] intent INPUT_TEXT", ActionScopeGuard.Intent.INPUT_TEXT, p.intent)
            assertTrue("[$u] allowsInput", p.allowsInput)
            assertFalse("[$u] allowsDraw", p.allowsDraw)
            assertNotNull(
                "[$u] draw blocked in typing turn",
                ActionScopeGuard.violationForTool(p, "draw_path", null)
            )
        }
    }

    @Test
    fun mixedDrawAndTypeRequestStaysBroadExecution() {
        val p = ActionScopeGuard.analyze("화살표 그리고 글자도 써줘")
        assertEquals(ActionScopeGuard.Intent.BROAD_EXECUTION, p.intent)
        assertTrue(p.allowsDraw)
        assertTrue(p.allowsInput)
    }

    @Test
    fun existingTapAndScrollIntentTestsAreNotRegressedByDrawCues() {
        val tap = ActionScopeGuard.analyze("인스타에서 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, tap.intent)
        assertFalse(tap.allowsDraw)
        val scroll = ActionScopeGuard.analyze("아래로 내려줘")
        assertEquals(ActionScopeGuard.Intent.NAVIGATE_SCROLL, scroll.intent)
        val obs = ActionScopeGuard.analyze("이거 뭐야?")
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, obs.intent)
        assertFalse(obs.allowsDraw)
        // "그리고" 접속사가 그리기 큐("그리…")로 오인되지 않는다(관찰 전용이 깨지지 않음)
        val andQuestion = ActionScopeGuard.analyze("이거 뭐야? 그리고 저거는?")
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, andQuestion.intent)
        val andTap = ActionScopeGuard.analyze("그리고 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, andTap.intent)
        assertFalse(andTap.allowsDraw)
    }
}
