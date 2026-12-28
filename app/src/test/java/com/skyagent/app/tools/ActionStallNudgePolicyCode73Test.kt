package com.skyagent.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10 (code 73): ActionStallNudgePolicy — 멀티태스크 중간 멈춤(Unfinished-Work Stall) 확장 테스트.
 */
class ActionStallNudgePolicyCode73Test {

    private fun input(
        transcript: String = "",
        tools: Int = 2,
        unfinished: Boolean = false,
        multiTask: Boolean = false,
        status: String = "EXECUTING",
        correction: Boolean = false,
        action: Boolean = true,
        observe: Boolean = false,
        interrupted: Boolean = false
    ) = ActionStallNudgePolicy.Input(
        actionRequestTurn = action,
        observeOnly = observe,
        goalStatus = status,
        toolCallsThisTurn = tools,
        claimCorrectionIssuedThisTurn = correction,
        outputTranscript = transcript,
        unfinishedWork = unfinished,
        multiTaskTurn = multiTask,
        userInterrupted = interrupted
    )

    @Test
    fun unfinishedChecklistAfterToolsFiresAndIsCappedPerTurn() {
        val p = ActionStallNudgePolicy()
        val i = input(transcript = "인스타는 열었어요.", tools = 3, unfinished = true)
        val d = p.decide(i)
        assertTrue(d != null)
        assertEquals(ActionStallNudgePolicy.KIND_UNFINISHED_WORK, d!!.kind)
        assertEquals(ActionStallNudgePolicy.UNFINISHED_NUDGE_TEXT, d.text)
        p.markSent(d.kind)
        // 넛지 뒤에 새 도구 호출이 없는 채 또 멈추면 재넛지 금지(연속 무도구 캡 = 1)
        assertNull("no new tool call since nudge", p.decide(input(transcript = "인스타는 열었어요.", tools = 3, unfinished = true)))
        // 새 도구 호출로 진전했는데 또 멈추면 다시 깨울 수 있다(턴당 상한 3회).
        val second = p.decide(input(transcript = "인스타는 열었어요.", tools = 4, unfinished = true))
        assertTrue(second != null)
        p.markSent(second!!.kind)
        val third = p.decide(input(transcript = "유튜브 열었어요.", tools = 5, unfinished = true))
        assertTrue(third != null)
        p.markSent(third!!.kind)
        assertEquals(3, p.nudgesSentThisTurn)
        assertNull("cap reached", p.decide(input(transcript = "유튜브 열었어요.", tools = 6, unfinished = true)))
        p.onNewUserTurn()
        assertEquals(0, p.nudgesSentThisTurn)
        assertTrue("next user turn resets cap", p.decide(input(transcript = "유튜브 열었어요.", tools = 1, unfinished = true)) != null)
    }

    @Test
    fun repeatedNudgesRequireNewToolCallInBetween() {
        val p = ActionStallNudgePolicy()
        val first = p.decide(input(transcript = "인스타는 열었어요.", tools = 2, unfinished = true))
        assertTrue(first != null)
        p.markSent(first!!.kind)
        // 같은 도구 호출 수로 또 IDLE → 즉시 중단(무한 잔소리 봉쇄)
        assertNull(p.decide(input(transcript = "인스타는 열었어요.", tools = 2, unfinished = true)))
        assertNull(p.decide(input(transcript = "", tools = 2, multiTask = true)))
        // 도구 호출이 늘면 다시 허용(빈 자막이 아니라 이어가기 표지가 있는 출력)
        assertTrue(p.decide(input(transcript = "이제 다음 거 할게요.", tools = 3, multiTask = true)) != null)
    }

    @Test
    fun unfinishedWorkNudgesEvenWhenTranscriptIsEmpty() {
        // code 73 자산 보존(오디오 없이 전사만 빈 침묵 정지) → 종전처럼 깨운다.
        val p = ActionStallNudgePolicy()
        val d = p.decide(input(transcript = "   ", tools = 1, unfinished = true))
        assertTrue(d != null)
        assertEquals(ActionStallNudgePolicy.KIND_UNFINISHED_WORK, d!!.kind)
        // v1.2.10-test (code 76): 모델이 오디오를 냈는데 전사가 비어 있으면(질문·보고가 늦게 전사되는 중) 넛지 금지.
        val pAudio = ActionStallNudgePolicy()
        assertNull(
            "spoken audio with blank transcript must not be nudged",
            pAudio.decide(ActionStallNudgePolicy.Input(
                actionRequestTurn = true, goalStatus = "EXECUTING", toolCallsThisTurn = 1,
                outputTranscript = "   ", unfinishedWork = true, modelSpokeAudioSinceLastTool = true
            ))
        )
        // 진행 중 작업이 없으면(IDLE — 완료·취소·비동작 턴) 넛지하지 않는다.
        val pIdle = ActionStallNudgePolicy()
        assertNull(pIdle.decide(input(transcript = "인스타를 열었어요.", tools = 3, unfinished = true, status = "IDLE")))
        assertNull(pIdle.decide(input(transcript = "이제 다음 거 할게요.", tools = 2, multiTask = true, status = "IDLE")))
    }

    @Test
    fun multiTaskTurnMidStopWithContinuationMarkerFiresWithoutChecklist() {
        val p = ActionStallNudgePolicy()
        assertTrue(
            p.decide(input(transcript = "인스타는 열었어요. 이제 유튜브 열게요.", tools = 2, multiTask = true)) != null
        )
        assertTrue(
            p.decide(input(transcript = "Opened Instagram. Now I'll search YouTube.", tools = 2, multiTask = true)) != null
        )
        // 빈 출력으로 조용히 턴을 끝낸 멀티태스크는 추측으로 깨우지 않는다(Gemini R2 P1-2: 빈 자막 오탐 제거).
        assertNull(p.decide(input(transcript = "", tools = 2, multiTask = true)))
    }

    @Test
    fun userInterruptedTurnIsNeverNudged() {
        val p = ActionStallNudgePolicy()
        assertNull(p.decide(input(transcript = "이제 다음 거 할게요.", tools = 2, unfinished = true, interrupted = true)))
    }

    @Test
    fun singleTaskPlainSentenceAndFinalReportsAreNeverNudged() {
        val p = ActionStallNudgePolicy()
        assertNull("single-task plain sentence (no multi-task cue)", p.decide(input(transcript = "인스타 열었어요.", tools = 1, multiTask = false)))
        assertNull("final report marker", p.decide(input(transcript = "다 됐어요. 이제 다 했어요.", tools = 2, multiTask = true)))
        assertNull("final report en", p.decide(input(transcript = "All done. Both are finished.", tools = 2, multiTask = true)))
        assertNull("unfinished but final report", p.decide(input(transcript = "모두 완료했어요.", tools = 2, unfinished = true)))
    }

    @Test
    fun questionUnavailableAwaitingCorrectionObserveNeverNudgeMidTask() {
        val p = ActionStallNudgePolicy()
        assertNull(p.decide(input(transcript = "유튜브에서 뭐라고 검색할까요?", tools = 2, unfinished = true)))
        assertNull(p.decide(input(transcript = "유튜브는 못 찾았어요.", tools = 2, unfinished = true)))
        assertNull(p.decide(input(transcript = "I can't find it.", tools = 2, unfinished = true)))
        assertNull(p.decide(input(tools = 2, unfinished = true, status = "AWAITING_CLARIFY")))
        assertNull(p.decide(input(tools = 2, unfinished = true, status = "AWAITING_CONFIRM")))
        assertNull(p.decide(input(tools = 2, unfinished = true, correction = true)))
        assertNull(p.decide(input(tools = 2, unfinished = true, observe = true)))
        assertNull(p.decide(input(tools = 2, unfinished = true, action = false)))
    }

    @Test
    fun intentOnlyLegacyLockRemainsOnePerTurnWhileUnfinishedCapIsSeparate() {
        val p = ActionStallNudgePolicy()
        val intentOnly = input(transcript = "인스타그램 열어볼게요.", tools = 0, multiTask = true)
        assertEquals(ActionStallNudgePolicy.KIND_INTENT_ONLY, p.decide(intentOnly)!!.kind)
        p.markSent() // default kind = intent_only
        assertNull("intent-only hard lock once per turn", p.decide(intentOnly))
        // 같은 턴에서 도구 호출 뒤 중간 멈춤이 나면 unfinished 모드로는 깨울 수 있다.
        val unfinished = input(transcript = "인스타 열었어요.", tools = 1, unfinished = true)
        val second = p.decide(unfinished)
        assertNotNullDecision(second)
        assertEquals(ActionStallNudgePolicy.KIND_UNFINISHED_WORK, second!!.kind)
        p.markSent(second.kind)
        assertEquals(2, p.nudgesSentThisTurn)
    }

    @Test
    fun multiTaskUtteranceDetection() {
        assertTrue(ActionStallNudgePolicy.isMultiTaskUtterance("인스타 열고 수연한테 메시지 보내줘"))
        assertTrue(ActionStallNudgePolicy.isMultiTaskUtterance("유튜브 열어서 노래 검색하고 첫 번째 틀어줘"))
        assertTrue(ActionStallNudgePolicy.isMultiTaskUtterance("먼저 설정 열고 배터리 확인해줘"))
        assertTrue(ActionStallNudgePolicy.isMultiTaskUtterance("open Instagram then send a DM to Suyeon"))
        assertFalse(ActionStallNudgePolicy.isMultiTaskUtterance("인스타 열어"))
        assertFalse(ActionStallNudgePolicy.isMultiTaskUtterance("설정 열어줘"))
        assertFalse(ActionStallNudgePolicy.isMultiTaskUtterance(""))
        // 인용구 내부 연결어미는 멀티태스크 표지가 아니다(Gemini R2 P1-2)
        assertFalse(ActionStallNudgePolicy.isMultiTaskUtterance("민수한테 '도착했고 곧 갈게' 보내줘"))
        assertTrue(ActionStallNudgePolicy.isMultiTaskUtterance("와이파이 꺼주고 블루투스도 켜줘"))
    }

    @Test
    fun unfinishedNudgeTextIsPlainEnglishWithoutTagsOrHangul() {
        val text = ActionStallNudgePolicy.UNFINISHED_NUDGE_TEXT
        assertTrue(text.contains("not finished yet"))
        assertTrue(text.contains("Do not speak"))
        assertTrue(text.contains("call the next required tool"))
        assertFalse("no bracket tags (read-aloud risk)", text.contains("["))
        val hangul = Regex("[\\uac00-\\ud7a3\\u1100-\\u11ff\\u3130-\\u318f]")
        assertFalse(hangul.containsMatchIn(text))
    }

    private fun assertNotNullDecision(d: ActionStallNudgePolicy.Decision?) {
        assertTrue("expected a nudge decision", d != null)
    }
}
