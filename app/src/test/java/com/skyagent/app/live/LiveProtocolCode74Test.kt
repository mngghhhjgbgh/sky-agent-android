package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 74): 실행 경로 딜레마 선택지 1회 질문 + 사진 촬영 거절 방지 계약.
 *
 * 사용자 제보 (2026-12-28 00:35~00:39 실기기 연속 발화):
 *  1. "스카이 에이전트한테 카메라로 사진찍으라니까 할수없다는데 왜 이래"
 *  2. "그리고 내가 방금 인스타를 클었다가 사진을 찍게했는데 난 일반 카메라를 원한건데 갑자기 인스타카메라를 트는데"
 *  3. "이런 딜레마 상황이 나올때는 어떤걸로할지 선택지를 물어보게해"
 *  4. "이런 상황 말고도 다른 딜레마 상황에서도 작동되게하는거지"
 *
 *  - 질문 허용 목록의 4번째 ④ "경로 딜레마"(카메라 전용이 아닌 일반 원칙): 인앱 기능(카메라·검색·공유·메모 등)과
 *    기본 앱, 또는 서로 다른 앱·계정·방식 중 둘 다 가능하고 발화가 정하지 않았을 때만 두 선택지를 1회 묻는다.
 *    대상이 명시됐거나 한쪽만 명백하면 즉시 실행, 답이 오면 다시 묻지 말고 실행한다.
 *  - 사진·촬영 요청은 CAMERA 권한/전용 도구 부재를 이유로 거절하지 않는다.
 *  - code 70/71 과잉 질문 금지 자산(금지 질문 템플릿 부재·"셋뿐" 말하기 규칙·닫힌 허용 목록)은 보존한다.
 */
class LiveProtocolCode74Test {

    private val ko = LiveProtocol.koreanPromptForTest()
    private val en = LiveProtocol.englishPromptForTest()
    private val koGuide = ManipulationGuide.KOREAN
    private val enGuide = ManipulationGuide.ENGLISH
    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun koreanPromptAddsRouteDilemmaAsFourthAllowlistedCase() {
        assertTrue(ko.contains("질문 허용 목록(아래 4가지 경우에만 묻는다)"))
        assertTrue(ko.contains("사용자에게 물을 수 있는 경우는 다음 4가지뿐이다"))
        assertTrue(ko.contains("④ 경로 딜레마"))
        // 일반 원칙: 인앱 기능 vs 기본 앱, 서로 다른 앱·계정·방식
        assertTrue(ko.contains("인앱 기능(카메라·검색·공유·메모 등)과 기본 앱"))
        assertTrue(ko.contains("다른 앱·계정·방식 중 둘 다 가능한 경우"))
        // 선택지 질문 예시(A·B 선택형 — "~할까요?" 권한 템플릿 아님)
        assertTrue(ko.contains("\"기본 카메라로 찍을까요, 인스타 카메라로 찍을까요?\""))
        // 명시·단일 경로면 즉시 실행, 답이 오면 재질문 금지
        assertTrue(ko.contains("대상이 명시됐거나(\"일반 카메라로\", \"인스타로\") 한쪽만 명백하면 바로 실행"))
        assertTrue(ko.contains("답이 오면 다시 묻지 말고 실행한다"))
        // 사진·촬영 거절 방지
        assertTrue(ko.contains("사진·촬영은 권한·도구가 없다는 이유로 거절하지 말고 카메라를 열어 셔터를 누른다"))
        // 같은 턴 해석 규칙(질문 허용 4가지)도 일관되게 갱신
        assertTrue(ko.contains("질문 허용 4가지면 그때만 한 번 묻는다"))
    }

    @Test
    fun englishPromptAddsRouteDilemmaWithoutHangul() {
        assertTrue(en.contains("closed question allowlist (ask ONLY in these 4 cases)"))
        assertTrue(en.contains("Ask ONLY in these 4 cases"))
        assertTrue(en.contains("(4) Route dilemma"))
        assertTrue(en.contains("the open app's in-app feature (camera, search, share, notes…)"))
        assertTrue(en.contains("or two apps/accounts/methods that both fit"))
        assertTrue(en.contains("\"Default camera or the Instagram camera?\""))
        assertTrue(en.contains("A named side or one obvious route: run at once"))
        assertTrue(en.contains("on the answer run immediately, never re-ask"))
        assertTrue(en.contains("Never refuse photo/capture for missing permission or tool"))
        assertTrue(en.contains("under the 4-case allowlist, ask once"))
        assertEquals(0, hangul.findAll(en).count())
        assertEquals(0, hangul.findAll(enGuide).count())
    }

    @Test
    fun overQuestioningGuardsFromCode70And71Remain() {
        // 말하기 규칙(셋뿐)은 그대로 — 딜레마 질문은 "질문 허용 목록의 1회 확인"에 포함된다.
        assertTrue(ko.contains("말할 수 있는 순간은 셋뿐이다"))
        assertTrue(ko.contains("② 질문 허용 목록의 1회 확인"))
        assertTrue(en.contains("Speak only in 3 cases"))
        assertTrue(en.contains("the 1 allowlisted question"))
        // code 70 금지 질문 템플릿 부재 유지
        assertFalse(ko.contains("할까요?"))
        assertFalse(ko.contains("진행할까요?"))
        assertFalse(ko.contains("누를까요?"))
        assertFalse(ko.contains("해도 될까요?"))
        assertFalse(en.contains("Should I proceed?"))
        assertFalse(en.contains("Shall I...?"))
        // 허락·재확인 없이 즉시 실행 원칙 유지
        assertTrue(ko.contains("명확한 요청은 허락·재확인 없이 즉시 실행하고"))
        assertTrue(en.contains("never ask permission or reconfirm"))
        // 질문 허용 목록은 여전히 닫혀 있다(딱 4가지뿐).
        assertTrue(ko.contains("사용자에게 물을 수 있는 경우는 다음 4가지뿐이다"))
        assertTrue(en.contains("Ask ONLY in these 4 cases"))
        // 받는 사람 질문 템플릿은 정확히 1회씩만 유지
        assertEquals(1, Regex("누구에게 보낼까요\\?").findAll(ko).count())
        assertEquals(1, Regex("누구에게 어떤 내용을 보낼까요\\?").findAll(ko).count())
        assertEquals(1, Regex("Who should I send it to\\?").findAll(en).count())
        assertEquals(1, Regex("Who should I send what to\\?").findAll(en).count())
    }

    @Test
    fun guidesCarryGeneralDilemmaAndPhotoRow() {
        assertTrue(koGuide.contains("4가지 허용 목록(받는 사람 미지정·clarify_required·SIDE_EFFECT_NOT_REQUESTED·경로 딜레마)"))
        assertTrue(koGuide.contains("경로 딜레마: 발화가 어느 쪽인지 정하지 않았고 인앱 기능과 기본 앱, 또는 서로 다른 앱·계정·방식 중 둘 다 가능할 때만"))
        assertTrue(koGuide.contains("| 사진 찍기·촬영 요청 |"))
        assertTrue(koGuide.contains("권한·전용 도구가 없다는 이유로 거절하지 마라"))
        assertTrue(koGuide.contains("새 촬영은 카메라 화면의 셔터를 누른다"))
        assertTrue(koGuide.contains("| 검색·공유·메모 등 경로 딜레마 |"))
        assertTrue(koGuide.contains("답을 들은 뒤 다시 묻지 마라"))
        assertTrue(enGuide.contains("4 allowlisted cases (missing recipient, clarify_required, SIDE_EFFECT_NOT_REQUESTED, route dilemma)"))
        assertTrue(enGuide.contains("Route dilemma: only when the utterance names no side"))
        assertTrue(enGuide.contains("| Photo / capture request |"))
        assertTrue(enGuide.contains("Never refuse for missing permission or tool"))
        assertTrue(enGuide.contains("| Search/share/notes route dilemma |"))
        assertTrue(enGuide.contains("Never re-ask after the answer"))
        // code 70 가이드 중복 금지 유지
        assertFalse(koGuide.contains("누구에게 보낼까요?"))
        assertFalse(enGuide.contains("Who should I send it to?"))
        assertFalse(koGuide.contains("진행할까요?"))
        assertFalse(enGuide.contains("Should I proceed?"))
    }

    @Test
    fun budgetsStayInsideCapsAfterCode74() {
        assertTrue("KO prompt ${ko.length} > 6300", ko.length <= 6300)
        assertTrue("EN prompt ${en.length} > 8940", en.length <= 8940)
        assertTrue("KO prompt ${ko.length} > 6500", ko.length <= 6500)
        assertTrue("EN prompt ${en.length} > 9000", en.length <= 9000)
        assertEquals(0, hangul.findAll(en).count())
        assertTrue(hangul.findAll(ko).count() > 100)
    }
}
