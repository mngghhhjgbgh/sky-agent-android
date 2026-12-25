package com.skyagent.app.tools

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 66): PostActionVerification — 도구별 사후 완료 검증 정책 테스트.
 */
class PostActionVerificationTest {

    private fun el(
        text: String = "",
        desc: String = "",
        resId: String = "",
        zone: String = "body",
        checked: Boolean = false,
        selected: Boolean = false,
        focused: Boolean = false,
        editable: Boolean = false
    ) = PostActionVerification.Element(
        text = text, desc = desc, resId = resId, zone = zone,
        checked = checked, selected = selected, focused = focused, editable = editable
    )

    private fun snap(
        pkg: String = "com.instagram.android",
        app: String = "Instagram",
        elements: List<PostActionVerification.Element> = listOf(el("홈"), el("메시지")),
        focused: String = ""
    ) = PostActionVerification.Snapshot(
        foregroundPackage = pkg, foregroundApp = app, elements = elements,
        focusedInputText = focused, capturedAtMs = 1_000L
    )

    // ------------------------------------------------------------ open_app

    @Test
    fun openAppVerifiedOnlyWhenForegroundSwitched() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "open_app",
                before = snap(pkg = "com.android.launcher", app = "Launcher"),
                after = snap(pkg = "com.instagram.android", app = "Instagram"),
                openAppPackage = "com.instagram.android",
                openAppName = "인스타그램"
            )
        )
        assertEquals(PostActionVerification.VERIFIED, v.result)
        assertEquals("open_app", v.action)
        assertTrue(v.evidence.any { it.contains("com.instagram.android") })
        assertEquals("", v.warning)

        val notSwitched = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "open_app",
                before = snap(pkg = "com.android.launcher", app = "Launcher"),
                after = snap(pkg = "com.android.launcher", app = "Launcher"),
                openAppPackage = "com.instagram.android",
                openAppName = "인스타그램"
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, notSwitched.result)
        assertTrue(notSwitched.failedChecks.contains("foreground_not_switched"))
        assertTrue(notSwitched.warning.contains("WARNING: verification.result=unverified"))
    }

    @Test
    fun openAppLabelFallbackAndUnreadableForeground() {
        val byLabel = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "open_app",
                after = snap(pkg = "com.instagram.android", app = "Instagram"),
                openAppPackage = "",
                openAppName = "Instagram"
            )
        )
        assertEquals(PostActionVerification.VERIFIED, byLabel.result)

        val unreadable = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "open_app",
                after = PostActionVerification.Snapshot(),
                openAppPackage = "com.instagram.android"
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, unreadable.result)
        assertTrue(unreadable.failedChecks.contains("foreground_unreadable"))
    }

    // ------------------------------------------------------------ tap

    @Test
    fun tapWithUiChangeIsVerified() {
        val after = snap(elements = listOf(el("홈"), el("메시지"), el("새 메시지")))
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap_id",
                before = snap(),
                after = after,
                targetMatch = ActionVerificationReport.EXACT,
                tappedLabel = "메시지",
                tappedFound = true
            )
        )
        assertEquals(PostActionVerification.VERIFIED, v.result)
        assertTrue(v.evidence.any { it == "ui_elements_changed" })
        assertTrue(v.evidence.any { it == "target_match=EXACT" })
    }

    @Test
    fun tapUnchangedIsUnverifiedWithWarning() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                before = snap(),
                after = snap(),
                targetMatch = ActionVerificationReport.UNVERIFIED,
                tappedLabel = "메시지",
                tappedFound = true
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, v.result)
        assertTrue(v.failedChecks.contains("no_visible_change"))
        assertTrue(v.warning.contains("WARNING: verification.result=unverified"))
        assertTrue(v.nextStepHint.contains("No visible UI change"))
    }

    @Test
    fun tapTextMismatchFails() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap_text",
                before = snap(),
                after = snap(),
                targetMatch = ActionVerificationReport.MISMATCH,
                tappedLabel = "삭제",
                tappedFound = true,
                requestedText = "보내기"
            )
        )
        assertEquals(PostActionVerification.FAILED, v.result)
        assertTrue(v.failedChecks.contains("target_mismatch"))
        assertTrue(v.warning.contains("MISMATCH"))
    }

    @Test
    fun toggleFlipAloneCountsAsVerifiedChange() {
        // 화면 글자·구조는 그대로지만 스위치 checked 만 false → true 로 바뀐 경우
        val before = snap(elements = listOf(el("알림"), el("", resId = "switch_notify", checked = false)))
        val after = snap(elements = listOf(el("알림"), el("", resId = "switch_notify", checked = true)))
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap_id",
                before = before,
                after = after,
                tappedFound = true,
                tappedResId = "switch_notify"
            )
        )
        assertEquals(PostActionVerification.VERIFIED, v.result)
        assertTrue(v.toggleChanged)
        assertTrue(v.evidence.any { it.startsWith("toggle_changed:") })
    }

    @Test
    fun tapFallsBackToFingerprintWhenSnapshotsMissing() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap_text",
                before = null,
                after = snap(),
                targetMatch = ActionVerificationReport.EXACT,
                uiFingerprintChanged = true,
                screenChanged = false
            )
        )
        assertEquals(PostActionVerification.VERIFIED, v.result)
        assertTrue(v.evidence.contains("ui_fingerprint_changed=true"))
    }

    // ------------------------------------------------------------ input_text / send

    @Test
    fun inputTextChecksFieldReflection() {
        val ok = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                textVerified = true,
                status = ToolStatus.TYPED_NOT_SENT,
                submit = false
            )
        )
        assertEquals(PostActionVerification.VERIFIED, ok.result)
        assertTrue(ok.evidence.contains("field_text_reflected"))

        val mismatch = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "input_text", textVerified = false)
        )
        assertEquals(PostActionVerification.FAILED, mismatch.result)

        val unreadable = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "input_text", textVerified = null)
        )
        assertEquals(PostActionVerification.UNVERIFIED, unreadable.result)
    }

    @Test
    fun submitVerifiedOnlyWithSentVerified() {
        val ok = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                submit = true,
                status = ToolStatus.OK,
                textVerified = true,
                sentVerified = true,
                sendChecked = true,
                fieldCleared = true
            )
        )
        assertEquals(PostActionVerification.VERIFIED, ok.result)
        assertEquals("send", ok.action)
        assertTrue(ok.evidence.contains("sent_verified=true"))

        // 전송 버튼만 눌리고 입력창에 글이 남은 경우 → unverified
        val notCleared = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                submit = true,
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                textVerified = true,
                sentVerified = false,
                sendChecked = true,
                fieldCleared = false,
                failedChecks = listOf("field_not_cleared", "no_screen_or_content_change")
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, notCleared.result)
        assertEquals("send", notCleared.action)
        assertTrue(notCleared.failedChecks.contains("field_not_cleared"))
        assertTrue(notCleared.warning.contains("sent_verified=false"))
    }

    @Test
    fun sendFailureWithErrorShownIsFailed() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                submit = true,
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                sentVerified = false,
                sendChecked = true,
                fieldCleared = false,
                errorShown = true,
                failedChecks = listOf("error_shown")
            )
        )
        assertEquals(PostActionVerification.FAILED, v.result)
        assertEquals("send", v.action)
    }

    @Test
    fun tapOnSendButtonUsesSendVerification() {
        val verified = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap_text",
                status = ToolStatus.OK,
                sendChecked = true,
                sentVerified = true,
                fieldCleared = true,
                before = snap(),
                after = snap()
            )
        )
        assertEquals(PostActionVerification.VERIFIED, verified.result)
        assertEquals("send", verified.action)

        val uncertain = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                sendChecked = true,
                sentVerified = false,
                fieldCleared = false,
                failedChecks = listOf("field_not_cleared")
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, uncertain.result)
        assertEquals("send", uncertain.action)
    }

    // ------------------------------------------------------------ scroll / back / home / wait

    @Test
    fun scrollVerifiedOnlyWhenContentMoves() {
        val moved = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "scroll",
                before = snap(elements = listOf(el("게시물 1"), el("게시물 2"))),
                after = snap(elements = listOf(el("게시물 3"), el("게시물 4"))),
                scrollDirection = "down"
            )
        )
        assertEquals(PostActionVerification.VERIFIED, moved.result)
        assertTrue(moved.evidence.contains("view_moved"))

        val stuck = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "scroll",
                before = snap(elements = listOf(el("게시물 1"))),
                after = snap(elements = listOf(el("게시물 1"))),
                scrollDirection = "down",
                sameDirectionUnchangedStreak = 1
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, stuck.result)
        assertTrue(stuck.warning.contains("did not move"))

        // 같은 방향으로 두 번 연속 무변화 → 목록 끝 안내
        val edge = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "scroll",
                before = snap(elements = listOf(el("게시물 1"))),
                after = snap(elements = listOf(el("게시물 1"))),
                scrollDirection = "down",
                sameDirectionUnchangedStreak = 2
            )
        )
        assertTrue(edge.nextStepHint.contains("end of the list"))
    }

    @Test
    fun backAndHomeVerification() {
        val backMoved = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "press_back",
                before = snap(elements = listOf(el("메시지"))),
                after = snap(elements = listOf(el("홈")))
            )
        )
        assertEquals(PostActionVerification.VERIFIED, backMoved.result)

        val backStuck = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "press_back", before = snap(), after = snap())
        )
        assertEquals(PostActionVerification.UNVERIFIED, backStuck.result)

        val home = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "press_home",
                before = snap(pkg = "com.instagram.android", app = "Instagram"),
                after = snap(pkg = "com.sec.android.app.launcher", app = "One UI Home", elements = listOf(el("앱"))),
                homeLaunchers = setOf("com.sec.android.app.launcher")
            )
        )
        assertEquals(PostActionVerification.VERIFIED, home.result)
        assertTrue(home.evidence.any { it.startsWith("home_launcher=") })

        val homeNot = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "press_home",
                before = snap(pkg = "com.instagram.android", app = "Instagram"),
                after = snap(pkg = "com.instagram.android", app = "Instagram"),
                homeLaunchers = setOf("com.sec.android.app.launcher")
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, homeNot.result)
    }

    @Test
    fun waitForTextAndNotApplicableTools() {
        val found = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "wait_for_text", found = true)
        )
        assertEquals(PostActionVerification.VERIFIED, found.result)

        val missing = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "wait_for_text", found = false)
        )
        assertEquals(PostActionVerification.FAILED, missing.result)

        val readOnly = PostActionVerification.evaluate(PostActionVerification.Inputs(tool = "get_screen_elements"))
        assertEquals(PostActionVerification.NOT_APPLICABLE, readOnly.result)
        assertFalse(readOnly.applicable)

        val drawing = PostActionVerification.evaluate(PostActionVerification.Inputs(tool = "draw_path"))
        assertEquals(PostActionVerification.NOT_APPLICABLE, drawing.result)
    }

    @Test
    fun failedToolExecutionIsFailedNotApplicableCheck() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "tap", ok = false, status = ToolStatus.ERROR, executedNow = false)
        )
        assertEquals(PostActionVerification.FAILED, v.result)
        assertTrue(v.failedChecks.contains("not_executed"))
        assertTrue(v.applicable)
    }

    @Test
    fun diffDetectsFocusForegroundAndSelection() {
        val unknown = PostActionVerification.diff(null, snap())
        assertFalse(unknown.known)

        val focus = PostActionVerification.diff(
            snap(focused = ""),
            snap(focused = "안녕")
        )
        assertTrue(focus.known)
        assertTrue(focus.focusedInputChanged)
        assertTrue(focus.anyChange)

        val fg = PostActionVerification.diff(
            snap(pkg = "com.kakao.talk", app = "KakaoTalk"),
            snap(pkg = "com.instagram.android", app = "Instagram")
        )
        assertTrue(fg.foregroundChanged)

        val selected = PostActionVerification.diff(
            snap(elements = listOf(el("탭1", selected = false))),
            snap(elements = listOf(el("탭1", selected = true)))
        )
        assertTrue(selected.selectedChanged)
        assertTrue(selected.anyChange)
    }

    @Test
    fun snapshotMapperReadsUiElementsJson() {
        val arr = JSONArray()
            .put(
                JSONObject()
                    .put("text", "메시지")
                    .put("res_id", "btn_dm")
                    .put("zone", "top_bar")
                    .put("rect", JSONArray().put(700).put(50).put(800).put(100))
                    .put("center", JSONArray().put(750).put(75))
            )
            .put(
                JSONObject()
                    .put("text", "안녕")
                    .put("editable", true)
                    .put("focused", true)
                    .put("checked", true)
            )
        val snap = VerificationSnapshots.fromUiElements(arr, "com.instagram.android", "Instagram")
        assertEquals("com.instagram.android", snap.foregroundPackage)
        assertEquals(2, snap.elements.size)
        assertEquals("btn_dm", snap.elements[0].resId)
        assertEquals(listOf(700, 50, 800, 100), snap.elements[0].rect)
        assertTrue(snap.elements[1].checked)
        assertTrue(snap.elements[1].focused)
        assertEquals("안녕", snap.focusedInputText)
    }

    // ------------------------------------------------------------ code 66.1: stateDescription·오류 토스트·검색 분기

    @Test
    fun stateDescriptionChangeCountsAsToggleEvidence() {
        // Compose·Flutter 등 checked 가 그대로이고 stateDescription 만 OFF→ON 으로 바뀐 경우
        val before = snap(
            elements = listOf(el("알림"), PostActionVerification.Element(text = "", desc = "알림 스위치", state = "OFF"))
        )
        val after = snap(
            elements = listOf(el("알림"), PostActionVerification.Element(text = "", desc = "알림 스위치", state = "ON"))
        )
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap_id", before = before, after = after, tappedFound = true, tappedResId = "sw"
            )
        )
        assertEquals(PostActionVerification.VERIFIED, v.result)
        assertTrue(v.evidence.any { it.startsWith("state_desc_changed:") })
        assertTrue(v.toggleChanged)
    }

    @Test
    fun errorToastWithNoChangeFailsTap() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                before = snap(),
                after = snap(),
                tappedFound = true,
                errorToastTexts = listOf("Toast:전송 실패 — 다시 시도하세요")
            )
        )
        assertEquals(PostActionVerification.FAILED, v.result)
        assertTrue(v.failedChecks.contains("error_shown"))
        assertEquals("ERROR_SHOWN", v.reasonCode)
        assertFalse(v.claimAllowed)
        assertEquals("CHECK_TARGET_OR_TRY_ALTERNATIVE", PostActionVerification.recoveryAction(v))
    }

    @Test
    fun errorToastFailsEvenWhenSomeUiChanged() {
        // v1.2.9-test (code 66.2): 오류 토스트가 떴으면 화면 변화가 있어도 failed (거짓 통과 방지)
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap_id",
                before = snap(elements = listOf(el("홈"))),
                after = snap(elements = listOf(el("홈"), el("안내"))),
                tappedFound = true,
                errorToastTexts = listOf("Toast:다시 시도하세요")
            )
        )
        assertEquals(PostActionVerification.FAILED, v.result)
        assertTrue(v.evidence.contains("error_event_seen"))
        assertTrue(v.failedChecks.contains("error_shown"))
        assertFalse(v.claimAllowed)
    }

    @Test
    fun screenChangedAloneDoesNotVerifyWhenSnapshotsMissing() {
        // v1.2.9-test (code 66.2): 시계·커서로 인한 1 FPS 프레임 변화만으로는 verified 금지
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                before = null,
                after = null,
                tappedFound = true,
                screenChanged = true
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, v.result)
        assertTrue(v.failedChecks.contains("snapshot_unreadable"))
        assertTrue(v.nextStepHint.contains("could not be read"))
    }

    @Test
    fun timerTextChangeIsNotAVisibleChange() {
        val before = snap(elements = listOf(el("남은 시간 01:23"), el("시작")))
        val after = snap(elements = listOf(el("남은 시간 01:24"), el("시작")))
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "tap", before = before, after = after, tappedFound = true)
        )
        assertEquals(PostActionVerification.UNVERIFIED, v.result)
        assertTrue(v.failedChecks.contains("no_visible_change"))
    }

    @Test
    fun pickerTimeOnlyOrEditableTimeChangeIsStillAVisibleChange() {
        // v1.2.9-test (code 66.3): 시간만 있는 피커(07:00→07:30)와 편집 가능한 시간 입력은 진짜 변화다
        val picker = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                before = snap(elements = listOf(el("07:00"))),
                after = snap(elements = listOf(el("07:30"))),
                tappedFound = true
            )
        )
        assertEquals(PostActionVerification.VERIFIED, picker.result)

        val editable = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                before = snap(elements = listOf(el("07:00", editable = true))),
                after = snap(elements = listOf(el("07:30", editable = true))),
                tappedFound = true
            )
        )
        assertEquals(PostActionVerification.VERIFIED, editable.result)
    }

    @Test
    fun fingerprintFallbackBlockedWhenAfterSnapshotHasNoElements() {
        // v1.2.9-test (code 66.3): after 요소가 비어 해시가 뒤집힌 경우엔 폴백 금지
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                before = null,
                after = PostActionVerification.Snapshot(foregroundPackage = "com.instagram.android"),
                tappedFound = true,
                uiFingerprintChanged = true
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, v.result)
        assertTrue(v.failedChecks.contains("snapshot_unreadable"))
    }

    @Test
    fun shouldRecheckOnlyForTransientUnverified() {
        val transient = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap", before = snap(), after = snap(), tappedFound = true
            )
        )
        assertTrue(PostActionVerification.shouldRecheck(transient))

        val failed = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap", before = snap(), after = snap(), tappedFound = true,
                errorToastTexts = listOf("Toast:실패")
            )
        )
        assertFalse(PostActionVerification.shouldRecheck(failed))

        val edge = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "scroll", before = snap(elements = listOf(el("1"))), after = snap(elements = listOf(el("1"))),
                scrollDirection = "down", sameDirectionUnchangedStreak = 2
            )
        )
        assertFalse(PostActionVerification.shouldRecheck(edge))

        val verified = PostActionVerification.evaluate(
            PostActionVerification.Inputs(tool = "open_app", after = snap(pkg = "com.instagram.android", app = "Instagram"), openAppPackage = "com.instagram.android")
        )
        assertFalse(PostActionVerification.shouldRecheck(verified))
    }

    @Test
    fun searchSubmitWithQueryKeptIsVerified() {
        val search = PostActionVerification.evaluate(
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
                searchContext = true
            )
        )
        assertEquals(PostActionVerification.VERIFIED, search.result)
        assertEquals("search", search.action)
        assertTrue(search.evidence.contains("search_query_kept_in_field"))
        assertTrue(search.claimAllowed)

        val message = PostActionVerification.evaluate(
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
                searchContext = false
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, message.result)
        assertEquals("RECHECK_OR_RETRY_SEND", PostActionVerification.recoveryAction(message))
    }

    @Test
    fun errorToastCountsAsSendError() {
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "input_text",
                submit = true,
                ok = false,
                status = ToolStatus.SEND_UNCERTAIN,
                sentVerified = false,
                sendChecked = true,
                fieldCleared = false,
                errorToastTexts = listOf("Toast:메시지 전송 실패")
            )
        )
        assertEquals(PostActionVerification.FAILED, v.result)
        assertEquals("send", v.action)
    }

    @Test
    fun recoveryActionMapping() {
        assertEquals("WAIT_AND_RECHECK_APP", PostActionVerification.recoveryAction(PostActionVerification.Verdict(PostActionVerification.UNVERIFIED, "open_app")))
        assertEquals("TRY_OTHER_DIRECTION_OR_REPORT_END", PostActionVerification.recoveryAction(PostActionVerification.Verdict(PostActionVerification.UNVERIFIED, "scroll")))
        assertEquals("RECHECK_SCREEN", PostActionVerification.recoveryAction(PostActionVerification.Verdict(PostActionVerification.UNVERIFIED, "press_back")))
        assertEquals("RECHECK_FIELD_OR_TAP_FIELD", PostActionVerification.recoveryAction(PostActionVerification.Verdict(PostActionVerification.UNVERIFIED, "input_text")))
        assertEquals("", PostActionVerification.recoveryAction(PostActionVerification.Verdict(PostActionVerification.VERIFIED, "tap")))
        assertEquals("", PostActionVerification.recoveryAction(PostActionVerification.Verdict(PostActionVerification.NOT_APPLICABLE, "wait")))
    }

    // ------------------------------------------------------------ v1.2.9-test (code 67): focus_changed 델타

    @Test
    fun focusOnlyChangeCountsAsVerifiedTapAndCarriesFocusEvidence() {
        val before = snap(elements = listOf(el("검색"), el("", resId = "search_input", editable = true, focused = false)))
        val after = snap(elements = listOf(el("검색"), el("", resId = "search_input", editable = true, focused = true)))
        val d = PostActionVerification.diff(before, after)
        assertTrue(d.known)
        assertTrue(d.focusChanged)
        assertTrue(d.elementsChanged.not())
        assertTrue(d.anyChange)
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap",
                ok = true,
                before = before,
                after = after,
                screenChanged = false,
                uiFingerprintChanged = null,
                tappedFound = true,
                tappedLabel = "검색창",
                tappedResId = "search_input"
            )
        )
        assertEquals(PostActionVerification.VERIFIED, v.result)
        assertTrue(v.evidence.any { it == "focus_changed" })
    }

    @Test
    fun sameFocusedFieldStaysUnverifiedWhenNothingElseChanged() {
        val before = snap(elements = listOf(el("검색"), el("", resId = "search_input", editable = true, focused = true)))
        val after = snap(elements = listOf(el("검색"), el("", resId = "search_input", editable = true, focused = true)))
        val d = PostActionVerification.diff(before, after)
        assertTrue(d.known)
        assertTrue(d.focusChanged.not())
        assertTrue(d.anyChange.not())
        val v = PostActionVerification.evaluate(
            PostActionVerification.Inputs(
                tool = "tap", ok = true, before = before, after = after,
                screenChanged = false, tappedFound = true, tappedLabel = "검색창", tappedResId = "search_input"
            )
        )
        assertEquals(PostActionVerification.UNVERIFIED, v.result)
    }
}
