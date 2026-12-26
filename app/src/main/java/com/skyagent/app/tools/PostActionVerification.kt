package com.skyagent.app.tools

/**
 * v1.2.9-test (code 66): 도구별 사후 완료 검증(Post-Action Verification) — 순수 Kotlin 정책.
 *
 * code 64 의 `ActionVerificationReport`(target_match · ui_fingerprint_changed)를 모든 동작 도구로 넓혀,
 * 각 도구 응답에 구조화된 `verification` 블록을 만든다:
 *   { result: verified | unverified | failed | not_applicable, action, evidence[], failed_checks[], next_step_hint }
 *
 *  - open_app : 실제 포그라운드 패키지/앱이 요청 앱으로 바뀌었는지
 *  - tap / tap_id / tap_text : 대상 일치 여부 + 화면 구조·포그라운드·토글/선택 상태·입력창 변화
 *  - input_text : 포커스 입력창에 글자가 실제로 반영됐는지(text_verified), submit=true 면 전송 3중 검증
 *  - send(tap 으로 전송 버튼을 누른 경우 포함) : sent_verified / 실패 체크
 *  - scroll / swipe : 보이는 항목·구조가 실제로 움직였는지(무변화면 솔직하게 unverified)
 *  - press_back / press_home : 화면 전환 · 런처 패키지 진입 확인
 *  - wait_for_text : 글자가 실제로 나타났는지
 *
 * Android 의존성이 없어 JVM 단위 테스트(PostActionVerificationTest)로 검증한다.
 */
object PostActionVerification {

    const val VERIFIED = "verified"
    const val UNVERIFIED = "unverified"
    const val FAILED = "failed"
    const val NOT_APPLICABLE = "not_applicable"

    /** 모델에게 붙이는 동적 경고( next_step_hint 끝에 한 번만 붙인다 ). (code 67: 반복 질문 유도 문구 순화) */
    const val WARNING_OPEN_UNVERIFIED =
        " WARNING: verification.result=unverified — the app switch is not confirmed yet on the fresh screen. " +
            "Do NOT say it opened yet; check foreground_app, wait and re-check, or call open_app again."
    const val WARNING_SCROLL_UNCHANGED =
        " WARNING: verification.result=unverified — the visible content did not move. Do NOT say you scrolled or found it; " +
            "this may be the end of the list — try another direction silently first; only if the list truly ends, report one line."
    const val WARNING_ACTION_UNVERIFIED =
        " WARNING: verification.result=unverified — the effect is not confirmed yet. " +
            "Do NOT claim completion yet; inspect the latest screen/ui_elements and continue."
    const val WARNING_ACTION_FAILED =
        " WARNING: verification.result=failed — this action did NOT achieve its result. " +
            "Do NOT report success; check the fresh screen and retry with a corrected target or report one line."

    const val WARNING_TARGET_MISMATCH =
        " WARNING: verification.result=failed, target_match=MISMATCH — the element that was actually tapped does not match " +
            "what the user asked for. Do NOT report success. Check the fresh screen: undo it (press_back) or tap the right element."

    const val WARNING_SEND_UNVERIFIED =
        " WARNING: verification.result=unverified, sent_verified=false — the send is NOT confirmed yet. " +
            "Do NOT say it was sent, and do NOT type or send the same message again (it may already have gone out — avoid a duplicate). " +
            "Check the fresh screen/ui_elements: if the sent text is visible in the conversation, report it briefly and stop; " +
            "only if the text is still in the input field, tap Send once more."

    const val HINT_OPEN_UNVERIFIED =
        "The requested app is not confirmed in the foreground yet (verification.result=unverified). Do NOT say it opened yet. " +
            "Check foreground_app/screen: wait and re-check, or call open_app again."
    const val HINT_TAP_UNCHANGED =
        "No visible UI change was observed after this tap (verification.result=unverified). Do NOT claim completion yet. " +
            "Check the fresh screen/ui_elements and continue with the right element if the goal is not reached."
    const val HINT_TAP_MISMATCH =
        "The tapped element does not match what the user asked for (verification.result=failed, target_match=MISMATCH). " +
            "Do NOT report success. Undo it (press_back) or tap the right element."
    const val HINT_TAP_ERROR =
        "An error appeared after this action (verification.result=failed). Do NOT claim success. " +
            "Read the error on the fresh screen, then try a different target or stop."
    const val HINT_TAP_SNAPSHOT_UNREADABLE =
        "The screen after this tap could not be read (verification.result=unverified). Do NOT claim completion yet. " +
            "Call get_screen_elements / wait to check the fresh screen, then continue."
    const val HINT_TEXT_UNVERIFIED =
        "The typed text is not confirmed in the input field (verification.result=unverified). " +
            "Check the focused input on the fresh screen and retype if needed."
    const val HINT_TEXT_FAILED =
        "The field text does not match what was requested (verification.result=failed). Do NOT say it was typed. " +
            "Check the focused input or tap the field again."
    const val HINT_SEND_UNVERIFIED =
        "The send/submit is NOT confirmed yet (verification.result=unverified, sent_verified=false). Do NOT say it was sent. " +
            "Do NOT type or send the same text again — it may already have been sent (a resend would duplicate it). " +
            "Check the latest screen/ui_elements: if the sent text is visible in the conversation, it WAS sent — report it briefly and stop. " +
            "Only if the text is still in the input field, tap the Send/Submit button once more."
    const val HINT_SEND_RESEND_ONCE =
        "The send/submit is NOT verified yet (verification.result=unverified, sent_verified=false) and the text is still in the input field. " +
            "Do NOT say it was sent and do NOT retype it. Tap the Send/Submit button once more (the one from action_buttons)."
    const val HINT_SEND_FAILED =
        "The send/submit FAILED (verification.result=failed). Do NOT say it was sent. " +
            "Report what failed in one short line and what is needed."
    const val HINT_SCROLL_UNCHANGED =
        "The visible content did not move (verification.result=unverified). Do NOT say you scrolled or found something. " +
            "Check the fresh screen and try another direction silently first."
    const val HINT_SCROLL_AT_EDGE =
        "The content still did not move — this is likely the end of the list (verification.result=unverified). " +
            "Do NOT keep scrolling or claim more was found; report one line that there is nothing more in that direction."
    const val HINT_BACK_UNCHANGED =
        "No visible screen change after going back (verification.result=unverified). It may already be the root screen. " +
            "Check the fresh screen before saying anything."
    const val HINT_HOME_UNVERIFIED =
        "The home screen could not be confirmed (verification.result=unverified). " +
            "Check foreground_app/screen before claiming it."
    const val HINT_WAIT_TEXT_FAILED =
        "The text did not appear on screen in time (verification.result=failed). Do NOT say it is there. " +
            "Check the fresh screen or report one line."
    const val HINT_NOT_EXECUTED =
        "This action did NOT run (verification.result=failed). Do NOT claim it is done. " +
            "Check the fresh screen and follow the tool's next_step_hint."

    private val SUPPORTED_TOOLS: Set<String> = setOf(
        "open_app", "tap", "tap_text", "tap_id", "input_text", "send",
        "scroll", "swipe", "press_back", "press_home", "wait_for_text", "execute_actions"
    )

    /** ui_elements 한 항목에서 검증에 필요한 부분만 담은 불변 값. */
    data class Element(
        val text: String = "",
        val desc: String = "",
        val hint: String = "",
        val state: String = "",
        val resId: String = "",
        val zone: String = "",
        val checked: Boolean = false,
        val selected: Boolean = false,
        val editable: Boolean = false,
        val focused: Boolean = false,
        val scrollable: Boolean = false,
        val rect: List<Int> = emptyList(),
        val cx: Int = 0,
        val cy: Int = 0,
        /** v1.2.10 (code 73): 원소 클래스명(WebView·SurfaceView 등 동적 서피스 판별용 — 스냅샷 캐시 우회). */
        val className: String = ""
    )

    /** 동작 전/후 화면 상태 요약. */
    data class Snapshot(
        val foregroundPackage: String = "",
        val foregroundApp: String = "",
        val elements: List<Element> = emptyList(),
        val focusedInputText: String = "",
        val capturedAtMs: Long = 0L
    ) {
        fun hasContent(): Boolean =
            foregroundPackage.isNotBlank() || foregroundApp.isNotBlank() || elements.isNotEmpty()
    }

    /** 검증 입력(도구 인자 + 응답의 원시 신호 + 전/후 스냅샷). */
    data class Inputs(
        val tool: String,
        val ok: Boolean = true,
        val status: String = "",
        val executedNow: Boolean = true,
        val before: Snapshot? = null,
        val after: Snapshot? = null,
        // open_app
        val openAppPackage: String = "",
        val openAppName: String = "",
        val homeLaunchers: Set<String> = emptySet(),
        // tap_text / tap_id
        val requestedText: String = "",
        val targetMatch: String = "",
        val tappedLabel: String = "",
        val tappedResId: String = "",
        val tappedFound: Boolean = false,
        // input_text / send
        val submit: Boolean = false,
        val textVerified: Boolean? = null,
        val sentVerified: Boolean? = null,
        val sendChecked: Boolean = false,
        val fieldCleared: Boolean? = null,
        val errorShown: Boolean = false,
        val failedChecks: List<String> = emptyList(),
        /** v1.2.9-test (code 68): 전/후 스냅샷에서 보낸 문구가 비입력창 글자(말풍선·결과)에 보이는가(트리 지연 보정용). */
        val sentTextSeen: Boolean? = null,
        // scroll / swipe
        val scrollDirection: String = "",
        val sameDirectionUnchangedStreak: Int = 0,
        // wait_for_text
        val found: Boolean = false,
        // 오류 토스트·시스템 오류 이벤트(EventRingBuffer 에서 도구 실행 이후 구간만 추림)
        val errorToastTexts: List<String> = emptyList(),
        // 검색 제출(searchContext=true)은 제출 후에도 검색어가 입력창에 남는 것이 정상이다.
        val searchContext: Boolean = false,
        // 응답의 기존 신호(전/후 스냅샷을 못 읽은 경우의 폴백)
        val screenChanged: Boolean = false,
        val uiFingerprintChanged: Boolean? = null
    )

    data class Verdict(
        val result: String,
        val action: String,
        val evidence: List<String> = emptyList(),
        val failedChecks: List<String> = emptyList(),
        val nextStepHint: String = "",
        val warning: String = "",
        val toggleChanged: Boolean = false
    ) {
        val verified: Boolean get() = result == VERIFIED
        val unverified: Boolean get() = result == UNVERIFIED
        val failed: Boolean get() = result == FAILED
        val applicable: Boolean get() = result != NOT_APPLICABLE
        /** 검증된 경우에만 완료 단정이 허용된다. */
        val claimAllowed: Boolean get() = result == VERIFIED
        val reasonCode: String get() = if (verified) "" else failedChecks.firstOrNull()?.uppercase() ?: result.uppercase()
    }

    /** 전/후 스냅샷 비교 결과. */
    data class Diff(
        val known: Boolean,
        val foregroundChanged: Boolean = false,
        val elementsChanged: Boolean = false,
        val focusedInputChanged: Boolean = false,
        /** v1.2.9-test (code 67): 포커스된 요소가 바뀜(빈 입력창을 눌러 포커스만 옮겨간 경우). */
        val focusChanged: Boolean = false,
        val toggleChanged: Boolean = false,
        val selectedChanged: Boolean = false,
        val stateDescChanged: Boolean = false,
        val toggleDetail: String = "",
        val stateDescDetail: String = "",
        val anyChange: Boolean = false
    )

    private fun norm(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun canonical(raw: String): String = when (raw.trim().lowercase()) {
        "click_text" -> "tap_text"
        "back" -> "press_back"
        "home" -> "press_home"
        "type_text" -> "input_text"
        "execute_action_batch" -> "execute_actions"
        else -> raw.trim().lowercase()
    }

    /** 보이는 요소 서명(순서 포함 · checked/selected 같은 토글 상태는 별도 판정 · 시계/타이머 HH:MM 은 제외). */
    fun elementSignature(s: Snapshot): String =
        s.elements.take(24).joinToString("\u001f") { e ->
            val raw = e.editable || e.selected || e.focused
            val t = if (raw) norm(e.text) else normTime(e.text)
            val d = if (raw) norm(e.desc) else normTime(e.desc)
            t + "|" + d + "|" + e.resId + "|" + norm(e.zone)
        }

    private val TIME_TOKEN_RE = Regex("(?<!\\d)\\d{1,2}:\\d{2}(?!\\d)")
    private val LETTER_RE = Regex("[\\p{L}]")

    /**
     * 시계·타이머(01:23→01:24) 같은 순수 시간 토큰을 제거해 거짓 변화를 막는다.
     * v1.2.9-test (code 66.3): 시간만 있는 피커 노드(07:00→07:30)는 진짜 변화이므로 그대로 둔다
     *  (시간 토큰 밖에 문자·한글이 남을 때만 정규화).
     */
    private fun normTime(s: String): String {
        val n = norm(s)
        val replaced = n.replace(TIME_TOKEN_RE, "#t")
        if (replaced == n) return n
        val rest = replaced.replace("#t", "").replace(Regex("[\\s\\d:.,~-]"), "")
        return if (LETTER_RE.containsMatchIn(rest)) replaced else n
    }

    private data class Flags(val checked: Boolean, val selected: Boolean, val state: String, val label: String)

    private fun stateMap(s: Snapshot): Map<String, Flags> {
        val out = LinkedHashMap<String, Flags>()
        val seen = HashMap<String, Int>()
        for (e in s.elements.take(24)) {
            val base = if (e.resId.isNotBlank()) {
                "id:" + e.resId + "|" + norm(e.zone)
            } else {
                val raw = e.editable || e.selected || e.focused
                val t = if (raw) norm(e.text) else normTime(e.text)
                val d = if (raw) norm(e.desc) else normTime(e.desc)
                "t:" + t + "|" + d + "|" + norm(e.zone)
            }
            val n = (seen[base] ?: 0) + 1
            seen[base] = n
            out["$base#$n"] = Flags(e.checked, e.selected, norm(e.state), e.text.ifBlank { e.desc }.ifBlank { e.resId }.take(24))
        }
        return out
    }

    private fun focusKey(e: Element?): String {
        if (e == null) return ""
        return norm(e.resId) + "|" + norm(e.text) + "|" + norm(e.desc) + "|" + norm(e.zone)
    }

    /** 동작 전/후 스냅샷의 구조적 차이. 한쪽이 비었으면 known=false. */
    fun diff(before: Snapshot?, after: Snapshot?): Diff {
        if (before == null || after == null || !before.hasContent() || !after.hasContent()) {
            return Diff(known = false)
        }
        val bp = before.foregroundPackage.trim()
        val ap = after.foregroundPackage.trim()
        val fgChanged = bp.isNotEmpty() && ap.isNotEmpty() && !bp.equals(ap, ignoreCase = true)
        val elementsChanged = elementSignature(before) != elementSignature(after)
        val focusedChanged = norm(before.focusedInputText) != norm(after.focusedInputText)
        val bf = before.elements.firstOrNull { it.focused }
        val af = after.elements.firstOrNull { it.focused }
        val focusChanged = (bf != null || af != null) && focusKey(bf) != focusKey(af)
        val bs = stateMap(before)
        val asMap = stateMap(after)
        var toggleChanged = false
        var selectedChanged = false
        var stateDescChanged = false
        var detail = ""
        var stateDetail = ""
        for ((key, b) in bs) {
            val a = asMap[key] ?: continue
            if (b.checked != a.checked) {
                toggleChanged = true
                detail = b.label + " checked " + b.checked + "→" + a.checked
            }
            if (b.selected != a.selected) selectedChanged = true
            if (b.state != a.state) {
                stateDescChanged = true
                stateDetail = b.label + " state " + b.state + "→" + a.state
            }
        }
        val any = fgChanged || elementsChanged || focusedChanged || focusChanged || toggleChanged || selectedChanged || stateDescChanged
        return Diff(
            known = true,
            foregroundChanged = fgChanged,
            elementsChanged = elementsChanged,
            focusedInputChanged = focusedChanged,
            focusChanged = focusChanged,
            toggleChanged = toggleChanged,
            selectedChanged = selectedChanged,
            stateDescChanged = stateDescChanged,
            toggleDetail = detail,
            stateDescDetail = stateDetail,
            anyChange = any
        )
    }

    /**
     * v1.2.9-test (code 68): 스냅샷의 **비입력창** 글자(text·desc)에 [text] 가 보이는가.
     * (보낸 말풍선이 접근성 트리에 늦게 나타나는 경우를 사후 검증에서 구제한다)
     */
    fun snapshotContainsText(s: Snapshot?, text: String): Boolean {
        if (s == null || text.isBlank()) return false
        val t = norm(text)
        if (t.isEmpty()) return false
        val prefix = t.substring(0, minOf(t.length, 12)).trim()
        for (e in s.elements) {
            if (e.editable) continue
            val cand = norm(e.text + " " + e.desc).trim()
            if (cand.isEmpty()) continue
            if (prefix.length >= 2 && cand.contains(prefix)) return true
            if (cand == t) return true
        }
        return false
    }

    /**
     * v1.2.9-test (code 68.4): 스냅샷의 비입력창 글자(text·desc)에서 [text] 와 일치하는 요소 수(멀티셋 빈도).
     */
    private fun countTextIn(s: Snapshot?, text: String): Int {
        if (s == null || text.isBlank()) return 0
        val t = norm(text)
        if (t.isEmpty()) return 0
        val prefix = t.substring(0, minOf(t.length, 12)).trim()
        var n = 0
        for (e in s.elements) {
            if (e.editable) continue
            val cand = norm(e.text + " " + e.desc).trim()
            if (cand.isEmpty()) continue
            if ((prefix.length >= 2 && cand.contains(prefix)) || cand == t) n++
        }
        return n
    }

    /**
     * v1.2.9-test (code 68.4): 전/후 스냅샷으로 본 "보낸 문구가 새로 보임" 증거 — **멀티셋 빈도 증가**.
     *  R2-01: 대화방에 이미 있는 문구(예: "사랑해")를 다시 보낼 때는 before 1 → after 2 증가를 새 말풍선으로 본다.
     *  빈도가 그대로면(전송 실패로 입력창만 빈 경우 포함) false — fieldCleared 만으로 성공을 단언하지 않는다.
     */
    @Suppress("UNUSED_PARAMETER")
    fun sentTextSeen(before: Snapshot?, after: Snapshot?, requestedText: String, fieldCleared: Boolean?): Boolean? {
        if (after == null || requestedText.isBlank()) return null
        return countTextIn(after, requestedText) > countTextIn(before, requestedText)
    }

    /** 도구 이름이 검증 대상 동작 도구인지. */
    fun isSupported(rawTool: String): Boolean = canonical(rawTool) in SUPPORTED_TOOLS

    /**
     * 도구 실행 후 실제 결과를 판정한다.
     *  - 검증 대상이 아닌 도구(읽기·그리기·기억 등)는 NOT_APPLICABLE.
     *  - 실행되지 않았거나 오류(단, send_uncertain·typed_not_sent 는 정상 판정 경로)면 FAILED.
     */
    fun evaluate(input: Inputs): Verdict {
        val tool = canonical(input.tool)
        if (tool !in SUPPORTED_TOOLS) return Verdict(NOT_APPLICABLE, tool)
        val status = ToolStatus.normalize(input.status)
        val sendPath = (input.submit && status != ToolStatus.TYPED_NOT_SENT) ||
            (input.sendChecked && status != ToolStatus.TYPED_NOT_SENT) ||
            tool == "send"
        if (sendPath) return evalSend(tool, input, status)
        if (!input.executedNow || !input.ok || status == ToolStatus.ERROR || status == ToolStatus.SKIPPED) {
            return Verdict(
                result = FAILED,
                action = tool,
                failedChecks = listOf("not_executed"),
                nextStepHint = HINT_NOT_EXECUTED,
                warning = WARNING_ACTION_FAILED
            )
        }
        return when (tool) {
            "open_app" -> evalOpenApp(input)
            "tap", "tap_text", "tap_id" -> evalTap(tool, input)
            "input_text" -> evalInputText(input)
            "scroll", "swipe" -> evalScroll(tool, input)
            "press_back" -> evalBack(input)
            "press_home" -> evalHome(input)
            "wait_for_text" -> evalWaitForText(input)
            "execute_actions" -> Verdict(NOT_APPLICABLE, tool)
            else -> Verdict(NOT_APPLICABLE, tool)
        }
    }

    private fun verified(action: String, evidence: List<String>, hint: String = "", toggle: Boolean = false): Verdict =
        Verdict(
            result = VERIFIED, action = action, evidence = evidence.take(8),
            nextStepHint = hint, warning = "", toggleChanged = toggle
        )

    private fun unverified(action: String, evidence: List<String>, failed: List<String>, hint: String, warning: String, toggle: Boolean = false): Verdict =
        Verdict(
            result = UNVERIFIED, action = action, evidence = evidence.take(8),
            failedChecks = failed, nextStepHint = hint, warning = warning, toggleChanged = toggle
        )

    private fun failed(action: String, evidence: List<String>, failed: List<String>, hint: String, warning: String): Verdict =
        Verdict(
            result = FAILED, action = action, evidence = evidence.take(8),
            failedChecks = failed, nextStepHint = hint, warning = warning, toggleChanged = false
        )

    private fun addDiffEvidence(evidence: MutableList<String>, d: Diff, after: Snapshot?) {
        if (!d.known) return
        if (d.foregroundChanged) evidence.add("foreground_changed=" + after?.foregroundPackage.orEmpty().take(40))
        if (d.elementsChanged) evidence.add("ui_elements_changed")
        if (d.focusedInputChanged) evidence.add("focused_input_changed")
        if (d.focusChanged) evidence.add("focus_changed")
        if (d.toggleChanged) evidence.add("toggle_changed:" + d.toggleDetail.take(48))
        if (d.selectedChanged) evidence.add("selection_changed")
        if (d.stateDescChanged) evidence.add("state_desc_changed:" + d.stateDescDetail.take(48))
    }

    /** 사후 검증 결과에 따른 복구 안내 코드(모델·진단용). */
    fun recoveryAction(v: Verdict): String = when {
        v.verified || !v.applicable -> ""
        v.action == "send" || v.action == "search" -> "RECHECK_OR_RETRY_SEND"
        v.action == "open_app" -> "WAIT_AND_RECHECK_APP"
        v.action == "scroll" || v.action == "swipe" -> "TRY_OTHER_DIRECTION_OR_REPORT_END"
        v.action == "press_back" || v.action == "press_home" -> "RECHECK_SCREEN"
        v.action == "input_text" -> "RECHECK_FIELD_OR_TAP_FIELD"
        v.action == "tap" || v.action == "tap_text" || v.action == "tap_id" -> "CHECK_TARGET_OR_TRY_ALTERNATIVE"
        v.action == "wait_for_text" -> "SCROLL_OR_RETURN"
        else -> "TELL_USER_HONESTLY"
    }

    /**
     * v1.2.9-test (code 66.2): 시간 지연(애니메이션 중값 482ms · Compose 100ms 배지)으로 해소될 수 있는
     * unverified 에만 1회 제한 재확인(bounded recheck)을 허용한다.
     *  - FAILED · target_mismatch · error_shown · 스크롤 연속 무변화(목록 끝)는 재확인 없이 바로 종료.
     *  - v1.2.9-test (code 68): 전송 미확인(send)도 말풍선이 트리에 늦게 올라올 수 있으므로 1회 재확인 대상에 넣는다.
     */
    fun shouldRecheck(v: Verdict): Boolean {
        if (!v.unverified) return false
        if (v.nextStepHint == HINT_SCROLL_AT_EDGE) return false
        if (v.action == "send") return true
        return v.failedChecks.any {
            it == "no_visible_change" || it == "snapshot_unreadable" || it == "foreground_not_switched" ||
                it == "foreground_unreadable" || it == "field_not_cleared" || it == "field_unreadable"
        }
    }

    private fun evalOpenApp(i: Inputs): Verdict {
        val ev = ArrayList<String>()
        val after = i.after
        if (after == null || after.foregroundPackage.isBlank() && after.foregroundApp.isBlank()) {
            return unverified(
                "open_app", ev, listOf("foreground_unreadable"),
                HINT_OPEN_UNVERIFIED, WARNING_OPEN_UNVERIFIED
            )
        }
        val targetPkg = i.openAppPackage.trim()
        val targetName = i.openAppName.trim()
        val fgPkg = after.foregroundPackage.trim()
        val fgApp = after.foregroundApp.trim()
        if (targetPkg.isNotEmpty() && fgPkg.equals(targetPkg, ignoreCase = true)) {
            ev.add("foreground_app=" + fgPkg.take(48))
            return verified("open_app", ev)
        }
        // 패키지를 모를 때(앱 이름만)는 포그라운드 앱 라벨로 확인한다.
        if (targetPkg.isEmpty() && targetName.isNotEmpty() &&
            (fgApp.contains(targetName, ignoreCase = true) || fgPkg.contains(targetName, ignoreCase = true))
        ) {
            ev.add("foreground_app=" + fgApp.ifBlank { fgPkg }.take(48))
            return verified("open_app", ev)
        }
        if (fgPkg.isNotEmpty() || fgApp.isNotEmpty()) {
            ev.add("foreground_app=" + (fgPkg.ifBlank { fgApp }).take(48))
        }
        if (i.errorToastTexts.isNotEmpty()) {
            ev.add("error_event_seen")
        }
        return unverified(
            "open_app", ev, listOf("foreground_not_switched"),
            HINT_OPEN_UNVERIFIED, WARNING_OPEN_UNVERIFIED
        )
    }

    private fun evalTap(tool: String, i: Inputs): Verdict {
        val ev = ArrayList<String>()
        val valid = ArrayList<String>()
        if (i.tappedLabel.isNotBlank() || i.tappedResId.isNotBlank()) {
            ev.add("target=" + (i.tappedLabel.ifBlank { i.tappedResId }).replace(' ', '_').take(32))
        }
        if (i.targetMatch.isNotBlank()) ev.add("target_match=" + i.targetMatch)
        if (tool == "tap_text" && i.targetMatch == ActionVerificationReport.MISMATCH) {
            return failed(
                tool, ev, listOf("target_mismatch"),
                HINT_TAP_MISMATCH, WARNING_TARGET_MISMATCH
            )
        }
        val d = diff(i.before, i.after)
        // v1.2.9-test (code 66.2): 오류 토스트·오류 이벤트가 떴으면 화면 변화 여부와 무관하게 failed.
        //  (오류 토스트 + 리플·포커스 이동만의 변화를 verified 로 통과시키지 않는다)
        if (i.errorToastTexts.isNotEmpty()) {
            addDiffEvidence(ev, d, i.after)
            ev.add("error_event_seen")
            return failed(tool, ev, listOf("error_shown"), HINT_TAP_ERROR, WARNING_ACTION_FAILED)
        }
        if (d.known) {
            addDiffEvidence(ev, d, i.after)
            if (d.anyChange) {
                return verified(
                    tool, ev, "",
                    toggle = d.toggleChanged || d.stateDescChanged || d.selectedChanged
                )
            }
        } else {
            // 전/후 스냅샷을 못 읽은 경우: after 요소가 실제로 읽힌 경우에만 요소 지문 변화(ui_fingerprint_changed)를 인정한다.
            // (v1.2.9-test code 66.3: after 요소가 비어 해시가 뒤집힌 경우(false true)에는 폴백을 금지하고 snapshot_unreadable 로 잠근다)
            val afterReadable = i.after != null && i.after.elements.isNotEmpty()
            if (i.uiFingerprintChanged == true && afterReadable) {
                ev.add("ui_fingerprint_changed=true")
                return verified(tool, ev)
            }
            // v1.2.9-test (code 66.2): 1 FPS 프레임 변화(screen_changed)만으로는 verified 금지(시계·커서 거짓 양성).
            valid.add("snapshot_unreadable")
            return unverified(tool, ev, valid, HINT_TAP_SNAPSHOT_UNREADABLE, WARNING_ACTION_UNVERIFIED)
        }
        valid.add("no_visible_change")
        return unverified(tool, ev, valid, HINT_TAP_UNCHANGED, WARNING_ACTION_UNVERIFIED)
    }

    private fun evalInputText(i: Inputs): Verdict {
        val ev = ArrayList<String>()
        return when (i.textVerified) {
            true -> {
                ev.add("field_text_reflected")
                verified("input_text", ev, "")
            }
            false -> {
                ev.add("field_text_mismatch")
                failed(
                    "input_text", ev, listOf("field_text_mismatch"),
                    HINT_TEXT_FAILED, WARNING_ACTION_FAILED
                )
            }
            null -> unverified(
                "input_text", ev, listOf("field_text_unreadable"),
                HINT_TEXT_UNVERIFIED, WARNING_ACTION_UNVERIFIED
            )
        }
    }

    private fun evalSend(tool: String, i: Inputs, status: String): Verdict {
        val ev = ArrayList<String>()
        val fail = ArrayList<String>()
        val action = "send"
        val hasError = i.errorShown || i.errorToastTexts.isNotEmpty()
        if (hasError) fail.add("error_shown")
        if (i.sentVerified == true) {
            ev.add("sent_verified=true")
            if (i.fieldCleared == true) ev.add("field_cleared=true")
            if (i.fieldCleared == false) ev.add("field_not_cleared")
            return verified(action, ev)
        }
        // v1.2.9-test (code 68): 도구 응답은 미확인이었어도, 최신 스냅샷의 비입력창 글자(말풍선)에
        //  보낸 문구가 보이면(또는 입력창이 비고 말풍선이 보이면) 실제 전송 성공으로 인정한다.
        if (!hasError && i.sentTextSeen == true) {
            ev.add("sent_verified=true")
            ev.add("sent_text_visible=true")
            if (i.fieldCleared == true) ev.add("field_cleared=true")
            return verified(action, ev)
        }
        // 검색 제출은 검색어가 입력창에 남는 것이 정상 — 화면·결과 변화 + 오류 없음이면 검증으로 본다.
        if (i.searchContext && !hasError && i.fieldCleared == false &&
            "no_screen_or_content_change" !in i.failedChecks && "error_shown" !in i.failedChecks
        ) {
            ev.add("search_query_kept_in_field")
            ev.add("results_or_screen_changed")
            return verified("search", ev)
        }
        if (i.fieldCleared == false) fail.add("field_not_cleared")
        if (i.fieldCleared == null) fail.add("field_unreadable")
        for (f in i.failedChecks) if (f.isNotBlank() && f !in fail) fail.add(f)
        if (failureHard(i, status, fail, hasError)) {
            return failed(
                action, ev, fail, HINT_SEND_FAILED, WARNING_SEND_UNVERIFIED
            )
        }
        // v1.2.9-test (code 68): 입력창에 글이 남아 있을 때만 "Send 한 번 더" 를 안내한다.
        //  입력창이 비었거나 못 읽었으면 재전송을 유도하지 않는다(이미 전송됐을 수 있음 → 중복 발송 방지).
        if (i.fieldCleared == false) {
            return unverified(action, ev, fail, HINT_SEND_RESEND_ONCE, WARNING_SEND_UNVERIFIED)
        }
        return unverified(action, ev, fail, HINT_SEND_UNVERIFIED, WARNING_SEND_UNVERIFIED)
    }

    /** 전송 경로에서 '실패'로 단정할 수 있는가 — 오류 표시·오류 토스트 또는 status=error. 그 밖은 미확인. */
    private fun failureHard(i: Inputs, status: String, fail: List<String>, hasError: Boolean): Boolean =
        hasError || status == ToolStatus.ERROR || "error_shown" in fail

    private fun evalScroll(tool: String, i: Inputs): Verdict {
        val ev = ArrayList<String>()
        val d = diff(i.before, i.after)
        if (d.known) {
            addDiffEvidence(ev, d, i.after)
            if (d.elementsChanged || d.focusedInputChanged || d.foregroundChanged) {
                ev.add("view_moved")
                return verified(tool, ev)
            }
        } else {
            if (i.uiFingerprintChanged == true) {
                ev.add("ui_fingerprint_changed=true")
                return verified(tool, ev)
            }
            if (i.screenChanged) {
                ev.add("screen_changed=true")
                return verified(tool, ev)
            }
        }
        val atEdge = i.sameDirectionUnchangedStreak >= 2
        val hint = if (atEdge) HINT_SCROLL_AT_EDGE else HINT_SCROLL_UNCHANGED
        return unverified(tool, ev, listOf("no_scroll_change"), hint, WARNING_SCROLL_UNCHANGED)
    }

    private fun evalBack(i: Inputs): Verdict {
        val ev = ArrayList<String>()
        val d = diff(i.before, i.after)
        if (d.known) {
            addDiffEvidence(ev, d, i.after)
            if (d.anyChange) return verified("press_back", ev)
        } else {
            if (i.uiFingerprintChanged == true) {
                ev.add("ui_fingerprint_changed=true")
                return verified("press_back", ev)
            }
            if (i.screenChanged) {
                ev.add("screen_changed=true")
                return verified("press_back", ev)
            }
        }
        return unverified("press_back", ev, listOf("no_screen_change"), HINT_BACK_UNCHANGED, WARNING_ACTION_UNVERIFIED)
    }

    private fun evalHome(i: Inputs): Verdict {
        val ev = ArrayList<String>()
        val after = i.after
        val fgPkg = after?.foregroundPackage?.trim().orEmpty()
        if (fgPkg.isNotEmpty() && i.homeLaunchers.any { it.equals(fgPkg, ignoreCase = true) }) {
            ev.add("home_launcher=" + fgPkg.take(48))
            return verified("press_home", ev)
        }
        val d = diff(i.before, i.after)
        if (d.known) {
            addDiffEvidence(ev, d, after)
            if (d.anyChange) return verified("press_home", ev)
        } else {
            if (i.uiFingerprintChanged == true || i.screenChanged) {
                ev.add("screen_changed=true")
                return verified("press_home", ev)
            }
        }
        if (fgPkg.isNotEmpty()) ev.add("foreground_app=" + fgPkg.take(48))
        return unverified("press_home", ev, listOf("home_not_confirmed"), HINT_HOME_UNVERIFIED, WARNING_ACTION_UNVERIFIED)
    }

    private fun evalWaitForText(i: Inputs): Verdict {
        return if (i.found) {
            verified("wait_for_text", listOf("text_found"))
        } else {
            failed(
                "wait_for_text", emptyList(), listOf("text_not_found"),
                HINT_WAIT_TEXT_FAILED, WARNING_ACTION_FAILED
            )
        }
    }
}
