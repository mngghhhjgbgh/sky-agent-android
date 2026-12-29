package com.skyagent.app.tools

import org.json.JSONObject
import com.skyagent.app.live.LiveProtocol
import com.skyagent.app.live.ManipulationGuide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.2.10-test (code 77): 새 기능 회귀 테스트.
 *  1) 현재 목표·맥락 카드용 contextGoal(DONE/INTERRUPTED/백업)
 *  2) 진단 저널 DiagnosticJournal — 8턴 링버퍼, input_text 본문 마스킹, API 키·전화·이메일 마스킹, 탭 대상/stale 이유 기록
 *  3) 자주 쓰는 요청 빠른 실행 칩 QuickShortcuts — 정리·추가·삭제·저장/해독·상한
 *  4) 맥락 초기화 안전성 — reset() 은 목표·확인·확인질문 슬롯만 비우고 SendAttemptGuard(12초 중복 전송 방어)는 보존
 */
class NewFeaturesCode77Test {

    @Before
    fun setUp() {
        DiagnosticJournal.reset()
    }

    // ------------------------------------------------------------ 1) contextGoal

    @Test
    fun contextGoalShowsActiveCompletedAndInterruptedStates() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        assertEquals("" to "", t.contextGoal())
        t.onNewTurn("사진 찍어줘")
        assertEquals("사진 찍어줘" to "EXECUTING", t.contextGoal())
        t.onModelAskedQuestion()
        assertEquals("사진 찍어줘" to "AWAITING_CLARIFY", t.contextGoal())
        t.onTurnCompleted()
        assertEquals("사진 찍어줘" to "DONE", t.contextGoal())
        now += 46_000L
        assertEquals("45초 뒤 완료 표시는 사라진다", "" to "", t.contextGoal())
        // 중단 표시
        val i = ActionScopeTracker(clock = { now })
        i.onNewTurn("유튜브 열어줘")
        i.onInterrupted(manual = true)
        assertEquals("유튜브 열어줘" to "INTERRUPTED", i.contextGoal())
    }

    // ------------------------------------------------------------ 2) DiagnosticJournal

    @Test
    fun journalRecordsTurnsToolsAndTapTargetsWithSummaries() {
        DiagnosticJournal.onUserTurn("인스타에서 민수한테 디엠 보내줘")
        DiagnosticJournal.onModelOutput("보내는 중이에요")
        DiagnosticJournal.onGoal("인스타에서 민수한테 디엠 보내줘", "EXECUTING")
        DiagnosticJournal.onToolCall("input_text", JSONObject().put("text", "비밀 메시지").put("submit", true))
        DiagnosticJournal.onToolCall("tap_id", JSONObject().put("id", 3))
        DiagnosticJournal.onToolResult("tap_id", JSONObject()
            .put("status", "error")
            .put("ok", false)
            .put("reason", "stale_som_moved")
            .put("executed_now", false)
            .put("stale_tap_id", true)
            .put("live_match", "strict_ambiguous")
            .put("tapped_target", JSONObject().put("label", "보내기").put("res_id", "composer_send")
                .put("center", org.json.JSONArray().put(1010).put(2250)).put("reason", "tap_id")))
        val report = DiagnosticJournal.render(nowMs = 1_700_000_000_000L)
        assertTrue(report.contains("[Sky Agent 진단 리포트]"))
        assertTrue(report.contains("인스타에서 민수한테 디엠 보내줘"))
        assertTrue(report.contains("보내는 중이에요"))
        assertTrue(report.contains("call input_text"))
        assertTrue("input_text 본문 원문은 남기지 않는다", !report.contains("비밀 메시지"))
        assertTrue("길이만 남긴다", report.contains("[TEXT len=6]"))
        assertTrue(report.contains("call tap_id {id=3}"))
        assertTrue(report.contains("reason=stale_som_moved"))
        assertTrue(report.contains("stale_tap_id=true"))
        assertTrue(report.contains("target=보내기/composer_send(1010,2250)"))
        assertTrue(report.contains("live_match=strict_ambiguous"))
    }

    @Test
    fun journalMasksApiKeyPhoneEmailAndKeepsOnlyLastEightTurns() {
        DiagnosticJournal.onUserTurn("내 번호 010-1234-5678 이메일 hani4842@naver.com 키 AIzaSyA1234567890abcdefghijklmnopqrstuv")
        DiagnosticJournal.onModelOutput("알겠어요")
        val first = DiagnosticJournal.render(nowMs = 1_700_000_000_000L)
        assertFalse(first.contains("010-1234-5678"))
        assertFalse(first.contains("hani4842@naver.com"))
        assertFalse(first.contains("AIzaSyA1234567890abcdefghijklmnopqrstuv"))
        assertTrue(first.contains("***-****-****"))
        assertTrue(first.contains("***@***"))
        for (i in 1..12) {
            DiagnosticJournal.onUserTurn("요청 $i")
            DiagnosticJournal.onModelOutput("응답 $i")
        }
        assertEquals(DiagnosticJournal.MAX_TURNS, DiagnosticJournal.turnCount())
        val report = DiagnosticJournal.render(nowMs = 1_700_000_000_000L)
        assertFalse("오래된 턴은 밀려난다", report.contains("사용자: 요청 1\n"))
        assertTrue(report.contains("사용자: 요청 12\n"))
        assertTrue(report.contains("기록 턴: 8"))
    }

    @Test
    fun journalRebuildsGoalContextOnToolResultsEvenWithoutExplicitGoal() {
        DiagnosticJournal.onUserTurn("좋아요 눌러줘")
        DiagnosticJournal.onToolResult("tap_text", JSONObject().put("status", "error").put("ok", false)
            .put("reason_code", "UNREQUESTED_SIDE_EFFECT")
            .put("message", "요청하지 않은 좋아요는 누르지 않았어요. 010-9999-8888 로 문의"))
        DiagnosticJournal.onToolResult("wait", JSONObject().put("status", "ok").put("ok", true)
            .put("verification", JSONObject().put("result", "verified")))
        val report = DiagnosticJournal.render(nowMs = 1_700_000_000_000L)
        assertTrue(report.contains("reason=UNREQUESTED_SIDE_EFFECT"))
        assertTrue(report.contains("verification=verified"))
        assertTrue(report.contains("***-****-****"))
        assertFalse(report.contains("010-9999-8888"))
    }

    // ------------------------------------------------------------ 3) QuickShortcuts

    @Test
    fun quickShortcutsSanitizeLimitsAndRoundTrip() {
        assertEquals(4, QuickShortcuts.defaults(true).size)
        assertEquals(4, QuickShortcuts.defaults(false).size)
        assertTrue(QuickShortcuts.defaults(true).all { s -> s.any { ch -> ch.code in 0xAC00..0xD7A3 } })
        assertTrue(QuickShortcuts.defaults(false).none { s -> s.any { ch -> ch.code in 0xAC00..0xD7A3 } })

        val cleaned = QuickShortcuts.sanitize(listOf("  인스타 열어줘  ", "", "인스타 열어줘", "줄바꿈\n문구", "x".repeat(200)))
        assertEquals(3, cleaned.size)
        assertEquals("인스타 열어줘", cleaned[0])
        assertEquals("줄바꿈 문구", cleaned[1])
        assertEquals(QuickShortcuts.MAX_CHARS, cleaned[2].length)

        val added = QuickShortcuts.add(QuickShortcuts.defaults(true), "  유튜브 열어줘 ")
        assertEquals("중복은 추가되지 않는다", 4, added.size)
        val added2 = QuickShortcuts.add(added, "카톡 보내줘")
        assertEquals(5, added2.size)
        val removed = QuickShortcuts.remove(added2, "카톡 보내줘")
        assertFalse(removed.contains("카톡 보내줘"))

        val many = QuickShortcuts.sanitize((1..30).map { "요청 $it" })
        assertEquals(QuickShortcuts.MAX_COUNT, many.size)

        val encoded = QuickShortcuts.encode(added2)
        assertEquals(added2, QuickShortcuts.decode(encoded))
        assertEquals(emptyList<String>(), QuickShortcuts.decode(null))
        assertEquals(emptyList<String>(), QuickShortcuts.decode("  "))
    }

    // ------------------------------------------------------------ 4) 맥락 초기화 안전성

    @Test
    fun resetClearsContextSlotsButKeepsSendAttemptGuard() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        // 같은 시각에 전송 시도 기록(12초 중복 전송 방어) — ActionScopeTracker 와 별개 상태다.
        val sendGuard = SendAttemptGuard()
        sendGuard.record(
            SendAttemptGuard.Attempt(
                text = "안녕", packageName = "com.instagram.android", atMs = 1_000L,
                fieldCleared = true, sentVerified = true, turnId = 1L
            )
        )
        assertNotNull(t.pendingConfirmationValue())

        // 맥락 초기화 — 목표·승인 슬롯·확인 질문 슬롯이 비워진다.
        t.reset()
        assertEquals("" to "", t.contextGoal())
        assertNull(t.activeGoalValue())
        assertEquals("", t.currentGoalStatus())
        assertNull(t.pendingConfirmationValue())
        assertNull(t.pendingClarifyValue())
        assertTrue(t.currentProfile().empty)
        assertFalse(t.isLocked())

        // SendAttemptGuard 는 reset 대상이 아니다 — 12초 안 같은 전송 재시도·재입력은 여전히 막힌다.
        assertNotNull(sendGuard.lastClearedAttemptSameTurn(turnId = 1L, nowMs = 3_000L, packageName = "com.instagram.android"))
        assertNotNull(sendGuard.blockerForRetype("안녕", "com.instagram.android", 1L, 3_000L))
    }

    // ------------------------------------------------------------ 5) 프롬프트·가이드(짧은 답·정정 연장 1줄 + 예산 불변)

    @Test
    fun guideAddsShortReplyAndCorrectionContinuationLineWithinBudget() {
        assertTrue(
            ManipulationGuide.KOREAN.contains("짧은 답(\"어\", \"그거\")·정정(\"아니 왼쪽\")은 직전 질문·요청의 연장 — 되묻지 말고 이어 실행한다.")
        )
        assertTrue(
            ManipulationGuide.ENGLISH.contains("Short replies (\"yes\", \"that one\") and corrections (\"no, the left one\") continue the previous question or request — never re-ask; run it onward.")
        )
        val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")
        assertEquals("EN 가이드 한글 0자", 0, hangul.findAll(ManipulationGuide.ENGLISH).count())
        val ko = LiveProtocol.koreanPromptForTest()
        val en = LiveProtocol.englishPromptForTest()
        assertTrue("KO prompt ${ko.length} ≤ 6300", ko.length <= 6300)
        assertTrue("EN prompt ${en.length} ≤ 8940", en.length <= 8940)
        assertTrue("KO prompt ≤ 6500", ko.length <= 6500)
        assertTrue("EN prompt ≤ 9000", en.length <= 9000)
        assertEquals("EN 프롬프트 한글 0자", 0, hangul.findAll(en).count())
    }

    // ------------------------------------------------------------ Gemini Round 2 P1: 전사·목표의 계좌·카드·OTP 마스킹

    @Test
    fun journalMasksAccountCardAndOtpInTranscriptGoalAndTargets() {
        DiagnosticJournal.reset()
        DiagnosticJournal.onUserTurn("계좌 110-123-456789 로 보내줘 인증번호 482910 입력해줘", independent = false)
        DiagnosticJournal.onGoal("카드 1234-5678-9012-3456 결제 확인", "EXECUTING")
        DiagnosticJournal.onToolCall("tap_text", org.json.JSONObject().put("text", "비밀번호 482910"))
        DiagnosticJournal.onToolResult(
            "tap_text",
            org.json.JSONObject()
                .put("status", "error")
                .put("reason", "x")
                .put("tapped_target", org.json.JSONObject().put("label", "인증번호 482910"))
        )
        DiagnosticJournal.onModelOutput("인증번호 482910 를 입력할게요")
        val r = DiagnosticJournal.render()
        for (secret in listOf("110-123-456789", "1234-5678-9012-3456", "482910")) {
            assertFalse("leaked $secret", r.contains(secret))
        }
        assertTrue(r.contains("***-***-******"))
        assertTrue(r.contains("****-****-****-****"))
        assertTrue(r.contains("****"))
    }
}
