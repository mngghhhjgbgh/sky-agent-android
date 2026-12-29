package com.skyagent.app.tools

import com.skyagent.app.live.PreToolSpeechGate
import com.skyagent.app.live.UserTurnTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 77): 말 맥락(짧은 답·정정·방향 지시어·바지인·부분 전사) 회귀 테스트.
 *
 * 사용자 제보(2026-12-30 01:31 KST): "스카이 에이전트에서 말 맥락을 이해 못 하고 계속 이상한 행동을 하면서
 *  이상한 클릭을 하는데 이것 좀 고쳐줘 … 사람 말을 제대로 이해 못 하는 것 같으니까".
 *
 * 근본 원인 → 수정 매핑:
 *  - A1/A8: 바지인이 AWAITING_CLARIFY/AWAITING_CONFIRM 문맥을 INTERRUPTED 로 덮어씀 → onInterrupted(answerable, manual)
 *  - A2: AWAITING TTL 20초 → 45초(질문 답변이 20초 뒤 비동작으로 막히고 목표까지 지워짐)
 *  - A3/A4: "아니 왼쪽" 정정이 code76 NO_ACTION 게이트·확인 DENIED 로 막힘 → 단일 후속 문맥 경로
 *  - A5: 구두 질문 어미("할래", "인가요") 미감지 → QuestionMarkerPolicy 닫힌 어미 추가
 *  - A6: 1.8초 침묵이 턴을 쪼갬 → 3.5초(모델 턴 경계는 강제 분리)
 *  - A7: 답변 자막("어"/"그걸로")이 genericTapApproval 을 열어 좋아요·공유 차단 해제 → 동사 필수 + 답변 턴 false 고정
 *  - A9: 완료 직후 "첫 번째 거"/"밑에 거" 가 NO_ACTION 으로 막힘 → 완료 40초 후속 지시어 창
 */
class ContextFollowUpCode77Test {

    private val likeTarget = ActionScopeGuard.Target(label = "좋아요", resId = "row_favorite", iconHint = "like")
    private val shareTarget = ActionScopeGuard.Target(label = "공유", resId = "share_button", iconHint = "share")

    private fun sendAllowed(t: ActionScopeTracker) =
        ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects

    // ------------------------------------------------------------ A1/A8: 바지인 문맥 보존

    @Test
    fun voiceBargeInDuringAwaitingQuestionKeepsAnswerContext() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사진 찍어줘")
        t.onModelAskedQuestion()
        assertEquals("AWAITING_CLARIFY", t.currentGoalStatus())
        now += 1_000L
        // 모델이 질문을 말하는 도중 사용자가 말을 시작 → 서버 interrupted (수동 정지 아님)
        t.onInterrupted(manual = false, answerable = false)
        assertEquals("바지인은 질문 대기 문맥을 유지한다", "AWAITING_CLARIFY", t.currentGoalStatus())
        // 답이 바로 이어져 실행된다.
        t.onNewTurn("기본 카메라")
        assertNull("answer turn opens actions", t.checkTool("tap"))
        assertEquals("사진 찍어줘", t.currentGoal())
    }

    @Test
    fun voiceBargeInDuringAwaitingConfirmationKeepsPendingSlot() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        assertEquals("AWAITING_CONFIRM", t.currentGoalStatus())
        assertNotNull(t.pendingConfirmationValue())
        t.onInterrupted(manual = false)
        assertEquals("AWAITING_CONFIRM", t.currentGoalStatus())
        assertNotNull("승인 슬롯이 바지인으로 지워지지 않는다", t.pendingConfirmationValue())
        now += 500L
        t.onNewTurn("응")
        assertTrue(ActionScopeGuard.SideEffect.DELETE in t.currentProfile().allowedSideEffects)
        assertNull(t.pendingConfirmationValue())
    }

    @Test
    fun manualStopStillInterruptsAndNeedsExplicitResumeOrCorrection() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("유튜브 열어줘")
        t.onInterrupted(manual = true)
        assertEquals("INTERRUPTED", t.contextGoal().second)
        t.onNewTurn("어")
        assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, t.checkTool("tap")?.reasonCode)
        // 수동 정지 뒤에도 정정("아니 왼쪽")은 새 대상으로 이어 실행된다.
        now += 1_000L
        t.onNewTurn("아니 왼쪽")
        assertNull(t.checkTool("tap"))
    }

    @Test
    fun executingTurnInterruptedWhileSpeakingQuestionBecomesAwaitingAnswer() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사진 찍어줘")
        // 모델이 실행 중 질문을 말하던 중 바지인 — 출력 전사에 질문 어미가 있었다(answerable=true)
        t.onInterrupted(manual = false, answerable = true)
        assertEquals("AWAITING_CLARIFY", t.currentGoalStatus())
        t.onNewTurn("인스타")
        assertNull(t.checkTool("tap"))
        assertEquals("사진 찍어줘 인스타", t.currentUtterance())
    }

    // ------------------------------------------------------------ A2: TTL 45초

    @Test
    fun questionAnswerWorksUpToFortyFiveSecondsAndExpiresAfter() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사진 찍어줘")
        t.onModelAskedQuestion()
        now += 44_000L
        t.onNewTurn("기본 카메라")
        assertNull("44초 뒤 답변은 통과", t.checkTool("tap"))
        assertEquals("기본 카메라", t.currentUtterance().substringAfter("사진 찍어줘 "))

        var now2 = 1_000L
        val e = ActionScopeTracker(clock = { now2 })
        e.onNewTurn("사진 찍어줘")
        e.onModelAskedQuestion()
        now2 += 45_001L
        e.onNewTurn("일반 카메라")
        // 45초 경과 → 답변 문맥 만료: 예전처럼 원 요청(사진 찍어줘)을 합쳐 이어가지 않는다.
        assertEquals("일반 카메라", e.currentUtterance())
        assertFalse(e.currentUtterance().contains("사진 찍어줘"))
    }

    // ------------------------------------------------------------ A3/A9: 정정·후속 지시어

    @Test
    fun correctionAfterCompletionOpensFollowUpWithoutHighRiskOrSendInheritance() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타로 디엠 보내줘")
        assertTrue(sendAllowed(t))
        t.onTurnCompleted() // 완료(IDLE)
        assertNull(t.activeGoalValue())
        assertEquals("DONE", t.contextGoal().second)
        now += 5_000L
        t.onNewTurn("아니 왼쪽")
        assertFalse("correction must not inherit SEND", sendAllowed(t))
        assertFalse("genericTapApproval must stay closed", t.currentProfile().genericTapApproval)
        assertNull(t.checkTool("tap"))
        assertEquals("인스타로 디엠 보내줘 아니 왼쪽", t.currentUtterance())
        assertEquals("EXECUTING", t.currentGoalStatus())
        // 요청하지 않은 좋아요·공유는 여전히 막힌다.
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), likeTarget))
    }

    @Test
    fun correctionDoesNotInheritHighRiskDelete() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("이거 삭제 눌러")
        now += 1_000L
        t.onNewTurn("아니 그거 말고 위에 거")
        assertFalse(ActionScopeGuard.SideEffect.DELETE in t.currentProfile().allowedSideEffects)
        assertNull(t.checkTool("tap"))
    }

    @Test
    fun independentNewRequestWithAppAndVerbIsNotMergedWithOldGoal() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타로 디엠 보내줘")
        t.onTurnCompleted()
        now += 3_000L
        t.onNewTurn("아니 유튜브 열어줘")
        assertEquals("아니 유튜브 열어줘", t.currentUtterance())
        assertFalse("새 요청은 옛 목표 문맥을 합치지 않는다", t.currentUtterance().contains("디엠"))
        assertFalse(sendAllowed(t))
        assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "유튜브")))
    }

    @Test
    fun correctionShapedObservationQuestionStaysObserveOnly() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("유튜브 열어줘")
        t.onTurnCompleted()
        now += 3_000L
        t.onNewTurn("아니 이거 뭐야?")
        assertTrue(t.currentProfile().observeOnly)
        assertEquals(ActionScopeGuard.REASON_OBSERVE_ONLY, t.checkTool("tap")?.reasonCode)
    }

    @Test
    fun deicticFollowUpAfterCompletionWorksWithinWindowAndExpires() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("유튜브 열어줘")
        t.onTurnCompleted()
        now += 30_000L
        t.onNewTurn("첫 번째 거")
        assertNull(t.checkTool("tap"))
        assertEquals("EXECUTING", t.currentGoalStatus())
        assertEquals("유튜브 열어줘 첫 번째 거", t.currentUtterance())

        // 45초가 지난 완료 목표에는 맨 지시어를 열지 않는다.
        var now2 = 1_000L
        val e = ActionScopeTracker(clock = { now2 })
        e.onNewTurn("유튜브 열어줘")
        e.onTurnCompleted()
        now2 += 46_000L
        e.onNewTurn("밑에 거")
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, e.checkTool("tap")?.reasonCode)

        // 유휴(초기) 상태에서도 맨 지시어는 막힌다.
        val idle = ActionScopeTracker(clock = { 1_000L })
        idle.onNewTurn("왼쪽 거")
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, idle.checkTool("tap")?.reasonCode)
    }

    @Test
    fun pendingConfirmationCorrectionRedirectsAndPureCancelCloses() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        now += 1_000L
        t.onNewTurn("아니 왼쪽")
        assertNull("승인 슬롯 폐기", t.pendingConfirmationValue())
        assertFalse("redirect must not inherit DELETE", ActionScopeGuard.SideEffect.DELETE in t.currentProfile().allowedSideEffects)
        assertFalse(t.currentProfile().observeOnly)
        assertNull(t.checkTool("tap"))

        var now2 = 1_000L
        val c = ActionScopeTracker(clock = { now2 })
        c.onNewTurn("이거 삭제 눌러")
        c.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        c.onNewTurn("아니 취소")
        assertNull(c.pendingConfirmationValue())
        assertTrue(c.currentProfile().observeOnly)
        assertNotNull(c.checkTool("tap"))
        assertEquals("", c.currentGoal())

        var now3 = 1_000L
        val s = ActionScopeTracker(clock = { now3 })
        s.onNewTurn("인스타로 디엠 보내줘")
        s.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        s.onNewTurn("아니 보내지 마")
        assertNull(s.pendingConfirmationValue())
        assertTrue(s.currentProfile().cancelStop || s.currentProfile().observeOnly)
        assertNotNull(s.checkTool("tap"))
        assertEquals("", s.currentGoal())
    }

    @Test
    fun partialTranscriptDenialThenCorrectionStillOpensFollowUp() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사진 찍어줘")
        t.onModelAskedQuestion()
        // STT 첫 조각이 "아니" 만 먼저 도착
        t.onNewTurn("아니")
        // 같은 턴 누적 자막이 "아니 왼쪽" 으로 완성
        t.onUtterance("아니 왼쪽")
        assertNull("누적 자막 정정이 후속으로 열린다", t.checkTool("tap"))
        assertEquals("사진 찍어줘 아니 왼쪽", t.currentUtterance())
        assertEquals("EXECUTING", t.currentGoalStatus())
    }

    // ------------------------------------------------------------ A5: 질문 어미

    @Test
    fun spokenQuestionTailsAreDetectedAndNonQuestionsAreNot() {
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("어느 쪽으로 할래"))
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("기본 카메라 인가요"))
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("뭐로 할래요"))
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("어느 걸 원해"))
        assertFalse(QuestionMarkerPolicy.isStrictDirectQuestion("로딩 중인가 봐요"))
        assertFalse(QuestionMarkerPolicy.isStrictDirectQuestion("이 결과 어때요"))
        assertFalse(QuestionMarkerPolicy.isStrictDirectQuestion("이미 켜져 있는 상태인가 보네요"))
        // 마무리 의례 질문은 답 대기(AWAITING)로 열지 않는다.
        assertTrue(QuestionMarkerPolicy.isCourtesyClosingQuestion("더 도와드릴까요?"))
        val answerable = QuestionMarkerPolicy.isStrictDirectQuestion("더 도와드릴까요?") &&
            !QuestionMarkerPolicy.isCourtesyClosingQuestion("더 도와드릴까요?")
        assertFalse(answerable)
    }

    // ------------------------------------------------------------ A6: 발화 내 침묵과 턴 경계

    @Test
    fun inactivityGapMergesMidSentencePauseButModelTurnBoundaryAlwaysSplits() {
        assertEquals(3_500L, UserTurnTracker.DEFAULT_INACTIVITY_GAP_MS)
        val t = UserTurnTracker()
        val e1 = t.onInputDelta("인스타", 1_000L)
        assertTrue(e1.newTurn)
        val e2 = t.onInputDelta("열어줘", 1_000L + 2_800L)
        assertFalse("2.8초 침묵은 같은 발화로 병합", e2.newTurn)
        assertTrue(t.currentUtterance().contains("인스타"))
        assertTrue(t.currentUtterance().contains("열어줘"))
        // 모델 응답이 끝난 뒤 1.5초 만의 새 말은 간격과 무관하게 새 턴.
        t.onModelTurnComplete()
        val e3 = t.onInputDelta("유튜브", 4_300L)
        assertTrue(e3.newTurn)
        assertEquals("유튜브", t.currentUtterance().trim())
        // 바지인 뒤에도 새 턴.
        t.onModelInterrupted()
        val e4 = t.onInputDelta("카톡", 4_900L)
        assertTrue(e4.newTurn)
    }

    // ------------------------------------------------------------ A7: genericTapApproval 우회 차단

    @Test
    fun genericTapApprovalRequiresTapVerb() {
        assertFalse(ActionScopeGuard.isGenericTapApproval("어"))
        assertFalse(ActionScopeGuard.isGenericTapApproval("그걸로"))
        assertFalse(ActionScopeGuard.isGenericTapApproval("첫 번째"))
        assertFalse(ActionScopeGuard.isGenericTapApproval("응"))
        assertTrue(ActionScopeGuard.isGenericTapApproval("눌러줘"))
        assertTrue(ActionScopeGuard.isGenericTapApproval("그거 눌러줘"))
        assertTrue(ActionScopeGuard.isGenericTapApproval("두 번째 클릭해"))
        assertFalse("앱 이름이 남으면 순수 지시 탭이 아니다", ActionScopeGuard.isGenericTapApproval("인스타에서 두 번째 눌러"))
    }

    @Test
    fun answerTurnNeverOpensGenericTapOrSocialBlocks() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("사진 찍어줘")
        t.onModelAskedQuestion()
        t.onNewTurn("그걸로")
        assertFalse(t.currentProfile().genericTapApproval)
        assertNotNull("좋아요는 여전히 차단", ActionScopeGuard.evaluateTargetTap(t.currentProfile(), likeTarget))
        // 답변 자막이 누적되는 경로(onUtterance)도 genericTapApproval 을 열지 않는다.
        val a = ActionScopeTracker(clock = { now })
        a.onNewTurn("사진 찍어줘")
        a.onModelAskedQuestion()
        a.onNewTurn("기본 카메라")
        assertFalse(a.currentProfile().genericTapApproval)
        a.onUtterance("기본 카메라 그걸로")
        assertFalse(a.currentProfile().genericTapApproval)
        assertNotNull(ActionScopeGuard.evaluateTargetTap(a.currentProfile(), shareTarget))
    }

    // ------------------------------------------------------------ PreToolSpeechGate: 정정 턴도 행동 턴

    @Test
    fun correctionTurnCountsAsActionRequestForSpeechGate() {
        assertTrue(PreToolSpeechGate.analyzeActionRequestTurn("아니 왼쪽").actionRequest)
        assertTrue(PreToolSpeechGate.analyzeActionRequestTurn("그거 말고 위에 거").actionRequest)
        assertTrue("취소는 중지 발화다", ActionScopeGuard.analyze("아니 취소").cancelStop)
        assertFalse(PreToolSpeechGate.analyzeActionRequestTurn("사진 찍어").actionRequest)
        assertFalse(PreToolSpeechGate.analyzeActionRequestTurn("이 화면 뭐야?").actionRequest)
        assertTrue(PreToolSpeechGate.analyzeActionRequestTurn("이 화면 뭐야?").observeOnly)
    }

    // ------------------------------------------------------------ A10: 차단 반복은 잠금으로 수렴

    @Test
    fun repeatedBlockedInsideSameTurnLocksTheTurn() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("유튜브 열어줘")
        repeat(ActionScopeGuard.MAX_BLOCKED_ATTEMPTS) {
            t.noteBlocked(ActionScopeGuard.REASON_OTHER_APP, stopTurn = false)
        }
        assertTrue(t.isLocked())
        assertEquals(ActionScopeGuard.REASON_LOCKED, t.checkTool("tap")?.reasonCode)
    }

    // ------------------------------------------------------------ Gemini Round 2 P1: 칩(independent)·백업 창

    @Test
    fun independentChipClearsPendingConfirmationAndFollowUpContext() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        val oldPending = t.pendingConfirmationValue()
        assertNotNull(oldPending)
        // 승인·정정 키워드가 섞였어도 칩(독립 새 요청)은 옛 확인 슬롯을 승인하지 않고 폐기한다.
        t.onNewTurn("설정 확인해줘", independent = true)
        assertNull("독립 칩은 이전 확인 슬롯을 폐기한다", t.pendingConfirmationValue())
        assertFalse("독립 칩은 이전 DELETE 확인을 승인하지 않는다", ActionScopeGuard.SideEffect.DELETE in t.currentProfile().allowedSideEffects)
        assertEquals("설정 확인해줘", t.currentGoal())
        assertEquals("EXECUTING", t.currentGoalStatus())

        // 질문 대기 중 "응" 칩도 이전 질문의 답(answer)으로 소비하지 않는다.
        var now2 = 1_000L
        val q = ActionScopeTracker(clock = { now2 })
        q.onNewTurn("사진 찍어줘")
        q.onModelAskedQuestion()
        q.onNewTurn("응", independent = true)
        assertFalse("칩 \"응\"은 옛 질문의 답 턴으로 합쳐지지 않는다", q.currentUtterance().contains("사진 찍어줘"))
        assertEquals("", q.contextGoal().first)
    }

    @Test
    fun rejectedGoalBackupIsShortLivedAndDeicticNeverReadsIt() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타로 디엠 보내줘")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        // bare "아니" 거부(부분 전사) → 백업은 5초짜리
        t.onNewTurn("아니")
        assertEquals("", t.currentGoal())
        // 같은 턴 직후 누적 자막 정정은 열린다.
        t.onUtterance("아니 왼쪽")
        assertNull(t.checkTool("tap"))
        assertEquals("EXECUTING", t.currentGoalStatus())

        // 거부 10초 뒤 지시어("첫 번째 거") — 백업·거부 목표를 부활시키지 않는다.
        var now2 = 1_000L
        val r = ActionScopeTracker(clock = { now2 })
        r.onNewTurn("인스타로 디엠 보내줘")
        r.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        r.onNewTurn("아니")
        now2 += 10_000L
        r.onNewTurn("첫 번째 거")
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, r.checkTool("tap")?.reasonCode)
        assertEquals("", r.currentGoal())

        // 거부 6초 뒤에도 정정("아니 왼쪽")은 백업 5초 창을 넘어 부활하지 않는다.
        var now3 = 1_000L
        val c = ActionScopeTracker(clock = { now3 })
        c.onNewTurn("인스타로 디엠 보내줘")
        c.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        c.onNewTurn("아니")
        now3 += 6_000L
        c.onNewTurn("아니 왼쪽")
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, c.checkTool("tap")?.reasonCode)
        assertEquals("", c.currentGoal())

        // reset() 은 백업을 반드시 비운다.
        var now4 = 1_000L
        val z = ActionScopeTracker(clock = { now4 })
        z.onNewTurn("사진 찍어줘")
        z.onModelAskedQuestion()
        z.onNewTurn("아니")
        z.reset()
        z.onNewTurn("아니 왼쪽")
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, z.checkTool("tap")?.reasonCode)
    }
}
