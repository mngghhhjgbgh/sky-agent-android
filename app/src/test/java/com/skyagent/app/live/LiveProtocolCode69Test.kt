package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 69): "인스타로 디엠 보내줘"처럼 받는 사람이 없는 요청에서 이전 상대·기억·목록 첫 항목을
 * 임의로 고르지 않도록 하는 시스템 프롬프트·조작 가이드 계약.
 */
class LiveProtocolCode69Test {

    private val ko = LiveProtocol.koreanPromptForTest()
    private val en = LiveProtocol.englishPromptForTest()
    private val koGuide = ManipulationGuide.KOREAN
    private val enGuide = ManipulationGuide.ENGLISH

    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun koreanPromptHasMissingTargetPrinciple() {
        // code 70: 받는 사람 미지정 원칙은 질문 허용 목록 ①로 보존되고, 검색에는 적용하지 않는다.
        assertTrue(ko.contains("받는 사람 미지정"))
        assertTrue(ko.contains("연락·전송 요청의 받는 사람이 이번 발화에 없으면 이전 대화·기억·목록 상단·고정 방·이미 열려 있던 채팅방에서 고르지 말고"))
        assertTrue(ko.contains("누구에게 보낼까요?"))
        assertTrue(ko.contains("누구에게 어떤 내용을 보낼까요?"))
        assertTrue(ko.contains("검색·열린 탐색에는 적용하지 않는다"))
        // 지목한 대상이 있을 때만 즉시 탭한다
        assertTrue(ko.contains("이번 발화가 지목한 대상이 이미 ui_elements에 있으면"))
        assertFalse(ko.contains("이미 ui_elements에 보이는 대상은 get_screen_elements를 다시 부르지 말고 바로 누른다"))
        // 장기 기억은 기본값이 아니다
        assertTrue(ko.contains("[장기 기억]은 사용자가 말한 호칭·선호 해석에만 참고하고, 미지정 대상의 기본값으로 쓰지 마라"))
        assertFalse(ko.contains("[기억하고 있는 내용]은 자연스럽게만 참고"))
        // 지목된 전송 요청만 끝까지 완수
        assertTrue(ko.contains("받는 사람·대상을 말한 전송·제출 요청"))
    }

    @Test
    fun englishPromptHasSamePrincipleWithoutHangul() {
        assertTrue(en.contains("Missing recipient: a DM/SMS/comment/reply request naming no recipient in this utterance"))
        assertTrue(en.contains("never pick one from prior turns, saved memory, the top/pinned row or an open chat"))
        assertTrue(en.contains("Who should I send it to?"))
        assertTrue(en.contains("Who should I send what to?"))
        assertTrue(en.contains("Not for search/browsing"))
        assertTrue(en.contains("If a target named in the current utterance is already in ui_elements, tap it directly."))
        assertFalse(en.contains("If the target is already in ui_elements, tap it directly."))
        assertTrue(en.contains("Use [Saved memory] only to interpret references or preferences — never as the default target"))
        assertEquals(0, hangul.findAll(en).count())
    }

    @Test
    fun promptBudgetsHoldAfterCode69Additions() {
        assertTrue("KO prompt ${ko.length} > 6500", ko.length <= 6500)
        assertTrue("EN prompt ${en.length} > 9000", en.length <= 9000)
        // 후속 패치 1~2줄을 위한 최소 여유
        assertTrue("KO prompt ${ko.length} leaves < 200 headroom", ko.length <= 6300)
        assertTrue("EN prompt ${en.length} leaves < 60 headroom", en.length <= 8940)
    }

    @Test
    fun guidesCarryTheRecipientPrinciple() {
        assertTrue(koGuide.contains("받는 사람이 이번 발화에 없으면 이전 대화·장기 기억·목록 첫 항목·고정 채팅방·이미 열려 있던 화면의 상대를 고르지 마라"))
        assertTrue(koGuide.contains("검색에는 적용하지 않는다"))
        // code 70: 질문 문구 예시는 LiveProtocol 한 곳에만 둔다(가이드 중복 주입 제거).
        assertFalse(koGuide.contains("누구에게 보낼까요?"))
        assertTrue(koGuide.contains("받는 사람이 발화에 명시된 경우에만 그 사람 채팅방에 들어가"))
        assertTrue(enGuide.contains("If the current utterance names no recipient, never pick one from prior conversation"))
        assertTrue(enGuide.contains("only when the utterance names the recipient, open that chat"))
        assertEquals(0, hangul.findAll(enGuide).count())
    }
}
