package com.skyagent.app.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 71): ActionStallNudgePolicy — "예고만 하고 멈춘 턴"(Intent-Only Stall) 1회 넛지 6중 조건.
 */
class ActionStallNudgePolicyTest {

    private fun base(
        transcript: String = "인스타그램 열어볼게요.",
        action: Boolean = true,
        observe: Boolean = false,
        status: String = "EXECUTING",
        tools: Int = 0,
        correction: Boolean = false
    ) = ActionStallNudgePolicy.Input(
        actionRequestTurn = action,
        observeOnly = observe,
        goalStatus = status,
        toolCallsThisTurn = tools,
        claimCorrectionIssuedThisTurn = correction,
        outputTranscript = transcript
    )

    @Test
    fun stallPreambleOnlyTurnFiresOncePerTurn() {
        val p = ActionStallNudgePolicy()
        assertTrue(p.shouldNudge(base()))
        assertFalse("not marked until sent", p.sentThisTurn)
        p.markSent()
        assertFalse("hard lock: once per turn", p.shouldNudge(base()))
        p.onNewUserTurn()
        assertFalse(p.sentThisTurn)
        assertTrue("next user turn may fire again", p.shouldNudge(base()))
    }

    @Test
    fun englishPreambleAlsoFires() {
        val p = ActionStallNudgePolicy()
        assertTrue(p.shouldNudge(base(transcript = "Let me open Instagram for you.")))
        assertTrue(p.shouldNudge(base(transcript = "I'll search that right away.")))
        assertTrue(p.shouldNudge(base(transcript = "One moment, just a moment.")))
    }

    @Test
    fun clarificationQuestionIsNeverNudged() {
        val p = ActionStallNudgePolicy()
        assertFalse(p.shouldNudge(base(transcript = "누구에게 보낼까요?")))
        assertFalse(p.shouldNudge(base(transcript = "Who should I send it to?")))
        assertFalse(p.shouldNudge(base(transcript = "어느 앱으로 열어볼게요?")))
        assertFalse(p.shouldNudge(base(transcript = "인스타그램 열어볼까요?")))
    }

    @Test
    fun alreadyDoneOrNotFoundReportsAreNeverNudged() {
        val p = ActionStallNudgePolicy()
        assertFalse(p.shouldNudge(base(transcript = "이미 열려 있어요.")))
        assertFalse(p.shouldNudge(base(transcript = "화면에서 못 찾았어요.")))
        assertFalse(p.shouldNudge(base(transcript = "그 버튼이 안 보여요.")))
        assertFalse(p.shouldNudge(base(transcript = "I can't find it on this screen.")))
        assertFalse(p.shouldNudge(base(transcript = "It is already open.")))
    }

    @Test
    fun claimCorrectionTurnIsMutuallyExclusive() {
        val p = ActionStallNudgePolicy()
        assertFalse(p.shouldNudge(base(transcript = "보냈어요.", correction = true)))
        assertFalse(p.shouldNudge(base(transcript = "인스타그램 열어볼게요.", correction = true)))
    }

    @Test
    fun nonActionObserveAwaitingAndToolCalledTurnsAreNeverNudged() {
        val p = ActionStallNudgePolicy()
        assertFalse("not an action request", p.shouldNudge(base(action = false)))
        assertFalse("observe-only", p.shouldNudge(base(observe = true)))
        assertFalse("awaiting clarification", p.shouldNudge(base(status = "AWAITING_CLARIFY")))
        assertFalse("awaiting confirm", p.shouldNudge(base(status = "AWAITING_CONFIRM")))
        assertFalse("a tool was called", p.shouldNudge(base(tools = 1)))
        assertFalse("empty transcript", p.shouldNudge(base(transcript = "   ")))
        // 예고 표지 없는 일반 답변은 넛지 대상이 아니다.
        assertFalse(p.shouldNudge(base(transcript = "여기는 인스타그램 피드입니다.")))
    }

    @Test
    fun nudgeTextIsPlainNaturalInstructionWithoutTagsOrHangul() {
        val text = ActionStallNudgePolicy.NUDGE_TEXT
        assertTrue(text.contains("Do not speak"))
        assertTrue(text.contains("call the required tool"))
        assertFalse("no bracket tags (read-aloud risk)", text.contains("["))
        val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")
        assertFalse(hangul.containsMatchIn(text))
    }
}
