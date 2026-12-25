package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 68): 중복 전송·전송 직후 `+` 오클릭 하드 가드 테스트.
 */
class SendAttemptGuardTest {

    private fun attempt(
        text: String = "사랑해",
        pkg: String = "com.instagram.android",
        atMs: Long = 1_000L,
        fieldCleared: Boolean? = true,
        sentVerified: Boolean = false,
        resendAllowed: Boolean = false,
        turnId: Long = 7L
    ) = SendAttemptGuard.Attempt(text, pkg, atMs, fieldCleared, sentVerified, resendAllowed, turnId)

    @Test
    fun sameTextRetypeAfterClearedSendIsBlockedInSameTurn() {
        val g = SendAttemptGuard()
        g.record(attempt(fieldCleared = true, turnId = 7L, atMs = 1_000L))
        // 같은 턴·같은 문구 → 재입력 차단
        val blocked = g.blockerForRetype("사랑해", "com.instagram.android", turnId = 7L, nowMs = 3_000L)
        assertNotNull(blocked)
        // 띄어쓰기·문장부호 차이만 있어도 같은 문구로 본다
        assertNotNull(g.blockerForRetype(" 사랑해! ", "com.instagram.android", turnId = 7L, nowMs = 3_000L))
        // 다른 문구 → 허용
        assertNull(g.blockerForRetype("잘 자", "com.instagram.android", turnId = 7L, nowMs = 3_000L))
        // 새 사용자 턴 → 허용
        assertNull(g.blockerForRetype("사랑해", "com.instagram.android", turnId = 8L, nowMs = 3_000L))
        // 명시적 반복 요청("한번 더 보내") → 허용
        assertNull(g.blockerForRetype("사랑해", "com.instagram.android", turnId = 7L, nowMs = 3_000L, repeatAllowed = true))
        // TTL(25s) 경과 → 허용
        assertNull(g.blockerForRetype("사랑해", "com.instagram.android", turnId = 7L, nowMs = 1_000L + 30_000L))
        // 다른 앱이면 미적용
        assertNull(g.blockerForRetype("사랑해", "com.kakao.talk", turnId = 7L, nowMs = 3_000L))
    }

    @Test
    fun draftStillInFieldDoesNotBlockRetypeButClearedOrVerifiedDoes() {
        val g = SendAttemptGuard()
        // 입력창에 글이 남아 있어 resend_allowed 인 시도 → 재입력 차단하지 않는다
        g.record(attempt(text = "안녕", fieldCleared = false, resendAllowed = true, atMs = 1_000L))
        assertNull(g.blockerForRetype("안녕", "com.instagram.android", 7L, 2_000L))

        // fieldCleared=null(읽지 못함)은 "이미 전송됐을 수 있음" → 차단
        val g2 = SendAttemptGuard()
        g2.record(attempt(text = "안녕", fieldCleared = null, atMs = 1_000L))
        assertNotNull(g2.blockerForRetype("안녕", "com.instagram.android", 7L, 2_000L))

        // 검증된 전송 → 차단
        val g3 = SendAttemptGuard()
        g3.record(attempt(text = "안녕", fieldCleared = true, sentVerified = true, atMs = 1_000L))
        assertNotNull(g3.blockerForRetype("안녕", "com.instagram.android", 7L, 2_000L))
    }

    @Test
    fun clearedAttemptIsRememberedOnlyWithinComposerTtlAndSameTurn() {
        val g = SendAttemptGuard()
        g.record(attempt(fieldCleared = true, turnId = 7L, atMs = 10_000L))
        assertNotNull(g.lastClearedAttemptSameTurn(7L, 12_000L))
        // 다른 턴이면 null
        assertNull(g.lastClearedAttemptSameTurn(8L, 12_000L))
        // 컴포저 TTL(12s) 경과 → null
        assertNull(g.lastClearedAttemptSameTurn(7L, 10_000L + 12_001L))
        // 입력창에 글이 남았던 시도(resend_allowed)는 "접혔다" 신호가 아니므로 제외
        val g2 = SendAttemptGuard()
        g2.record(attempt(fieldCleared = false, resendAllowed = true, turnId = 7L, atMs = 10_000L))
        assertNull(g2.lastClearedAttemptSameTurn(7L, 12_000L))
    }

    @Test
    fun composerExtraButtonClassification() {
        // + / 첨부 / 카메라 / 마이크 / 스티커 / 이모지 / 갤러리 → 컴포저 보조 버튼(오클릭 차단 대상)
        assertTrue(SendAttemptGuard.isComposerExtra("추가"))
        assertTrue(SendAttemptGuard.isComposerExtra("", "사진 첨부"))
        assertTrue(SendAttemptGuard.isComposerExtra("", resId = "composer_attach"))
        assertTrue(SendAttemptGuard.isComposerExtra("", resId = "row_camera_button"))
        assertTrue(SendAttemptGuard.isComposerExtra("", iconHint = "camera"))
        assertTrue(SendAttemptGuard.isComposerExtra("", iconHint = "mic"))
        assertTrue(SendAttemptGuard.isComposerExtra("스티커"))
        assertTrue(SendAttemptGuard.isComposerExtra("이모지"))
        assertTrue(SendAttemptGuard.isComposerExtra("Photo gallery"))
        // 전송 버튼·일반 버튼은 절대 아님
        assertFalse(SendAttemptGuard.isComposerExtra("보내기"))
        assertFalse(SendAttemptGuard.isComposerExtra("전송"))
        assertFalse(SendAttemptGuard.isComposerExtra("Send", "Send message"))
        assertFalse(SendAttemptGuard.isComposerExtra("", resId = "send_button", iconHint = "send"))
        assertFalse(SendAttemptGuard.isComposerExtra("", resId = "composer_add_text", iconHint = "send"))
        assertFalse(SendAttemptGuard.isComposerExtra("좋아요"))
        assertFalse(SendAttemptGuard.isComposerExtra("메시지 입력"))
        assertFalse(SendAttemptGuard.isComposerExtra(""))
    }

    @Test
    fun duplicateAndComposerHintsNeverEncourageResending() {
        val a = attempt(fieldCleared = true)
        val dupHint = SendAttemptGuard.duplicateSendHint(a)
        assertTrue(dupHint.contains("Do NOT resend"))
        assertTrue(dupHint.contains("it WAS sent"))
        assertFalse(dupHint.contains("retry the send"))
        val compHint = SendAttemptGuard.composerAfterSendHint(a)
        assertTrue(compHint.contains("Do NOT tap composer buttons"))
        assertTrue(compHint.contains("not Send"))
        assertEquals("DUPLICATE_SEND_BLOCKED".lowercase(), SendAttemptGuard.REASON_DUPLICATE_SEND)
        assertEquals("send_just_completed_composer_button", SendAttemptGuard.REASON_COMPOSER_AFTER_SEND)
    }
}
