package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 51): 의도-범위 가드(ActionScopeGuard) + 턴 행동 예산·스톨 트래커(ActionScopeTracker) 단위 테스트.
 *
 * v1.2.9-test (code 67): **Action-First 전환**에 맞춰 기대값을 갱신했다.
 *  - 의도 3분류(OBSERVE_ONLY / DRAW / EXECUTE). 명령형 요청은 모두 EXECUTE 로 넓게 허용.
 *  - OBSERVE_ONLY 는 순수 화면 읽기 질문만("이거 뭐야?", "어디 있어?", "화면에 뭐라고 써 있어?").
 *  - 부작용 게이트는 결제·삭제·전화·차단/신고·비구술 전송(SEND) 5종만. 좋아요·리포스트·공유·팔로우·저장·검색은 기본 허용.
 *  - 부작용 차단은 stopTurn=false(턴 잠금 없음) + 1회 확인 슬롯(category). 3연속 무진전이면 잠금.
 */
class ActionScopeGuardTest {

    private fun target(label: String = "", desc: String = "", resId: String = "", iconHint: String = "") =
        ActionScopeGuard.Target(label, desc, resId, iconHint)

    private val dmTarget = target(label = "DM", desc = "Direct", resId = "direct_tab", iconHint = "dm")
    private val repostTarget = target(label = "리포스트", resId = "repost_button", iconHint = "repost")
    private val likeTarget = target(label = "좋아요 12", resId = "like_button", iconHint = "like")
    private val sendTarget = target(label = "보내기", resId = "composer_send", iconHint = "send")
    private val deleteTarget = target(label = "삭제", resId = "delete_button", iconHint = "delete")
    private val saveTarget = target(label = "저장", resId = "save_button", iconHint = "save")
    private val followTarget = target(label = "팔로우", resId = "follow_button", iconHint = "follow")
    private val shareTarget = target(label = "공유", resId = "share_button", iconHint = "share")
    private val buyTarget = target(label = "결제하기", resId = "checkout_button")
    private val callTarget = target(label = "전화", resId = "call_button", iconHint = "call")
    private val reportTarget = target(label = "신고", resId = "report_button")
    private val settingsTarget = target(label = "설정", resId = "settings_button", iconHint = "settings")

    // ------------------------------------------------------------ 의도 분석 (3분류)

    @Test
    fun actionRequestsAreExecuteWithAllToolsAllowed() {
        for (u in listOf(
            "인스타에서 디엠 눌러", "유튜브 열어", "아래로 내려줘", "뒤로 가", "이거 입력해",
            "홈으로 가", "이 팝업 닫아", "인스타에서 디엠 눌러", "유튜브 보여줘", "날씨 알려줘",
            "볼륨 좀 줄여줄래?", "설정 들어가도 돼?", "이거 삭제해줘", "이거 지워줘",
            "인스타 열어서 디엠 눌러"
        )) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] EXECUTE", ActionScopeGuard.Intent.EXECUTE, p.intent)
            assertFalse("[$u] not observeOnly", p.observeOnly)
            assertTrue("[$u] allowsTap", p.allowsTap)
            assertTrue("[$u] allowsScroll", p.allowsScroll)
            assertTrue("[$u] allowsSwipe", p.allowsSwipe)
            assertTrue("[$u] allowsOpenApp", p.allowsOpenApp)
            assertTrue("[$u] allowsBack", p.allowsBack)
            assertTrue("[$u] allowsHome", p.allowsHome)
            assertTrue("[$u] allowsInput", p.allowsInput)
            assertTrue("[$u] allowsDraw", p.allowsDraw)
            assertNull("[$u] tap allowed", ActionScopeGuard.violationForTool(p, "tap", null))
            assertNull("[$u] swipe allowed", ActionScopeGuard.violationForTool(p, "swipe", null))
            assertNull("[$u] home allowed", ActionScopeGuard.violationForTool(p, "press_home", null))
        }
    }

    @Test
    fun pureScreenReadingQuestionsAreObserveOnly() {
        for (u in listOf("이거 뭐야?", "어디 있어?", "화면에 뭐라고 써 있어?", "이 버튼 설명해줘", "what is this?", "이거 읽어줘")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue(p.observeOnly)
            for (tool in listOf("tap", "tap_id", "tap_text", "swipe", "scroll", "input_text", "press_back", "press_home", "open_app", "draw_path")) {
                assertEquals("[$u] $tool blocked", ActionScopeGuard.REASON_OBSERVE_ONLY,
                    ActionScopeGuard.violationForTool(p, tool, ActionScopeGuard.ToolIntentArgs(submit = true))?.reasonCode)
            }
            // 읽기 전용 도구는 통과.
            assertNull(ActionScopeGuard.violationForTool(p, "get_screen_elements", null))
            assertNull(ActionScopeGuard.violationForTool(p, "highlight_screen", null))
            // 대상 탭도 차단(일반 버튼이라도).
            assertEquals(ActionScopeGuard.REASON_OBSERVE_ONLY, ActionScopeGuard.evaluateTargetTap(u, settingsTarget)?.reasonCode)
        }
        // 실행 동사가 있으면 관찰 전용이 아니다.
        assertFalse(ActionScopeGuard.analyze("어디 있어? 눌러줘").observeOnly)
        // 부작용 명사만 있는 관찰 질문은 여전히 관찰 전용.
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, ActionScopeGuard.analyze("여기 결제 버튼 있어?").intent)
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, ActionScopeGuard.analyze("좋아요 버튼 어디 있어?").intent)
    }

    @Test
    fun requestFormQuestionsAreExecuteNotObserve() {
        for (u in listOf("볼륨 좀 줄여줄 수 있어?", "설정 들어가도 돼?", "삭제해줄 수 있어?", "문자 보내줄래?", "can you open youtube?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] EXECUTE", ActionScopeGuard.Intent.EXECUTE, p.intent)
            assertFalse("[$u] observeOnly", p.observeOnly)
        }
        // Round 3: "~해도 돼?" 조언·허락 질문에 게이트 부작용이 언급되면 실행하지 않고 관찰 전용(답만)이다.
        for (u in listOf("이거 삭제해도 돼?", "지금 결제해도 돼?", "이거 삭제해도 될까?", "전화해도 돼?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY (advice question)", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue("[$u] observeOnly", p.observeOnly)
            assertTrue("[$u] gated side effects sealed", p.allowedSideEffects.isEmpty())
        }
        // 명시적 관찰 표지는 요청형 의문문보다 우선한다.
        for (u in listOf("이 글 읽어줄 수 있어?", "이 화면 설명해줄 수 있어?")) {
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, ActionScopeGuard.analyze(u).intent)
        }
        // 대기/상태 폭주 방지: "응/어/그래"는 능동 긍정, "아/음/오"는 수동 추임새.
        assertTrue(ActionScopeGuard.isActiveAffirmative("응"))
        assertTrue(ActionScopeGuard.isActiveAffirmative("어"))
        assertTrue(ActionScopeGuard.isActiveAffirmative("눌러"))
        assertFalse(ActionScopeGuard.isActiveAffirmative("아"))
        assertTrue(ActionScopeGuard.isPassiveBackchannel("아"))
        assertTrue(ActionScopeGuard.isPassiveBackchannel("아하"))
        assertTrue(ActionScopeGuard.isPassiveBackchannel("음"))
    }

    @Test
    fun sideEffectGateAllowsReversibleSocialActionsByDefault() {
        val u = "인스타에서 디엠 눌러"
        // v1.2.10-test (code 76): 요청하지 않은 좋아요·리포스트·공유·팔로우 4종은 질문 없이 차단한다(비요청 작업 금지).
        for (t in listOf(repostTarget, likeTarget, followTarget, shareTarget)) {
            val b = ActionScopeGuard.evaluateTargetTap(u, t)
            assertNotNull("should block unrequested ${t.label}", b)
            assertEquals(ActionScopeGuard.REASON_UNREQUESTED_SIDE_EFFECT, b!!.reasonCode)
            assertEquals(ActionScopeGuard.NEXT_DO_REQUESTED_ONLY, b.nextAction)
            assertFalse("unrequested side effect must not lock the whole turn", b.stopTurn)
            assertFalse("never ask the user about it", b.message.contains("?"))
        }
        // 저장·검색은 설정 화면의 저장 버튼·탐색이라 발화에 없어도 허용한다(보수적으로 4종만 차단).
        for (t in listOf(saveTarget, target(label = "검색", resId = "search_button", iconHint = "search"))) {
            assertNull("should allow ${t.label}", ActionScopeGuard.evaluateTargetTap(u, t))
        }
        // 대상 없는 순수 탭·승인("그거 눌러줘", "눌러줘")은 눌러달라는 승인으로 보고 허용한다.
        assertNull(ActionScopeGuard.evaluateTargetTap("그거 눌러줘", likeTarget))
        assertNull(ActionScopeGuard.evaluateTargetTap("눌러줘", shareTarget))
        // 반대로 대상을 지목한 탭("인스타에서 두 번째 눌러")은 승인이 아니라서 좋아요는 막힌다.
        assertNotNull(ActionScopeGuard.evaluateTargetTap("인스타에서 두 번째 눌러", likeTarget))
        // 게이트 5종(결제·삭제·전화·차단/신고 + 비구술 SEND)은 1회 확인을 위해 차단.
        for (t in listOf(deleteTarget, buyTarget, callTarget, reportTarget)) {
            val b = ActionScopeGuard.evaluateTargetTap(u, t)
            assertNotNull("should gate ${t.label}", b)
            assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, b!!.reasonCode)
            assertEquals(ActionScopeGuard.NEXT_CONFIRM_ONCE, b.nextAction)
            assertFalse("gate must not lock the whole turn", b.stopTurn)
            assertTrue(b.category.isNotBlank())
        }
        // SEND 도 게이트 대상(문맥 없을 때).
        val sendBlock = ActionScopeGuard.evaluateTargetTap(u, sendTarget)
        assertNotNull(sendBlock)
        assertEquals(ActionScopeGuard.SideEffect.SEND.id, sendBlock!!.category)
        assertFalse(sendBlock.stopTurn)
        // 일반 설정 버튼은 부작용이 아니라 통과.
        assertNull(ActionScopeGuard.evaluateTargetTap(u, settingsTarget))
        // 무라벨 종이비행기(DM 입구)와 "메시지 보내기"·"새 메시지" 라벨의 DM 입구도 통과한다.
        assertNull(ActionScopeGuard.evaluateTargetTap(u, target(desc = "Direct", resId = "action_bar_paperplane", iconHint = "send")))
        assertNull(ActionScopeGuard.evaluateTargetTap(u, target(desc = "메시지 보내기", resId = "direct_icon", iconHint = "dm")))
        assertNull(ActionScopeGuard.evaluateTargetTap(u, target(desc = "새 메시지", resId = "compose_paperplane", iconHint = "send")))
    }

    @Test
    fun gatedCategoryAllowsWhenUserExplicitlyAsked() {
        val deleteU = "이거 지워줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(deleteU, deleteTarget))
        val buyU = "이거 결제해줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(buyU, buyTarget))
        val callU = "전화 걸어줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(callU, callTarget))
        val reportU = "이거 신고해줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(reportU, reportTarget))
        val sendU = "인스타에서 디엠 보내"
        val p = ActionScopeGuard.analyze(sendU)
        assertEquals(ActionScopeGuard.Intent.EXECUTE, p.intent)
        assertTrue(ActionScopeGuard.SideEffect.SEND in p.allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(sendU, sendTarget))
        // 다른 게이트 카테고리는 여전히 1회 확인.
        val other = ActionScopeGuard.evaluateTargetTap(sendU, deleteTarget)
        assertNotNull(other)
        assertEquals(ActionScopeGuard.SideEffect.DELETE.id, other!!.category)
    }

    @Test
    fun sendAllowedWithInputTextContext() {
        val p = ActionScopeGuard.analyze("인스타에서 디엠 눌러").copy(sendContextUnlocked = true)
        assertNull(ActionScopeGuard.evaluateTargetTap(p, sendTarget))
        // 다른 게이트(삭제)는 문맥이 있어도 막힌다.
        assertNotNull(ActionScopeGuard.evaluateTargetTap(p, deleteTarget))
    }

    @Test
    fun submitRequiresSendOrSearchOrContext() {
        val typeOnly = ActionScopeGuard.analyze("이거 입력해")
        assertEquals(ActionScopeGuard.Intent.EXECUTE, typeOnly.intent)
        assertNull(ActionScopeGuard.violationForTool(typeOnly, "input_text", ActionScopeGuard.ToolIntentArgs(submit = false)))
        assertEquals(
            ActionScopeGuard.REASON_SUBMIT,
            ActionScopeGuard.violationForTool(typeOnly, "input_text", ActionScopeGuard.ToolIntentArgs(submit = true))?.reasonCode
        )
        // 검색해 → 제출까지 허용.
        val search = ActionScopeGuard.analyze("냥뇽녕냥 검색해")
        assertTrue(ActionScopeGuard.SideEffect.SEARCH in search.allowedSideEffects)
        assertNull(ActionScopeGuard.violationForTool(search, "input_text", ActionScopeGuard.ToolIntentArgs(submit = true)))
        // 입력 문맥(sendContextUnlocked)이 있으면 submit 허용.
        assertNull(ActionScopeGuard.violationForTool(typeOnly.copy(sendContextUnlocked = true), "input_text", ActionScopeGuard.ToolIntentArgs(submit = true)))
    }

    @Test
    fun emptyUtteranceAndPureAckNeverBlock() {
        val empty = ActionScopeGuard.analyze("")
        assertTrue(empty.empty)
        assertNull(ActionScopeGuard.violationForTool(empty, "swipe", null))
        assertNull(ActionScopeGuard.evaluateTargetTap("", repostTarget))
        assertNull(ActionScopeGuard.evaluateTargetTap("   ", likeTarget))
        assertTrue(ActionScopeGuard.isPureAck("어"))
        assertTrue(ActionScopeGuard.isPureAck("응"))
        assertTrue(ActionScopeGuard.isPureAck("ok"))
        assertFalse(ActionScopeGuard.isPureAck("인스타에서 디엠 눌러"))
    }

    @Test
    fun drawOnlyTurnStillBlocksOtherActions() {
        val p = ActionScopeGuard.analyze("동그라미 그려줘")
        assertEquals(ActionScopeGuard.Intent.DRAW, p.intent)
        assertTrue(p.allowsDraw)
        assertTrue(p.allowsBack)
        assertNull(ActionScopeGuard.violationForTool(p, "draw_path", null))
        assertNotNull(ActionScopeGuard.violationForTool(p, "tap", null))
        assertNotNull(ActionScopeGuard.violationForTool(p, "swipe", null))
    }

    @Test
    fun mentionsAppMatchesKoreanStemAndPackageSegment() {
        assertTrue(ActionScopeGuard.mentionsApp("인스타에서디엠눌러", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
        assertTrue(ActionScopeGuard.mentionsApp("open instagram app", ActionScopeGuard.ToolIntentArgs(packageName = "com.instagram.android")))
        assertFalse(ActionScopeGuard.mentionsApp("인스타에서디엠눌러", ActionScopeGuard.ToolIntentArgs(appName = "유튜브", packageName = "com.google.android.youtube")))
        assertTrue(ActionScopeGuard.hasAppContext("인스타에서 디엠 눌러"))
        assertFalse(ActionScopeGuard.hasAppContext("디엠 눌러"))
        assertTrue(ActionScopeGuard.mentionsApp("open youtube", ActionScopeGuard.ToolIntentArgs(appName = "YouTube")))
    }

    // ------------------------------------------------------------ 대상 분류

    @Test
    fun classifyTargetUsesLabelsIdTokensAndIconHints() {
        assertEquals(ActionScopeGuard.SideEffect.REPOST, ActionScopeGuard.classifyTarget(repostTarget))
        assertEquals(ActionScopeGuard.SideEffect.LIKE, ActionScopeGuard.classifyTarget(likeTarget))
        assertEquals(ActionScopeGuard.SideEffect.SEND, ActionScopeGuard.classifyTarget(sendTarget))
        assertEquals(ActionScopeGuard.SideEffect.DELETE, ActionScopeGuard.classifyTarget(deleteTarget))
        assertEquals(ActionScopeGuard.SideEffect.SAVE, ActionScopeGuard.classifyTarget(saveTarget))
        assertEquals(ActionScopeGuard.SideEffect.FOLLOW, ActionScopeGuard.classifyTarget(followTarget))
        assertEquals(ActionScopeGuard.SideEffect.SHARE, ActionScopeGuard.classifyTarget(shareTarget))
        assertEquals(ActionScopeGuard.SideEffect.PURCHASE, ActionScopeGuard.classifyTarget(buyTarget))
        assertEquals(
            ActionScopeGuard.SideEffect.LIKE,
            ActionScopeGuard.classifyTarget(target(label = "", resId = "favorite_heart", iconHint = "like"))
        )
        assertEquals(
            ActionScopeGuard.SideEffect.SEARCH,
            ActionScopeGuard.classifyTarget(target(label = "검색", resId = "main_search", iconHint = "search"))
        )
        // DM/메시지함 아이콘은 부작용이 아니다.
        assertNull(ActionScopeGuard.classifyTarget(dmTarget))
        assertNull(ActionScopeGuard.classifyTarget(target(label = "", resId = "action_bar_inbox_button", iconHint = "dm")))
        assertNull(ActionScopeGuard.classifyTarget(settingsTarget))
        // paperplane 별칭만으로 iconHint="send" 가 된 DM 입구는 SEND 가 아니다.
        assertNull(ActionScopeGuard.classifyTarget(target(label = "", resId = "action_bar_paperplane", iconHint = "send")))
        assertNull(ActionScopeGuard.classifyTarget(target(label = "", desc = "메시지 보내기", resId = "direct_top_action", iconHint = "dm")))
        assertNull(ActionScopeGuard.classifyTarget(target(label = "", desc = "Send message", resId = "direct_icon", iconHint = "send")))
        // 반대로 실제 전송 버튼(res_id 에 send) 과 전송 라벨은 계속 SEND 다.
        assertEquals(
            ActionScopeGuard.SideEffect.SEND,
            ActionScopeGuard.classifyTarget(target(label = "보내기", resId = "row_send_button", iconHint = "send"))
        )
        // 긴 본문에 우연히 들어간 단어는 부작용으로 보지 않는다(짧은 버튼 라벨만).
        val longCaption = target(label = "이 게시물을 친구에게 공유하고 좋아요를 눌러 보세요 정말 재미있어요", resId = "post_text")
        assertNull(ActionScopeGuard.classifyTarget(longCaption))
    }

    // ------------------------------------------------------------ 턴 트래커: 예산·스톨·잠금·맞장구

    @Test
    fun turnBudgetBlocksAfterMaxActionsAndLocks() {
        val t = ActionScopeTracker()
        // v1.2.10 (code 73): 2단 상한 — 멀티태스크 발화만 36회(단일 작업은 16회)
        t.onNewTurn("인스타 열고 디엠 보내줘")
        for (i in 1..ActionScopeGuard.MAX_ACTIONS_PER_TURN) {
            assertNull("action $i allowed", t.checkTool("tap_text"))
        }
        assertEquals(ActionScopeGuard.MAX_ACTIONS_PER_TURN, t.actionsUsed())
        val over = t.checkTool("tap_text")
        assertNotNull(over)
        assertEquals(ActionScopeGuard.REASON_BUDGET, over!!.reasonCode)
        assertTrue(over.stopTurn)
        // 잠긴 뒤에는 다른 조작 도구도 turn_locked.
        val locked = t.checkTool("swipe")
        assertEquals(ActionScopeGuard.REASON_LOCKED, locked?.reasonCode)
        // 읽기 전용은 잠금과 무관하게 허용.
        assertNull(t.checkTool("get_screen_elements"))
        assertNull(t.checkTool("wait"))
        assertNull(t.checkTool("highlight_screen"))
        // 새 사용자 요청이면 풀린다.
        t.onNewTurn("설정 열어")
        assertFalse(t.isLocked())
        assertEquals(0, t.actionsUsed())
        assertNull(t.checkTool("tap_text"))
    }

    @Test
    fun singleTaskTurnStopsAtSixteenActionsWhileMultiTaskGetsThirtySix() {
        val single = ActionScopeTracker()
        single.onNewTurn("설정 열어")
        for (i in 1..ActionScopeGuard.SINGLE_TASK_ACTIONS_PER_TURN) {
            assertNull("single action $i allowed", single.checkTool("tap_text"))
        }
        val over = single.checkTool("tap_text")
        assertNotNull(over)
        assertEquals(ActionScopeGuard.REASON_BUDGET, over!!.reasonCode)
        assertTrue(over.nextStepHint.contains("16 actions"))
        val multi = ActionScopeTracker()
        multi.onNewTurn("유튜브 열어서 노래 검색하고 첫 번째 틀어줘")
        for (i in 1..ActionScopeGuard.SINGLE_TASK_ACTIONS_PER_TURN + 5) {
            assertNull("multi action $i allowed", multi.checkTool("tap_text"))
        }
    }

    @Test
    fun threeNoProgressResultsLockTheTurn() {
        val t = ActionScopeTracker()
        t.onNewTurn("유튜브 열어")
        assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "유튜브")))
        t.noteExecuted(true, screenChanged = false)
        assertEquals(1, t.noProgressStreakValue())
        assertFalse(t.isLocked())
        assertNull(t.checkTool("tap_text"))
        t.noteExecuted(true, screenChanged = false)
        assertEquals(2, t.noProgressStreakValue())
        assertFalse("2연속은 아직 잠그지 않는다(code 67)", t.isLocked())
        // 세 번째 화면 변화 없는 실행에서 잠금.
        assertNull(t.checkTool("tap_text"))
        t.noteExecuted(true, screenChanged = false)
        assertTrue(t.isLocked())
        assertEquals(ActionScopeGuard.REASON_LOCKED, t.checkTool("tap_text")?.reasonCode)
        // 읽기 전용 결과로 늦게 화면이 바뀌어 잠금은 새 사용자 턴까지 유지.
        t.noteReadOnlyResult(screenChanged = true)
        assertTrue(t.isLocked())
    }

    @Test
    fun screenChangeResetsNoProgressStreak() {
        val t = ActionScopeTracker()
        t.onNewTurn("유튜브 열어")
        assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "유튜브")))
        t.noteExecuted(true, screenChanged = false)
        assertEquals(1, t.noProgressStreakValue())
        t.noteReadOnlyResult(screenChanged = true) // wait/get_* 에서 화면이 바뀜
        assertEquals(0, t.noProgressStreakValue())
        assertNull(t.checkTool("tap_text"))
        t.noteExecuted(true, screenChanged = true)
        assertEquals(0, t.noProgressStreakValue())
        assertFalse(t.isLocked())
    }

    @Test
    fun failedOrNotExecutedResultDoesNotCountProgress() {
        val t = ActionScopeTracker()
        t.onNewTurn("유튜브 열어")
        assertNull(t.checkTool("tap_text"))
        t.noteExecuted(succeeded = false, screenChanged = false)
        t.noteExecuted(succeeded = false, screenChanged = false)
        t.noteExecuted(succeeded = false, screenChanged = false)
        assertEquals(0, t.noProgressStreakValue())
        assertFalse(t.isLocked())
    }

    @Test
    fun threeOutOfScopeBlocksLockTheTurn() {
        val t = ActionScopeTracker()
        t.onNewTurn("동그라미 그려줘") // DRAW 턴 — 탭·스와이프는 범위 밖
        val b1 = t.checkTool("tap")
        val b2 = t.checkTool("swipe")
        val b3 = t.checkTool("press_home")
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE, b1?.reasonCode)
        assertFalse(b1!!.stopTurn)
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE, b2?.reasonCode)
        assertEquals(ActionScopeGuard.REASON_BLOCKED_STREAK, b3?.reasonCode)
        assertTrue(b3!!.stopTurn)
        assertTrue(t.isLocked())
        assertEquals(ActionScopeGuard.REASON_LOCKED, t.checkTool("draw_path")?.reasonCode)
    }

    @Test
    fun sideEffectBlockDoesNotLockTurnAndOpensConfirmationSlot() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        assertEquals(
            ActionScopeGuard.REASON_SIDE_EFFECT,
            ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget)?.reasonCode
        )
        // 서비스가 보내기 버튼을 게이트로 차단(1회 확인 안내)
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        assertFalse("게이트 차단은 턴 잠금이 아니다", t.isLocked())
        assertEquals(ActionScopeGuard.SideEffect.SEND, t.pendingConfirmationValue()?.category)
        // 같은 턴에서 다른 도구는 계속 쓸 수 있다.
        assertFalse(t.isLocked())
    }

    @Test
    fun pureAckResetsLockAndCounters() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서 디엠 눌러")
        assertNull(t.checkTool("tap_text"))
        t.noteExecuted(true, screenChanged = false)
        t.noteExecuted(true, screenChanged = false)
        t.noteExecuted(true, screenChanged = false) // 3연속 무진전 → 잠금
        assertTrue(t.isLocked())
        // v1.2.9-test (code 67): "어" 같은 능동 긍정은 잠금·카운터를 풀고 이어간다(질문 교착 방지).
        t.onNewTurn("어")
        assertFalse("active affirmative unlocks", t.isLocked())
        assertEquals(0, t.actionsUsed())
        assertEquals(0, t.noProgressStreakValue())
        assertEquals("인스타에서 디엠 눌러", t.currentUtterance())
        // 새 요청은 프로파일도 새로 만든다.
        t.onNewTurn("설정 열어")
        assertFalse(t.isLocked())
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
    }

    @Test
    fun passiveBackchannelKeepsObserveOnlyButUnlocks() {
        val t = ActionScopeTracker()
        t.onNewTurn("이 화면 뭐야?")
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, t.currentProfile().intent)
        assertNotNull(t.checkTool("tap"))
        assertTrue(t.isLocked())
        // "아/음/오" 같은 수동적 추임새는 observeOnly 를 유지하고 잠금만 해제한다.
        t.onNewTurn("아")
        assertFalse(t.isLocked())
        assertTrue(t.currentProfile().observeOnly)
        // v1.2.10-test (code 76): 관찰 질문에 답한 턴은 이미 끝난 턴이다 — 맨 "어/응" 맞장구로는 조작 권한이 열리지 않는다.
        t.onNewTurn("어")
        assertFalse(t.isLocked())
        assertTrue(t.currentProfile().observeOnly)
        assertNotNull("관찰 질문 턴 뒤 맞장구로는 조작 권한이 열리지 않는다", t.checkTool("tap"))
    }

    @Test
    fun observeOnlyThenActiveAffirmativeAllowsAction() {
        val t = ActionScopeTracker()
        t.onNewTurn("설정 열어줄 수 있어?") // 요청형 의문문 → EXECUTE
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
        t.onNewTurn("이 화면 뭐야?") // 순수 읽기 → OBSERVE_ONLY
        assertTrue(t.currentProfile().observeOnly)
        t.noteBlocked(ActionScopeGuard.REASON_OBSERVE_ONLY, stopTurn = true)
        assertTrue(t.isLocked())
        // v1.2.10-test (code 76): 완료된 관찰 턴 뒤의 "어"는 맞장구다 — 잠금만 풀리고 권한은 열리지 않는다.
        t.onNewTurn("어")
        assertFalse(t.isLocked())
        assertNotNull(t.checkTool("tap"))
        // 모델이 말로 질문해 답을 기다리는 상태(AWAITING_CLARIFY)에서만 "어/응"이 실행 턴을 연다.
        val q = ActionScopeTracker()
        q.onNewTurn("사진 찍어줘")
        assertEquals(ActionScopeGuard.Intent.EXECUTE, q.currentProfile().intent)
        q.onModelAskedQuestion()
        q.onNewTurn("어")
        assertNull("answer turn opens actions", q.checkTool("tap"))
        assertEquals("사진 찍어줘", q.currentGoal())
    }

    @Test
    fun ackFirstChunkThenRealRequestResetsPreviousLock() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_OUT_OF_SCOPE, stopTurn = true)
        assertTrue(t.isLocked())
        // 새 발화의 첫 조각이 "어"로 들어와도, 뒤이어 실제 요청이 이어지면 새 턴으로 초기화한다.
        t.onNewTurn("어")
        t.onUtterance("어 인스타 열어")
        assertFalse(t.isLocked())
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
        assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
    }

    @Test
    fun repeatRequestInheritsPreviousSideEffectPermissionExceptHighRisk() {
        val t = ActionScopeTracker()
        t.onNewTurn("이거 좋아요 눌러")
        assertTrue(ActionScopeGuard.SideEffect.LIKE in t.currentProfile().allowedSideEffects)
        assertNull(t.checkTool("tap_text"))
        t.onNewTurn("한 번 더", repeatAllowed = true)
        assertTrue(ActionScopeGuard.SideEffect.LIKE in t.currentProfile().allowedSideEffects)
        // 다른 새 요청이면 이전 허용을 물려주지 않는다.
        t.onNewTurn("디엠 눌러")
        assertFalse(ActionScopeGuard.SideEffect.LIKE in t.currentProfile().allowedSideEffects)

        // 고위험 4종은 이어가기·맞장구 상속에서 제거된다.
        val t2 = ActionScopeTracker()
        t2.onNewTurn("이거 결제해")
        assertTrue(ActionScopeGuard.SideEffect.PURCHASE in t2.currentProfile().allowedSideEffects)
        t2.onNewTurn("어")
        assertFalse(ActionScopeGuard.SideEffect.PURCHASE in t2.currentProfile().allowedSideEffects)
    }

    @Test
    fun accumulatedUtteranceUpdatesScopeMidTurn() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서")
        // 첫 조각만으로는 동사가 없어 넓게 허용(EXECUTE) — 전사 지연 시 정상 동작을 막지 않는다.
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
        assertNull(t.checkTool("scroll"))
        // 같은 턴 자막이 누적되며 관찰 질문이 되면 OBSERVE_ONLY 로 좁혀진다.
        t.onUtterance("이 화면 뭐야?")
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, t.currentProfile().intent)
        assertEquals(ActionScopeGuard.REASON_OBSERVE_ONLY, t.checkTool("tap")?.reasonCode)
    }

    @Test
    fun executeActionsStepsCountIndividuallyAndCheckScope() {
        val t = ActionScopeTracker()
        t.onNewTurn("동그라미 그려줘")
        // execute_actions 자체는 예약하지 않는다(스텝에서 소비).
        assertNull(t.checkTool("execute_actions"))
        assertEquals(0, t.actionsUsed())
        assertNull(t.checkTool("draw_path"))
        assertEquals(1, t.actionsUsed())
        val block = t.checkTool("tap")
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE, block?.reasonCode)
    }

    @Test
    fun resetClearsLockAndCounters() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = true)
        assertTrue(t.isLocked())
        t.reset()
        assertFalse(t.isLocked())
        assertEquals("", t.currentUtterance())
        assertEquals(0, t.actionsUsed())
        assertEquals(0, t.noProgressStreakValue())
    }

    @Test
    fun zoneAndRowContextNeverChangeSideEffectClassification() {
        // 같은 모양 버튼의 행 맥락·영역은 대상을 구분하는 설명일 뿐
        // 부작용 분류는 버튼 자신의 라벨·res_id·icon_hint 만 본다.
        val messageWithDeleteCaption = ActionScopeGuard.Target(
            label = "메시지", resId = "tab_inbox", iconHint = "dm", zone = "top_bar", rowContext = "삭제"
        )
        assertEquals(null, ActionScopeGuard.classifyTarget(messageWithDeleteCaption))
        val sendInBody = ActionScopeGuard.Target(
            label = "보내기", resId = "row_send", iconHint = "send", zone = "body", rowContext = "엄마"
        )
        assertEquals(ActionScopeGuard.SideEffect.SEND, ActionScopeGuard.classifyTarget(sendInBody))
        // 탭 요청이지만 삭제를 말하지 않았으면 행 맥락에 "삭제"가 있어도 통과, 버튼 자신이 "삭제"일 때만 차단한다.
        val p = ActionScopeGuard.analyze("인스타에서 메시지 눌러")
        assertNull(ActionScopeGuard.evaluateTargetTap(p, messageWithDeleteCaption))
        val blocked = ActionScopeGuard.evaluateTargetTap(p, messageWithDeleteCaption.copy(label = "삭제", resId = "row_delete"))
        assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, blocked?.reasonCode)
        assertEquals(ActionScopeGuard.SideEffect.DELETE.id, blocked?.category)
        // 관찰 전용 요청은 대상과 무관하게 탭 자체가 차단된다.
        assertEquals(
            ActionScopeGuard.REASON_OBSERVE_ONLY,
            ActionScopeGuard.evaluateTargetTap(ActionScopeGuard.analyze("이거 뭐야?"), messageWithDeleteCaption)?.reasonCode
        )
    }

    // ------------------------------------------------------------ v1.2.8-test (code 57): 재개·상속·자연스러운 확인

    @Test
    fun resumeAfterReconnectKeepsSharePermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("이거 공유해줘")
        assertTrue(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), shareTarget))
        // 재연결(세션 재개·새 세션·WebRTC→WS 폴백)은 트래커를 리셋하지 않는다 — 상태가 그대로 남아 있다.
        for (u in listOf("다시말해봐", "다시 말해봐", "하던 거 다시 해", "하던거", "계속해", "계속", "이어서", "이어해", "마저 해", "그거 해", "그거", "진행해", "해줘", "빨리")) {
            t.onNewTurn(u) // repeatAllowed=false 여도 이어가기 표현이면 상속
            assertTrue("[$u] SHARE must stay allowed", ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
            assertNull("[$u] share tap allowed", ActionScopeGuard.evaluateTargetTap(t.currentProfile(), shareTarget))
        }
    }

    @Test
    fun unrelatedNewQuestionClearsOldSideEffectPermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("공유해줘")
        assertTrue(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        t.onNewTurn("지금 몇 시야?")
        assertFalse(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        // v1.2.10-test (code 76): 동작 요청이 아닌 질문은 진행 중 목표를 남기지 않는다(권한·목표 모두 닫힘).
        assertEquals("", t.currentGoal())
    }

    @Test
    fun dmSendThenYesResumeKeepsSendPermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("디엠 보내")
        assertTrue(ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        t.onNewTurn("응 해")
        assertTrue(ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        // Round 3: SEND 발화 직후 1턴의 이어가기까지만 SEND 를 유지한다(무기한 상속 방지).
        t.onNewTurn("어")
        assertFalse("두 번째 이어가기에서는 SEND 권한이 해제된다",
            ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        assertNotNull("SEND tap needs confirmation again", ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        // "디엠 보내" 목표는 이어가기 후에도 그대로 남는다(재연결 컨텍스트용).
        assertEquals("디엠 보내", t.currentGoal())
    }

    @Test
    fun splitResumeChunksKeepSharePermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("이거 공유해줘")
        // 전사가 "다시" / "말해 봐" 로 끊겨 각각 새 턴으로 들어와도 이어가기로 인식한다.
        t.onNewTurn("다시")
        assertTrue(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        t.onNewTurn("말해 봐")
        assertTrue(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), shareTarget))
        // 같은 턴 안의 누적 자막도 이어가기면 상속을 유지한다.
        t.onNewTurn("계속")
        t.onUtterance("계속해")
        assertTrue(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
    }

    @Test
    fun sideEffectConfirmationResumeUnlocksAndKeepsPermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("이거 공유해줘")
        // 부작용 버튼 차단 → 1회 확인 질문. (code 67: 차단 자체는 턴 잠금이 아니다)
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = true)
        assertTrue(t.isLocked())
        // 사용자가 "응 해"로 확인 — 새 턴 카운터·잠금은 풀리고 이전 허용(SHARE)은 그대로 쓴다.
        t.onNewTurn("응 해")
        assertFalse(t.isLocked())
        assertTrue(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), shareTarget))
        assertNull(t.checkTool("tap_text"))
    }

    @Test
    fun continuationClassifierRejectsNewRequests() {
        for (u in listOf("계속해", "계속", "이어서", "이어해", "하던 거", "하던거", "다시해", "다시 해", "다시말해봐", "다시 말해봐", "마저 해", "마저해", "그거 해", "그거", "진행해", "응", "어", "그래", "네", "해", "해줘", "빨리", "응 해", "continue", "keep going", "go ahead", "do it", "resume", "retry", "again")) {
            assertTrue("[$u] should be continuation", ActionScopeGuard.isContinuationRequest(u))
        }
        for (u in listOf("지금 몇 시야?", "인스타 열어", "이거 공유해줘", "다시 공유해줘", "유튜브 다시 틀어줘", "그거 말고 이거 해")) {
            assertFalse("[$u] should not be continuation", ActionScopeGuard.isContinuationRequest(u))
        }
    }

    @Test
    fun sideEffectBlockMessageIsNaturalAndAsksOnce() {
        val block = ActionScopeGuard.evaluateTargetTap(ActionScopeGuard.analyze("인스타에서 디엠 눌러"), deleteTarget)
        assertNotNull(block)
        assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, block!!.reasonCode)
        assertFalse(block.message.contains("명시적으로"))
        assertFalse(block.message.contains("요청하지 않아"))
        assertTrue(block.message.contains("진행할까요?"))
        assertFalse(block.nextStepHint.contains("never asked for"))
        assertTrue(block.nextStepHint.contains("Ask the user once briefly"))
        assertTrue(block.nextStepHint.contains("never re-ask").not() || block.nextStepHint.contains("call this exact tap again right away"))
        assertTrue(block.nextStepHint.contains("Never say the user"))
    }
}
