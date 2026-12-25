package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 68): 전송 미확인(False Negative) 구제와 재전송 금지 안내 테스트.
 *  - 도구 응답이 send_uncertain 이어도 최신 스냅샷의 비입력창 글자에 보낸 문구가 보이면 verified.
 *  - 입력창이 비었거나 못 읽었으면 "재전송" 힌트를 주지 않는다.
 *  - 입력창에 초안이 남아 있을 때만 "Send 한 번 더" 힌트.
 */
class PostActionVerificationCode68Test {

    private fun el(
        text: String = "",
        desc: String = "",
        editable: Boolean = false,
        resId: String = ""
    ) = PostActionVerification.Element(text = text, desc = desc, resId = resId, editable = editable)

    private fun snap(elements: List<PostActionVerification.Element>) = PostActionVerification.Snapshot(
        foregroundPackage = "com.instagram.android",
        foregroundApp = "Instagram",
        elements = elements,
        focusedInputText = "",
        capturedAtMs = 2_000L
    )

    @Test
    fun snapshotBubbleRescuesSendUncertainToVerified() {
        val before = snap(listOf(el("이전 메시지", editable = false), el("", editable = true, desc = "메시지 입력")))
        val after = snap(
            listOf(
                el("이전 메시지", editable = false),
                el("사랑해", editable = false),
                el("사랑해", editable = false),
                el("", editable = true, desc = "메시지 입력")
            )
        )
        // 단위 정책: 스냅샷에서 보낸 문구가 새로 보이면(반복 전송 아님) true
        assertTrue(PostActionVerification.sentTextSeen(before, after, "사랑해", fieldCleared = null) == true)
        assertTrue(PostActionVerification.snapshotContainsText(after, "사랑해"))
        // 편집 가능한 입력창 글자는 "보낸 말풍선"으로 세지 않는다
        assertFalse(PostActionVerification.snapshotContainsText(snap(listOf(el("사랑해", editable = true))), "사랑해"))

        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                sendChecked = true,
                sentVerified = false,
                fieldCleared = null,
                failedChecks = listOf("field_unreadable"),
                before = before,
                after = after,
                sentTextSeen = true
            )
        )
        assertEquals(PostActionVerification.VERIFIED, v.result)
        assertEquals("send", v.action)
        assertTrue(v.evidence.contains("sent_verified=true"))
        assertTrue(v.evidence.contains("sent_text_visible=true"))
        assertTrue(v.claimAllowed)
    }

    @Test
    fun repeatedSameTextNeedsCountIncreaseNotJustPresence() {
        val before = snap(listOf(el("사랑해", editable = false)))
        // 1 → 2 로 늘어난 경우만 새 말풍선(새 전송)으로 본다.
        val twice = snap(listOf(el("사랑해", editable = false), el("사랑해", editable = false)))
        assertEquals(true, PostActionVerification.sentTextSeen(before, twice, "사랑해", fieldCleared = null))
        // 빈도 변화가 없으면 fieldCleared 여부와 무관하게 false — 이미 있던 말풍선을 새 전송으로 오인하지 않는다(R2-01).
        val same = snap(listOf(el("사랑해", editable = false)))
        assertEquals(false, PostActionVerification.sentTextSeen(before, same, "사랑해", fieldCleared = true))
        assertEquals(false, PostActionVerification.sentTextSeen(before, same, "사랑해", fieldCleared = null))
    }

    @Test
    fun unverifiedSendWithoutDraftInFieldDoesNotSuggestResend() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                submit = true,
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                textVerified = true,
                sentVerified = false,
                sendChecked = true,
                fieldCleared = null,
                failedChecks = listOf("field_unreadable"),
                sentTextSeen = false
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, v.result)
        assertEquals("send", v.action)
        assertTrue(v.nextStepHint.contains("Do NOT type or send the same text again"))
        assertFalse(v.nextStepHint.contains("retry the send"))
        assertTrue(v.warning.contains("sent_verified=false"))
    }

    @Test
    fun unverifiedSendWithDraftStillInFieldSuggestsOneMoreSendTapOnly() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                submit = true,
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                textVerified = true,
                sentVerified = false,
                sendChecked = true,
                fieldCleared = false,
                failedChecks = listOf("field_not_cleared"),
                sentTextSeen = false
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, v.result)
        assertTrue(v.nextStepHint.contains("still in the input field"))
        assertTrue(v.nextStepHint.contains("Tap the Send/Submit button once more"))
        assertTrue(v.nextStepHint.contains("do NOT retype it"))
    }

    @Test
    fun unverifiedSendIsEligibleForBoundedRecheck() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                sendChecked = true,
                sentVerified = false,
                fieldCleared = null,
                failedChecks = listOf("field_unreadable")
            )
        )
        assertTrue(PostActionVerification.shouldRecheck(v))
    }

    @Test
    fun errorToastStillFailsSendEvenWithBubbleText() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                submit = true,
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                sentVerified = false,
                sendChecked = true,
                fieldCleared = true,
                sentTextSeen = true,
                errorToastTexts = listOf("Toast:메시지 전송 실패")
            )
        )
        assertEquals(PostActionVerification.FAILED, v.result)
    }
}
