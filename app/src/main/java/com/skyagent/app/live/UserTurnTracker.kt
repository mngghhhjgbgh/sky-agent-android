package com.skyagent.app.live

/**
 * v1.2.6: 사용자의 "새 요청 한 턴"의 시작을 판정하는 순수 Kotlin 트래커.
 *
 * Gemini Live 의 inputTranscription 은 조각(delta)으로 오고, turnComplete/interrupted 뒤에
 * 다음 사용자 발화가 새 턴이 된다. 턴이 바뀌면 ToolExecutor 의 턴 단위 중복 차단이 풀리므로
 * "같은 도구 재실행이 정상인 경우(사용자가 다시 요청)"와 "같은 턴 안의 중복 호출"을 정확히 가른다.
 *
 *  - 첫 조각 / turnComplete·interrupted 뒤 첫 조각 / [inactivityGapMs] 이상 조용하다가 온 조각 → 새 턴
 *  - 새 턴의 발화가 직전 사용자 발화와 같거나 "다시·한 번 더·두 번·again·once more" 같은 반복 표현을
 *    담으면 repeatAllowed=true (ToolExecutor 가 이전 명령 기록을 비워 정상 재실행을 허용한다)
 */
class UserTurnTracker(
    private val inactivityGapMs: Long = DEFAULT_INACTIVITY_GAP_MS,
    private val maxTextChars: Int = MAX_TEXT_CHARS
) {

    data class TurnEvent(val newTurn: Boolean, val repeatAllowed: Boolean)

    private var awaitingNewTurn: Boolean = true
    private var lastDeltaAtMs: Long = 0L
    private val currentText = StringBuilder()
    private var previousText: String = ""
    private var repeatSignaled: Boolean = false

    /** 음성 입력 자막 조각(inputTranscription delta)이 도착했을 때 호출한다. */
    @Synchronized
    fun onInputDelta(text: String, nowMs: Long): TurnEvent {
        if (text.isBlank()) return TurnEvent(false, false)
        val gap = lastDeltaAtMs > 0L && nowMs - lastDeltaAtMs > inactivityGapMs
        val newTurn = awaitingNewTurn || gap
        if (newTurn) {
            commitCurrentAsPrevious()
            currentText.setLength(0)
            awaitingNewTurn = false
            repeatSignaled = false
        }
        if (currentText.length < maxTextChars) currentText.append(text)
        lastDeltaAtMs = nowMs
        var allowRepeat = false
        if (!repeatSignaled && isRepeatRequest(currentText.toString(), previousText)) {
            repeatSignaled = true
            allowRepeat = true
        }
        return TurnEvent(newTurn = newTurn || allowRepeat, repeatAllowed = allowRepeat)
    }

    /** 채팅 텍스트 전송(sendUserText)처럼 완성된 새 요청이 들어왔을 때 호출한다. */
    @Synchronized
    fun onChatText(text: String, nowMs: Long): TurnEvent {
        val t = text.trim()
        if (t.isEmpty()) return TurnEvent(false, false)
        val allowRepeat = isRepeatRequest(t, previousText)
        commitCurrentAsPrevious()
        currentText.setLength(0)
        if (currentText.length < maxTextChars) currentText.append(t)
        awaitingNewTurn = false
        lastDeltaAtMs = nowMs
        repeatSignaled = allowRepeat
        return TurnEvent(newTurn = true, repeatAllowed = allowRepeat)
    }

    /** 모델 턴이 정상 종료됐을 때(turnComplete). 다음 입력 조각은 새 사용자 턴으로 본다. */
    @Synchronized
    fun onModelTurnComplete() {
        awaitingNewTurn = true
    }

    /** 모델 발화가 끊겼을 때(interrupted). 다음 입력 조각은 새 사용자 턴으로 본다. */
    @Synchronized
    fun onModelInterrupted() {
        awaitingNewTurn = true
    }

    @Synchronized
    fun currentUtterance(): String = currentText.toString()

    @Synchronized
    fun previousUtterance(): String = previousText

    @Synchronized
    fun reset() {
        awaitingNewTurn = true
        lastDeltaAtMs = 0L
        currentText.setLength(0)
        previousText = ""
        repeatSignaled = false
    }

    private fun commitCurrentAsPrevious() {
        val norm = normalize(currentText.toString())
        if (norm.isNotEmpty()) previousText = norm
    }

    companion object {
        /** 같은 발화의 자막 조각 사이 허용 간격: v1.2.10-test (code 77) 1.8초 → 3.5초. 말 중간 숨고르기·생각 사이 멈춤에서
         *  한 문장이 두 턴으로 쪼개져 앞 조각 맥락이 사라지는 것을 막는다. 모델 turnComplete·interrupted 뒤에는
         *  onModelTurnComplete/onModelInterrupted 가 awaitingNewTurn=true 로 강제 경계를 만들기 때문에
         *  "AI 응답 뒤 새 발화"는 간격과 무관하게 항상 새 턴이다(Gemini Round 1). */
        const val DEFAULT_INACTIVITY_GAP_MS = 3_500L

        const val MAX_TEXT_CHARS = 240

        /** 새 발화가 반복 요청임을 나타내는 표현(소문자·공백 정리 후 부분 일치). */
        val REPEAT_CUES: List<String> = listOf(
            "다시", "한 번 더", "한번 더", "두 번", "두번", "연속",
            "again", "once more", "one more", "twice", "repeat"
        )

        /** 한글·영문·숫자만 남기고 공백·문장부호를 제거해 비교를 쉽게 만든다. */
        fun normalize(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text.lowercase()) {
                if (ch in 'a'..'z' || ch in '0'..'9' || ch in '\uAC00'..'\uD7A3') sb.append(ch)
            }
            return sb.toString()
        }

        /**
         * [text] 가 직전 발화와 같은 내용이거나 반복을 명시하는 표현을 담았는지 판정한다.
         * @param previousText [normalize] 된 직전 사용자 발화
         */
        fun isRepeatRequest(text: String, previousText: String): Boolean {
            val norm = normalize(text)
            if (norm.isEmpty()) return false
            if (previousText.isNotEmpty()) {
                if (norm == previousText) return true
                if (previousText.length >= 2 && norm.contains(previousText)) return true
            }
            val spaced = text.lowercase().replace(Regex("\\s+"), " ").trim()
            for (cue in REPEAT_CUES) {
                if (spaced.contains(cue)) return true
            }
            return false
        }
    }
}
