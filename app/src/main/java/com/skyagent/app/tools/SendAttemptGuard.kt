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
            if (turnId >= 0L && a.turnId >= 0L && a.turnId != turnId) continue
            if (packageName.isNotBlank() && a.packageName.isNotBlank() &&
                !a.packageName.equals(packageName, ignoreCase = true)
            ) continue
            // 입력창이 비었거나 검증된 전송 → 이미 전송됐을 수 있으므로 재입력 금지.
            // (초안이 그대로 남아 "Send 한 번 더" 가 가능한 경우에는 재입력이 아니라 재탭 안내를 쓴다)
            if (a.sentVerified || a.fieldCleared != false) return a
        }
        return null
    }

    /**
     * 방금 전송 시도로 입력창이 비었거나(접힘) 검증된 뒤 같은 턴에서, 컴포저 보조 버튼을 누르려는지 판정용.
     * null 이 아니면 그 attempt(최근).
     */
    @Synchronized
    fun lastClearedAttemptSameTurn(turnId: Long, nowMs: Long): Attempt? {
        for (i in attempts.indices.reversed()) {
            val a = attempts[i]
            val age = nowMs - a.atMs
            if (age < 0 || age > composerTtlMs) continue
            if (turnId >= 0L && a.turnId >= 0L && a.turnId != turnId) continue
            if (a.sentVerified || a.fieldCleared != false) return a
        }
        return null
    }

    companion object {
        /** 같은 문구 재입력 차단 기간(ms). */
        const val RETYPE_TTL_MS = 25_000L

        /** 전송 직후 컴포저 보조 버튼 오클릭 차단 기간(ms). */
        const val COMPOSER_TTL_MS = 12_000L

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

        fun duplicateSendMessage(attempt: Attempt): String =
            "방금 같은 문구를 이미 전송 시도했어요(입력창 비움/검증 상태). 중복 발송을 막기 위해 다시 입력하지 않았어요."

        fun duplicateSendHint(attempt: Attempt): String =
            "DUPLICATE SEND BLOCKED: \"" + attempt.text.take(30) + "\" was already sent/attempted a moment ago, so it was NOT typed again. " +
                "Do NOT resend it and do NOT tap the composer's extra buttons (+, camera, mic, sticker). " +
                "Check the latest screen/ui_elements: if the sent text is visible in the conversation, it WAS sent — report it briefly and STOP. " +
                "If you can see it was NOT sent, tell the user plainly instead of resending automatically. " +
                ToolResultPolicy.NO_INTERNAL_TERMS_SPEECH_RULE

        fun composerAfterSendMessage(label: String): String =
            "방금 전송으로 입력창이 접혀 전송 버튼이 사라진 자리예요('${label.take(30)}'은 전송 버튼이 아니라 첨부·카메라 같은 보조 버튼) — 누르지 않았어요."

        fun composerAfterSendHint(attempt: Attempt): String =
            "This tap did NOT run: a send just went through and the composer collapsed, so this button is an extra composer button " +
                "(attach/camera/mic/sticker), not Send. The message \"" + attempt.text.take(30) + "\" was most likely already sent. " +
                "Do NOT tap composer buttons. Check the screen/ui_elements for the sent message; if it is there, report it briefly and STOP." +
                ToolResultPolicy.NO_INTERNAL_TERMS_SPEECH_RULE
    }
}
