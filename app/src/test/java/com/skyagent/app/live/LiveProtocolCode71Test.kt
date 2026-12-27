package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 71): "AI가 너무 모든 작업을 말로 설명하는거 같아 답답하고, 행동을 먼저하고 말을 하면 좋겠다" 대응 계약.
 *  - 시스템 프롬프트 최상단(실행 루프 직전)에 `[행동 먼저 — 단계 중 침묵]` / `[Act First — No Speech Between Steps]` 를 두고,
 *    "동작 요청이면 첫 출력은 도구 호출", "도구 호출 전·사이에는 말하지 마라", "발화는 셋뿐(최종 1문장·허용 질문·실패 1문장)"을 못 박는다.
 *  - 중간 단계 퓨샷 오염 예시("디엠창 들어갔어요." / "Opened your DMs.")와 부정 앵커용 따옴표 예문을 프롬프트·가이드에서 제거했다.
 *  - code 68~70 자산(질문 허용 목록·대상 미지정·전송 3중 검증 등)은 그대로 보존한다. (code 74: 질문 허용 목록은 4경우로 확장)
 */
class LiveProtocolCode71Test {

    private val ko = LiveProtocol.koreanPromptForTest()
    private val en = LiveProtocol.englishPromptForTest()
    private val koGuide = ManipulationGuide.KOREAN
    private val enGuide = ManipulationGuide.ENGLISH
    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun koreanPromptPutsActFirstSilenceContractBeforeTheExecutionLoop() {
        assertTrue(ko.contains("[행동 먼저 — 단계 중 침묵]"))
        assertTrue(ko.contains("첫 출력은 말이 아니라 도구 호출이다"))
        assertTrue(ko.contains("도구 호출 전·도구 사이에는 말하지 마라"))
        assertTrue(ko.contains("사전 예고·진행 중계·대기 멘트·단계 설명 금지"))
        assertTrue(ko.contains("진행은 앱 배지가 표시"))
        assertTrue(ko.contains("말할 수 있는 순간은 셋뿐이다"))
        assertTrue(ko.contains("작업을 마친 뒤 결과 1문장"))
        assertTrue(ko.contains("질문 허용 목록의 1회 확인"))
        assertTrue(ko.contains("실제 실패·차단 1문장"))
        assertTrue(ko.contains("도구 없이 답하는 화면 읽기·설명 질문만 바로 말로 답한다"))
        // 실행 루프보다 앞(먼저 읽히는 위치)에 있다.
        assertTrue(ko.indexOf("[행동 먼저 — 단계 중 침묵]") < ko.indexOf("[실행 루프 — 한 번에 도구 하나]"))
        // 말하기·완료 보고 섹션 순서 유지
        assertTrue(ko.indexOf("[말하기 — 내부 정보 낭독 금지]") < ko.indexOf("[완료 보고 — 증거 없이 말하지 마라]"))
    }

    @Test
    fun englishPromptPutsActFirstSilenceContractWithoutHangul() {
        assertTrue(en.contains("[Act First — No Speech Between Steps]"))
        assertTrue(en.contains("first output is the tool call, zero speech"))
        assertTrue(en.contains("Never speak before or between tool calls"))
        assertTrue(en.contains("no pre-announcements, narration, filler, or status"))
        assertTrue(en.contains("the app badge shows progress"))
        assertTrue(en.contains("Speak only in 3 cases"))
        assertTrue(en.contains("one short sentence after the task is done"))
        assertTrue(en.contains("the 1 allowlisted question"))
        assertTrue(en.contains("one short sentence on failure/block"))
        assertTrue(en.contains("Tool-free screen-reading/info questions: answer directly"))
        assertTrue(en.indexOf("[Act First — No Speech Between Steps]") < en.indexOf("[Execution loop — one tool at a time]"))
        assertEquals(0, hangul.findAll(en).count())
        assertEquals(0, hangul.findAll(enGuide).count())
    }

    @Test
    fun intermediateStepExampleAndNegativeAnchorsAreGone() {
        // 중간 단계(디엠창 진입)를 모범 발화로 예시하던 퓨샷 오염 제거
        assertFalse(ko.contains("디엠창 들어갔어요"))
        assertFalse(en.contains("Opened your DMs"))
        assertFalse(koGuide.contains("디엠창 들어갔어요"))
        assertFalse(enGuide.contains("Opened your DMs"))
        // 부정 앵커(따옴표 금지 예문) 금지 — 금지 항목은 행동 범주명으로만 적는다.
        for (bad in listOf("\"~할게요\"", "\"잠시만요\"", "\"눌러볼게요\"", "할게요\"")) {
            assertFalse("KO prompt must not quote forbidden preamble: $bad", ko.contains(bad))
        }
        // 최종 결과 예시는 남긴다(긍정 앵커).
        assertTrue(ko.contains("\"보냈어요.\""))
        assertTrue(ko.contains("\"못 찾았어요.\""))
        assertTrue(en.contains("\"Sent it.\""))
        // 가이드는 말하기 규칙을 중복 주입하지 않고 새 섹션을 참조한다(SSOT).
        assertTrue(koGuide.contains("말하기·침묵 규칙은 [행동 먼저 — 단계 중 침묵]·[말하기]를 따른다"))
        assertTrue(enGuide.contains("Follow the [Act First — No Speech Between Steps] and [Speaking] rules"))
    }

    @Test
    fun previousCode68To70ProtectionsRemain() {
        for (phrase in listOf(
            "행동 우선", "질문 허용 목록(아래 4가지 경우에만 묻는다)", "허락·재확인 없이 즉시 실행",
            "사용자에게 물을 수 있는 경우는 다음 4가지뿐이다", "① 받는 사람 미지정", "② 해석 불가·전송 오인식",
            "③ 부작용 차단", "검색·열린 탐색에는 적용하지 않는다", "누구에게 보낼까요?", "누구에게 어떤 내용을 보낼까요?",
            "clarify_required", "SIDE_EFFECT_NOT_REQUESTED", "긍정(응/어/맞아/보내)이 오면 곧바로 실행하고 두 번 다시 묻지 마라",
            "순수 화면 읽기", "이번 발화가 지목한 대상이 이미 ui_elements에 있으면",
            "전송 직후 같은 문구를 재입력·재전송하거나 사라진 전송 버튼 자리의 +(첨부)·카메라·마이크·스티커를 누르지 마라",
            "이미 전송한 문구는 다시 입력·재전송하지 마라",
            "입력창이 비었거나 못 읽었으면 재입력·재전송하지 말고",
            "전송 미확인이어도 보낸 글이 대화에 보이면 보냈다고 보고하고 멈춰라",
            "가려짐/없음\" 오류가 났어도 최신 스크린샷에 버튼이 뚜렷이 보이면",
            "화면에 뚜렷이 보이는 버튼을 \"가려져 있다\"고 말하지 마라",
            "sent_verified=true", "verification.result=unverified 면 완료라고 말하지 말고 최신 화면·ui_elements를 확인해 이어서 처리한다",
            "정상 경로 스크롤·뒤로 1회까지 허용", "Direct·Messages·Inbox·Chat", "종이비행기",
            "요청과 무관한 좋아요·리포스트·팔로우·공유·삭제 버튼은 추측으로 누르지 마라",
            "[장기 기억]은 사용자가 말한 호칭·선호 해석에만 참고하고, 미지정 대상의 기본값으로 쓰지 마라"
        )) {
            assertTrue("KO prompt lost code68-70 protection: $phrase", ko.contains(phrase))
        }
        for (phrase in listOf(
            "Action-first", "closed question allowlist (ask ONLY in these 4 cases)", "Ask ONLY in these 4 cases",
            "(1) Missing recipient", "(2) Unintelligible / clarify_required", "(3) Side-effect gate",
            "Not for search/browsing", "never re-ask just because you asked earlier", "never ask twice",
            "verify on screen instead of asking", "SIDE_EFFECT_NOT_REQUESTED", "clarify_required",
            "never retype or resend", "Even if send is unverified, if the sent text is visible in the conversation report it as sent and stop",
            "Never tap + / camera / mic / sticker buttons where Send used to be",
            "try tap(x,y) on its center once", "subtitles, glow, badge, cursor are not occluders",
            "Never say a clearly visible button is hidden", "one normal scroll/back is allowed",
            "Direct, Messages, Inbox, paper plane", "Never guess-tap like/repost/follow/share/delete buttons unrelated to the goal",
            "Use [Saved memory] only to interpret references or preferences — never as the default target"
        )) {
            assertTrue("EN prompt lost code68-70 protection: $phrase", en.contains(phrase))
        }
    }

    @Test
    fun budgetsStayInsideSoftCapsAfterCode71Rewrite() {
        assertTrue("KO prompt ${ko.length} > 6300", ko.length <= 6300)
        assertTrue("EN prompt ${en.length} > 8940", en.length <= 8940)
        assertTrue("KO prompt ${ko.length} > 6500", ko.length <= 6500)
        assertTrue("EN prompt ${en.length} > 9000", en.length <= 9000)
        // 이전 code 70 질문 템플릿은 되살아나지 않았다.
        assertFalse(ko.contains("할까요?"))
        assertFalse(ko.contains("진행할까요?"))
        assertFalse(en.contains("Should I proceed?"))
        assertEquals(1, Regex("누구에게 보낼까요\\?").findAll(ko).count())
        assertEquals(1, Regex("누구에게 어떤 내용을 보낼까요\\?").findAll(ko).count())
    }
}
