package com.skyagent.app.tools

import com.skyagent.app.live.ManipulationGuide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 76): "시키지 않은 작업" 전면 차단 회귀 테스트.
 *
 * 사용자 제보(2026-12-28 15:55 KST): "또 하라한절도 없는 작업을해 고쳐 전체적으로 완벽히 고쳐".
 *  F1 비동작 발화 게이트(잡담·평서문·상태 질문·잡음 → 동작 도구 전부 차단)
 *  F2 중지·취소 발화 → 동작 도구 전부 차단
 *  F3 턴 권한 수명주기(turnClosed) — 완료·바레인·세션 시작 뒤 잔존 권한 toolCall 차단
 *  F4 모델 질문 → 답변 대기(AWAITING_CLARIFY) → 답변 턴이 원래 요청을 이어서 실행
 *  F5 넛지는 빈 전사·IDLE 목표에서 발동하지 않음
 *  F6 요청하지 않은 좋아요·리포스트·공유·팔로우는 질문 없이 차단(대상 없는 순수 탭·승인은 예외)
 *  F7 발화가 지목한 앱이 아닌 다른 앱 열기 차단(발화에 앱이 없으면 허용)
 *  F9 가이드·도구 힌트의 "요청 범위가 끝나면 멈춘다" 계약
 */
class UnrequestedActionCode76Test {

    private val likeTarget = ActionScopeGuard.Target(label = "좋아요", resId = "row_favorite", iconHint = "like")
    private val repostTarget = ActionScopeGuard.Target(label = "리포스트", resId = "repost_btn", iconHint = "repost")
    private val shareTarget = ActionScopeGuard.Target(label = "공유", resId = "share_button", iconHint = "share")
    private val followTarget = ActionScopeGuard.Target(label = "팔로우", resId = "follow_button", iconHint = "follow")
    private val saveTarget = ActionScopeGuard.Target(label = "저장", resId = "save_button", iconHint = "save")
    private val searchTarget = ActionScopeGuard.Target(label = "검색", resId = "search_button", iconHint = "search")
    private val shutterTarget = ActionScopeGuard.Target(label = "사진 찍기", desc = "사진 찍기", resId = "camera:id/shutter", iconHint = "camera")

    private val actionTools = listOf(
        "tap", "tap_id", "tap_text", "swipe", "scroll", "input_text",
        "open_app", "press_back", "press_home", "execute_actions", "draw_path", "draw_shape"
    )

    private fun args(app: String = "", pkg: String = "") = ActionScopeGuard.ToolIntentArgs(appName = app, packageName = pkg)

    // ------------------------------------------------------------ F1: 비동작 발화

    @Test
    fun chatterStatementsStateQuestionsAndNoiseBlockEveryActionTool() {
        val nonAction = listOf(
            "오늘 날씨 좋다", "심심하다", "어제 뭐 했어", "지금 이상하네", "음...", "응", "어", "ok"
        )
        for (u in nonAction) {
            val p = ActionScopeGuard.analyze(u)
            assertTrue("[$u] noActionRequest", p.noActionRequest)
            assertFalse("[$u] not observeOnly (별도 사유)", p.observeOnly)
            assertFalse("[$u] not action request", p.actionRequest)
            for (tool in actionTools) {
                val b = ActionScopeGuard.violationForTool(p, tool, null)
                assertNotNull("[$u] $tool must be blocked", b)
                assertEquals("[$u] $tool reason", ActionScopeGuard.REASON_NO_ACTION_REQUEST, b!!.reasonCode)
                assertTrue("[$u] $tool stops the turn", b.stopTurn)
                assertFalse("[$u] $tool never asks a question", b.message.contains("?"))
            }
            // 대상 탭 검사도 같은 사유로 막는다(부작용 게이트 질문이 아니라 비동작 차단).
            val tb = ActionScopeGuard.evaluateTargetTap(u, likeTarget)
            assertNotNull("[$u] tap target blocked", tb)
            assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, tb!!.reasonCode)
            // 읽기 전용 도구는 항상 통과한다.
            assertNull(ActionScopeGuard.violationForTool(p, "wait", null))
            assertNull(ActionScopeGuard.violationForTool(p, "ui_elements", null))
        }
        // 상태 질문("와이파이 켜져 있어?", "배터리 몇이야?")은 기존처럼 OBSERVE_ONLY 로 막힌다(조작 불가·말로 답).
        for (q in listOf("배터리 몇이야?", "와이파이 켜져 있어?", "방금 뭐한거야?")) {
            val p = ActionScopeGuard.analyze(q)
            assertTrue("[$q] observeOnly", p.observeOnly)
            assertFalse("[$q] not action request", p.actionRequest)
            val b = ActionScopeGuard.violationForTool(p, "tap", null)
            assertNotNull("[$q] tap blocked", b)
            assertEquals(ActionScopeGuard.REASON_OBSERVE_ONLY, b!!.reasonCode)
        }
        // 순수 관찰 질문 사유 비교(기존 동작 보존).
        val o = ActionScopeGuard.violationForTool(ActionScopeGuard.analyze("이거 뭐야?"), "tap", null)
        assertEquals(ActionScopeGuard.REASON_OBSERVE_ONLY, o?.reasonCode)
    }

    @Test
    fun trackerBlocksActionsOnNonActionTurnButAllowsReadOnlyTools() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("오늘 날씨 좋다")
        val b = t.checkTool("tap")
        assertNotNull(b)
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, b!!.reasonCode)
        assertNull("read-only tool always passes", t.checkTool("wait"))
        assertNull("read-only tool always passes", t.checkTool("get_ui_tree"))
        assertNull("read-only tool always passes", t.checkTool("highlight_screen"))
    }

    @Test
    fun genuineActionRequestsStillExecute() {
        val requests = listOf(
            "유튜브 열어줘", "설정 열어", "사진 찍어줘", "인스타", "그게 아니라 카톡으로",
            "볼륨 좀 줄여줄래?", "이거 지워줘", "클릭해줘", "뒤로 가", "켜", "인스타 디엠 눌러",
            "이거 좋아요 눌러", "유튜브 열어서 노래 검색하고 첫 번째 틀어줘"
        )
        for (u in requests) {
            val p = ActionScopeGuard.analyze(u)
            assertFalse("[$u] must be an action request", p.noActionRequest)
            assertFalse("[$u] not observeOnly", p.observeOnly)
            assertTrue("[$u] actionRequest flag", p.actionRequest)
            assertEquals("[$u] EXECUTE", ActionScopeGuard.Intent.EXECUTE, p.intent)
            assertNull("[$u] tap allowed", ActionScopeGuard.violationForTool(p, "tap", null))
        }
    }

    // ------------------------------------------------------------ F2: 중지·취소

    @Test
    fun cancelStopWordsBlockEveryActionToolAndCloseGoal() {
        for (u in listOf("그만", "그만해", "하지마", "취소", "멈춰", "됐어", "스탑", "stop")) {
            val p = ActionScopeGuard.analyze(u)
            assertTrue("[$u] cancelStop", p.cancelStop)
            assertEquals("[$u] EXECUTE (code 64 계약 유지)", ActionScopeGuard.Intent.EXECUTE, p.intent)
            assertTrue("[$u] allowsBack 유지", p.allowsBack)
            for (tool in actionTools) {
                val b = ActionScopeGuard.violationForTool(p, tool, null)
                assertNotNull("[$u] $tool must be blocked", b)
                assertEquals("[$u] $tool reason", ActionScopeGuard.REASON_CANCEL_STOP, b!!.reasonCode)
                assertTrue(b.stopTurn)
            }
            assertEquals(
                ActionScopeGuard.REASON_CANCEL_STOP,
                ActionScopeGuard.evaluateTargetTap(u, shutterTarget)?.reasonCode
            )
            assertNull(ActionScopeGuard.violationForTool(p, "wait", null))
        }
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        assertNull(t.checkTool("swipe"))
        t.onNewTurn("그만!")
        assertEquals("", t.currentGoal())
        val late = t.checkTool("swipe")
        assertNotNull("late toolCall after stop is blocked", late)
        assertEquals(ActionScopeGuard.REASON_CANCEL_STOP, late!!.reasonCode)
    }

    // ------------------------------------------------------------ F3: 턴 권한 수명주기

    @Test
    fun sessionStartAndCompletedTurnRejectToolCallsWithoutNewRequest() {
        // 세션 시작 직후(사용자 발화 없음) — 빈 프로필의 fail-open 으로 아무 도구나 실행되던 경로 차단.
        val fresh = ActionScopeTracker(clock = { 1_000L })
        assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, fresh.checkTool("tap")?.reasonCode)
        assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, fresh.checkTool("open_app", args("유튜브"))?.reasonCode)
        assertNull(fresh.checkTool("wait"))

        // 요청 → 실행 → 턴 완료 → 재연결 직후 스스로 toolCall(사용자 발화 없음) → 차단.
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("유튜브 열어줘")
        assertNull(t.checkTool("open_app", args("YouTube", "com.google.android.youtube")))
        t.onTurnCompleted(keepForPendingWork = false)
        assertEquals("", t.currentGoal())
        for (tool in listOf("tap", "scroll", "open_app", "input_text", "execute_actions")) {
            val b = t.checkTool(tool)
            assertNotNull("[$tool] after completion must be blocked", b)
            assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, b!!.reasonCode)
        }
        // 완료 뒤 맨 \"어/응\" 맞장구는 권한을 다시 열지 않는다.
        t.onNewTurn("어")
        assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, t.checkTool("tap")?.reasonCode)
        assertEquals("", t.currentGoal())
        // 명시적 재개(\"계속해\")만 180초 안에 goal 과 권한을 되살린다.
        t.onNewTurn("계속해")
        assertNull("explicit resume reopens", t.checkTool("tap"))
        assertEquals("유튜브 열어줘", t.currentGoal())
    }

    @Test
    fun interruptAndPendingWorkKeepAuthorityLifecycle() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("유튜브 열어줘")
        assertNull(t.checkTool("scroll"))
        t.onInterrupted()
        assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, t.checkTool("tap")?.reasonCode)
        // 바레인 뒤 새 요청이 오면 다시 열린다.
        t.onNewTurn("설정 열어")
        assertNull(t.checkTool("tap"))

        // 남은 작업(넛지·정정·배치 잔여)이 있으면 턴 완료 뒤에도 권한을 유지한다.
        val w = ActionScopeTracker(clock = { 1_000L })
        w.onNewTurn("유튜브 열어줘")
        w.onTurnCompleted(keepForPendingWork = true)
        assertNull("pending work keeps the turn open", w.checkTool("tap"))

        // 부작용 승인 대기(pendingConfirmation)는 턴을 닫아 둔다 — 답("응")이 오면 승인 경로가 다시 연다.
        val c = ActionScopeTracker(clock = { 1_000L })
        c.onNewTurn("인스타에서 디엠 눌러")
        c.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        c.onTurnCompleted()
        assertEquals("awaiting answer closes the turn", ActionScopeGuard.REASON_TURN_CLOSED, c.checkTool("tap")?.reasonCode)
        c.onNewTurn("응")
        assertNull("approval opens the turn again", c.checkTool("tap"))
    }

    @Test
    fun ekolessToolCallAfterMidTurnObserveQuestionIsBlocked() {
        // 같은 턴 누적 자막이 관찰 질문으로 바뀌면 프로파일이 조작을 막는다(기존 동작 보존 확인).
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서")
        t.onUtterance("이 화면 뭐야?")
        assertEquals(ActionScopeGuard.REASON_OBSERVE_ONLY, t.checkTool("tap")?.reasonCode)
        // 같은 턴 자막이 잡담으로 바뀌어도 마찬가지다.
        val t2 = ActionScopeTracker(clock = { 1_000L })
        t2.onNewTurn("인스타에서")
        t2.onUtterance("배터리가 부족하네")
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, t2.checkTool("tap")?.reasonCode)
    }

    // ------------------------------------------------------------ F4: 모델 질문 → 답변 대기

    @Test
    fun modelQuestionAwaitsAnswerAndAnswerTurnContinuesOriginalGoal() {
        val t = ActionScopeTracker(clock = { 10_000L })
        t.onNewTurn("인스타에서 사진 찍어줘")
        t.onTurnCompleted(keepForPendingWork = false)
        assertEquals("", t.currentGoal())
        // 모델이 도구 없이 말로 질문하고 턴을 끝냄 → 답변 대기.
        t.onModelAskedQuestion()
        assertEquals("AWAITING_CLARIFY", t.currentGoalStatus())
        assertEquals("인스타에서 사진 찍어줘", t.currentGoal())
        // 대기 중에는 스스로 toolCall 을 다시 호출하지 못한다.
        assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, t.checkTool("tap")?.reasonCode)

        // 선택지 답변(\"기본 카메라로\") → 원래 요청을 유지한 채 EXECUTE 로 이어서 실행.
        t.onNewTurn("기본 카메라로")
        assertFalse(t.isLocked())
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
        assertEquals("인스타에서 사진 찍어줘", t.currentGoal())
        assertTrue(t.currentUtterance().startsWith("인스타에서 사진 찍어줘"))
        assertNull(t.checkTool("tap"))
        assertNull("answer names default camera — camera app allowed", t.checkTool("open_app", args("카메라")))
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), shutterTarget))
    }

    @Test
    fun modelQuestionAnswerExpiresAndCancelClosesIt() {
        var now = 10_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타에서 사진 찍어줘")
        t.onTurnCompleted(false)
        t.onModelAskedQuestion()
        // 20초 TTL 경과 뒤의 발화는 답변이 아니라 새 발화로 처리한다.
        now += ActionScopeTracker.AWAITING_GOAL_TTL_MS + 1L
        t.onNewTurn("일반")
        assertEquals("", t.currentGoal())
        assertEquals(ActionScopeGuard.REASON_NO_ACTION_REQUEST, t.checkTool("tap")?.reasonCode)

        // 답변 대기 중 \"그만/취소\"는 답이 아니라 중지다.
        var n2 = 10_000L
        val c = ActionScopeTracker(clock = { n2 })
        c.onNewTurn("인스타에서 사진 찍어줘")
        c.onTurnCompleted(false)
        c.onModelAskedQuestion()
        n2 += 1_000L
        c.onNewTurn("그만")
        assertEquals("", c.currentGoal())
        assertEquals(ActionScopeGuard.REASON_CANCEL_STOP, c.checkTool("tap")?.reasonCode)
    }

    @Test
    fun dilemmaAnswerNamingInstagramBlocksDefaultCameraOpen() {
        val t = ActionScopeTracker(clock = { 10_000L })
        t.onNewTurn("사진 찍어줘")
        t.onTurnCompleted(false)
        t.onModelAskedQuestion()
        t.onNewTurn("인스타")
        assertEquals("사진 찍어줘", t.currentGoal())
        val other = t.checkTool("open_app", args("카메라"))
        assertNotNull("named Instagram — default camera is another app", other)
        assertEquals(ActionScopeGuard.REASON_OTHER_APP, other!!.reasonCode)
        assertNull(t.checkTool("open_app", args("인스타그램", "com.instagram.android")))
    }

    // ------------------------------------------------------------ F6: 비요청 소셜 부작용

    @Test
    fun unrequestedSocialSideEffectsAreBlockedSilently() {
        val p = ActionScopeGuard.analyze("인스타에서 디엠 눌러")
        for (target in listOf(likeTarget, repostTarget, shareTarget, followTarget)) {
            val b = ActionScopeGuard.evaluateTargetTap(p, target)
            assertNotNull("${target.label} blocked", b)
            assertEquals(ActionScopeGuard.REASON_UNREQUESTED_SIDE_EFFECT, b!!.reasonCode)
            assertEquals(ActionScopeGuard.NEXT_DO_REQUESTED_ONLY, b.nextAction)
            assertFalse("no turn lock", b.stopTurn)
            assertFalse("no question", b.message.contains("?"))
            assertTrue(b.message.contains(target.label))
        }
        // 저장(설정 저장 버튼 오차단 방지)·검색(탐색)은 종전처럼 허용.
        assertNull(ActionScopeGuard.evaluateTargetTap(p, saveTarget))
        assertNull(ActionScopeGuard.evaluateTargetTap(p, searchTarget))
        // 사용자가 그 동작을 말했으면 허용.
        assertNull(ActionScopeGuard.evaluateTargetTap("이거 좋아요 눌러", likeTarget))
        assertNull(ActionScopeGuard.evaluateTargetTap("이거 공유해줘", shareTarget))
        // 대상 없는 순수 탭·승인은 예외.
        assertNull(ActionScopeGuard.evaluateTargetTap("그거 눌러줘", likeTarget))
        assertNull(ActionScopeGuard.evaluateTargetTap("눌러줘", followTarget))
        // 대상을 지목한 탭은 예외가 아니다.
        assertNotNull(ActionScopeGuard.evaluateTargetTap("인스타에서 두 번째 눌러", likeTarget))
    }

    // ------------------------------------------------------------ F7: 다른 앱 열기

    @Test
    fun namedBrandAppBlocksOpeningADifferentApp() {
        val p = ActionScopeGuard.analyze("유튜브 열어줘")
        assertNull(ActionScopeGuard.violationForTool(p, "open_app", args("YouTube", "com.google.android.youtube")))
        val other = ActionScopeGuard.violationForTool(p, "open_app", args("인스타그램", "com.instagram.android"))
        assertNotNull(other)
        assertEquals(ActionScopeGuard.REASON_OTHER_APP, other!!.reasonCode)
        assertFalse(other.stopTurn)
        assertNotNull("camera is not the named app either", ActionScopeGuard.violationForTool(p, "open_app", args("카메라")))

        // 발화가 브랜드 앱을 지목하지 않으면 자유롭게 연다.
        for (u in listOf("사진 찍어줘", "설정 열어", "알람 설정해줘", "문자 보내줘")) {
            assertNull("[$u] no named brand app", ActionScopeGuard.violationForTool(ActionScopeGuard.analyze(u), "open_app", args("유튜브")))
        }
        // 발화에 언급된 앱은 연다.
        val k = ActionScopeGuard.analyze("카톡으로 보내줘")
        assertNull(ActionScopeGuard.violationForTool(k, "open_app", args("KakaoTalk", "com.kakao.talk")))
        assertNotNull(ActionScopeGuard.violationForTool(k, "open_app", args("인스타그램", "com.instagram.android")))
    }

    // ------------------------------------------------------------ F9: 가이드·힌트

    @Test
    fun guideAndHintCarryStopWhenDoneDiscipline() {
        val ko = ManipulationGuide.KOREAN
        val en = ManipulationGuide.ENGLISH
        assertTrue(ko.contains("시키지 않은 일 금지"))
        assertTrue(ko.contains("그 자리에서 멈춘다"))
        assertTrue(ko.contains("질문·잡담·평서문·관찰·추임새·깨진 전사·배경음에는 어떤 조작도 하지 않는다"))
        assertTrue(en.contains("never do what the user did not ask"))
        assertTrue(en.contains("stop right there"))
        assertTrue(en.contains("wait for the answer without acting"))
        assertEquals("EN 가이드 한글 0자", 0, Regex("[\\uAC00-\\uD7A3\\u3131-\\u318E]").findAll(en).count())
        val hint = ToolResultPolicy.nextStepHint()
        assertTrue(hint.contains("STOP as soon as the requested scope is done"))
        assertTrue(hint.contains("call the next tool silently without speaking"))
        assertFalse(hint.contains("tell the user"))
    }

    // ------------------------------------------------------------ Gemini Round 2 보강 (P0-1 / P1-1 / P1-2 / P2)

    @Test
    fun stateQuestionsWithoutQuestionMarkStayObserveAndSingleSyllableChatterStaysNoAction() {
        // P1-2: “켜/꺼”가 일반 부분문자열 큐에서 빠졌고, 상태 질문은 물음표 없어도 OBSERVE_ONLY 로 선차단된다.
        for (q in listOf("와이파이 켜져 있어", "불 꺼져 있어", "배터리 몇이야", "지금 왜 이래")) {
            val p = ActionScopeGuard.analyze(q)
            assertTrue("[$q] observeOnly", p.observeOnly)
            assertFalse("[$q] not actionRequest", p.actionRequest)
            assertEquals(
                ActionScopeGuard.REASON_OBSERVE_ONLY,
                ActionScopeGuard.violationForTool(p, "tap", null)?.reasonCode
            )
        }
        // “켜/꺼”를 포함한 잡담·평서문은 동작 요청이 아니어야 한다(비동작 또는 관찰 전용으로 막힘).
        for (u in listOf("지켜보고 있어", "이상하게 느껴져", "내 꺼야", "비켜")) {
            val p = ActionScopeGuard.analyze(u)
            assertFalse("[$u] must not be action request", p.actionRequest)
            assertTrue("[$u] non-action (noAction or observe)", p.noActionRequest || p.observeOnly)
            assertNotNull("[$u] tap blocked", ActionScopeGuard.violationForTool(p, "tap", null))
        }
        // 문장 끝 단독 제어는 계속 동작 요청이다.
        for (u in listOf("불 켜", "와이파이 꺼", "켜줘", "꺼봐")) {
            val p = ActionScopeGuard.analyze(u)
            assertFalse("[$u] actionRequest", p.noActionRequest)
            assertTrue("[$u] actionRequest flag", p.actionRequest)
        }
    }

    @Test
    fun approvalAndContinuationDoNotOpenGenericTapOrSocialBlocks() {
        // P0-1: allAllowed(승인·이어가기)가 genericTapApproval 을 열지 않는다 — 좋아요·공유 등이 여전히 막힌다.
        var now = 10_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        t.onNewTurn("응")
        assertFalse("approval must not open genericTapApproval", t.currentProfile().genericTapApproval)
        assertEquals(
            ActionScopeGuard.REASON_UNREQUESTED_SIDE_EFFECT,
            ActionScopeGuard.evaluateTargetTap(t.currentProfile(), likeTarget)?.reasonCode
        )
        // 이어가기도 마찬가지다.
        val c = ActionScopeTracker(clock = { now })
        c.onNewTurn("디엠 보내")
        c.onNewTurn("계속해")
        assertFalse("continuation must not open genericTapApproval", c.currentProfile().genericTapApproval)
        assertEquals(
            ActionScopeGuard.REASON_UNREQUESTED_SIDE_EFFECT,
            ActionScopeGuard.evaluateTargetTap(c.currentProfile(), shareTarget)?.reasonCode
        )
        // 정직히 그 동작을 말한 경우만 허용된다.
        assertNull(ActionScopeGuard.evaluateTargetTap(ActionScopeGuard.analyze("이거 좋아요 눌러"), likeTarget))
    }

    @Test
    fun interruptedGoalNeedsExplicitResumeWord() {
        // P2-1: 바지인(INTERRUPTED) 뒤 우발적 "어/응" 추임새로는 턴이 열리지 않는다.
        var now = 10_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("유튜브 열어줘")
        t.onInterrupted()
        now += 1_000L
        t.onNewTurn("어")
        assertEquals(ActionScopeGuard.REASON_TURN_CLOSED, t.checkTool("tap")?.reasonCode)
        // 명시 재개어면 40초 안에 열린다.
        now += 1_000L
        t.onNewTurn("계속해")
        assertNull(t.checkTool("tap"))
    }

    @Test
    fun transcriptHoldWindowOnlyWhenRecentSpeechOrPartialChunk() {
        // P1-1: 최근 음성/전사 활동이 있을 때만(지연·부분 전사 레이스) 비동기 보류를 허용한다.
        var now = 50_000L
        val fresh = ActionScopeTracker(clock = { now })
        assertFalse("no speech activity → no hold", fresh.shouldHoldForTranscript(ActionScopeGuard.REASON_TURN_CLOSED))
        fresh.noteUserSpeechActivity()
        now += 120L
        assertTrue("recent speech + TURN_CLOSED → hold", fresh.shouldHoldForTranscript(ActionScopeGuard.REASON_TURN_CLOSED))
        assertFalse("other blocks are never held", fresh.shouldHoldForTranscript(ActionScopeGuard.REASON_CANCEL_STOP))
        now += 3_001L
        assertFalse("stale speech activity → no hold", fresh.shouldHoldForTranscript(ActionScopeGuard.REASON_TURN_CLOSED))

        // 부분 전사 한 조각(“방금 보낸”)으로 noAction 이 된 직후 400ms 미만만 보류한다.
        now = 80_000L
        val p = ActionScopeTracker(clock = { now })
        p.onNewTurn("방금 보낸")
        now += 50L
        assertTrue(p.shouldHoldForTranscript(ActionScopeGuard.REASON_NO_ACTION_REQUEST))
        now += 400L
        p.onNewTurn("방금 보낸 메시지 지워줘")
        assertTrue(p.isTurnOpenForAction())
        assertFalse(p.shouldHoldForTranscript(ActionScopeGuard.REASON_NO_ACTION_REQUEST))
    }

    @Test
    fun kakaoFamilyAndNaverAppsDoNotCrossMatch() {
        // P2 F7: 3자 stem 매칭을 빼서 카카오톡 그룹이 카카오맵을 통과시키지 않는다.
        val k = ActionScopeGuard.analyze("카톡으로 보내줘")
        assertNull(ActionScopeGuard.violationForTool(k, "open_app", args("KakaoTalk", "com.kakao.talk")))
        val map = ActionScopeGuard.violationForTool(k, "open_app", args("카카오맵", "net.daum.android.map"))
        assertNotNull("카카오맵 is not 카카오톡", map)
        assertEquals(ActionScopeGuard.REASON_OTHER_APP, map!!.reasonCode)
    }
}

