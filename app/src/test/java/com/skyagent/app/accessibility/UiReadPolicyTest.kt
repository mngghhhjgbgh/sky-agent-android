package com.skyagent.app.accessibility

import com.skyagent.app.tools.SendVerificationPolicy
import com.skyagent.app.tools.ToolStatus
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
        assertEquals(ToolStatus.TYPED_NOT_SENT, plan.status)
        assertTrue(plan.textEntered)
        assertTrue(plan.textVerified)
        assertFalse(plan.sent)
        assertFalse(plan.sentVerified)
        assertFalse(plan.submitted)
        assertFalse(plan.completedAction)
        assertTrue(plan.notDoneYet)
        assertEquals("send", plan.remainingStep)
        assertTrue(plan.message.contains("아직 보내지 않았어요"))
        assertTrue(plan.nextStepHint.contains("NOT sent"))
        assertTrue(plan.nextStepHint.contains("action_buttons"))
        assertTrue(plan.nextStepHint.contains("Do NOT say it was sent"))
        assertTrue(plan.nextActionHint.isNotEmpty())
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
    fun submitPlanCompletedOnlyWhenTripleCheckVerified() {
        val done = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "전송 버튼 클릭: 보내기",
            fieldCleared = true,
            evidence = SendVerificationPolicy.Evidence(
                fieldCleared = true,
                screenChanged = true,
                contentChanged = true,
                sendButtonStateChanged = true,
                errorShown = false
            )
        )
        assertTrue(done.sent)
        assertTrue(done.sentVerified)
        assertEquals(ToolStatus.OK, done.status)
        assertTrue(done.submitted)
        assertTrue(done.completedAction)
        assertFalse(done.notDoneYet)
        assertEquals("", done.remainingStep)
        assertTrue(done.nextStepHint.contains("verified"))
        assertTrue(done.message.contains("입력창이 비었어요"))

        // 눌렀는데 입력창이 안 비었음 → send_uncertain
        val stuck = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "ACTION_IME_ENTER",
            fieldCleared = false,
            evidence = SendVerificationPolicy.Evidence(
                fieldCleared = false, screenChanged = false, contentChanged = false, errorShown = false
            )
        )
        assertEquals(ToolStatus.SEND_UNCERTAIN, stuck.status)
        assertFalse(stuck.sent)
        assertFalse(stuck.sentVerified)
        assertFalse(stuck.submitted)
        assertFalse(stuck.completedAction)
        assertTrue(stuck.notDoneYet)
        assertEquals(false, stuck.fieldCleared)
        assertTrue(stuck.failedChecks.contains("field_not_cleared"))
        assertTrue(stuck.message.contains("아직 확인되지 않았어요"))
        assertTrue(stuck.message.contains("전송 버튼을 한 번 더"))
        assertTrue(stuck.nextStepHint.contains("NOT verified"))
        assertTrue(stuck.nextStepHint.contains("sent=false"))

        // v1.2.9-test (code 68.4): 입력창만 비고 등반 변화가 없으면 성공 단정 금지(미확인·재전송 금지) — R2-01.
        val clearedOnly = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "전송 버튼 클릭: 보내기",
            fieldCleared = true,
            evidence = SendVerificationPolicy.Evidence(
                fieldCleared = true, screenChanged = false, contentChanged = false, errorShown = false
            )
        )
        assertFalse(clearedOnly.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, clearedOnly.status)
        assertTrue(clearedOnly.failedChecks.contains("no_screen_or_content_change"))

        // 입력창이 비고 말풍선/화면 변화가 동반되면 verified(정상 전송)
        val clearedWithChange = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "전송 버튼 클릭: 보내기",
            fieldCleared = true,
            evidence = SendVerificationPolicy.Evidence(
                fieldCleared = true, screenChanged = true, contentChanged = true, errorShown = false
            )
        )
        assertTrue(clearedWithChange.sentVerified)
        assertEquals(ToolStatus.OK, clearedWithChange.status)

        // 입력창을 다시 읽지 못하고 보낸 글도 안 보임 → 미확인. 이때는 재전송을 유도하지 않는다.
        val unreadable = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "전송 버튼 클릭: 보내기",
            fieldCleared = null,
            evidence = SendVerificationPolicy.Evidence(
                fieldCleared = null, screenChanged = true, contentChanged = true, errorShown = false
            )
        )
        assertFalse(unreadable.sentVerified)
        assertEquals(ToolStatus.SEND_UNCERTAIN, unreadable.status)
        assertTrue(unreadable.failedChecks.contains("field_unreadable"))
        assertTrue(unreadable.message.contains("재입력·재전송하지 말고"))
        assertTrue(unreadable.nextStepHint.contains("do NOT type or send the same message again"))

        // 오류 토스트가 뜸 → send_uncertain
        val errored = UiReadPolicy.planInputText(
            submit = true,
            requested = "안녕",
            fieldText = "안녕",
            submitMethod = "전송 버튼 클릭: 보내기",
            fieldCleared = true,
            evidence = SendVerificationPolicy.Evidence(
                fieldCleared = true, contentChanged = true, errorShown = true
            )
        )
        assertFalse(errored.sentVerified)
        assertTrue(errored.failedChecks.contains("error_shown"))

        // 전송 버튼을 못 찾아 아무것도 누르지 못함 → typed_not_sent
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
        assertEquals(ToolStatus.TYPED_NOT_SENT, noButton.status)
        assertTrue(noButton.message.contains("버튼을 찾지 못했어요"))
    }

    @Test
    fun unlabeledIconButtonsAreIncludedByResIdAndIconHint() {
        val sendIcon = UiReadPolicy.UiCandidate(
            viewId = "row_thread_composer_button_send", clickableSelf = true,
            left = 960, top = 1980, right = 1060, bottom = 2080
        )
        assertTrue(UiReadPolicy.shouldInclude(sendIcon, w, h))
        assertEquals(1, UiReadPolicy.rank(sendIcon))
        assertEquals("send", UiReadPolicy.actionKind(sendIcon))
        assertEquals("send", UiReadPolicy.iconHint(sendIcon))
        assertEquals("send", UiReadPolicy.displayLabel(sendIcon))
        assertTrue(UiReadPolicy.isSendSuspect(sendIcon))
        assertTrue(UiReadPolicy.sendScore(sendIcon) > 0)

        val backIcon = UiReadPolicy.UiCandidate(
            viewId = "navigate_up_back", clickableSelf = true,
            left = 20, top = 80, right = 120, bottom = 180
        )
        assertTrue(UiReadPolicy.shouldInclude(backIcon, w, h))
        assertEquals(2, UiReadPolicy.rank(backIcon))
        assertEquals("back", UiReadPolicy.iconHint(backIcon))

        // res_id 토큰 기반 판정
        assertEquals("send", UiReadPolicy.idActionKind("row_thread_composer_button_send"))
        assertEquals("send", UiReadPolicy.idActionKind("comment_post_button"))
        assertEquals("submit", UiReadPolicy.idActionKind("toolbar_search"))
        assertEquals("", UiReadPolicy.idActionKind("avatar_image"))
        assertEquals("more", UiReadPolicy.iconHint("menu_more"))
        assertEquals("like", UiReadPolicy.iconHint("favorite_heart"))
        assertEquals("search", UiReadPolicy.iconHint("main_search"))
    }

    @Test
    fun unlabeledHugeContainerIsExcludedButCheckableSwitchIsIncluded() {
        val huge = UiReadPolicy.UiCandidate(
            clickableSelf = true, left = 0, top = 0, right = w, bottom = h
        )
        assertFalse(UiReadPolicy.shouldInclude(huge, w, h))

        val toggle = UiReadPolicy.UiCandidate(
            viewId = "settings_wifi_switch", checkable = true, checked = true, neighborLabel = "Wi‑Fi",
            left = 800, top = 400, right = 900, bottom = 500
        )
        assertTrue(UiReadPolicy.shouldInclude(toggle, w, h))
        assertEquals(2, UiReadPolicy.rank(toggle))
        assertEquals("Wi‑Fi", UiReadPolicy.displayLabel(toggle))

        // 라벨 없는 아주 작은 찌꺼기 노드는 제외
        val tiny = UiReadPolicy.UiCandidate(clickableSelf = true, left = 100, top = 100, right = 103, bottom = 103)
        assertFalse(UiReadPolicy.shouldInclude(tiny, w, h))
    }

    @Test
    fun candidateAtNormalizedPointFindsSendIcon() {
        val tx = UiReadPolicy.UiCandidate(text = "이전 메시지", left = 40, top = 300, right = 640, bottom = 380)
        val send = UiReadPolicy.UiCandidate(
            viewId = "row_thread_composer_button_send", clickableSelf = true,
            left = 960, top = 2160, right = 1060, bottom = 2260
        )
        // send 중심: x=1010/1080*1000≈935, y=2210/2400*1000≈921
        val hit = UiReadPolicy.candidateAtNormalizedPoint(listOf(tx, send), 935, 921, w, h)
        assertEquals("row_thread_composer_button_send", hit?.viewId)
        assertTrue(UiReadPolicy.isSendSuspect(hit!!))
        val miss = UiReadPolicy.candidateAtNormalizedPoint(listOf(tx, send), 500, 500, w, h)
        assertEquals(null, miss)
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

    // ------------------------------------------------------------ v1.2.7-test (code 48)

    @Test
    fun unlabeledClickableViewsAreRank4AndEmptyContainersAreExcluded() {
        assertEquals(0.15f, UiReadPolicy.MAX_UNLABELED_AREA_FRACTION, 0.0001f)
        // 라벨·iconHint 없는 아이콘 버튼은 포함되지만 rank 4(글자 뒤)로 밀린다.
        val iconButton = UiReadPolicy.UiCandidate(
            clickableSelf = true, className = "ImageButton", left = 900, top = 1900, right = 1000, bottom = 2000
        )
        assertTrue(UiReadPolicy.shouldInclude(iconButton, w, h))
        assertEquals(4, UiReadPolicy.rank(iconButton))

        // 큰 무라벨 레이아웃 컨테이너는 제외
        val bigLayout = UiReadPolicy.UiCandidate(
            clickableSelf = true, className = "FrameLayout", left = 0, top = 0, right = w, bottom = h / 2
        )
        assertFalse(UiReadPolicy.shouldInclude(bigLayout, w, h))
        // 자식 3개 이상·클릭 자식이 있는 레이아웃은 제외
        val multi = UiReadPolicy.UiCandidate(
            clickableSelf = true, className = "LinearLayout", childCount = 3, left = 900, top = 600, right = 1000, bottom = 700
        )
        assertFalse(UiReadPolicy.shouldInclude(multi, w, h))
        val withClickChild = UiReadPolicy.UiCandidate(
            clickableSelf = true, className = "FrameLayout", childCount = 1, childClickable = true,
            left = 900, top = 600, right = 1000, bottom = 700
        )
        assertFalse(UiReadPolicy.shouldInclude(withClickChild, w, h))
        // 작은 단일 아이콘 래퍼(≤2% 면적, 비클릭 자식 1~2개)는 실제 버튼이므로 유지
        val wrapper = UiReadPolicy.UiCandidate(
            clickableSelf = true, className = "FrameLayout", childCount = 1, left = 940, top = 1900, right = 1020, bottom = 1980
        )
        assertTrue(UiReadPolicy.shouldInclude(wrapper, w, h))
        assertEquals(4, UiReadPolicy.rank(wrapper))
        // 무라벨 스크롤 컨테이너는 제외
        val scroll = UiReadPolicy.UiCandidate(
            clickableSelf = true, className = "RecyclerView", left = 100, top = 300, right = 900, bottom = 1500
        )
        assertFalse(UiReadPolicy.shouldInclude(scroll, w, h))
        // res_id 단서가 있으면 레이아웃이어도 유지(전송 버튼 컨테이너)
        val idLayout = UiReadPolicy.UiCandidate(
            clickableSelf = true, viewId = "row_thread_composer_button_send", className = "FrameLayout",
            childCount = 1, left = 960, top = 1980, right = 1060, bottom = 2080
        )
        assertTrue(UiReadPolicy.shouldInclude(idLayout, w, h))
        assertEquals(1, UiReadPolicy.rank(idLayout))
    }

    @Test
    fun neighborLabelNeverPollutesSendScoreOrActionKind() {
        val sw = UiReadPolicy.UiCandidate(
            viewId = "settings_wifi_switch", checkable = true, neighborLabel = "보내기",
            left = 800, top = 400, right = 900, bottom = 500
        )
        assertEquals(0, UiReadPolicy.sendScore(sw))
        assertEquals("", UiReadPolicy.actionKind(sw))
        assertEquals("보내기", UiReadPolicy.displayLabel(sw))
        assertTrue(UiReadPolicy.shouldInclude(sw, w, h))
        assertEquals(2, UiReadPolicy.rank(sw))
    }

    @Test
    fun neighborLabelFilterRejectsTimestampsAndStatusWords() {
        assertFalse(UiReadPolicy.isUsefulNeighborLabel("오전 12:41"))
        assertFalse(UiReadPolicy.isUsefulNeighborLabel("12:41"))
        assertFalse(UiReadPolicy.isUsefulNeighborLabel("읽음"))
        assertFalse(UiReadPolicy.isUsefulNeighborLabel("전송됨"))
        assertFalse(UiReadPolicy.isUsefulNeighborLabel("1"))
        assertFalse(UiReadPolicy.isUsefulNeighborLabel("3분"))
        assertFalse(UiReadPolicy.isUsefulNeighborLabel("😀"))
        assertTrue(UiReadPolicy.isUsefulNeighborLabel("Wi‑Fi"))
        assertTrue(UiReadPolicy.isUsefulNeighborLabel("알림"))
    }

    @Test
    fun composerSendAnchorFindsUnlabeledSendButtonBesideDraftField() {
        val edit = UiReadPolicy.UiCandidate(
            text = "안녕", hint = "메시지", editable = true, clickableSelf = true,
            left = 200, top = 1980, right = 800, bottom = 2080
        )
        val mic = UiReadPolicy.UiCandidate(clickableSelf = true, left = 830, top = 1980, right = 900, bottom = 2080)
        val send = UiReadPolicy.UiCandidate(clickableSelf = true, left = 960, top = 1980, right = 1050, bottom = 2080)
        val marked = UiReadPolicy.markComposerSend(listOf(edit, mic, send))
        assertEquals(1, marked.count { it.composerSend })
        assertTrue(marked[2].composerSend) // 입력창 오른쪽 끝의 가장 오른쪽 버튼
        assertEquals("send", UiReadPolicy.actionKind(marked[2]))
        assertEquals(1, UiReadPolicy.rank(marked[2]))
        assertEquals("send", UiReadPolicy.iconHint(marked[2]))
        assertTrue(UiReadPolicy.isSendSuspect(marked[2]))
        assertTrue(UiReadPolicy.shouldInclude(marked[2], w, h))

        // 입력창이 비어 있으면(초안 없음) 절대 전송 버튼으로 표시하지 않는다.
        val emptyEdit = edit.copy(text = "", hint = "메시지")
        val none = UiReadPolicy.markComposerSend(listOf(emptyEdit, mic, send))
        assertTrue(none.none { it.composerSend })
        assertEquals("", UiReadPolicy.actionKind(none[2]))
    }
}
