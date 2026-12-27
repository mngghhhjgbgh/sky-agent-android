package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 70): "AI가 ~할까요? 같은 질문이 다시 많아졌다" 제보 대응 계약.
 *  - (code 74 갱신) 시스템 프롬프트는 **질문 허용 목록 4가지 경우에만** 묻는다고 못 박는다(받는 사람 미지정 · clarify_required · SIDE_EFFECT_NOT_REQUESTED · 경로 딜레마).
 *  - "~할까요?" 질문 문구 예시(사랑해라고 보내면 될까요? / 진행할까요? / 누를까요? / 해도 될까요?)를 시스템 프롬프트·가이드에서 제거했다
 *    (few-shot 앵커로 작용해 정상 요청에서도 질문을 유발하던 템플릿).
 *  - 대상 미지정 원칙(code 69)은 유지하되 검색에는 적용하지 않고, 같은 대화에서 앞서 물었다는 이유로 새 요청에서 다시 묻지 않는다.
 */
class LiveProtocolCode70Test {

    private val ko = LiveProtocol.koreanPromptForTest()
    private val en = LiveProtocol.englishPromptForTest()
    private val koGuide = ManipulationGuide.KOREAN
    private val enGuide = ManipulationGuide.ENGLISH

    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun koreanPromptClosesTheQuestionAllowlist() {
        assertTrue(ko.contains("질문 허용 목록(아래 4가지 경우에만 묻는다)"))
        assertTrue(ko.contains("사용자에게 물을 수 있는 경우는 다음 4가지뿐이다"))
        assertTrue(ko.contains("① 받는 사람 미지정"))
        assertTrue(ko.contains("② 해석 불가·전송 오인식"))
        assertTrue(ko.contains("③ 부작용 차단"))
        assertTrue(ko.contains("검색·열린 탐색에는 적용하지 않는다"))
        assertTrue(ko.contains("화면에서 확인할 수 있는 것은 묻지 말고 확인하라"))
        assertTrue(ko.contains("앞서 물었다는 이유로 새 요청에서도 묻지 마라"))
        assertTrue(ko.contains("긍정(응/어/맞아/보내)이 오면 곧바로 실행하고 두 번 다시 묻지 마라"))
    }

    @Test
    fun koreanPromptNoLongerCarriesPermissionQuestionTemplates() {
        assertFalse(ko.contains("사랑해라고 보내면 될까요?"))
        assertFalse(ko.contains("진행할까요?"))
        assertFalse(ko.contains("누를까요?"))
        assertFalse(ko.contains("해도 될까요?"))
        assertFalse(ko.contains("구분이 안 되면 딱 한 번 짧게 물어라"))
        assertFalse(ko.contains("구분이 안 되면 딱 한 번 짧게 묻는다"))
        assertFalse(ko.contains("행동 우선 + 못 알아들으면 1회 확인"))
        // 질문 문구는 남은 1개(대상 미지정)만 LiveProtocol 에 격리 유지한다.
        assertFalse(ko.contains("할까요?"))
        assertEquals(1, Regex("누구에게 보낼까요\\?").findAll(ko).count())
        assertEquals(1, Regex("누구에게 어떤 내용을 보낼까요\\?").findAll(ko).count())
    }

    @Test
    fun englishPromptClosesTheQuestionAllowlistWithoutHangul() {
        assertTrue(en.contains("closed question allowlist (ask ONLY in these 4 cases)"))
        assertTrue(en.contains("Ask ONLY in these 4 cases"))
        assertTrue(en.contains("(1) Missing recipient"))
        assertTrue(en.contains("(2) Unintelligible / clarify_required"))
        assertTrue(en.contains("(3) Side-effect gate"))
        assertTrue(en.contains("Not for search/browsing"))
        assertTrue(en.contains("never re-ask just because you asked earlier"))
        assertTrue(en.contains("never ask twice"))
        assertFalse(en.contains("Should I send 'I love you'?"))
        assertFalse(en.contains("Should I proceed?"))
        assertFalse(en.contains("Shall I...?"))
        assertFalse(en.contains("ask once when truly unclear"))
        assertEquals(0, hangul.findAll(en).count())
    }

    @Test
    fun guideStopsDuplicatingQuestionTemplates() {
        assertTrue(koGuide.contains("4가지 허용 목록(받는 사람 미지정·clarify_required·SIDE_EFFECT_NOT_REQUESTED·경로 딜레마)"))
        assertTrue(koGuide.contains("검색에는 적용하지 않는다"))
        assertFalse(koGuide.contains("진행할까요?"))
        assertFalse(koGuide.contains("사랑해라고 보내면 될까요?"))
        assertFalse(koGuide.contains("해도 될까요?"))
        assertFalse(koGuide.contains("누구에게 보낼까요?"))
        assertTrue(enGuide.contains("4 allowlisted cases (missing recipient, clarify_required, SIDE_EFFECT_NOT_REQUESTED, route dilemma)"))
        assertFalse(enGuide.contains("Should I proceed?"))
        assertFalse(enGuide.contains("Should I send 'I love you'?"))
        assertFalse(enGuide.contains("Who should I send it to?"))
        assertEquals(0, hangul.findAll(enGuide).count())
    }

    @Test
    fun budgetsKeepHeadroomAfterCode70Rewrite() {
        assertTrue("KO prompt ${ko.length} > 6300", ko.length <= 6300)
        assertTrue("EN prompt ${en.length} > 8940", en.length <= 8940)
        assertTrue("KO prompt ${ko.length} > 6500", ko.length <= 6500)
        assertTrue("EN prompt ${en.length} > 9000", en.length <= 9000)
    }
}
