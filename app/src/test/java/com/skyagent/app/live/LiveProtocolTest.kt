package com.skyagent.app.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 55): 시스템 프롬프트·조작 가이드 정적 계약 테스트.
 *
 * 사용자 피드백: "Ai가 어디좌표에있는 어떤걸 클릭했다고맣하능데 그렇게안하게 고쳐"
 *  - 좌표(x, y)·픽셀/정규화 좌표·번호표(tap_id)·res_id·zone·row_context·icon_hint·도구/함수 이름·
 *    JSON 필드명을 사용자에게 말하지 말고, "디엠창 들어갔어요."처럼 결과만 짧고 자연스럽게 말한다.
 *  - 영문 프롬프트·가이드에는 한글이 0자, 글자 예산(KO ≤ 6500, EN ≤ 9000)을 지킨다.
 *  - code 51~54의 Action-First·범위 경계·완료 보고 검증 지침이 그대로 남아 있는지도 확인한다.
 */
class LiveProtocolTest {

    private val ko = LiveProtocol.koreanPromptForTest()
    private val en = LiveProtocol.englishPromptForTest()
    private val koGuide = ManipulationGuide.KOREAN
    private val enGuide = ManipulationGuide.ENGLISH

    private val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")

    @Test
    fun koreanPromptForbidsSpeakingCoordinatesAndInternalTerms() {
        assertTrue(ko.contains("[말하기 — 내부 정보 낭독 금지]"))
        assertTrue(ko.contains("결과만 아주 짧고 자연스럽게 말한다"))
        assertTrue(ko.contains("\"디엠창 들어갔어요.\""))
        assertTrue(ko.contains("\"보냈어요.\""))
        assertTrue(ko.contains("\"열었어요.\""))
        assertTrue(ko.contains("클릭마다 중계하지 마라"))
        assertTrue(ko.contains("좌표·픽셀/정규화 위치"))
        assertTrue(ko.contains("배지 번호/tap_id"))
        assertTrue(ko.contains("tap_id"))
        assertTrue(ko.contains("res_id"))
        assertTrue(ko.contains("zone"))
        assertTrue(ko.contains("row_context"))
        assertTrue(ko.contains("icon_hint"))
        assertTrue(ko.contains("함수 이름"))
        assertTrue(ko.contains("JSON 필드명"))
        assertTrue(ko.contains("내부 판단용일 뿐 절대 말하지 마라"))
        assertTrue(ko.contains("오류·차단도 쉬운 말로 설명하라"))
    }

    @Test
    fun englishPromptForbidsSpeakingCoordinatesAndInternalTerms() {
        assertTrue(en.contains("[Speaking — no internal terms aloud]"))
        assertTrue(en.contains("Say only the short natural outcome"))
        assertTrue(en.contains("\"Opened your DMs.\""))
        assertTrue(en.contains("\"Sent it.\""))
        assertTrue(en.contains("No tap-by-tap narration"))
        assertTrue(en.contains("Never say coordinates, pixels"))
        assertTrue(en.contains("tap_id"))
        assertTrue(en.contains("res_id"))
        assertTrue(en.contains("zone"))
        assertTrue(en.contains("row_context"))
        assertTrue(en.contains("icon_hint"))
        assertTrue(en.contains("tool names"))
        assertTrue(en.contains("JSON fields"))
        assertTrue(en.contains("Explain failures in plain words"))
    }

    @Test
    fun guidesForbidSpeakingCoordinatesAndInternalTerms() {
        assertTrue(koGuide.contains("결과만 짧고 자연스럽게 말한다"))
        assertTrue(koGuide.contains("\"디엠창 들어갔어요.\""))
        assertTrue(koGuide.contains("절대 말하지 말고"))
        assertTrue(koGuide.contains("tap_id"))
        assertTrue(koGuide.contains("res_id"))
        assertTrue(koGuide.contains("zone"))
        assertTrue(koGuide.contains("row_context"))
        assertTrue(koGuide.contains("JSON 필드명"))
        assertTrue(koGuide.contains("클릭마다 중계하지 마라"))
        assertTrue(enGuide.contains("Tell the user only the short natural outcome"))
        assertTrue(enGuide.contains("Never say coordinates (x, y)"))
        assertTrue(enGuide.contains("tap_id"))
        assertTrue(enGuide.contains("tool names or JSON fields"))
        assertTrue(enGuide.contains("do not narrate every tap"))
    }

    @Test
    fun englishPromptAndGuideContainNoHangul() {
        assertEquals(0, hangul.findAll(en).count())
        assertEquals(0, hangul.findAll(enGuide).count())
        assertTrue(hangul.findAll(ko).count() > 100)
        assertTrue(hangul.findAll(koGuide).count() > 100)
    }

    @Test
    fun promptBudgetsAreRespected() {
        assertTrue("KO prompt ${ko.length} > 6500", ko.length <= 6500)
        assertTrue("EN prompt ${en.length} > 9000", en.length <= 9000)
    }

    @Test
    fun code60VadRestoresFullSentenceDetection() {
        // v1.2.8-test (code 60): code 59 의 400ms/HIGH 조기 절단을 되돌리고 700ms/LOW 로 복원.
        val setup = LiveProtocol.buildSetupMessage(
            modelId = "gemini-4-live",
            screenWidth = 1440,
            screenHeight = 3200,
            captureWidth = 576,
            captureHeight = 1280,
            includeThinkingConfig = false,
            english = false,
            includeContextWindowCompression = false,
            includeRecognitionTuning = true,
            includeBlockingFunctions = false,
            includeTurnCoverage = false
        ).getJSONObject("setup")
        val vad = setup.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertEquals("END_SENSITIVITY_LOW", vad.getString("endOfSpeechSensitivity"))
        assertEquals("START_SENSITIVITY_HIGH", vad.getString("startOfSpeechSensitivity"))
        assertEquals(900, vad.getInt("silenceDurationMs"))
        assertEquals(500, vad.getInt("prefixPaddingMs"))
        // 화질: MEDIA_RESOLUTION_HIGH 복원 + 한국어 앱 이름 음성 편향 어휘 ≤ 100개
        assertEquals("MEDIA_RESOLUTION_HIGH", setup.getJSONObject("generationConfig").getString("mediaResolution"))
        val vocab = setup.getJSONObject("inputAudioTranscription").getJSONArray("customVocabulary")
        assertTrue("customVocabulary count=${vocab.length()} <= 100", vocab.length() <= 100)
        val joined = (0 until vocab.length()).joinToString("|") { vocab.getString(it) }
        for (term in listOf("토스", "배민", "넷플릭스", "틱톡", "카카오맵")) {
            assertTrue("vocab has $term", joined.contains(term))
        }
        // v1.2.9-test (code 64): 오인식 변형("다엠")과 일반 동사구("열어 줘" 등)는 편향 목록에서 뺐다.
        assertTrue("vocab must not bias mis-hearing '다엠'", !joined.contains("다엠"))
        assertTrue("verb phrases stay out of vocabulary", !joined.contains("열어 줘") && !joined.contains("검색해 줘"))
        assertTrue("vocab stays curated (45~80)", vocab.length() in 45..80)
    }

    @Test
    fun earlierActionFirstAndScopeGuidanceIsKept() {
        // code 67 Action-First — code 70 에서 질문 허용 목록(3경우) 중심으로 재정리
        assertTrue(ko.contains("행동 우선"))
        assertTrue(ko.contains("허락·재확인 없이 즉시 실행"))
        assertTrue(ko.contains("순수 화면 읽기"))
        assertTrue(ko.contains("질문 허용 목록"))
        assertTrue(ko.contains("SIDE_EFFECT_NOT_REQUESTED"))
        assertTrue(ko.contains("종이비행기"))
        assertTrue(ko.contains("Direct·Messages·Inbox·Chat"))
        assertTrue(ko.contains("정상 경로 스크롤·뒤로 1회까지 허용"))
        assertTrue(en.contains("Action-first"))
        assertTrue(en.contains("closed question allowlist"))
        assertTrue(en.contains("verify on screen instead of asking"))
        assertTrue(en.contains("paper plane"))
        assertTrue(en.contains("Direct, Messages, Inbox, paper plane"))
        assertTrue(en.contains("one normal scroll/back is allowed"))
        // 시키지 않은 소셜 동작 금지·완료 보고 검증
        assertTrue(ko.contains("요청과 무관한 좋아요·리포스트·팔로우·공유·삭제 버튼은 추측으로 누르지 마라"))
        assertTrue(en.contains("Never guess-tap like/repost/follow/share/delete buttons unrelated to the goal"))
        assertTrue(ko.contains("허위 완료 보고 금지"))
        assertTrue(ko.contains("sent_verified=true"))
        assertTrue(en.contains("Verify before claiming done"))
        assertTrue(en.contains("sent_verified=true"))
        // 완료 보고 문구는 이제 '완료 주장 금지 + 화면 확인 후 계속'으로 순화됐다(질문 유도 없음)
        assertTrue(ko.contains("verification.result=unverified 면 완료라고 말하지 말고 최신 화면·ui_elements를 확인해 이어서 처리한다"))
        assertTrue(en.contains("If verification.result=unverified, do NOT claim completion; inspect the latest screen/ui_elements and continue without re-asking"))
        // 낭독 금지 규칙이 완료 보고 섹션보다 먼저 온다
        assertTrue(ko.indexOf("[말하기 — 내부 정보 낭독 금지]") < ko.indexOf("[완료 보고 — 증거 없이 말하지 마라]"))
        assertTrue(en.indexOf("[Speaking — no internal terms aloud]") < en.indexOf("[Completion report — never claim without proof]"))
        // 예전의 즉시 중단 지침이 되살아나지 않았다
        assertFalse(ko.contains("추측으로 스와이프·스크롤·주변 버튼·뒤로·홈·앱 전환을 하지 마라"))
        assertFalse(en.contains("do NOT guess by swiping, scrolling, tapping nearby buttons, Back/Home"))
        // code 67: 홈·실행형 "보여줘/알려"를 관찰전용으로 묶던 문구가 사라졌다
        assertFalse(ko.contains("질문·관찰(\"어디 있어?\", \"뭐야?\", \"알려줘\", \"보여줘\")"))
    }

    @Test
    fun code68ClarifyBalanceAndFalseNegativeGuidance() {
        // ② code 70: 질문 허용 목록 3경우(받는 사람 미지정·clarify_required·SIDE_EFFECT_NOT_REQUESTED)만 묻고,
        //    "~할까요?" 질문 템플릿은 시스템 프롬프트에서 제거됐다(과잉 질문 재발 방지).
        assertTrue(ko.contains("질문 허용 목록(아래 3가지 경우에만 묻는다)"))
        assertTrue(ko.contains("사용자에게 물을 수 있는 경우는 다음 3가지뿐이다"))
        assertTrue(ko.contains("검색·열린 탐색에는 적용하지 않는다"))
        assertTrue(ko.contains("clarify_required"))
        assertTrue(ko.contains("긍정(응/어/맞아/보내)이 오면 곧바로 실행하고 두 번 다시 묻지 마라"))
        assertFalse(ko.contains("사랑해라고 보내면 될까요?"))
        assertFalse(ko.contains("진행할까요?"))
        assertFalse(ko.contains("누를까요?"))
        assertFalse(ko.contains("해도 될까요?"))
        assertTrue(en.contains("closed question allowlist (ask ONLY in these 3 cases)"))
        assertTrue(en.contains("clarify_required"))
        assertTrue(en.contains("never ask twice"))
        assertFalse(en.contains("Should I send 'I love you'?"))
        assertFalse(en.contains("Should I proceed?"))
        assertFalse(en.contains("Shall I...?"))
        // ① 전송 False Negative — 재입력·재전송 금지·이미 보낸 글이 보이면 보고하고 멈춤
        assertTrue(ko.contains("전송 직후 같은 문구를 재입력·재전송하거나 사라진 전송 버튼 자리의 +(첨부)·카메라·마이크·스티커를 누르지 마라"))
        assertTrue(ko.contains("입력창이 비었거나 못 읽었으면 재입력·재전송하지 말고"))
        assertTrue(ko.contains("전송 미확인이어도 보낸 글이 대화에 보이면 보냈다고 보고하고 멈춰라"))
        assertTrue(en.contains("never retype or resend"))
        assertTrue(en.contains("Even if send is unverified, if the sent text is visible in the conversation report it as sent and stop"))
        assertTrue(en.contains("Never tap + / camera / mic / sticker buttons where Send used to be"))
        // ③ False Occlusion — 가려짐 오류여도 스크린샷에 뚜렷이 보이면 center로 tap(x,y) 1회
        assertTrue(ko.contains("가려짐/없음\" 오류가 났어도 최신 스크린샷에 버튼이 뚜렷이 보이면 그 버튼의 center로 tap(x,y)를 한 번 시도하라"))
        assertTrue(en.contains("try tap(x,y) on its center once"))
        assertTrue(ko.contains("화면에 뚜렷이 보이는 버튼을 \"가려져 있다\"고 말하지 마라"))
        assertTrue(en.contains("Never say a clearly visible button is hidden"))
        // 가이드(ManipulationGuide)도 같은 균형·가림 규칙을 유지한다
        val gko = ManipulationGuide.forLanguage(false)
        val gen = ManipulationGuide.forLanguage(true)
        assertTrue(gko.contains("3가지 허용 목록"))
        assertTrue(gko.contains("가려져 있어\" 오류가 났어도"))
        assertFalse(gko.contains("진행할까요?"))
        assertFalse(gko.contains("사랑해라고 보내면 될까요?"))
        assertTrue(gen.contains("3 allowlisted cases"))
        assertTrue(gen.contains("try tap(x,y) on its center once"))
        assertFalse(gen.contains("Should I proceed?"))
    }
}
