package com.skyagent.app.tools

import com.skyagent.app.live.PreToolSpeechGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.10-test (code 75): "고친거 질문 안하던데" — ④ 경로 딜레마 질문 유실 방지 회귀 테스트.
 *
 *  - QuestionMarkerPolicy: 닫힌 질문구만 질문으로 인정 · 자유 어간(알려/말해/선택/골라/어떤) 오분류 방지 ·
 *    `?` 없는 예고 어미(할게요·i'll…)는 비질문.
 *  - PreToolSpeechGate.onToolCall: 읽기 전용 도구(get_ui_tree/get_screen_elements)와 함께 온 질문은
 *    폐기하지 않고 플러시(ARMED), 액션 도구와 함께 온 질문은 폐기+questionDropped 표시, 비질문 예고는 종전처럼 폐기.
 *  - ActionStallNudgePolicy: 구두점 없는 딜레마 질문은 넛지 0회, 진짜 예고-멈춤은 여전히 1회.
 */
class QuestionMarkerPolicyCode75Test {

    // ── QuestionMarkerPolicy ───────────────────────────────────────────────────

    @Test
    fun closedDilemmaQuestionPhrasesAreQuestions() {
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("기본 카메라 아니면 인스타 카메라 골라 주세요"))
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("기본 카메라와 인스타 카메라 중 어느 걸로 할지 선택해 주세요"))
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("어떤 걸로 할지 알려주세요"))
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("어떤 거로 열까"))
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("어느 쪽으로 진행할지 말해 주세요"))
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("Default camera or the Instagram camera, which one"))
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("Which app should I use"))
    }

    @Test
    fun freeStemsInActionPreamblesAreNotQuestions() {
        // Gemini Round 1: 자유 어간(알려/말해/선택/골라/어떤/choose/or the)은 예고를 오분류한다.
        assertFalse(QuestionMarkerPolicy.isQuestionLike("결과를 알려드릴게요"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("화면 내용을 말해드릴게요"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("첫 번째 항목을 선택할게요"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("사진을 골라볼게요"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("어떤 앱인지 확인해볼게요"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("이 중에 하나 눌러볼게요"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("안 되면 아니면 설정으로 갈게요"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("인스타그램 열어볼게요."))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("I'll check the chat or the settings"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("I'll choose the first one"))
    }

    @Test
    fun questionWithQuestionMarkIsAlwaysQuestionEvenWithPreambleWords() {
        assertTrue(QuestionMarkerPolicy.isQuestionLike("잠시만요, 기본 카메라로 할까요?"))
        assertTrue(QuestionMarkerPolicy.isQuestionLike("기본 카메라 아니면 인스타 카메라 골라 주세요?"))
        assertTrue(QuestionMarkerPolicy.isQuestionLike("Default camera or the Instagram camera?"))
    }

    @Test
    fun closedDilemmaQuestionWithoutQuestionMarkIsQuestionLike() {
        assertTrue(QuestionMarkerPolicy.isQuestionLike("기본 카메라 아니면 인스타 카메라 골라 주세요"))
        assertTrue(QuestionMarkerPolicy.isQuestionLike("어떤 걸로 할지 선택해 주세요"))
        assertTrue(QuestionMarkerPolicy.isQuestionLike("어느 쪽으로 할지 알려주세요"))
        assertTrue(QuestionMarkerPolicy.isQuestionLike("Which one do you want, choose one"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike(""))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("   "))
    }

    @Test
    fun strictDirectQuestionRejectsProgressPreambles() {
        // Gemini Round 2 P1: 넓은 단어(누구·어느·which·who)는 진행형 예고를 질문으로 오분류한다.
        assertFalse(QuestionMarkerPolicy.isStrictDirectQuestion("어느 버튼인지 확인 중입니다"))
        assertFalse(QuestionMarkerPolicy.isStrictDirectQuestion("누구 채팅방인지 찾고 있어요"))
        assertFalse(QuestionMarkerPolicy.isStrictDirectQuestion("Checking which app is open"))
        assertFalse(QuestionMarkerPolicy.isStrictDirectQuestion("Looking up who sent it"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("어느 버튼인지 확인 중입니다"))
        assertFalse(QuestionMarkerPolicy.isQuestionLike("Checking which app is open"))
        // 직접 질문은 통과
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("기본 카메라 아니면 인스타 카메라 골라 주세요"))
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("기본 카메라로 할까요?"))
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("어느 쪽으로 할지 알려 주세요"))
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("Which one do you want, choose one"))
        assertTrue(QuestionMarkerPolicy.isStrictDirectQuestion("Default camera or Instagram?"))
        // 넓은 표지는 여전히 ActionStallNudgePolicy 용으로 유지된다
        assertTrue(QuestionMarkerPolicy.hasQuestionMarker("누구에게 보낼까요?"))
    }

    // ── PreToolSpeechGate: 질문 + 도구 동시 호출 ────────────────────────────────

    private fun armedGate(): PreToolSpeechGate {
        val g = PreToolSpeechGate()
        g.beginUserTurn()
        g.updateEligibility(true)
        assertEquals(PreToolSpeechGate.State.ARMED, g.state)
        return g
    }

    @Test
    fun questionFlushedWhenReadOnlyQueryToolArrives() {
        val g = armedGate()
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedTranscript("기본 카메라 아니면 인스타 카메라 골라 주세요", 1_000L))
        assertEquals(PreToolSpeechGate.Feed.HELD, g.feedAudio(byteArrayOf(1, 2, 3, 4), 1_010L))
        assertEquals(PreToolSpeechGate.State.HOLDING, g.state)

        val dropped = g.onToolCall(1_100L, readOnlyTool = true)
        assertTrue("질문은 폐기하지 않는다", dropped.questionFlushed)
        assertFalse(dropped.questionDropped)
        assertTrue("사용자에게 실제로 들려야 한다", dropped.isEmpty)
        val flush = g.drainFlush()
        assertNotNull("읽기 전용 도구 + 질문 → 즉시 플러시", flush)
        assertEquals("기본 카메라 아니면 인스타 카메라 골라 주세요", flush!!.transcript)
        assertEquals(4, flush.pcmBytes)
        // Gemini Round 2 P1: 플러시 뒤에는 BYPASS — 같은 발화의 꼬리 PCM 이 다시 HOLDING 에 잡혀 끝 음절이 끊기지 않게.
        assertEquals(PreToolSpeechGate.State.BYPASS, g.state)
        assertEquals("폐기 카운터에 잡히지 않는다", 0, g.droppedSegments)
        // 꼬리 청크는 그대로 통과한다.
        assertEquals(PreToolSpeechGate.Feed.PASS, g.feedTranscript(" ", 1_105L))
    }

    @Test
    fun questionWithActionToolIsStillDroppedAndFlagged() {
        val g = armedGate()
        g.feedTranscript("기본 카메라로 할까요?", 1_000L)
        g.feedAudio(byteArrayOf(1, 2, 3, 4), 1_010L)
        val dropped = g.onToolCall(1_100L, readOnlyTool = false)
        assertTrue("액션 도구 + 질문 → 묻는 동시에 실행 모순이므로 종전처럼 폐기", dropped.questionDropped)
        assertFalse(dropped.questionFlushed)
        assertEquals(4, dropped.pcmBytes)
        assertNull(g.drainFlush())
        assertEquals(PreToolSpeechGate.State.ARMED, g.state)
    }

    @Test
    fun nonQuestionPreambleIsDroppedEvenWithReadOnlyTool() {
        val g = armedGate()
        g.feedTranscript("인스타그램 열어볼게요. ", 1_000L)
        g.feedAudio(byteArrayOf(1, 2, 3, 4, 5, 6), 1_010L)
        val dropped = g.onToolCall(1_100L, readOnlyTool = true)
        assertFalse(dropped.questionFlushed)
        assertFalse(dropped.questionDropped)
        assertEquals(6, dropped.pcmBytes)
        assertNull("code 71 자산: 비질문 예고는 읽기 도구여도 폐기", g.drainFlush())
        assertEquals(1, g.droppedSegments)
    }

    @Test
    fun readOnlyQueryToolClassification() {
        assertTrue(PreToolSpeechGate.isReadOnlyQueryTool("get_ui_tree"))
        assertTrue(PreToolSpeechGate.isReadOnlyQueryTool("get_screen_elements"))
        assertFalse(PreToolSpeechGate.isReadOnlyQueryTool("open_app"))
        assertFalse(PreToolSpeechGate.isReadOnlyQueryTool("tap"))
        assertFalse(PreToolSpeechGate.isReadOnlyQueryTool("execute_actions"))
        assertFalse(PreToolSpeechGate.isReadOnlyQueryTool("input_text"))
    }

    // ── ActionStallNudgePolicy: 질문 표지 회귀 ──────────────────────────────────

    private fun stallInput(transcript: String) = ActionStallNudgePolicy.Input(
        actionRequestTurn = true,
        observeOnly = false,
        goalStatus = "EXECUTING",
        toolCallsThisTurn = 0,
        claimCorrectionIssuedThisTurn = false,
        outputTranscript = transcript
    )

    @Test
    fun dilemmaQuestionWithoutQuestionMarkIsNeverNudged() {
        val p = ActionStallNudgePolicy()
        assertFalse(p.shouldNudge(stallInput("기본 카메라 아니면 인스타 카메라 골라 주세요")))
        assertFalse(p.shouldNudge(stallInput("어떤 걸로 할지 선택해 주세요")))
        assertFalse(p.shouldNudge(stallInput("카메라 앱 중 어느 걸로 열지 알려 주세요")))
        assertFalse(p.shouldNudge(stallInput("Default camera or the Instagram camera, which one")))
        assertFalse(p.shouldNudge(stallInput("Choose one: default camera or Instagram camera")))
    }

    @Test
    fun freeStemStallPreamblesStillFireNudge() {
        val p = ActionStallNudgePolicy()
        assertTrue("어떤 항목인지 확인해볼게요 → 예고-멈춤", p.shouldNudge(stallInput("어떤 항목인지 확인해볼게요")))
        p.onNewUserTurn()
        assertTrue("첫 번째 선택할게요 → 예고-멈춤", p.shouldNudge(stallInput("첫 번째 항목을 선택할게요")))
        p.onNewUserTurn()
        assertTrue("I'll choose the first one → 예고-멈춤", p.shouldNudge(stallInput("I'll choose the first one.")))
        p.onNewUserTurn()
        assertTrue("I'll check the chat or the settings → 예고-멈춤", p.shouldNudge(stallInput("I'll check the chat or the settings.")))
    }

    @Test
    fun existingQuestionMarkersStillSuppressNudge() {
        assertTrue("기존 recipient 질문 표지 유지", ActionStallNudgePolicy.hasQuestionMarker("누구에게 보낼까요?"))
        assertTrue("기존 어느 질문 표지 유지", ActionStallNudgePolicy.hasQuestionMarker("어느 앱으로 열어볼게요?"))
        assertFalse("질문 없는 예고는 표지 아님", ActionStallNudgePolicy.hasQuestionMarker("인스타그램 열어볼게요."))
    }
}
