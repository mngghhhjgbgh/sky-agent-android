package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): 확인 교착 해소(추적기) · 관찰/실행 경계 · 구어체 정정 통합 단위 테스트.
 * v1.2.9-test (code 67): Action-First 전환에 맞춰 갱신 —
 *  - 1단계 단회 확인(고위험 4종도 "어/응/눌러/그걸로" 1회로 즉시 허용), TTL 45초.
 *  - 요청형 의문문·부작용 동사가 있는 의문문은 EXECUTE.
 *  - SYSTEM_NAV 세분류 폐지 — 뒤로/취소 발화도 EXECUTE 로 넓게 허용.
 */
class ActionScopeGuardCode64Test {

    private val sendTarget = ActionScopeGuard.Target(label = "보내기", resId = "composer_send", iconHint = "send")
    private val payTarget = ActionScopeGuard.Target(label = "결제하기", resId = "checkout_button")
    private val deleteTarget = ActionScopeGuard.Target(label = "삭제", resId = "delete_button", iconHint = "delete")
    private val likeTarget = ActionScopeGuard.Target(label = "좋아요 12", resId = "like_button", iconHint = "like")
    private val settingsTarget = ActionScopeGuard.Target(label = "설정", resId = "settings_button")

    // ------------------------------------------------------------ B1: 확인 교착 해소 (1단계 단회 확인)

    @Test
    fun blockedSendIsConfirmedByShortAckAndRunsOnce() {
        var now = 10_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타에서 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.EXECUTE, t.currentProfile().intent)
        // 서비스가 보내기 버튼을 부작용(비구술 전송)으로 차단
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        assertFalse("게이트 차단은 턴을 잠그지 않는다", t.isLocked())
        assertEquals(ActionScopeGuard.SideEffect.SEND, t.pendingConfirmationValue()?.category)

        // 사용자가 "어"라고 답한다 → 그 카테고리 1회 허용 + 잠금 해제
        t.onNewTurn("어")
        now += 2_000L
        assertFalse(t.isLocked())
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertNull("pending slot is consumed", t.pendingConfirmationValue())
        // 이제 보내기 탭은 통과
        assertNull(ActionScopeGuard.violationForTool(t.currentProfile(), "tap_text", null))
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))

        // 다른 게이트(삭제)는 여전히 막힌다 — 허용은 그 카테고리만.
        assertEquals(
            ActionScopeGuard.REASON_SIDE_EFFECT,
            ActionScopeGuard.evaluateTargetTap(t.currentProfile(), deleteTarget)?.reasonCode
        )

        // 다음 새 턴에서는 허용이 사라진다(1회 한정).
        t.onNewTurn("설정 열어")
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
    }

    @Test
    fun blockedSendConfirmedByPressWordAndNaturalPhrases() {
        for (u in listOf("눌러", "해줘", "그거", "그걸로", "응 해", "아 그거", "ㅇㅋ", "그래")) {
            val t = ActionScopeTracker(clock = { 1_000L })
            t.onNewTurn("인스타에서 디엠 눌러")
            t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
            t.onNewTurn(u)
            assertFalse("[$u] unlock", t.isLocked())
            assertTrue("[$u] SEND allowed", t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        }
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        t.onNewTurn("눌러")
        assertEquals("눌러", t.currentUtterance())
    }

    @Test
    fun highRiskPurchaseConfirmedBySingleShortAck() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("이거 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "purchase", targetLabel = "결제하기")
        // code 67: 고위험 4종도 짧은 긍정 1회로 즉시 허용(2단계 재질문 폐지).
        t.onNewTurn("어")
        assertFalse(t.isLocked())
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.PURCHASE))
        assertNull(t.pendingConfirmationValue())
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), payTarget))
    }

    @Test
    fun expiredPendingDoesNotConfirmAndIsCleared() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        now += 46_000L
        t.onNewTurn("눌러")
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertNull(t.pendingConfirmationValue())
        assertFalse("expired confirmation is treated as a new request", t.isLocked())
    }

    @Test
    fun denialCancelsPendingAndKeepsOldRules() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "delete", targetLabel = "삭제")
        t.onNewTurn("아니 취소")
        assertNull(t.pendingConfirmationValue())
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.DELETE))
        // Round 3: 거부("아니 취소")는 폴스루로 다른 버튼을 누르지 않도록 관찰 전용(조작 정지)으로 고정한다.
        assertEquals(ActionScopeGuard.Intent.OBSERVE_ONLY, t.currentProfile().intent)
        assertTrue(t.currentProfile().observeOnly)
        assertTrue(t.currentProfile().allowedSideEffects.isEmpty())
        // 사용자가 방금 "삭제 눌러"라고 했던 문맥의 허용은 남지 않는다(새 발화 "아니 취소").
        val blocked = ActionScopeGuard.evaluateTargetTap(t.currentProfile(), deleteTarget)
        assertNotNull(blocked)
        assertEquals(ActionScopeGuard.REASON_OBSERVE_ONLY, blocked?.reasonCode)
    }

    @Test
    fun unrelatedNewRequestClearsPendingAndFollowsNormalScope() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, stopTurn = false, category = "send", targetLabel = "보내기")
        t.onNewTurn("설정 열어")
        assertNull(t.pendingConfirmationValue())
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertTrue(t.currentProfile().allowsOpenApp)
    }

    @Test
    fun inputTextContextUnlocksSendWithinSameOrNextTurnOnly() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 첫 번째 사람한테 인사해") // 실제로는 메시지 전송을 말하지 않은 턴
        assertNotNull("no context yet", ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        t.recordInputText("com.instagram.android")
        assertNull("same turn after input_text", ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        // Round 3: input_text 직후 다음 일반 턴("파란 버튼 눌러줘")에서도 SEND 맥락이 1턴 유지된다.
        val otherPkg = ActionScopeTracker(clock = { 1_000L })
        otherPkg.onNewTurn("인스타에서 첫 번째 사람한테 인사해")
        otherPkg.recordInputText("com.instagram.android")
        otherPkg.onNewTurn("파란 버튼 눌러줘")
        assertNull("next general turn keeps 1-turn send context",
            ActionScopeGuard.evaluateTargetTap(otherPkg.currentProfile(), sendTarget))
        // 그 다음 턴에는 문맥이 만료되어 다시 확인이 필요하다.
        otherPkg.onNewTurn("설정 열어")
        assertNotNull(ActionScopeGuard.evaluateTargetTap(otherPkg.currentProfile(), sendTarget))
        // 같은 턴의 "어" 이어가기에서는 직전 input_text 맥락이 유지된다.
        val next = ActionScopeTracker(clock = { 1_000L })
        next.onNewTurn("인스타에서 첫 번째 사람한테 인사해")
        next.recordInputText("com.instagram.android")
        next.onNewTurn("어")
        assertNull("next-turn ack keeps send context", ActionScopeGuard.evaluateTargetTap(next.currentProfile(), sendTarget))
    }

    // ------------------------------------------------------------ B5: 관찰/실행 경계 (code 67)

    @Test
    fun pureQuestionsStayObserveOnlyAndNeverOpenPermissions() {
        for (u in listOf("여기 결제 버튼 있어?", "삭제 메뉴 보여?", "좋아요 버튼 어디 있어?", "신고 버튼 있어", "공유 버튼 보여?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue("[$u] observeOnly", p.observeOnly)
            assertTrue("[$u] side effects sealed", p.allowedSideEffects.isEmpty())
            assertEquals("[$u] tap blocked", ActionScopeGuard.REASON_OBSERVE_ONLY,
                ActionScopeGuard.evaluateTargetTap(p, payTarget)?.reasonCode)
        }
    }

    @Test
    fun requestFormQuestionsWithSideEffectVerbsAreExecute() {
        // 요청형 의문문("~해줄 수 있어?/~줄래?")은 실행 요청이다.
        for (u in listOf("삭제해줄 수 있어?", "이거 전화해줄래?", "결제해줄 수 있어?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] EXECUTE", ActionScopeGuard.Intent.EXECUTE, p.intent)
            assertFalse("[$u] observeOnly", p.observeOnly)
        }
        // Round 3: "~해도 돼?/~해도 될까?" 조언 질문 + 게이트 부작용은 실행하지 않고 답만 한다(OBSERVE_ONLY).
        for (u in listOf("이거 삭제해도 돼?", "여기 결제해도 돼?", "이거 삭제해도 될까?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue("[$u] observeOnly", p.observeOnly)
            assertTrue("[$u] no side-effect permissions", p.allowedSideEffects.isEmpty())
        }
        // 부작용 없는 "설정 들어가도 돼?"는 실행 요청으로 본다.
        assertEquals(ActionScopeGuard.Intent.EXECUTE, ActionScopeGuard.analyze("설정 들어가도 돼?").intent)
    }

    @Test
    fun imperativeWithQuestionMarkIsStillAnAction() {
        val p = ActionScopeGuard.analyze("이거 공유해줘?")
        assertFalse(p.observeOnly)
        assertTrue(p.allowedSideEffects.contains(ActionScopeGuard.SideEffect.SHARE))
        val q = ActionScopeGuard.analyze("인스타 열어줘?")
        assertFalse(q.observeOnly)
    }

    @Test
    fun explicitActionWithSideEffectWordStillWorks() {
        val p = ActionScopeGuard.analyze("이거 좋아요 눌러줘")
        assertFalse(p.observeOnly)
        assertTrue(p.allowedSideEffects.contains(ActionScopeGuard.SideEffect.LIKE))
        assertNull(ActionScopeGuard.evaluateTargetTap(p, likeTarget))
        val del = ActionScopeGuard.analyze("이거 삭제해")
        assertFalse(del.observeOnly)
        assertTrue(del.allowedSideEffects.contains(ActionScopeGuard.SideEffect.DELETE))
    }

    @Test
    fun correctionPhraseWithTapVerbIsExecute() {
        val p = ActionScopeGuard.analyze("아니 그거 말고 두 번째 눌러")
        assertFalse(p.observeOnly)
        assertEquals(ActionScopeGuard.Intent.EXECUTE, p.intent)
        val replace = ActionScopeGuard.analyze("그게 아니라 카톡으로")
        assertFalse(replace.observeOnly)
        assertTrue(replace.allowsOpenApp || replace.allowsTap)
    }

    @Test
    fun cancelAndStopWordsAreExecuteAndDoNotObserve() {
        for (u in listOf("됐어", "그만해", "스탑", "중지", "하지마")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] EXECUTE", ActionScopeGuard.Intent.EXECUTE, p.intent)
            assertTrue("[$u] allowsBack", p.allowsBack)
            assertFalse("[$u] observeOnly", p.observeOnly)
        }
    }

    @Test
    fun sideEffectsMentionedHelperMirrorsCues() {
        assertTrue(ActionScopeGuard.sideEffectsMentioned("결제해").contains(ActionScopeGuard.SideEffect.PURCHASE))
        assertTrue(ActionScopeGuard.sideEffectsMentioned("다엠해줘").contains(ActionScopeGuard.SideEffect.SEND))
        assertTrue(ActionScopeGuard.sideEffectsMentioned("응 해").isEmpty())
        assertTrue(ActionScopeGuard.sideEffectsMentioned("설정 열어").isEmpty())
    }
}
