package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 75): ④ 경로 딜레마 질문이 실제로 나오게 하는 프롬프트 계약.
 *
 * 사용자 제보: "그리고 고친거 질문 안하던데"
 *  - [행동 먼저] 첫 출력 = 도구 호출 규칙에 ④ 예외가 없어 선두 규칙이 ④ 를 덮었다.
 *  - ④ 에 "도구 없이 말로 묻고 턴을 끝내 답을 기다린다"는 절차가 없었다.
 *  - 기존 code 70/71/74 고정 문구(금지 질문 템플릿 부재·"말할 수 있는 순간은 셋뿐"·"질문 허용 목록 4가지"·
 *    ④ 문장·따옴표 질문 예문 부재)는 그대로 보존한다(추가만 한다).
 */
class LiveProtocolCode75Test {

    private val ko = LiveProtocol.koreanPromptForTest()
    private val en = LiveProtocol.englishPromptForTest()
    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun koreanActFirstLineGetsRouteDilemmaException() {
        assertTrue(ko.contains("동작 요청이면 첫 출력은 말이 아니라 도구 호출이다(단, ④ 경로 딜레마는 도구 없이 먼저 말로 묻는다)."))
        // code 71 고정 문구 보존
        assertTrue(ko.contains("첫 출력은 말이 아니라 도구 호출이다"))
        // 예외는 [행동 먼저] 첫 줄에 있어야 한다(선두 규칙보다 먼저 읽히게).
        assertTrue(ko.indexOf("단, ④ 경로 딜레마는 도구 없이 먼저 말로 묻는다") < ko.indexOf("도구 호출 전·도구 사이에는 말하지 마라"))
    }

    @Test
    fun koreanRouteDilemmaGetsNoToolTurnEndProcedure() {
        assertTrue(ko.contains("만 선택지 이름만 짧게 1회 묻는다 — 도구 없이 말로 묻고 턴을 끝내 답을 기다린다."))
        // code 74 고정 문구 보존
        assertTrue(ko.contains("④ 경로 딜레마"))
        assertTrue(ko.contains("선택지 이름만 짧게 1회 묻는다"))
        assertTrue(ko.contains("경로가 명시됐거나 한쪽만 명백하면 즉시 실행, 답이 오면 재질문 없이 바로 실행한다"))
        // 절차는 ④ 안(④ 경로 딜레마 ~ 긍정(응/어/맞아/보내) 사이)에 있어야 한다.
        val idx = ko.indexOf("도구 없이 말로 묻고 턴을 끝내 답을 기다린다")
        val dilemmaItem = ko.indexOf("④ 경로 딜레마: 경로가 미지정이고")
        assertTrue(dilemmaItem > 0)
        assertTrue(idx > dilemmaItem)
        assertTrue(idx < ko.indexOf("긍정(응/어/맞아/보내)"))
        // 조건 예시("예: 인스타에서 '사진 찍어줘'")는 넣지 않는다(Gemini Round 1: 카메라 전용 앵커·예산 낭비)
        assertFalse(ko.contains("예: 인스타에서"))
    }

    @Test
    fun englishActFirstAndRouteDilemmaCarryExceptions() {
        assertTrue(en.contains("first output is the tool call, zero speech (except (4) route dilemma: no tool, ask first)."))
        assertTrue(en.contains("first output is the tool call, zero speech"))
        assertTrue(en.contains("briefly name the choices once with no tool, then end the turn."))
        assertTrue(en.contains("briefly name the choices once"))
        assertTrue(en.contains("(4) Route dilemma"))
        assertTrue(en.contains("Named or obvious route → act immediately; once answered, never re-ask."))
        assertTrue(en.indexOf("(except (4) route dilemma: no tool, ask first)") < en.indexOf("Never speak before or between tool calls"))
    }

    @Test
    fun code70And71And74PinnedPhrasesAndForbiddenTemplatesRemain() {
        // 말하기 순간 3개·허용 목록 4개(문구 불변)
        assertTrue(ko.contains("말할 수 있는 순간은 셋뿐이다"))
        assertTrue(ko.contains("질문 허용 목록(아래 4가지 경우에만 묻는다)"))
        assertTrue(ko.contains("사용자에게 물을 수 있는 경우는 다음 4가지뿐이다"))
        assertTrue(ko.contains("질문 허용 4가지면 그때만 한 번 묻는다"))
        assertTrue(en.contains("Speak only in 3 cases"))
        assertTrue(en.contains("closed question allowlist (ask ONLY in these 4 cases)"))
        assertTrue(en.contains("Ask ONLY in these 4 cases"))
        // 금지 질문 템플릿(few-shot 앵커) 부재 — code 70 자산
        listOf("할까요?", "진행할까요?", "누를까요?", "해도 될까요?").forEach {
            assertFalse("KO 금지 템플릿: $it", ko.contains(it))
        }
        listOf("Should I proceed?", "Shall I", "Shall we").forEach {
            assertFalse("EN 금지 템플릿: $it", en.contains(it))
        }
        // 따옴표 질문 예문 부재(받는 사람 질문 1개만 허용)
        assertFalse(ko.contains("\"기본 카메라로"))
        assertFalse(ko.contains("인스타 카메라로 찍을까요"))
        assertFalse(en.contains("Default camera or the Instagram camera?"))
        // 사진 촬영 거절 방지·완주 계약 보존
        assertTrue(ko.contains("내장 전용 도구·권한이 없는 작업(사진 촬영·알람 등)도 거절하지 말고 해당 앱을 열어 화면 조작으로 수행한다"))
        assertTrue(ko.contains("[여러 일 — 완주]"))
        assertTrue(en.contains("[Multi-item request — finish all]"))
    }

    @Test
    fun guideStatesOpenAppIsNotAnObviousRoute() {
        // Gemini Round 2: "앱이 열려 있음 ≠ 경로 명백" — 모델이 '이미 앱이 열려 있으니 즉시 실행'으로 합리화하는 것을 차단.
        assertTrue(ManipulationGuide.KOREAN.contains("단순히 앱이 열려 있는 것만으로 인앱 경로가 명백하다고 보지 마라."))
        assertTrue(ManipulationGuide.ENGLISH.contains("An open app alone does not make its in-app route obvious."))
        assertEquals("EN 가이드 한글 0자", 0, hangul.findAll(ManipulationGuide.ENGLISH).count().toInt())
    }

    @Test
    fun promptBudgetsAndEnglishHasNoHangul() {
        assertTrue("KO 길이(테스트 상한 6300), now=${ko.length}", ko.length <= 6300)
        assertTrue("KO 길이(제품 상한 6500)", ko.length <= 6500)
        assertTrue("EN 길이(테스트 상한 8940), now=${en.length}", en.length <= 8940)
        assertTrue("EN 길이(제품 상한 9000), now=${en.length}", en.length <= 9000)
        assertEquals("EN 한글 0자", 0, hangul.findAll(en).count().toInt())
    }
}
