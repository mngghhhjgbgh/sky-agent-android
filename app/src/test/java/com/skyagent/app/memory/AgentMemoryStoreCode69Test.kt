package com.skyagent.app.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 69): 영구 메모리 스키마 분리 테스트.
 *  - 시스템 프롬프트에는 사용자가 명시한 장기 기억(facts)만 들어간다 — 일회성 작업 로그(activityLog)의 요청 원문·대상은
 *    프롬프트 빌더의 입력에 아예 들어오지 않는다(과거 "아니몬" 같은 수신자 이름이 다음 요청의 기본값으로 새던 문제).
 *  - 장기 기억 섹션은 "미지정 대상의 기본값으로 쓰지 마라"는 의미를 담는다.
 *  - 활동 로그는 보존 기간(7일)이 지나면 정리된다.
 */
class AgentMemoryStoreCode69Test {

    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun promptSectionContainsOnlyExplicitLongTermFacts() {
        val facts = listOf(
            FactMemory(1, 1_000L, "좋아하는 커피: 아메리카노"),
            FactMemory(2, 2_000L, "자주 쓰는 지도 앱: 네이버지도")
        )
        val ko = AgentMemoryStore.formatPromptSection(facts, korean = true)
        assertTrue(ko.startsWith("[장기 기억]"))
        assertTrue(ko.contains("아메리카노"))
        assertTrue(ko.contains("네이버지도"))
        assertTrue(ko.contains("기본값으로 삼지 마라"))
        assertFalse("activity log must not be part of the prompt", ko.contains("최근 시킨 일"))
        assertFalse(ko.contains("[기억하고 있는 내용]"))
    }

    @Test
    fun englishPromptSectionHasSameSemanticsAndNoHangul() {
        val facts = listOf(FactMemory(1, 1_000L, "Favorite map app: Naver Map"))
        val en = AgentMemoryStore.formatPromptSection(facts, korean = false)
        assertTrue(en.startsWith("[Saved facts]"))
        assertTrue(en.contains("Favorite map app: Naver Map"))
        assertTrue(en.contains("never as the default recipient or target"))
        assertEquals(0, hangul.findAll(en).count())
        assertFalse(en.contains("[Recent requests]"))
    }

    @Test
    fun promptSectionIsEmptyWithoutFacts() {
        assertEquals("", AgentMemoryStore.formatPromptSection(emptyList(), korean = true))
        assertEquals("", AgentMemoryStore.formatPromptSection(emptyList(), korean = false))
        assertEquals(
            "",
            AgentMemoryStore.formatPromptSection(listOf(FactMemory(1, 0L, "   ")), korean = true)
        )
    }

    @Test
    fun promptSectionRespectsMaxFacts() {
        val facts = (1..20).map { FactMemory(it.toLong(), it.toLong(), "기억 $it") }
        val ko = AgentMemoryStore.formatPromptSection(facts, korean = true, maxFacts = 3)
        assertEquals(3, ko.lines().count { it.startsWith("- ") })
        assertTrue(ko.contains("기억 3"))
        assertFalse(ko.contains("기억 4"))
    }

    @Test
    fun schemaSeparatesActivityLogFromFacts() {
        assertEquals(2, AgentMemoryStore.SCHEMA_VERSION)
        assertEquals(7L * 24L * 60L * 60L * 1000L, AgentMemoryStore.ACTIVITY_RETENTION_MS)
        assertEquals(30, AgentMemoryStore.MAX_ACTIVITY)
    }

    @Test
    fun staleActivityLogEntriesArePrunedAfterRetention() {
        val now = 10_000_000_000L
        val day = 24L * 60L * 60L * 1000L
        val entries = listOf(
            ActivityLogEntry(1, now - 2 * day, "인스타로 디엠 보내줘", "완료", true),
            ActivityLogEntry(2, now - 8 * day, "아니몬한테 디엠 보내줘", "완료", true),
            ActivityLogEntry(3, 0L, "시각 없는 항목", "완료", true)
        )
        val kept = AgentMemoryStore.pruneStaleActivity(entries, now)
        assertEquals(listOf(1L, 3L), kept.map { it.id })
    }

    @Test
    fun activityLogEntryStoresRequestAndResultForUiOnly() {
        val e = ActivityLogEntry(1, 1_700_000_000_000L, "유튜브 검색", "완료 · 검색했어요", true)
        assertEquals("유튜브 검색", e.request)
        assertEquals("완료 · 검색했어요", e.result)
        assertTrue(e.success)
    }
}
