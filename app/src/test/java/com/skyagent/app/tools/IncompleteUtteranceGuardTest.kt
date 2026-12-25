package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): IncompleteUtteranceGuard — 미완성 발화 조기 실행 방어 테스트.
 */
class IncompleteUtteranceGuardTest {

    @Test
    fun connectiveEndingsAndStandaloneConnectivesAreIncomplete() {
        for (u in listOf(
            "카톡 열어서",
            "인스타 열고",
            "유튜브 켜고",
            "카톡에서",
            "인스타그램으로",
            "그리고",
            "그래서",
            "근데",
            "일단",
            "아 그리고",
            "메시지 보내려고",
            "설정 들어가면",
            "화면 보면서",
            "그거 말고",
            "찾았는데",
            "그리고 나서",
            "이거 하니까"
        )) {
            assertTrue("[$u] should be incomplete", IncompleteUtteranceGuard.isLikelyIncomplete(u))
        }
    }

    @Test
    fun completeCommandsAreNotIncomplete() {
        for (u in listOf(
            "카톡 열어줘",
            "인스타 열어",
            "유튜브 검색해줘",
            "뒤로 가",
            "더 내려",
            "설명해줘",
            "뭐야?",
            "응",
            "어",
            "해줘",
            "계속해",
            "화면에 뭐라고 써 있어?",
            "이거 눌러줘",
            "광고",
            "전화 걸어줘",
            "DM 보내줘",
            "위에 거 눌러",
            "그리고 싶어"
        )) {
            assertFalse("[$u] should be treated as complete", IncompleteUtteranceGuard.isLikelyIncomplete(u))
        }
    }

    @Test
    fun holdHappensOncePerTurnAndResetsOnNewTurn() {
        val guard = IncompleteUtteranceGuard(holdMs = 650L)
        assertEquals(650L, guard.holdMs())
        assertTrue("first hold in turn 1", guard.shouldHold(turnId = 1L, utterance = "카톡 열어서"))
        assertFalse("second hold in same turn is not allowed", guard.shouldHold(turnId = 1L, utterance = "카톡 열어서"))
        assertFalse("complete utterance never held", guard.shouldHold(turnId = 2L, utterance = "카톡 열어줘"))
        assertTrue("new turn allows one hold again", guard.shouldHold(turnId = 3L, utterance = "일단"))
        guard.resetForNewTurn()
        assertTrue("resetForNewTurn clears the per-turn limit", guard.shouldHold(turnId = 3L, utterance = "일단"))
    }

    @Test
    fun speechActivityAdvancesGenerationSoHeldCallIsCancelled() {
        val guard = IncompleteUtteranceGuard()
        val before = guard.generation()
        assertTrue(guard.shouldHold(turnId = 1L, utterance = "카톡 열어서"))
        guard.noteSpeechActivity() // 후속 음성 조각 도착
        assertTrue("generation must change to cancel the held call", guard.generation() != before)
    }
}
