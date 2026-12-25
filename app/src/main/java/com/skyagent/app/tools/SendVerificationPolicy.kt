package com.skyagent.app.tools

/**
 * v1.2.6 (code 47): "보내기" 전송 검증 순수 정책.
 *
 * v1.2.9-test (code 68): **성공 오판(False Negative) 근본 수정** — 제보: 인스타 DM 에서 "사랑해"가
 * 실제로 2번 전송됐는데(말풍선 2개), 앱은 "메시지가 전송되지 않았어요"를 반복하며 재입력·재전송 →
 * 중복 발송 + (전송 버튼이 사라진 자리의) `+` 오클릭까지 갔다.
 *
 *  - 원인 ①: 예전 verify() 는 `fieldCleared == true` **그리고** (contentChanged || screenChanged ||
 *    sendButtonStateChanged) **그리고** !errorShown 의 엄격한 단일 시점 AND 였다. 입력창이 비워진 직후
 *    한 번만 샘플링해, 말풍선이 접근성 트리에 올라오기 전이면 `no_screen_or_content_change` 로 탈락했다.
 *    입력창을 다시 읽지 못하면(null) 값이 무엇이든 `field_unreadable` 로 탈락했다.
 *  - 원인 ②: 탈락 시 nextActionHint 가 "…tap the Send button again…"처럼 재전송을 유도해
 *    재전송을 유도해 모델이 같은 문구를 다시 입력·재전송했다.
 *
 *  새 판정(다중 성공 신호 OR/가중치, 실패 단정 금지):
 *    - `sentTextAppeared`(보낸 문구가 대화/결과 글자에 보임) 또는 `fieldCleared == true`(초안이 비워짐)
 *      중 하나라도 있고 오류 표시가 없으면 verified (초안이 비어 있지 않았을 때).
 *    - 입력창에 글이 그대로 남아 있고 보낸 글이 보이지 않으면 verified 금지.
 *    - 어느 신호도 없으면 FAILED 가 아니라 SEND_UNCERTAIN — 그리고 **재전송을 유도하지 않는다**.
 *      `resendAllowed` 는 "입력창에 글이 아직 남아 있다"일 때만 true 다. 입력창이 비어 있거나 읽지 못했으면
 *      재입력·재전송 금지(이미 전송됐을 수 있음) 안내를 돌려준다.
 *    - 오류 문구 판정은 보낸 문구 자신(예: "시험 실패했어")을 오류로 오인하지 않는다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(SendVerificationPolicyTest · SendVerificationPolicyCode68Test)에서 검증한다.
 */
object SendVerificationPolicy {

    /** verify() 에 넘기는 관측 증거. 알 수 없는 값은 null 로 둔다. */
    data class Evidence(
        val fieldCleared: Boolean? = null,
        val screenChanged: Boolean = false,
        val contentChanged: Boolean = false,
        val sendButtonStateChanged: Boolean = false,
        val errorShown: Boolean = false,
        /** v1.2.9-test (code 68): 보낸 문구가 비입력창 글자(대화 말풍선·결과)에 실제로 보임. 가장 강한 성공 신호. */
        val sentTextAppeared: Boolean = false,
        /** v1.2.9-test (code 68): 전송 직전 초안이 비어 있지 않았는가(빈 초안 전송 시도는 판정하지 않는다). */
        val draftWasNonEmpty: Boolean = true
    )

    data class Verdict(
        val sentVerified: Boolean,
        val sent: Boolean,
        val status: String,
        val fieldCleared: Boolean?,
        val contentChanged: Boolean,
        val screenChanged: Boolean,
        val sendButtonStateChanged: Boolean,
        val errorShown: Boolean,
        val failedChecks: List<String>,
        val nextActionHint: String,
        /** v1.2.9-test (code 68): 보낸 문구가 화면 글자에 나타났는가. */
        val sentTextAppeared: Boolean = false,
        /** v1.2.9-test (code 68): 자동 재전송(같은 글 다시 탭/재입력)이 안전한가 — 입력창에 초안이 남아 있을 때만 true. */
        val resendAllowed: Boolean = false
    )

    /**
     * 다중 신호 판정 (code 68.4 — Round 2 적대적 리뷰 반영).
     *  - 성공: `sentTextAppeared`(진짜 새 말풍선 — 서비스가 멀티셋 빈도 증가로 계산) 단독,
     *    또는 `fieldCleared==true` + **동반 변화**(contentChanged/screenChanged/sendButtonStateChanged) 중 하나.
     *    → 입력창만 비는 무변화 상태(X 오탑·포커스 이동 오독)의 False Positive를 막는다.
     *  - 거부(veto): 입력창에 글이 그대로 남아 있고 보낸 글이 안 보이면 미전송 → 비검증.
     *  - 그 밖은 미확인(SEND_UNCERTAIN) — 실패로 단정하지 않는다.
     */
    fun verify(e: Evidence): Verdict {
        val appeared = e.sentTextAppeared
        val fieldCleared = e.fieldCleared == true
        val fieldHasText = e.fieldCleared == false
        val change = e.contentChanged || e.screenChanged || e.sendButtonStateChanged
        val checkNoError = !e.errorShown
        val score = (if (appeared) 3 else 0) + (if (fieldCleared) 2 else 0) +
            (if (e.contentChanged) 1 else 0) + (if (e.screenChanged) 1 else 0) +
            (if (e.sendButtonStateChanged) 1 else 0)

        val failed = ArrayList<String>(3)
        if (!e.draftWasNonEmpty) failed.add("empty_draft")
        val veto = fieldHasText && !appeared
        if (!fieldCleared) failed.add(if (e.fieldCleared == null) "field_unreadable" else "field_not_cleared")
        if (!change && !appeared) failed.add("no_screen_or_content_change")
        if (!checkNoError) failed.add("error_shown")
        if (!e.draftWasNonEmpty) failed.add("draft_unknown")

        // v1.2.9-test (code 68.4): fieldCleared 단독(무변화)은 AMBIGUOUS_HOLD — 성공으로 보지 않는다.
        val verified = e.draftWasNonEmpty && checkNoError && !veto && (appeared || (fieldCleared && change))
        val resendAllowed = !verified && e.draftWasNonEmpty && checkNoError && fieldHasText && !appeared
        val hint = when {
            verified ->
                "Send verified (sent_verified=true${if (appeared) ", sent_text_visible=true" else ""}" +
                    "${if (fieldCleared) ", field_cleared=true" else ""}). Report it briefly now; do not repeat the action."
            resendAllowed ->
                "Send NOT verified yet (sent_verified=false, failed=" + failed.joinToString(",") + "), but the text is still " +
                    "in the input field. Check the fresh screen: if the Send button is there, tap it ONCE more (tap_id / tap_text / tap). " +
                    "Do NOT retype the text — only tap Send once more."
            else ->
                "Send NOT confirmed yet (sent_verified=false, failed=" + failed.joinToString(",") + "). The send button was tapped " +
                    "and the draft is no longer readable in the input. Do NOT type or send the same message again — it may already " +
                    "have been sent (avoid a duplicate). Check the latest screen/ui_elements: if the sent text is visible in the " +
                    "conversation (or the input is empty and the send button is gone), it WAS sent — report it briefly and STOP. " +
                    "If it is clearly not sent (an error is shown, or the message is nowhere), tell the user plainly and ask before retrying."
        }
        return Verdict(
            sentVerified = verified,
            sent = verified,
            status = if (verified) ToolStatus.OK else ToolStatus.SEND_UNCERTAIN,
            fieldCleared = e.fieldCleared,
            contentChanged = e.contentChanged,
            screenChanged = e.screenChanged,
            sendButtonStateChanged = e.sendButtonStateChanged,
            errorShown = e.errorShown,
            failedChecks = if (verified) emptyList() else failed,
            nextActionHint = hint,
            sentTextAppeared = appeared,
            resendAllowed = resendAllowed
        )
    }

    private fun norm(s: String): String = s.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun normSent(s: String): String =
        norm(s).replace(Regex("[\\p{Punct}\\u2026]"), " ").replace(Regex("\\s+"), " ").trim()

    /**
     * v1.2.9-test (code 68.4): 화면 글자 목록에서 보낸 문구가 몇 번 나타나는가(멀티셋 빈도).
     * 같은 문구를 두 번째 보낼 때 1→2 증가를 "새 말풍선" 신호로 잡기 위해 필요(R2-01).
     */
    fun sentTextCount(screenTexts: List<String>, sentText: String): Int {
        val t = normSent(sentText)
        if (t.isEmpty()) return 0
        val prefixLen = minOf(t.length, 12)
        val prefix = t.substring(0, prefixLen).trim()
        if (prefix.length < 2) return screenTexts.count { norm(it) == t }
        return screenTexts.count { raw ->
            val s = norm(raw)
            s.isNotEmpty() && (s.contains(prefix) || s.contains(t))
        }
    }

    /** v1.2.9-test (code 68.4): 보낸 문구의 출현 횟수가 before → after 로 **증가**했는가. */
    fun sentTextNewlyAppeared(sentText: String, before: List<String>, after: List<String>): Boolean {
        val t = normSent(sentText)
        if (t.isEmpty()) return false
        val a = sentTextCount(after, sentText)
        if (a == 0) return false
        val b = sentTextCount(before, sentText)
        return a > b
    }

    /**
     * 보낸 문구가 화면 글자 목록(비입력창 텍스트)에 실제로 나타났는지.
     *  - 문구 앞 12자(짧으면 전체)를 접두사로 찾고, 짧은 문구는 전체 포함으로 본다.
     *  - v1.2.9-test (code 68): 구두점·강조 기호를 무시한 공백 정규화 비교도 허용한다.
     */
    fun sentTextAppears(sentText: String, screenTexts: List<String>): Boolean {
        // v1.2.9-test (code 68.1): 보낸 문구의 문장부호·말줄임표를 무시한다("사랑해!" → "사랑해").
        val t = norm(sentText).replace(Regex("[\\p{Punct}\\u2026]"), " ").replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return false
        val prefixLen = minOf(t.length, 12)
        val prefix = t.substring(0, prefixLen).trim()
        if (prefix.length < 2) {
            return screenTexts.any { norm(it) == t }
        }
        return screenTexts.any { raw ->
            val s = norm(raw)
            s.isNotEmpty() && (s.contains(prefix) || s.contains(t))
        }
    }

    /** after 에 새로 등장한(정규화 기준) 비입력창 텍스트 목록. */
    fun newScreenTexts(before: List<String>, after: List<String>): List<String> {
        val old = before.map { norm(it) }.filter { it.isNotEmpty() }.toHashSet()
        return after.filter { it.isNotBlank() && norm(it) !in old }
    }

    private val ERROR_MARKERS: List<String> = listOf(
        "전송 실패", "전송 오류", "메시지 전송 실패", "보내지 못", "전송하지 못", "보낼 수 없", "오류가 발생", "오류 발생", "실패했",
        "다시 시도", "재전송",
        "error", "failed to send", "couldn't send", "could not send", "unable to send", "message not sent", "network error",
        "not delivered", "retry", "try again"
    )

    /** 새로 뜬 짧은 글(토스트·다이얼로그)에 오류 표시가 있는지. 긴 대화 본문은 오류로 보지 않는다. */
    fun containsErrorSign(texts: List<String>): Boolean =
        texts.any { raw ->
            val s = norm(raw)
            s.isNotEmpty() && s.length <= 80 && ERROR_MARKERS.any { it in s }
        }

    /**
     * v1.2.9-test (code 68): 오류 토스트 판정에서 **보낸 문구 자신**을 제외한다.
     * (예: "시험 실패했어"라는 메시지를 보냈는데 그 말풍선을 '전송 실패' 오류로 오인하던 False Negative)
     */
    fun containsErrorSignExcept(texts: List<String>, sentText: String): Boolean {
        val rest = texts.filterNot { sentTextAppears(sentText, listOf(it)) }
        return containsErrorSign(rest)
    }
}
