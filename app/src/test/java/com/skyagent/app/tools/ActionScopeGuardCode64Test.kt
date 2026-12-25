package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 64): 확인 교착 해소(추적기) · 관찰/실행 경계 · 구어체 정정 통합 단위 테스트.
 */
class ActionScopeGuardCode64Test {

    private val sendTarget = ActionScopeGuard.Target(label = "보내기", resId = "composer_send", iconHint = "send")
    private val payTarget = ActionScopeGuard.Target(label = "결제하기", resId = "checkout_button")
    private val deleteTarget = ActionScopeGuard.Target(label = "삭제", resId = "delete_button", iconHint = "delete")
    private val likeTarget = ActionScopeGuard.Target(label = "좋아요 12", resId = "like_button", iconHint = "like")
    private val settingsTarget = ActionScopeGuard.Target(label = "설정", resId = "settings_button")

    // ------------------------------------------------------------ B1: 확인 교착 해소

    @Test
    fun blockedSendIsConfirmedByShortAckAndRunsOnce() {
        var now = 10_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타에서 디엠 눌러")
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, t.currentProfile().intent)
        // 서비스가 보내기 버튼을 부작용으로 차단
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, true, "send", "보내기")
        assertTrue(t.isLocked())
        assertEquals(ActionScopeGuard.SideEffect.SEND, t.pendingConfirmationValue()?.category)

        // 사용자가 "어"라고 답한다 → 그 카테고리 1회 허용 + 잠금 해제
        t.onNewTurn("어")
        now += 2_000L
        assertFalse("confirmation unlocks the turn lock", t.isLocked())
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertNull("pending slot is consumed", t.pendingConfirmationValue())
        // 이제 보내기 탭은 통과
        assertNull(ActionScopeGuard.violationForTool(t.currentProfile(), "tap_text", null))
        assertNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), sendTarget))

        // 다른 부작용(좋아요)은 여전히 막힌다 — 허용은 그 카테고리만.
        assertEquals(
            ActionScopeGuard.REASON_SIDE_EFFECT,
            ActionScopeGuard.evaluateTargetTap(t.currentProfile(), likeTarget)?.reasonCode
        )

        // 다음 새 턴에서는 허용이 사라진다(1회 한정).
        t.onNewTurn("설정 열어")
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
    }

    @Test
    fun blockedSendConfirmedByPressWord() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, true, "send", "보내기")
        t.onNewTurn("눌러")
        assertFalse(t.isLocked())
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertEquals("눌러", t.currentUtterance())
    }

    @Test
    fun highRiskPurchaseNeedsExplicitAcceptance() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("이거 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, true, "purchase", "결제하기")
        // 1음절 맞장구로는 열리지 않는다 — 잠금·대기 유지
        t.onNewTurn("어")
        assertTrue(t.isLocked())
        assertNotNull(t.pendingConfirmationValue())
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.PURCHASE))
        // 명시 수락
        t.onNewTurn("응 결제해")
        assertFalse(t.isLocked())
        assertTrue(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.PURCHASE))
        assertNull(t.pendingConfirmationValue())
    }

    @Test
    fun expiredPendingDoesNotConfirmAndIsCleared() {
        var now = 1_000L
        val t = ActionScopeTracker(clock = { now })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, true, "send", "보내기")
        now += 21_000L
        t.onNewTurn("눌러")
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertNull(t.pendingConfirmationValue())
        assertFalse("expired confirmation is treated as a new request", t.isLocked())
    }

    @Test
    fun denialCancelsPendingAndKeepsOldRules() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("이거 삭제 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, true, "delete", "삭제")
        t.onNewTurn("아니 취소")
        assertNull(t.pendingConfirmationValue())
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.DELETE))
        // "아니 취소" 는 기존대로 뒤로가기(SYSTEM_NAV)로 분류된다.
        assertEquals(ActionScopeGuard.Intent.SYSTEM_NAV, t.currentProfile().intent)
        assertNotNull(ActionScopeGuard.evaluateTargetTap(t.currentProfile(), deleteTarget))
    }

    @Test
    fun unrelatedNewRequestClearsPendingAndFollowsNormalScope() {
        val t = ActionScopeTracker(clock = { 1_000L })
        t.onNewTurn("인스타에서 디엠 눌러")
        t.noteBlocked(ActionScopeGuard.REASON_SIDE_EFFECT, true, "send", "보내기")
        t.onNewTurn("설정 열어")
        assertNull(t.pendingConfirmationValue())
        assertFalse(t.currentProfile().allowedSideEffects.contains(ActionScopeGuard.SideEffect.SEND))
        assertTrue(t.currentProfile().allowsOpenApp)
    }

    // ------------------------------------------------------------ B5: 관찰/실행 경계

    @Test
    fun questionsWithSideEffectNounsStayObserveOnlyAndNeverOpenPermissions() {
        for (u in listOf("여기 결제 버튼 있어?", "삭제 메뉴 보여?", "이거 삭제해도 돼?", "좋아요 버튼 어디 있어?", "신고 버튼 있어", "공유 버튼 보여?")) {
            val p = ActionScopeGuard.analyze(u)
            assertEquals("[$u] OBSERVE_ONLY", ActionScopeGuard.Intent.OBSERVE_ONLY, p.intent)
            assertTrue("[$u] observeOnly", p.observeOnly)
            assertTrue("[$u] side effects sealed", p.allowedSideEffects.isEmpty())
            assertEquals("[$u] tap blocked", ActionScopeGuard.REASON_OBSERVE_ONLY,
                ActionScopeGuard.evaluateTargetTap(p, payTarget)?.reasonCode)
        }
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
    fun correctionPhraseWithTapVerbIsTapTarget() {
        val p = ActionScopeGuard.analyze("아니 그거 말고 두 번째 눌러")
        assertFalse(p.observeOnly)
        assertEquals(ActionScopeGuard.Intent.TAP_TARGET, p.intent)
        assertTrue(p.allowedSideEffects.isEmpty())
        val replace = ActionScopeGuard.analyze("그게 아니라 카톡으로")
        assertFalse(replace.observeOnly)
        assertTrue(replace.allowsOpenApp || replace.allowsTap)
    }

    @Test
    fun cancelAndStopWordsAreBackCues() {
        for (u in listOf("됐어", "그만해", "스탑", "중지", "하지마")) {
            val p = ActionScopeGuard.analyze(u)
            assertTrue("[$u] SYSTEM_NAV", p.intent == ActionScopeGuard.Intent.SYSTEM_NAV)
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
