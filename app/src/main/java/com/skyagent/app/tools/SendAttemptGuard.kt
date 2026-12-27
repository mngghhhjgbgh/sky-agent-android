package com.skyagent.app.tools

/**
 * v1.2.9-test (code 68): **중복 전송·전송 직후 오클릭 하드 가드** — 순수 Kotlin.
 *
 * 제보: 인스타 DM "사랑해" 가 실제로 2번 전송됐고(말풍선 2개) 자막은 "메시지가 전송되지 않았어요" 를 반복,
 * 마지막에는 입력창이 접혀 사라진 전송 버튼 자리의 `+` 버튼을 탭했다.
 *
 *  - `record()`: 전송 시도 결과(`send_checked=true`)를 ToolExecutor 가 기록한다.
 *  - `blockerForRetype()`: 같은 사용자 턴에서 방금 전송 시도한 문구(입력창이 비었거나 검증됨)를
 *    `input_text` 로 다시 입력하려 하면 막는다 → 재입력·재전송 루프 차단.
 *  - `lastClearedAttemptSameTurn()` + `isComposerExtra()`: 방금 전송으로 입력창이 접힌(전송 버튼이 사라진) 뒤
 *    같은 턴에서 첨부·카메라·마이크·스티커·이모지·`+` 같은 컴포저 보조 버튼을 누르려 하면 막는다(오클릭 방지).
 *    앱 하드코딩 없이 일반적인 컴포저 보조 버튼 키워드만 본다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(SendAttemptGuardTest)로 검증한다.
 */
class SendAttemptGuard(
    private val retypeTtlMs: Long = RETYPE_TTL_MS,
    private val composerTtlMs: Long = COMPOSER_TTL_MS
) {

    data class Attempt(
        val text: String,
        val packageName: String = "",
        val atMs: Long,
        /** 응답의 field_cleared: true(비움) / false(글 남음) / null(못 읽음). */
        val fieldCleared: Boolean? = null,
        val sentVerified: Boolean = false,
        /** 입력창에 초안이 남아 있어 재전송 탭이 안전했던 경우. */
        val resendAllowed: Boolean = false,
        val turnId: Long = -1L
    ) {
        val key: String get() = normalizeText(text)
    }

    private val attempts = ArrayDeque<Attempt>()

    @Synchronized
    fun record(attempt: Attempt) {
        if (attempt.text.isBlank()) return
        attempts.addLast(attempt)
        while (attempts.size > MAX_ATTEMPTS) attempts.removeFirst()
    }

    @Synchronized
    fun clear() = attempts.clear()

    @Synchronized
    fun lastAttempt(): Attempt? = attempts.lastOrNull()

    /**
     * v1.2.10 (code 73): 최근 [windowMs] 안에 전송 시도 기록이 하나라도 있는가 —
     * 오클릭·재전송 하드 가드가 발동할 수 없는 흐름에서 tap 좌표의 전체 트리 스캔(resolveTapTargetInfo)을
     * 건너뛰기 위한 저비용 선검사다.
     */
    @Synchronized
    fun hasRecentAttempt(nowMs: Long, windowMs: Long = maxOf(retypeTtlMs, composerTtlMs)): Boolean {
        for (i in attempts.indices.reversed()) {
            val age = nowMs - attempts[i].atMs
            if (age in 0..windowMs) return true
        }
        return false
    }

    /**
     * 같은 사용자 턴에서 방금 전송 시도(초안 비움 또는 검증)한 **같은 문구**를 다시 `input_text` 하려는가.
     * 막아야 하면 그 attempt 를, 아니면 null 을 돌려준다.
     */
    @Synchronized
    fun blockerForRetype(
        text: String,
        packageName: String,
        turnId: Long,
        nowMs: Long,
        repeatAllowed: Boolean = false
    ): Attempt? {
        if (repeatAllowed || text.isBlank()) return null
        val key = normalizeText(text)
        for (i in attempts.indices.reversed()) {
            val a = attempts[i]
            val age = nowMs - a.atMs
            if (age < 0 || age > retypeTtlMs) continue
            if (a.key != key) continue
            if (packageName.isNotBlank() && a.packageName.isNotBlank() &&
                !a.packageName.equals(packageName, ignoreCase = true)
            ) continue
            val sameTurn = turnId < 0L || a.turnId < 0L || a.turnId == turnId
            // v1.2.9-test (code 68.4): 검증된 전송은 같은 턴에서만 재입력 차단(다른 턴의 새 요청은 허용).
            //  검증되지 않은 전송(AMBIGUOUS)은 턴이 바뀌어도 12초간 차단 — "보내졌어?" 질문 뒤 재시도 루프 방지(R2-03).
            val ambiguousRecent = !a.sentVerified && a.fieldCleared != false && age <= AMBIGUOUS_CROSS_TURN_TTL_MS
            if (!sameTurn && !ambiguousRecent) continue
            // 입력창이 비었거나 검증된 전송 → 이미 전송됐을 수 있으므로 재입력 금지.
            // (초안이 그대로 남아 "Send 한 번 더" 가 가능한 경우에는 재입력이 아니라 재탭 안내를 쓴다)
            if (a.sentVerified || a.fieldCleared != false) return a
        }
        return null
    }

    /**
     * v1.2.9-test (code 68.5): 전송 버튼이 사라지지 않고 유지되는 메신저에서, 전송 시도 직후
     * (검증됨 또는 모호) **전송 버튼을 다시 누르려는 탭**을 막는다(R2-03).
     *  - 같은 턴이거나 검증되지 않은 시도면 12초 이내 차단, repeatAllowed 면 해제.
     *  - v1.2.9-test (code 68.5 — R3-03): 다른 앱·다른 문구의 정당한 전송을 막지 않도록,
     *    패키지가 다르면 통과하고, 새 문구가 input_text 로 새로 입력되면(onNewInputText) 이전 시도를 잠금 해제한다.
     */
    @Synchronized
    fun blockerForResendTap(
        turnId: Long,
        packageName: String = "",
        nowMs: Long,
        repeatAllowed: Boolean = false
    ): Attempt? {
        if (repeatAllowed) return null
        for (i in attempts.indices.reversed()) {
            val a = attempts[i]
            val age = nowMs - a.atMs
            if (age < 0 || age > composerTtlMs) continue
            if (packageName.isNotBlank() && a.packageName.isNotBlank() &&
                !a.packageName.equals(packageName, ignoreCase = true)
            ) continue
            if (!(a.sentVerified || a.fieldCleared != false)) continue
            val sameTurn = turnId < 0L || a.turnId < 0L || a.turnId == turnId
            if (!sameTurn && a.sentVerified) continue
            return a
        }
        return null
    }

    /**
     * v1.2.9-test (code 68.5 — R3-03): 다른 문구를 새로 입력했으면 그 이전 문구의 전송 시도 잠금을 풀어
     * 두 번째 메시지의 전송 버튼 탭을 허용한다(같은 문구 재입력은 blockerForRetype 이 먼저 막는다).
     */
    @Synchronized
    fun onNewInputText(text: String, nowMs: Long) {
        val key = normalizeText(text)
        if (key.isEmpty()) return
        attempts.removeAll { it.key != key && nowMs - it.atMs <= retypeTtlMs }
    }

    /**
     * 방금 전송 시도로 입력창이 비었거나(접힘) 검증된 뒤 같은 턴에서, 컴포저 보조 버튼을 누르려는지 판정용.
     * null 이 아니면 그 attempt(최근).
     */
    @Synchronized
    fun lastClearedAttemptSameTurn(turnId: Long, nowMs: Long, packageName: String = ""): Attempt? {
        for (i in attempts.indices.reversed()) {
            val a = attempts[i]
            val age = nowMs - a.atMs
            if (age < 0 || age > composerTtlMs) continue
            if (turnId >= 0L && a.turnId >= 0L && a.turnId != turnId) continue
            // v1.2.10 (code 74): 패키지가 다르면 다른 앱 화면이다 — 카메라 앱 셔터("사진 찍기")처럼
            // 컴포저 보조 버튼과 이름이 비슷한 다른 앱 버튼을 오차단하지 않는다.
            if (packageName.isNotBlank() && a.packageName.isNotBlank() &&
                !a.packageName.equals(packageName, ignoreCase = true)
            ) continue
            if (a.sentVerified || a.fieldCleared != false) return a
        }
        return null
    }

    companion object {
        /** 같은 문구 재입력 차단 기간(ms). */
        const val RETYPE_TTL_MS = 25_000L

        /** 전송 직후 컴포저 보조 버튼 오클릭 차단 기간(ms). */
        const val COMPOSER_TTL_MS = 12_000L

        /** v1.2.9-test (code 68.4): 검증되지 않은 전송의 크로스턴 재시도 차단 기간(ms). */
        const val AMBIGUOUS_CROSS_TURN_TTL_MS = 12_000L

        private const val MAX_ATTEMPTS = 16

        const val REASON_DUPLICATE_SEND = "duplicate_send_blocked"
        const val REASON_COMPOSER_AFTER_SEND = "send_just_completed_composer_button"

        fun normalizeText(text: String): String =
            text.trim().lowercase().replace(Regex("\\s+"), " ").replace(Regex("[^\\p{L}\\p{N}]"), "")

        /** 컴포저 보조 버튼(첨부·카메라·마이크·스티커·이모지·갤러리·+ 등) 힌트. */
        private val COMPOSER_EXTRA_LABELS: List<String> = listOf(
            "추가", "첨부", "카메라", "사진", "이미지", "갤러리", "마이크", "음성", "보이스", "스티커", "이모지", "이모티콘",
            "add", "attach", "attachment", "plus", "camera", "photo", "image", "gallery", "mic", "microphone",
            "voice", "sticker", "emoji", "emoji button"
        )

        private val COMPOSER_EXTRA_ID_TOKENS: List<String> = listOf(
            "add", "attach", "camera", "photo", "gallery", "mic", "voice", "sticker", "emoji", "plus", "more_options",
            "album", "media"
        )

        private val SEND_TOKENS: List<String> = listOf("send", "submit", "paperplane", "paper_plane")

        /**
         * 이 대상이 컴포저 보조 버튼(첨부·카메라·마이크·스티커·이모지·`+`)인가.
         * 전송 버튼(send/submit/종이비행기)이면 절대 true 가 아니다.
         */
        fun isComposerExtra(label: String, desc: String = "", resId: String = "", iconHint: String = ""): Boolean {
            val rid = resId.trim().lowercase()
            val hint = iconHint.trim().lowercase()
            val tokens = rid.split('_', '-', '/', ' ', ':').filter { it.isNotBlank() }
            if (hint in SEND_TOKENS || tokens.any { t -> SEND_TOKENS.any { s -> t == s || t.startsWith(s) } }) return false
            if (hint.isNotEmpty() && COMPOSER_EXTRA_ID_TOKENS.any { it == hint }) return true
            if (tokens.any { t -> COMPOSER_EXTRA_ID_TOKENS.any { k -> t == k || t.startsWith(k) } }) return true
            val labels = listOf(label, desc).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            for (l in labels) {
                if (l.length > 30) continue
                if (SEND_TOKENS.any { it in l }) return false
                if (COMPOSER_EXTRA_LABELS.any { l == it || l.startsWith(it) || (l.contains(it) && l.length <= it.length + 8) }) {
                    return true
                }
            }
            return false
        }

        fun duplicateSendMessage(attempt: Attempt): String = if (attempt.sentVerified) {
            "방금 같은 문구를 이미 전송한 것으로 확인했어요. 중복 발송을 막기 위해 다시 입력하지 않았어요."
        } else {
            "방금 같은 문구를 이미 전송 시도했어요(전송 여부 미확인). 중복 발송을 막기 위해 다시 입력하지 않았어요."
        }

        fun duplicateSendHint(attempt: Attempt): String = if (attempt.sentVerified) {
            "DUPLICATE SEND BLOCKED: \"" + attempt.text.take(30) + "\" was already sent and verified a moment ago, so it was NOT typed again. " +
                "Do NOT resend it and do NOT tap the composer's extra buttons (+, camera, mic, sticker). " +
                "If the sent text is visible in the conversation, report it briefly and STOP." +
                ToolResultPolicy.SILENT_STEP_RULE
        } else {
            // v1.2.9-test (code 68.4): 미확인 상태를 "전송됨"으로 단정하지 않는다(R2-03).
            "DUPLICATE SEND BLOCKED: \"" + attempt.text.take(30) + "\" was already attempted a moment ago and is NOT confirmed, so it was NOT typed again. " +
                "Do NOT resend and do NOT tap the composer's extra buttons (+, camera, mic, sticker). " +
                "Check the latest screen/ui_elements: if the sent text is visible in the conversation, report it briefly and STOP; " +
                "if it is clearly not sent, do NOT claim it was sent — tell the user plainly or ask once before retrying." +
                ToolResultPolicy.SILENT_STEP_RULE
        }

        fun resendTapMessage(attempt: Attempt): String =
            "방금 전송한(또는 전송 시도한) 문구를 중복 발송하지 않도록 전송 버튼을 다시 누르지 않았어요."

        fun resendTapHint(attempt: Attempt): String = if (attempt.sentVerified) {
            "RESEND BLOCKED: this message was just sent and verified. Do not tap Send again — report it briefly and stop." +
                ToolResultPolicy.SILENT_STEP_RULE
        } else {
            "RESEND BLOCKED: a send was just attempted for \"" + attempt.text.take(30) + "\" and is NOT confirmed. " +
                "Do NOT tap Send again or retype it (avoid a duplicate). Check the latest screen/ui_elements: " +
                "if the sent text is visible in the conversation, report it briefly and STOP; otherwise tell the user plainly it is unconfirmed." +
                ToolResultPolicy.SILENT_STEP_RULE
        }

        fun composerAfterSendMessage(label: String): String =
            "방금 전송으로 입력창이 접혀 전송 버튼이 사라진 자리예요('${label.take(30)}'은 전송 버튼이 아니라 첨부·카메라 같은 보조 버튼) — 누르지 않았어요."

        fun composerAfterSendHint(attempt: Attempt): String =
            "This tap did NOT run: a send just went through and the composer collapsed, so this button is an extra composer button " +
                "(attach/camera/mic/sticker), not Send. The message \"" + attempt.text.take(30) + "\" was most likely already sent. " +
                "Do NOT tap composer buttons. Check the screen/ui_elements for the sent message; if it is there, report it briefly and STOP." +
                ToolResultPolicy.SILENT_STEP_RULE
    }
}
