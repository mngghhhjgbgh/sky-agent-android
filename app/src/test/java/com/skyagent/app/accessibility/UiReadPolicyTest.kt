package com.skyagent.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.6(code 44): UiReadPolicy 단위 테스트.
 *  - 인스타 DM 화면처럼 요소가 많은 화면에서도 입력창·'보내기' 버튼이 상한에 잘리지 않고 앞에 남는지
 *  - 초안(editable) vs 이미 보낸 글자(type=text) 구분, focused/selected/checked 전달
 *  - input_text 결과 판정(입력만 됨 vs 전송돼 입력창이 비었음 vs 눌렀는데 안 비었음)
 */
class UiReadPolicyTest {

    private val w = 1080
    private val h = 2400

    private fun input(text: String, focused: Boolean = true, top: Int = 1980) = UiReadPolicy.UiCandidate(
        index = 0, text = text, editable = true, clickableSelf = true, focused = focused,
        left = 120, top = top, right = 800, bottom = top + 100
    )

    private fun sendButton() = UiReadPolicy.UiCandidate(
        index = 1, desc = "보내기", clickableSelf = true,
        left = 980, top = 1980, right = 1060, bottom = 2080
    )

    private fun textItem(text: String, top: Int, left: Int = 40) = UiReadPolicy.UiCandidate(
        index = 2, text = text, left = left, top = top, right = left + 600, bottom = top + 70
    )

    private fun button(label: String, top: Int, left: Int = 900) = UiReadPolicy.UiCandidate(
        index = 3, desc = label, clickableSelf = true, left = left, top = top, right = left + 120, bottom = top + 100
    )

    @Test
    fun sendButtonAndInputAreNeverCutOffEvenWithManyElements() {
        val cands = ArrayList<UiReadPolicy.UiCandidate>()
        // 상단 버튼 8개, 대화 글 40개, 이모지/첨부 버튼 6개, 그리고 맨 마지막에 입력창·보내기
        cands.add(button("뒤로", 150, 20))
        var top = 300
        repeat(8) { cands.add(button("통화 $it", top)); top += 120 }
        repeat(40) { i -> cands.add(textItem("이전 메시지 $i", 400 + i * 50)) }
        repeat(6) { i -> cands.add(button("첨부 $i", 1800, 40 + i * 120)) }
        cands.add(input("안녕"))
        cands.add(sendButton())

        val sorted = UiReadPolicy.sortAndLimit(cands, 24, w, h)
        assertEquals(24, sorted.size)
        // 입력창이 첫 번째, 전송 버튼이 두 번째 — 상한과 무관하게 남는다.
        assertTrue(sorted[0].editable)
        assertEquals("send", UiReadPolicy.actionKind(sorted[1]))
        assertEquals("보내기", UiReadPolicy.displayLabel(sorted[1]))
        // 화면 글자도 포함된다.
        assertTrue(sorted.any { !it.editable && it.text.startsWith("이전 메시지") })
        // 상단 버튼보다 입력창·전송 버튼이 앞선다.
        assertTrue(sorted.indexOfFirst { it.editable } < sorted.indexOfFirst { it.desc == "뒤로" })
    }

    @Test
    fun readingOrderIsTopToBottomLeftToRightWithinSameRank() {
        val b1 = button("B", 100, 20)
        val b2 = button("A", 100, 300)
        val b3 = button("C", 500, 20)
        val sorted = UiReadPolicy.sortAndLimit(listOf(b3, b2, b1), 30, w, h)
        assertEquals(listOf("B", "A", "C"), sorted.map { it.desc })
    }

    @Test
    fun offScreenAndInvisibleAndPasswordAreExcluded() {
        val off = UiReadPolicy.UiCandidate(text = "화면밖", left = 40, top = 2600, right = 300, bottom = 2700)
        val hidden = UiReadPolicy.UiCandidate(text = "숨김", visible = false, left = 40, top = 300, right = 300, bottom = 400)
        val pwd = UiReadPolicy.UiCandidate(text = "1234", password = true, editable = true, left = 40, top = 500, right = 600, bottom = 600)
        val ok = textItem("보이는 글", 800)
        val sorted = UiReadPolicy.sortAndLimit(listOf(off, hidden, pwd, ok), 30, w, h)
        assertEquals(listOf("보이는 글"), sorted.map { it.text })
    }

    @Test
    fun duplicateCenterKeepsHigherRankedElement() {
        // 같은 중심에 일반 버튼과 '보내기' 버튼이 겹칠 때 우선순위가 높은 보내기 버튼이 남는다.
        val other = UiReadPolicy.UiCandidate(desc = "사진", clickableSelf = true, left = 100, top = 400, right = 500, bottom = 500)
        val send = UiReadPolicy.UiCandidate(desc = "보내기", clickableSelf = true, left = 100, top = 400, right = 500, bottom = 500)
        val sorted = UiReadPolicy.sortAndLimit(listOf(other, send), 30, w, h)
        assertEquals(1, sorted.size)
        assertEquals("보내기", sorted[0].desc)
    }

    @Test
    fun sendSubmitActionClassification() {
        assertTrue(UiReadPolicy.sendScore("보내기") > 0)
        assertTrue(UiReadPolicy.sendScore("Send message") > 0)
        assertTrue(UiReadPolicy.sendScore("메시지 보내기") > 0)
        assertEquals(0, UiReadPolicy.sendScore("보낸 메시지함"))
        assertEquals("send", UiReadPolicy.actionKind(UiReadPolicy.UiCandidate(desc = "보내기", clickableSelf = true)))
        assertEquals("send", UiReadPolicy.actionKind(UiReadPolicy.UiCandidate(desc = "Send", clickableSelf = true)))
        assertEquals("submit", UiReadPolicy.actionKind(UiReadPolicy.UiCandidate(text = "검색", clickableSelf = true)))
        assertEquals("submit", UiReadPolicy.actionKind(UiReadPolicy.UiCandidate(desc = "Search", clickableSelf = true)))
        assertEquals("", UiReadPolicy.actionKind(UiReadPolicy.UiCandidate(text = "안녕하세요", clickableSelf = true)))
        // 긴 대화 본문이 '검색'을 포함해도 액션 라벨로 보지 않는다.
        assertEquals("", UiReadPolicy.actionKind(UiReadPolicy.UiCandidate(text = "어제 검색해 본 결과는 이랬어요 정말 길게 말해요", clickableSelf = false)))
    }

    @Test
    fun actionButtonsOnlyClickableNonEditableOnScreen() {
        val send = sendButton()
        val disabledSend = UiReadPolicy.UiCandidate(desc = "보내기", clickableSelf = true, enabled = false, left = 980, top = 1700, right = 1060, bottom = 1780)
        val notClickable = UiReadPolicy.UiCandidate(desc = "보내기", left = 980, top = 1500, right = 1060, bottom = 1580)
        val editable = UiReadPolicy.UiCandidate(text = "보내기", editable = true, clickableSelf = true, left = 120, top = 1980, right = 800, bottom = 2080)
        val search = UiReadPolicy.UiCandidate(desc = "검색", clickableSelf = true, left = 960, top = 300, right = 1060, bottom = 400)

        val all = UiReadPolicy.actionButtons(listOf(send, disabledSend, notClickable, editable, search), w, h)
        assertEquals(2, all.size)
        assertEquals("send", UiReadPolicy.actionKind(all[0]))

        val sends = UiReadPolicy.actionButtons(listOf(send, search), w, h, "send")
        assertEquals(1, sends.size)
        assertEquals("보내기", UiReadPolicy.displayLabel(sends[0]))

        val submits = UiReadPolicy.actionButtons(listOf(send, search), w, h, "submit")
        assertEquals(1, submits.size)
        assertEquals("검색", UiReadPolicy.displayLabel(submits[0]))
    }

    @Test
    fun verifyFieldTextCases() {
        assertEquals(UiReadPolicy.FieldVerify.MATCH, UiReadPolicy.verifyFieldText("안녕", "안녕"))
        assertEquals(UiReadPolicy.FieldVerify.MATCH, UiReadPolicy.verifyFieldText("  안녕  ", "안녕"))
        assertEquals(UiReadPolicy.FieldVerify.CONTAINS, UiReadPolicy.verifyFieldText("안녕 친구야", "안녕"))
        assertEquals(UiReadPolicy.FieldVerify.MISMATCH, UiReadPolicy.verifyFieldText("다른 글자", "안녕"))
        assertEquals(UiReadPolicy.FieldVerify.EMPTY, UiReadPolicy.verifyFieldText("", "안녕"))
        assertEquals(UiReadPolicy.FieldVerify.UNAVAILABLE, UiReadPolicy.verifyFieldText(null, "안녕"))
        assertEquals(true, UiReadPolicy.isFieldCleared(""))
        assertEquals(true, UiReadPolicy.isFieldCleared("   "))
        assertEquals(false, UiReadPolicy.isFieldCleared("안녕"))
        assertEquals(null, UiReadPolicy.isFieldCleared(null))
    }

    @Test
    fun inputOnlyPlanNeverClaimsSent() {
        val plan = UiReadPolicy.planInputText(
            submit = false,
            requested = "안녕",
            fieldText = "안녕",
            hasActionButton = true
        )
        assertTrue(plan.ok)
        assertEquals("ok", plan.status)
        assertTrue(plan.textEntered)
        assertTrue(plan.textVerified)
        assertFalse(plan.sent)
        assertFalse(plan.submitted)
        assertFalse(plan.completedAction)
        assertTrue(plan.notDoneYet)
        assertEquals("send", plan.remainingStep)
        assertTrue(plan.message.contains("아직 보내지 않았어요"))
        assertTrue(plan.nextStepHint.contains("NOT sent"))
        assertTrue(plan.nextStepHint.contains("action_buttons"))
        assertTrue(plan.nextStepHint.contains("Do NOT say it was sent"))
    }

    @Test
    fun inputOnlyPlanWarnsWhenNoActionButtonFound() {
        val plan = UiReadPolicy.planInputText(
            submit = false,
            requested = "안녕",
            fieldText = "안녕",
            hasActionButton = false
        )
        assertTrue(plan.nextStepHint.contains("No send/submit button was found"))
        assertTrue(plan.notDoneYet)
    }

    @Test
    fun submitPlanCompletedOnlyWhenFieldCleared() {
        val done = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "전송 버튼 클릭: 보내기",
            fieldCleared = true
        )
        assertTrue(done.sent)
        assertTrue(done.submitted)
        assertTrue(done.completedAction)
        assertFalse(done.notDoneYet)
        assertEquals("", done.remainingStep)
        assertTrue(done.nextStepHint.contains("verify"))
        assertTrue(done.message.contains("입력창이 비었어요"))

        val stuck = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "ACTION_IME_ENTER",
            fieldCleared = false
        )
        assertFalse(stuck.sent)
        assertFalse(stuck.submitted)
        assertFalse(stuck.completedAction)
        assertTrue(stuck.notDoneYet)
        assertEquals(false, stuck.fieldCleared)
        assertTrue(stuck.message.contains("아직 전송되지 않았어요"))
        assertTrue(stuck.nextStepHint.contains("NOT sent"))

        val noButton = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "",
            fieldCleared = null
        )
        assertFalse(noButton.sent)
        assertFalse(noButton.completedAction)
        assertTrue(noButton.notDoneYet)
        assertTrue(noButton.message.contains("버튼을 찾지 못했어요"))
    }

    @Test
    fun mismatchFieldTextIsNotVerified() {
        val plan = UiReadPolicy.planInputText(
            submit = false,
            requested = "안녕",
            fieldText = "다른 글자",
            hasActionButton = true
        )
        assertFalse(plan.textVerified)
        assertEquals("mismatch", plan.verification)
        assertTrue(plan.message.contains("달라요"))
        assertFalse(plan.completedAction)
    }
}
