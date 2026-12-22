package com.skyagent.app.tools

/**
 * v1.2.6 (code 47): "보내기" 전송 3중 검증 순수 정책.
 *
 * 증상 ①("전송 안 했는데 전송했다 함")의 근본 수정:
 *  - 예전에는 `fieldCleared == true` 하나만으로 sent=true 를 판정했고, tap/tap_id/tap_text 로 전송 버튼을
 *    누른 경로에는 검증이 아예 없었다.
 *  - 이제 전송 시도 뒤 세 가지 신호를 모두 모아 판정한다:
 *      ① 입력창이 비었는가 (fieldCleared == true — 같은 입력창 기준)
 *      ② 화면/대화에 변화가 있었는가 (contentChanged || screenChanged || sendButtonStateChanged)
 *      ③ 오류 토스트·다이얼로그가 뜨지 않았는가 (errorShown == false)
 *    셋 중 하나라도 미충족이거나 확인 불가(null)면 `send_uncertain` 으로 정직하게 보고한다.
 *  - 전송 확인(sent_verified=true)이 됐을 때만 sent=true·completed_action=true·not_done_yet=false.
 *
 * Android 의존성이 없어 JVM 단위 테스트(SendVerificationPolicyTest · UiReadPolicyTest)에서 검증한다.
 */
object SendVerificationPolicy {

    /** verify() 에 넘기는 관측 증거. 알 수 없는 값은 null 로 둔다. */
    data class Evidence(
        val fieldCleared: Boolean? = null,
        val screenChanged: Boolean = false,
        val contentChanged: Boolean = false,
        val sendButtonStateChanged: Boolean = false,
        val errorShown: Boolean = false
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
        val nextActionHint: String
    )

    /**
     * 3중 검증.
     *  - check1: 입력창이 실제로 비었다 (fieldCleared == true; null/false 모두 실패)
     *  - check2: 대화/화면 변화 신호 중 하나 이상 (새 말풍선·보낸 글자 등장·화면 변경·전송 버튼 상태 변화)
     *  - check3: 오류 표시 없음
     */
    fun verify(e: Evidence): Verdict {
        val checkField = e.fieldCleared == true
        val checkChange = e.contentChanged || e.screenChanged || e.sendButtonStateChanged
        val checkNoError = !e.errorShown
        val verified = checkField && checkChange && checkNoError
        val failed = ArrayList<String>(3)
        if (!checkField) failed.add(if (e.fieldCleared == null) "field_unreadable" else "field_not_cleared")
        if (!checkChange) failed.add("no_screen_or_content_change")
        if (!checkNoError) failed.add("error_shown")
        return Verdict(
            sentVerified = verified,
            sent = verified,
            status = if (verified) ToolStatus.OK else ToolStatus.SEND_UNCERTAIN,
            fieldCleared = e.fieldCleared,
            contentChanged = e.contentChanged,
            screenChanged = e.screenChanged,
            sendButtonStateChanged = e.sendButtonStateChanged,
            errorShown = e.errorShown,
            failedChecks = failed,
            nextActionHint = if (verified) {
                "Send verified (sent_verified=true). Report it briefly now; do not repeat the action."
            } else {
                "Send NOT verified (sent_verified=false, failed=" + failed.joinToString(",") + "). " +
                    "Do NOT say it was sent. Check the latest screen/ui_elements: if the input still holds the text " +
                    "tap the Send button again (action_buttons / tap_id), if a send error is shown report it, " +
                    "or tell the user plainly it has not been sent yet."
            }
        )
    }

    private fun norm(s: String): String = s.trim().replace(Regex("\\s+"), " ").lowercase()

    /**
     * 보낸 문구가 화면 글자 목록(비입력창 텍스트)에 실제로 나타났는지.
     *  - 문구 앞 12자(짧으면 전체)를 접두사로 찾고, 짧은 문구는 전체 포함으로 본다.
     */
    fun sentTextAppears(sentText: String, screenTexts: List<String>): Boolean {
        val t = norm(sentText)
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
        "전송 실패", "보내지 못", "전송하지 못", "보낼 수 없", "오류가 발생", "오류 발생", "실패했",
        "error", "failed to send", "couldn't send", "could not send", "unable to send", "message not sent", "network error"
    )

    /** 새로 뜬 짧은 글(토스트·다이얼로그)에 오류 표시가 있는지. 긴 대화 본문은 오류로 보지 않는다. */
    fun containsErrorSign(texts: List<String>): Boolean =
        texts.any { raw ->
            val s = norm(raw)
            s.isNotEmpty() && s.length <= 80 && ERROR_MARKERS.any { it in s }
        }
}
