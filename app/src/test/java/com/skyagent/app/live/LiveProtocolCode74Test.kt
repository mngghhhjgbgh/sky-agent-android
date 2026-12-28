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
 *  - 질문 허용 목록의 4번째 ④ "경로 딜레마"(카메라 전용이 아닌 일반 원칙): 경로가 미지정이고 실행 수단이
 *    2개 이상 실제로 경합할 때(열린 앱 인앱 기능 대 기본 앱, 복수 앱·채널·계정·방식)만 선택지 이름만 짧게 1회 묻는다.
 *    경로가 명시됐거나 한쪽만 명백하면 즉시 실행, 답이 오면 재질문 없이 바로 실행한다.
 *    Gemini Round 1 반영: 따옴표 질문 예문(few-shot 질문 앵커)은 넣지 않고 구조·경계만 둔다.
 *  - 사진 촬영·알람처럼 전용 도구·권한이 없는 작업은 거절하지 않고 해당 앱을 열어 화면 조작으로 수행한다(실행 루프 1줄).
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
        // Gemini Round 2 P1: ④는 허용 목록 ①·②·③바로 뒤에 인접 배치(목록의 4번째 항목으로 읽히게).
        // v1.2.10-test (code 75): [행동 먼저] 첫 줄 예외("(단, ④ 경로 딜레마는 도구 없이 먼저 말로 묻는다)")가
        //  먼저 나오므로, 허용 목록 항목 자체("④ 경로 딜레마: 경로가 미지정이고")를 기준으로 순서를 확인한다.
        val dilemmaItem = ko.indexOf("④ 경로 딜레마: 경로가 미지정이고")
        assertTrue(dilemmaItem > 0)
        assertTrue(dilemmaItem > ko.indexOf("③ 부작용 차단"))
        assertTrue(dilemmaItem < ko.indexOf("긍정(응/어/맞아/보내)"))
        // 일반 원칙(카메라 전용 아님): 인앱 기능 vs 기본 앱, 복수 앱·채널·계정·방식
        assertTrue(ko.contains("경로가 미지정이고 실행 수단이 2개 이상 실제로 경합할 때"))
        assertTrue(ko.contains("열린 앱 인앱 기능 대 기본 앱, 복수 앱·채널·계정·방식"))
        assertTrue(ko.contains("선택지 이름만 짧게 1회 묻는다"))
        // 명시·단일 경로면 즉시 실행, 답이 오면 재질문 금지
        assertTrue(ko.contains("경로가 명시됐거나 한쪽만 명백하면 즉시 실행"))
        assertTrue(ko.contains("답이 오면 재질문 없이 바로 실행한다"))
        // Gemini Round 1: 따옴표 질문 예문(few-shot 질문 앵커) 부재 — 카메라 전용으로 좁히지 않는다
        assertFalse(ko.contains("찍을까요?"))
        assertFalse(ko.contains("\"기본 카메라로"))
        assertFalse(ko.contains("인스타 카메라로 찍을까요"))
        // 전용 도구·권한이 없는 작업도 거절하지 않는다(일반화 1줄 — 실행 루프 안)
        assertTrue(ko.contains("내장 전용 도구·권한이 없는 작업(사진 촬영·알람 등)도 거절하지 말고 해당 앱을 열어 화면 조작으로 수행한다"))
        // 같은 턴 해석 규칙(질문 허용 4가지)도 일관되게 갱신
        assertTrue(ko.contains("질문 허용 4가지면 그때만 한 번 묻는다"))
    }

    @Test
    fun englishPromptAddsRouteDilemmaWithoutHangul() {
        assertTrue(en.contains("closed question allowlist (ask ONLY in these 4 cases)"))
        assertTrue(en.contains("Ask ONLY in these 4 cases"))
        assertTrue(en.contains("(4) Route dilemma"))
        // Gemini Round 2 P1: (4)는 (3) 바로 뒤, 승인 문장 앞에 인접 배치.
        assertTrue(en.indexOf("(4) Route dilemma") > en.indexOf("(3) Side-effect gate"))
        assertTrue(en.indexOf("(4) Route dilemma") < en.indexOf("On a short affirmative"))
        assertTrue(en.contains("ONLY when no route is named and 2+ real paths compete"))
        assertTrue(en.contains("open app's in-app feature vs default app, or competing apps/channels/accounts/methods"))
        assertTrue(en.contains("briefly name the choices once"))
        assertTrue(en.contains("Named or obvious route → act immediately; once answered, never re-ask."))
        assertTrue(en.contains("Never refuse tasks lacking a dedicated tool/permission (photo capture, alarms, etc.); open the relevant app and use UI controls."))
        // Gemini Round 1: 따옴표 질문 예문 부재
        assertFalse(en.contains("Default camera or the Instagram camera?"))
        assertFalse(en.contains("which one ("))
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
        // ④에 따옴표 질문 예문을 다시 넣지 않는다(code 70 few-shot 앵커 회귀 방지)
        assertFalse(Regex("[\"'].*찍을까요").containsMatchIn(ko))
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
        assertTrue(koGuide.contains("경로 딜레마: 경로가 미지정이고 인앱 기능과 기본 앱, 또는 서로 다른 앱·채널·계정·방식 중 둘 이상이 실제로 경합할 때만"))
        assertTrue(koGuide.contains("경로가 명시됐거나(\"인스타에서 사진 찍어줘\"처럼 앱 이름만 있어도 포함)"))
        assertTrue(koGuide.contains("① 이미 그 기능 화면 안(카메라 뷰파인더·검색창·채팅 입력창)"))
        assertTrue(koGuide.contains("② 홈·무관한 앱 위라 인앱 경합이 없고 기본 앱 하나만 명백"))
        assertTrue(koGuide.contains("③ 열린 앱에 인앱 기능이 없거나 가능한 앱·계정이 하나뿐"))
        assertTrue(koGuide.contains("| 사진 찍기·촬영 요청 |"))
        assertTrue(koGuide.contains("권한·전용 도구가 없다는 이유로 거절하지 마라"))
        assertTrue(koGuide.contains("새 촬영은 카메라 화면의 셔터를 누른다"))
        // Gemini Round 2 P1: 가이드 카메라 행은 KO/EN 모두 비인용 선택지 이름(질문문 앵커 아님)으로 대칭
        assertTrue(koGuide.contains("기본 카메라와 이 앱 카메라 중 선택지를 이름만 짧게 1회 확인"))
        assertTrue(enGuide.contains("ask once with just the option names (default camera vs this app's camera)"))
        // Gemini Round 2: EN 카메라 행에도 KO 와 대칭으로 "명시됐거나 한쪽만 보이면 바로 진행" 추가
        assertTrue(enGuide.contains("If named (e.g. default camera, Instagram) or only one is visible, run directly."))
        assertFalse(koGuide.contains("\"기본 카메라 vs 이 앱 카메라\""))
        assertFalse(enGuide.contains("\"Default camera or this app's camera?\""))
        assertTrue(koGuide.contains("| 검색·공유·메모 등 경로 딜레마 |"))
        assertTrue(koGuide.contains("답을 들은 뒤 다시 묻지 마라"))
        assertTrue(enGuide.contains("4 allowlisted cases (missing recipient, clarify_required, SIDE_EFFECT_NOT_REQUESTED, route dilemma)"))
        assertTrue(enGuide.contains("Route dilemma: only when no route is named and an in-app feature and the default app, or two apps/channels/accounts/methods, truly compete"))
        assertTrue(enGuide.contains("even an app name like \"take a photo in Instagram\""))
        assertTrue(enGuide.contains("(1) already inside that feature screen (camera viewfinder, search field, chat composer)"))
        assertTrue(enGuide.contains("(2) on Home or an unrelated app with no in-app rival and one obvious default"))
        assertTrue(enGuide.contains("(3) the open app has no in-app feature or only one app/account can do it"))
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
