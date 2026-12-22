package com.skyagent.app.accessibility

/**
 * v1.2.6(code 44): 화면 텍스트·버튼 읽기와 input_text 결과 판정을 담당하는 순수 Kotlin 정책.
 *
 * 사용자 피드백: "인스타로 디엠 보내라 하면 쓰기만 하고 안 보내고 보냈다 하고, 글을 잘못 읽는 것 같다."
 *  - ui_elements 가 화면 트리 순서(DFS)로 상한(14~28개)까지 채워져, 인스타 DM 처럼 요소가 많은 화면에서는
 *    '보내기' 버튼과 대화 글이 잘려 나갔다. (키보드 창의 키 라벨 30여 개가 상한을 먹기도 했다)
 *  - 노드의 focused/selected/checked/hint/stateDescription 을 넘기지 않아 '입력창에 남은 초안'과
 *    '이미 보낸 메시지'를 구분하기 어려웠다.
 *  - input_text 결과가 그냥 ok 여서 "입력만 됨(아직 전송 안 됨)"을 모델에 분명히 알리지 못했다.
 *
 * 이 파일은 Android 의존성이 없어 JVM 단위 테스트(UiReadPolicyTest)에서 그대로 검증된다.
 */
object UiReadPolicy {

    /** 요소 text/desc 최대 길이 — 대화 한 줄·버튼 이름이 잘리지 않는 선. */
    const val MAX_TEXT_CHARS = 200

    /** 액션 버튼 라벨로 인정할 최대 길이(긴 대화 본문이 '검색'을 포함해 걸리는 것을 막는다). */
    const val MAX_LABEL_CHARS = 60

    /** 같은 요소(중심 3px 이내) 중복 제거. */
    const val DEDUPE_PX = 3

    const val MAX_ACTION_BUTTONS = 6
    const val DEFAULT_ELEMENT_LIMIT = 30
    const val MAX_ELEMENT_LIMIT = 40

    /** 전송(보내기) 버튼 라벨 키워드. */
    val SEND_KEYWORDS: List<String> = listOf(
        "보내기", "전송", "보냄", "전송하기", "send"
    )

    /** 제출·검색·게시 등 입력 후 확정하는 버튼 라벨 키워드. */
    val SUBMIT_KEYWORDS: List<String> = listOf(
        "검색", "찾기", "search", "제출", "submit", "게시", "올리기", "등록", "답글", "댓글",
        "reply", "comment", "post", "확인", "완료", "done", "go", "enter", "이동", "다음", "next",
        "저장", "save"
    )

    data class UiCandidate(
        val index: Int = 0,
        val text: String = "",
        val desc: String = "",
        val hint: String = "",
        val stateDesc: String = "",
        val viewId: String = "",
        val className: String = "",
        val editable: Boolean = false,
        val clickableSelf: Boolean = false,
        val clickableAncestor: Boolean = false,
        val enabled: Boolean = true,
        val focused: Boolean = false,
        val selected: Boolean = false,
        val checked: Boolean = false,
        val scrollable: Boolean = false,
        val visible: Boolean = true,
        val password: Boolean = false,
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        val interactive: Boolean get() = editable || clickableSelf || clickableAncestor
    }

    fun normalize(s: String): String = s.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun scoreLabel(raw: String, keywords: List<String>): Int {
        val label = normalize(raw)
        if (label.isEmpty() || label.length > MAX_LABEL_CHARS) return 0
        var best = 0
        for (k in keywords) {
            val v = when {
                label == k -> 100
                label.startsWith(k) -> 70
                label.contains(k) && label.length <= k.length + 12 -> 50
                else -> 0
            }
            if (v > best) best = v
        }
        return best
    }

    fun sendScore(vararg labels: String): Int =
        labels.maxOfOrNull { scoreLabel(it, SEND_KEYWORDS) } ?: 0

    fun submitScore(vararg labels: String): Int =
        maxOf(sendScore(*labels), labels.maxOfOrNull { scoreLabel(it, SUBMIT_KEYWORDS) } ?: 0)

    fun candidateLabels(c: UiCandidate): List<String> =
        listOf(c.text, c.desc, c.hint).map { it.trim() }.filter { it.isNotEmpty() }

    fun sendScore(c: UiCandidate): Int = sendScore(*candidateLabels(c).toTypedArray())

    fun submitScore(c: UiCandidate): Int = submitScore(*candidateLabels(c).toTypedArray())

    fun hasLabel(c: UiCandidate): Boolean =
        c.text.isNotBlank() || c.desc.isNotBlank() || c.hint.isNotBlank()

    fun displayLabel(c: UiCandidate): String =
        c.text.trim().ifBlank { c.desc.trim() }.ifBlank { c.hint.trim() }

    /** "send" | "submit" | "" — 전송 라벨이 제출 라벨보다 우선한다. */
    fun actionKind(c: UiCandidate): String {
        val labels = candidateLabels(c)
        if (labels.isEmpty()) return ""
        val arr = labels.toTypedArray()
        if (sendScore(*arr) > 0) return "send"
        if (submitScore(*arr) > 0) return "submit"
        return ""
    }

    /**
     * 상한에 걸려 잘려 나가지 않도록 중요한 요소를 앞에 둔다.
     *  0: 입력창(editable — 아직 보내지 않은 초안이 든 곳)
     *  1: 전송 버튼(보내기/전송/Send) — DM·문자·댓글의 마지막 단계라 절대 잘리면 안 된다
     *  2: 글자가 있는 클릭 가능한 버튼/항목
     *  3: 화면에 보이는 글자(이미 보낸 메시지·검색 결과 등)
     * 99: 제외
     */
    fun rank(c: UiCandidate): Int = when {
        c.editable -> 0
        c.interactive && actionKind(c) == "send" -> 1
        c.interactive && hasLabel(c) -> 2
        hasLabel(c) -> 3
        else -> 99
    }

    fun isOnScreen(c: UiCandidate, screenW: Int, screenH: Int): Boolean =
        c.width > 0 && c.height > 0 &&
            c.right > 0 && c.bottom > 0 && c.left < screenW && c.top < screenH &&
            c.centerX in 0 until screenW && c.centerY in 0 until screenH

    fun shouldInclude(c: UiCandidate, screenW: Int, screenH: Int): Boolean {
        if (!c.visible) return false
        // 비밀번호 입력창의 글자는 절대 모델에 보내지 않는다.
        if (c.password) return false
        if (!isOnScreen(c, screenW, screenH)) return false
        if (!hasLabel(c) && !c.editable && !c.focused) return false
        return rank(c) < 99
    }

    /**
     * 후보를 우선순위 → 읽기 순서(위→아래, 왼→오른쪽)로 정렬하고, 중심 3px 이내 중복을 제거한 뒤 limit 개를 남긴다.
     */
    fun sortAndLimit(cands: List<UiCandidate>, limit: Int, screenW: Int, screenH: Int): List<UiCandidate> {
        val lim = limit.coerceIn(5, MAX_ELEMENT_LIMIT)
        val kept = cands.filter { shouldInclude(it, screenW, screenH) }
            .sortedWith(
                compareBy<UiCandidate> { rank(it) }
                    .thenBy { it.top }
                    .thenBy { it.left }
                    .thenBy { it.width.toLong() * it.height.toLong() }
            )
        val out = ArrayList<UiCandidate>()
        val centers = ArrayList<Pair<Int, Int>>()
        for (c in kept) {
            var dup = false
            for (p in centers) {
                if (kotlin.math.abs(p.first - c.centerX) <= DEDUPE_PX &&
                    kotlin.math.abs(p.second - c.centerY) <= DEDUPE_PX
                ) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            centers.add(c.centerX to c.centerY)
            out.add(c)
            if (out.size >= lim) break
        }
        return out
    }

    /**
     * 화면에서 누를 수 있는 전송/제출 버튼 후보.
     *  - kind == "send": 보내기/전송/Send 라벨만
     *  - kind == "submit": 검색/제출 라벨(전송 라벨 제외)
     *  - kind == null: 둘 다
     * 클릭 가능(자신 또는 부모)·활성·화면 안·편집창 아님 조건. 점수 높은 순 → 화면 아래쪽 → 오른쪽 순.
     */
    fun actionButtons(
        cands: List<UiCandidate>,
        screenW: Int,
        screenH: Int,
        kind: String? = null,
        max: Int = MAX_ACTION_BUTTONS
    ): List<UiCandidate> {
        val filtered = cands.filter { c ->
            if (!c.visible || c.editable || c.password || !c.enabled) return@filter false
            if (!(c.clickableSelf || c.clickableAncestor)) return@filter false
            val ak = actionKind(c)
            if (ak.isEmpty()) return@filter false
            if (!isOnScreen(c, screenW, screenH)) return@filter false
            when (kind) {
                "send" -> ak == "send"
                "submit" -> ak == "submit"
                else -> true
            }
        }
        val sorted = filtered.sortedWith(
            compareByDescending<UiCandidate> { sendScore(it) * 10 + submitScore(it) }
                .thenByDescending { it.top }
                .thenByDescending { it.left }
        )
        val out = ArrayList<UiCandidate>()
        val centers = ArrayList<Pair<Int, Int>>()
        for (c in sorted) {
            var dup = false
            for (p in centers) {
                if (kotlin.math.abs(p.first - c.centerX) <= DEDUPE_PX &&
                    kotlin.math.abs(p.second - c.centerY) <= DEDUPE_PX
                ) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            centers.add(c.centerX to c.centerY)
            out.add(c)
            if (out.size >= max.coerceAtLeast(1)) break
        }
        return out
    }

    // ------------------------------------------------------------ 필드 텍스트 검증 · input_text 결과 판정

    enum class FieldVerify { MATCH, CONTAINS, MISMATCH, EMPTY, UNAVAILABLE }

    /** ACTION_SET_TEXT 후 입력창에서 다시 읽은 글자가 요청한 글자와 같은지 판정한다. */
    fun verifyFieldText(fieldText: String?, requested: String): FieldVerify {
        val req = requested.trim()
        if (req.isEmpty()) return FieldVerify.MATCH
        val actual = fieldText?.trim()
        if (actual == null) return FieldVerify.UNAVAILABLE
        if (actual.isEmpty()) return FieldVerify.EMPTY
        if (actual == req) return FieldVerify.MATCH
        if (actual.contains(req)) return FieldVerify.CONTAINS
        return FieldVerify.MISMATCH
    }

    /** 전송 후 입력창이 비었는지. null 이면 읽지 못함(모름). */
    fun isFieldCleared(fieldText: String?): Boolean? = fieldText?.let { it.trim().isEmpty() }

    data class InputTextPlan(
        val ok: Boolean,
        val status: String,
        val textEntered: Boolean,
        val textVerified: Boolean,
        val verification: String,
        val sent: Boolean,
        val submitted: Boolean,
        val fieldCleared: Boolean?,
        val completedAction: Boolean,
        val notDoneYet: Boolean,
        val remainingStep: String,
        val message: String,
        val nextStepHint: String
    )

    /**
     * input_text 결과를 만든다.
     *  - submit=false: 글자는 입력창에만 있다(sent=false, completed_action=false, not_done_yet=true).
     *  - submit=true: 전송/제출 후 입력창이 비었을 때만 completed_action=true.
     *    버튼을 눌렀는데도 입력창에 글자가 남아 있거나 버튼을 못 찾았으면 아직 전송되지 않은 것이다.
     */
    fun planInputText(
        submit: Boolean,
        requested: String,
        fieldText: String?,
        submitMethod: String = "",
        fieldCleared: Boolean? = null,
        hasActionButton: Boolean = false
    ): InputTextPlan {
        val v = verifyFieldText(fieldText, requested)
        val verified = v == FieldVerify.MATCH || v == FieldVerify.CONTAINS
        val verification = v.name.lowercase()
        val note = when (v) {
            FieldVerify.MISMATCH -> " 입력창의 글자가 요청한 글자와 달라요(field_text 확인)."
            FieldVerify.EMPTY -> " 입력 직후 입력창이 비어 있었어요(앱이 입력을 거부했거나 다른 입력창일 수 있어요)."
            FieldVerify.UNAVAILABLE -> " 입력된 글자를 다시 읽지 못했어요(화면에서 직접 확인 필요)."
            else -> ""
        }
        if (!submit) {
            val hint = buildString {
                append("Text was entered into the input field ONLY — it is NOT sent/submitted yet ")
                append("(sent=false, completed_action=false, not_done_yet=true). ")
                append("If the user asked to send/post/search it, you MUST now tap the send/submit button ")
                append("(see action_buttons / ui_elements; the button labelled Send/Submit/Search) with tap or tap_text, ")
                append("then verify the input field is empty and the sent text appears on screen. ")
                append("Do NOT say it was sent or done before that.")
                if (!hasActionButton) {
                    append(" No send/submit button was found in the UI tree — check the latest screenshot/ui_elements ")
                    append("for an icon button (content description may be the Send label) or call input_text(submit=true).")
                }
            }
            return InputTextPlan(
                ok = true,
                status = "ok",
                textEntered = true,
                textVerified = verified,
                verification = verification,
                sent = false,
                submitted = false,
                fieldCleared = null,
                completedAction = false,
                notDoneYet = true,
                remainingStep = "send",
                message = "입력창에 글자를 넣었어요 — 아직 보내지 않았어요(입력만 됨).$note",
                nextStepHint = hint
            )
        }
        if (submitMethod.isNotBlank() && fieldCleared == true) {
            return InputTextPlan(
                ok = true,
                status = "ok",
                textEntered = true,
                textVerified = verified,
                verification = verification,
                sent = true,
                submitted = true,
                fieldCleared = true,
                completedAction = true,
                notDoneYet = false,
                remainingStep = "",
                message = "입력 후 전송/제출($submitMethod)을 눌렀고 입력창이 비었어요. 대화·결과 화면에 실제로 나타났는지 최신 화면에서 확인한 뒤에만 완료라고 말하세요.$note",
                nextStepHint = "A send/submit action ($submitMethod) was performed and the input field is now empty. " +
                    "Now verify in the latest ui_elements/screen that the sent text actually appears in the conversation/results " +
                    "(or that the results opened) before telling the user it is done. If it does not appear, do not claim success — " +
                    "tap the send button from action_buttons/ui_elements or tell the user it did not go through."
            )
        }
        if (submitMethod.isNotBlank() && fieldCleared != true) {
            return InputTextPlan(
                ok = true,
                status = "ok",
                textEntered = true,
                textVerified = verified,
                verification = verification,
                sent = false,
                submitted = false,
                fieldCleared = fieldCleared,
                completedAction = false,
                notDoneYet = true,
                remainingStep = "send",
                message = "전송/제출($submitMethod)을 눌렀지만 입력창에 글자가 남아 있어요 — 아직 전송되지 않았어요.$note",
                nextStepHint = "A send/submit action ($submitMethod) was attempted, but the input field is NOT empty " +
                    "(field_cleared=false) — the text is NOT sent. Do NOT say it was sent. Tap the send button in " +
                    "action_buttons/ui_elements with tap(x,y) or tap_text and check again; if the field stays filled, " +
                    "tell the user plainly that it has not been sent yet."
            )
        }
        return InputTextPlan(
            ok = true,
            status = "ok",
            textEntered = true,
            textVerified = verified,
            verification = verification,
            sent = false,
            submitted = false,
            fieldCleared = fieldCleared,
            completedAction = false,
            notDoneYet = true,
            remainingStep = "send",
            message = "글자는 넣었지만 전송/검색 버튼을 찾지 못했어요 — 아직 전송되지 않았어요.$note",
            nextStepHint = "Text is in the field, but no IME enter or send/submit button was pressed — NOT sent. " +
                "Use action_buttons/ui_elements to find the Send/Submit/Search button and tap it with tap(x,y) or tap_text, " +
                "then verify the field cleared. Do NOT say it was sent yet."
        )
    }
}
