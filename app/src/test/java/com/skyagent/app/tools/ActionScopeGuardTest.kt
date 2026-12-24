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
 * - 범용 규칙(모든 앱 공통): 질문/관찰 전용, 좁은 "탭/열기" 요청에서의 추측 스와이프·입력 차단,
 *   카테고리별 부작용 버튼(좋아요·리포스트·공유·팔로우·삭제·저장·결제·전송·검색·신고/차단·전화) 차단.
 * - 대표 재현 사례: "인스타에서 디엠 눌러" → swipe·input·보내기·리포스트·좋아요·팔로우·삭제·저장 차단,
 *   디엠 버튼 탭은 허용. 특정 앱 하드코딩 없이 같은 규칙이 다른 앱·다른 문장에도 적용된다.
 * - v1.2.8-test (code 54): 목표 탐색(TAP_TARGET)에서는 스크롤·뒤로 1회를 허용하고, 종이비행기(DM 입구)
 *   아이콘을 SEND 로 오인하지 않는다.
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
    private val settingsTarget = target(label = "설정", resId = "settings_button", iconHint = "settings")

    // ------------------------------------------------------------ 의도 분석

    @Test
    fun instagramDmTapRequestIsTapTargetOnly() {
        val p = ActionScopeGuard.analyze("인스타에서 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, p.intent)
        assertFalse(p.empty)
        assertFalse(p.observeOnly)
        assertTrue(p.allowsTap)
        assertTrue(p.allowsOpenApp.not()) // "열어" 라는 말은 없음 — 앱 이름 언급은 mentionsApp 이 처리
        // code 54: 상단바가 접혔거나 상세 화면일 때 정상 경로 스크롤·뒤로 1회 허용(스톨·예산이 폭주를 막는다).
        assertTrue(p.allowsScroll)
        assertFalse(p.allowsSwipe)
        assertFalse(p.allowsInput)
        assertTrue(p.allowsBack)
        assertFalse(p.allowsHome)
        assertTrue(p.allowedSideEffects.isEmpty())
    }

    @Test
    fun instagramDmScenarioBlocksSwipesAndSideEffectsButAllowsDmTap() {
        val u = "인스타에서 디엠 눌러"
        // 추측 스와이프·입력·홈·앱 전환은 범위 밖. (code 54: 정상 경로 스크롤·뒤로 1회는 허용)
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE,
            ActionScopeGuard.violationForTool(ActionScopeGuard.analyze(u), "swipe", null)?.reasonCode)
        assertNull(ActionScopeGuard.violationForTool(ActionScopeGuard.analyze(u), "scroll", null))
        assertNotNull(ActionScopeGuard.violationForTool(ActionScopeGuard.analyze(u), "input_text", null))
        assertNull(ActionScopeGuard.violationForTool(ActionScopeGuard.analyze(u), "press_back", null))
        assertNotNull(ActionScopeGuard.violationForTool(ActionScopeGuard.analyze(u), "press_home", null))
        // 앱 이름이 발화에 있으면 open_app 은 허용("인스타" ↔ 인스타그램/instagram).
        assertNull(
            ActionScopeGuard.violationForTool(
                ActionScopeGuard.analyze(u), "open_app",
                ActionScopeGuard.ToolIntentArgs(appName = "인스타그램", packageName = "com.instagram.android")
            )
        )
        // "…에서" 같은 앱 맥락이 있는 발화에서는 패키지명만 넘긴 open_app 도 허용한다(패키지↔한글 앱이름 매핑 없이).
        assertNull(
            ActionScopeGuard.violationForTool(
                ActionScopeGuard.analyze(u), "open_app",
                ActionScopeGuard.ToolIntentArgs(packageName = "com.instagram.android")
            )
        )
        // 반대로 앱 맥락·이름이 전혀 없는 "디엠 눌러" 에서는 open_app 이 차단된다.
        assertNotNull(
            ActionScopeGuard.violationForTool(
                ActionScopeGuard.analyze("디엠 눌러"), "open_app",
                ActionScopeGuard.ToolIntentArgs(appName = "유튜브", packageName = "com.google.android.youtube")
            )
        )
        // 요청한 디엠 버튼은 통과.
        assertNull(ActionScopeGuard.evaluateTargetTap(u, dmTarget))
        // 사용자가 말하지 않은 부작용 버튼은 전부 차단.
        for (t in listOf(repostTarget, likeTarget, sendTarget, deleteTarget, saveTarget, followTarget, shareTarget, buyTarget)) {
            val b = ActionScopeGuard.evaluateTargetTap(u, t)
            assertNotNull("should block ${t.label}", b)
            assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, b!!.reasonCode)
            assertTrue(b.stopTurn)
        }
        // 일반 설정 버튼은 부작용이 아니라 통과.
        assertNull(ActionScopeGuard.evaluateTargetTap(u, settingsTarget))
        // code 54: 무라벨 종이비행기(DM 입구)와 "메시지 보내기"·"새 메시지" 라벨의 DM 입구도 통과한다.
        assertNull(ActionScopeGuard.evaluateTargetTap(u, target(desc = "Direct", resId = "action_bar_paperplane", iconHint = "send")))
        assertNull(ActionScopeGuard.evaluateTargetTap(u, target(desc = "메시지 보내기", resId = "direct_icon", iconHint = "dm")))
        assertNull(ActionScopeGuard.evaluateTargetTap(u, target(desc = "새 메시지", resId = "compose_paperplane", iconHint = "send")))
    }

    @Test
    fun sideEffectCategoriesAreGranularKotlin() {
        val likeU = "좋아요 눌러"
        assertNull(ActionScopeGuard.evaluateTargetTap(likeU, likeTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(likeU, repostTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(likeU, shareTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(likeU, followTarget))

        val repostU = "리포스트 눌러"
        assertNull(ActionScopeGuard.evaluateTargetTap(repostU, repostTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(repostU, likeTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(repostU, shareTarget))

        val shareU = "이거 공유해줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(shareU, shareTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(shareU, repostTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(shareU, likeTarget))

        val deleteU = "이거 지워줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(deleteU, deleteTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(deleteU, likeTarget))

        val saveU = "이거 저장해줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(saveU, saveTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(saveU, deleteTarget))

        val followU = "이 계정 팔로우해줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(followU, followTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(followU, likeTarget))

        val buyU = "이거 결제해줘"
        assertNull(ActionScopeGuard.evaluateTargetTap(buyU, buyTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(buyU, saveTarget))
    }

    @Test
    fun dmSendRequestAllowsSendButStillBlocksUnrelatedSideEffects() {
        val u = "인스타에서 디엠 보내"
        val p = ActionScopeGuard.analyze(u)
        assertEquals(ActionScopeGuard.Intent.BROAD_EXECUTION, p.intent)
        assertTrue(ActionScopeGuard.SideEffect.SEND in p.allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(u, sendTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(u, repostTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(u, deleteTarget))
        // 복합 요청은 탭·입력·스크롤 모두 허용(예산·스톨·부작용 게이트는 별도 적용).
        assertNull(ActionScopeGuard.violationForTool(p, "tap", null))
        assertNull(ActionScopeGuard.violationForTool(p, "input_text", ActionScopeGuard.ToolIntentArgs(submit = true)))
        assertNull(ActionScopeGuard.violationForTool(p, "scroll", null))
        assertNull(ActionScopeGuard.violationForTool(p, "open_app", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
    }

    @Test
    fun questionOrObservationRequestNeverActs() {
        for (u in listOf("이거 뭐야?", "어디 있어?", "화면에 뭐라고 써 있어?", "이 버튼 설명해줘", "what is this?")) {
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
        // "어디 있어? 눌러줘" 처럼 실행 동사가 있으면 관찰 전용이 아니다.
        assertFalse(ActionScopeGuard.analyze("어디 있어? 눌러줘").observeOnly)
    }

    @Test
    fun scrollOnlyRequestBlocksTapsAndInput() {
        val u = "아래로 내려줘"
        val p = ActionScopeGuard.analyze(u)
        assertEquals(ActionScopeGuard.Intent.NAVIGATE_SCROLL, p.intent)
        assertTrue(p.allowsScroll)
        assertTrue(p.allowsSwipe)
        assertFalse(p.allowsTap)
        assertFalse(p.allowsInput)
        assertNotNull(ActionScopeGuard.violationForTool(p, "tap", null))
        assertNotNull(ActionScopeGuard.violationForTool(p, "input_text", null))
        assertNull(ActionScopeGuard.violationForTool(p, "scroll", null))
        assertNull(ActionScopeGuard.violationForTool(p, "swipe", null))
        // 목표가 있어도 스크롤 요청 중 탭은 차단.
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE, ActionScopeGuard.evaluateTargetTap(u, settingsTarget)?.reasonCode)
    }

    @Test
    fun systemNavigationOnlyWhenAsked() {
        val back = ActionScopeGuard.analyze("뒤로 가")
        assertEquals(ActionScopeGuard.Intent.SYSTEM_NAV, back.intent)
        assertTrue(back.allowsBack)
        assertFalse(back.allowsHome)
        assertNull(ActionScopeGuard.violationForTool(back, "press_back", null))
        assertNotNull(ActionScopeGuard.violationForTool(back, "press_home", null))
        assertNotNull(ActionScopeGuard.violationForTool(back, "swipe", null))

        val home = ActionScopeGuard.analyze("홈으로 가")
        assertNull(ActionScopeGuard.violationForTool(home, "press_home", null))
        // v1.2.8-test (code 59): 기본 화면 이동(뒤로)은 실행 턴에서 막지 않는다.
        assertNull(ActionScopeGuard.violationForTool(home, "press_back", null))

        val close = ActionScopeGuard.analyze("이 팝업 닫아")
        assertEquals(ActionScopeGuard.Intent.SYSTEM_NAV, close.intent)
        assertTrue(close.allowsTap)
        assertTrue(close.allowsBack)
    }

    /**
     * v1.2.8-test (code 59): "나가라니까 홈화면으로 못 가게 돼 있어요" 제보 회귀 방지 —
     * 나가기·이전·닫기·종료·바탕화면 같은 기본 화면 이동 발화에서 press_back / press_home 이 막히지 않는다.
     */
    @Test
    fun exitAndPreviousScreenPhrasesAllowBackAndHome() {
        val bothAllowed = listOf(
            "나가", "나가줘", "나와", "나와줘", "앱 꺼", "꺼줘", "닫아", "종료", "바탕화면",
            "메인", "처음", "이전", "이전 화면", "이전화면", "돌아가", "홈으로 나가"
        )
        for (u in bothAllowed) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] SYSTEM_NAV", ActionScopeGuard.Intent.SYSTEM_NAV, p.intent)
            assertFalse("[$u] observeOnly", p.observeOnly)
            assertTrue("[$u] allowsBack", p.allowsBack)
            assertTrue("[$u] allowsHome", p.allowsHome)
            assertNull("[$u] press_back", ActionScopeGuard.violationForTool(p, "press_back", null))
            assertNull("[$u] press_home", ActionScopeGuard.violationForTool(p, "press_home", null))
        }
        val prev = ActionScopeGuard.analyze("이전 화면으로 가")
        assertTrue(prev.allowsBack)
        assertTrue(prev.allowsHome)
        assertNull(ActionScopeGuard.violationForTool(prev, "press_back", null))
        assertNull(ActionScopeGuard.violationForTool(prev, "press_home", null))
        // 순수 관찰 질문은 여전히 조작을 막는다.
        for (u in listOf("어디 있어?", "화면에 뭐가 있어?")) {
            val q = ActionScopeGuard.analyze(u)
            assertTrue("[$u] observeOnly", q.observeOnly)
            assertFalse(q.allowsBack)
            assertFalse(q.allowsHome)
            assertEquals(
                ActionScopeGuard.REASON_OBSERVE_ONLY,
                ActionScopeGuard.violationForTool(q, "press_home", null)?.reasonCode
            )
        }
    }

    /** v1.2.8-test (code 59): 다른 실행 턴(스크롤·입력·그리기)에서도 뒤로 가기는 막지 않는다. */
    @Test
    fun backIsAllowedInOtherExecutionIntents() {
        for (u in listOf("아래로 내려줘", "이거 입력해", "동그라미 그려줘")) {
            val p = ActionScopeGuard.analyze(u)
            assertTrue("[$u] allowsBack", p.allowsBack)
            assertNull("[$u] press_back", ActionScopeGuard.violationForTool(p, "press_back", null))
        }
    }

    @Test
    fun inputRequestSubmitAllowedOnlyWhenSendOrSearchWasRequested() {
        val typeOnly = ActionScopeGuard.analyze("이거 입력해")
        assertEquals(ActionScopeGuard.Intent.INPUT_TEXT, typeOnly.intent)
        assertNull(ActionScopeGuard.violationForTool(typeOnly, "input_text", ActionScopeGuard.ToolIntentArgs(submit = false)))
        assertEquals(
            ActionScopeGuard.REASON_SUBMIT,
            ActionScopeGuard.violationForTool(typeOnly, "input_text", ActionScopeGuard.ToolIntentArgs(submit = true))?.reasonCode
        )
        // "검색해" 는 검색(제출)까지 요청한 것.
        val search = ActionScopeGuard.analyze("냥뇽녕냥 검색해")
        assertEquals(ActionScopeGuard.Intent.INPUT_TEXT, search.intent)
        assertTrue(ActionScopeGuard.SideEffect.SEARCH in search.allowedSideEffects)
        assertNull(ActionScopeGuard.violationForTool(search, "input_text", ActionScopeGuard.ToolIntentArgs(submit = true)))
        // 검색 버튼 탭은 허용되지만, 검색과 무관한 좋아요·리포스트는 차단.
        assertNull(ActionScopeGuard.evaluateTargetTap("냥뇽녕냥 검색해", target(label = "검색", resId = "search_button", iconHint = "search")))
        assertNotNull(ActionScopeGuard.evaluateTargetTap("냥뇽녕냥 검색해", likeTarget))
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
    fun combinedOpenAndTapRequestAllowsOpenApp() {
        val p = ActionScopeGuard.analyze("인스타 열어서 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, p.intent)
        assertTrue(p.allowsTap)
        assertTrue(p.allowsOpenApp)
        assertFalse(p.allowsSwipe)
        assertFalse(p.allowsInput)
    }

    @Test
    fun mentionsAppMatchesKoreanStemAndPackageSegment() {
        assertTrue(ActionScopeGuard.mentionsApp("인스타에서디엠눌러", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
        assertTrue(ActionScopeGuard.mentionsApp("open instagram app", ActionScopeGuard.ToolIntentArgs(packageName = "com.instagram.android")))
        assertFalse(ActionScopeGuard.mentionsApp("인스타에서디엠눌러", ActionScopeGuard.ToolIntentArgs(appName = "유튜브", packageName = "com.google.android.youtube")))
        // "…에서" 같은 앱 맥락이 있으면 패키지명만 넘긴 open_app 도 허용한다.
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
        // code 54: res_id 에 send/submit 없이 paperplane 별칭만으로 iconHint="send" 가 된 DM 입구는 SEND 가 아니다.
        assertNull(ActionScopeGuard.classifyTarget(target(label = "", resId = "action_bar_paperplane", iconHint = "send")))
        assertNull(ActionScopeGuard.classifyTarget(target(label = "", desc = "메시지 보내기", resId = "direct_top_action", iconHint = "dm")))
        assertNull(ActionScopeGuard.classifyTarget(target(label = "", desc = "Send message", resId = "direct_icon", iconHint = "send")))
        // 반대로 실제 전송 버튼(res_id 에 send) 과 전송 라벨은 계속 SEND 다.
        assertEquals(ActionScopeGuard.SideEffect.SEND, ActionScopeGuard.classifyTarget(sendTarget))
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
        t.onNewTurn("인스타에서 디엠 눌러")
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
    fun twoNoProgressResultsLockTheTurn() {
        val t = ActionScopeTracker()
        t.onNewTurn("유튜브 열어")
        assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "유튜브")))
        t.noteExecuted(true, screenChanged = false)
        assertEquals(1, t.noProgressStreakValue())
        assertFalse(t.isLocked())
        // 한 번 더 화면 변화 없이 실행되면 잠금.
        assertNull(t.checkTool("tap_text"))
        t.noteExecuted(true, screenChanged = false)
        assertTrue(t.isLocked())
        assertEquals(ActionScopeGuard.REASON_LOCKED, t.checkTool("tap_text")?.reasonCode)
        // 읽기 전용 결과로 늦게 화면이 바뀌어도 잠금은 새 사용자 턴까지 유지.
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
        t.onNewTurn("인스타에서 디엠 눌러")
        val b1 = t.checkTool("swipe")
        val b2 = t.checkTool("input_text")
        val b3 = t.checkTool("press_home")
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE, b1?.reasonCode)
        assertFalse(b1!!.stopTurn)
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE, b2?.reasonCode)
        assertEquals(ActionScopeGuard.REASON_BLOCKED_STREAK, b3?.reasonCode)
        assertTrue(b3!!.stopTurn)
        assertTrue(t.isLocked())
        assertEquals(ActionScopeGuard.REASON_LOCKED, t.checkTool("tap_text")?.reasonCode)
    }

    @Test
    fun serviceSideEffectBlockLocksTurnImmediately() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = true)
        assertTrue(t.isLocked())
        assertEquals(ActionScopeGuard.REASON_LOCKED, t.checkTool("tap_text")?.reasonCode)
        // 읽기 전용은 여전히 허용.
        assertNull(t.checkTool("get_ui_tree"))
    }

    @Test
    fun pureAckKeepsPreviousProfileAndLock() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서 디엠 눌러")
        assertNull(t.checkTool("tap_text"))
        t.noteExecuted(true, screenChanged = false)
        t.noteExecuted(true, screenChanged = false) // 2연속 무진전 → 잠금
        assertTrue(t.isLocked())
        // 짧은 맞장구는 이전 프로파일·잠금을 유지한다(잠금 우회 방지).
        t.onNewTurn("어")
        assertTrue(t.isLocked())
        assertEquals("인스타에서 디엠 눌러", t.currentUtterance())
        // 새 요청은 잠금·카운터를 초기화한다.
        t.onNewTurn("설정 열어")
        assertFalse(t.isLocked())
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, t.currentProfile().intent)
    }

    @Test
    fun ackFirstChunkThenRealRequestResetsPreviousLock() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = true)
        assertTrue(t.isLocked())
        // 새 발화의 첫 조각이 "어"로 들어와도, 뒤이어 실제 요청이 이어지면 새 턴으로 초기화한다.
        t.onNewTurn("어")
        assertTrue(t.isLocked())
        t.onUtterance("어 인스타 열어")
        assertFalse(t.isLocked())
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, t.currentProfile().intent)
        assertNull(t.checkTool("open_app", ActionScopeGuard.ToolIntentArgs(appName = "인스타그램")))
    }

    @Test
    fun repeatRequestInheritsPreviousSideEffectPermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("이거 좋아요 눌러")
        assertTrue(ActionScopeGuard.SideEffect.LIKE in t.currentProfile().allowedSideEffects)
        assertNull(t.checkTool("tap_text"))
        t.onNewTurn("한 번 더", repeatAllowed = true)
        assertTrue(ActionScopeGuard.SideEffect.LIKE in t.currentProfile().allowedSideEffects)
        // 트래커가 유지한 프로파일로 검사하면 좋아요는 계속 허용, 리포스트는 여전히 차단.
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), likeTarget))
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), repostTarget))
        // 다른 새 요청이면 이전 허용을 물려주지 않는다.
        t.onNewTurn("디엠 눌러")
        assertFalse(ActionScopeGuard.SideEffect.LIKE in t.currentProfile().allowedSideEffects)
    }

    @Test
    fun accumulatedUtteranceUpdatesScopeMidTurn() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서")
        // 첫 조각만으로는 동사가 없어 넓게 허용(BROAD) — 전사 지연 시 정상 동작을 막지 않는다.
        assertEquals(ActionScopeGuard.Intent.BROAD_EXECUTION, t.currentProfile().intent)
        assertNull(t.checkTool("scroll"))
        // 같은 턴 자막이 누적되며 "눌러"가 붙으면 좁은 요청으로 조여진다.
        t.onUtterance("인스타에서 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, t.currentProfile().intent)
        assertEquals(ActionScopeGuard.REASON_OUT_OF_SCOPE, t.checkTool("swipe")?.reasonCode)
        assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, ActionScopeGuard.evaluateTargetTap(t.currentUtterance(), repostTarget)?.reasonCode)
    }

    @Test
    fun executeActionsStepsCountIndividuallyAndCheckScope() {
        val t = ActionScopeTracker()
        t.onNewTurn("인스타에서 디엠 눌러")
        // execute_actions 자체는 예약하지 않는다(스텝에서 소비).
        assertNull(t.checkTool("execute_actions"))
        assertEquals(0, t.actionsUsed())
        assertNull(t.checkTool("tap_text"))
        assertEquals(1, t.actionsUsed())
        val block = t.checkTool("swipe")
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
        // v1.2.7-test (code 52): 같은 모양 버튼의 행 맥락·영역은 대상을 구분하는 설명일 뿐
        // 부작용 분류는 버튼 자신의 라벨·res_id·icon_hint 만 본다.
        val messageWithDeleteCaption = ActionScopeGuard.Target(
            label = "메시지", resId = "tab_inbox", iconHint = "dm", zone = "top_bar", rowContext = "삭제"
        )
        assertEquals(null, ActionScopeGuard.classifyTarget(messageWithDeleteCaption))
        val sendInBody = ActionScopeGuard.Target(
            label = "보내기", resId = "row_send", iconHint = "send", zone = "body", rowContext = "엄마"
        )
        assertEquals(ActionScopeGuard.SideEffect.SEND, ActionScopeGuard.classifyTarget(sendInBody))
        val sendInTopBar = ActionScopeGuard.Target(
            label = "보내기", resId = "row_send", iconHint = "send", zone = "top_bar", rowContext = ""
        )
        assertEquals(ActionScopeGuard.SideEffect.SEND, ActionScopeGuard.classifyTarget(sendInTopBar))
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
            // 다른 부작용은 여전히 차단된다.
            assertNotNull("[$u] like still blocked", ActionScopeGuard.evaluateTargetTap(t.currentProfile(), likeTarget))
        }
    }

    @Test
    fun unrelatedNewQuestionClearsOldSideEffectPermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("공유해줘")
        assertTrue(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        t.onNewTurn("지금 몇 시야?")
        assertFalse(ActionScopeGuard.SideEffect.SHARE in t.currentProfile().allowedSideEffects)
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), shareTarget))
        assertEquals("지금 몇 시야?", t.currentGoal())
    }

    @Test
    fun dmSendThenYesResumeKeepsSendPermission() {
        val t = ActionScopeTracker()
        t.onNewTurn("디엠 보내")
        assertTrue(ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        t.onNewTurn("응 해")
        assertTrue(ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        // "어" 단독 맞장구도 프로파일(부작용 허용)은 유지한다.
        t.onNewTurn("어")
        assertTrue(ActionScopeGuard.SideEffect.SEND in t.currentProfile().allowedSideEffects)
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
        // 부작용 버튼 차단(→ "정말 누를까요? 한 번만 말해 주세요." 확인 질문)으로 잠김.
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = true)
        assertTrue(t.isLocked())
        // 사용자가 "응 해"로 확인(이어가기 표현) — 새 턴 카운터·잠금은 풀리고 이전 허용(SHARE)은 그대로 쓴다.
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
    fun sideEffectBlockMessageIsNaturalNotBlame() {
        val block = ActionScopeGuard.evaluateTargetTap(ActionScopeGuard.analyze("인스타에서 디엠 눌러"), shareTarget)
        assertNotNull(block)
        assertEquals(ActionScopeGuard.REASON_SIDE_EFFECT, block!!.reasonCode)
        assertFalse(block.message.contains("명시적으로"))
        assertFalse(block.message.contains("요청하지 않아"))
        assertTrue(block.message.contains("정말 누를까요? 한 번만 말해 주세요."))
        assertFalse(block.nextStepHint.contains("never asked for"))
        assertTrue(block.nextStepHint.contains("Please just say once"))
        assertTrue(block.nextStepHint.contains("Never say the user"))
    }
}

