package com.skyagent.app.live

/**
 * v1.2.6: 스피커로 나온 AI 음성이 마이크로 되돌아와 inputTranscription(사용자 발화)으로
 * 잘못 들어오는 "자기 발화 전사"를 UI 자막·작업 메모리에서 걸러 내는 보조 필터.
 *
 * 1차 방어는 오디오 업링크 차단(FullDuplexAudioRouter/EchoGate)이 담당한다. 이 필터는 이미
 * 서버가 자기 발화를 사용자 발화로 전사해 보낸 경우에 자막에 "나 · <AI 말>" 이 한 번 더
 * 나타나거나 작업 기록이 오염되는 것을 막는 2차 방어다. (서버가 이미 받은 오디오를 되돌릴 수는 없다.)
 *
 *  - 최근 [windowMs] 안에 AI 음성/출력 자막이 있었고,
 *  - 들어온 입력 조각이 최근 AI 출력 텍스트에 그대로 포함되거나 문자 2-gram 이 [similarityThreshold]
 *    이상 겹치면 자기 발화로 본다.
 *  - "응·어·아니·그만·멈춰·스탑·stop·wait" 같은 짧은 반응/제어어는 항상 통과시킨다.
 */
class SelfHeardFilter(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxModelChars: Int = MAX_MODEL_CHARS,
    private val similarityThreshold: Double = SIMILARITY_THRESHOLD
) {

    private val recentModelText = StringBuilder()
    private var lastModelActivityMs: Long = 0L

    /** AI 오디오 청크가 재생 대기열에 들어간 시각. */
    @Synchronized
    fun recordModelAudio(nowMs: Long) {
        lastModelActivityMs = maxOf(lastModelActivityMs, nowMs)
    }

    /** AI 출력 자막(outputTranscription) 조각. 최근 AI 말을 이어 붙여 기억한다. */
    @Synchronized
    fun recordModelText(text: String, nowMs: Long) {
        val norm = normalize(text)
        if (norm.isEmpty()) return
        lastModelActivityMs = maxOf(lastModelActivityMs, nowMs)
        recentModelText.append(norm)
        if (recentModelText.length > maxModelChars) {
            recentModelText.delete(0, recentModelText.length - maxModelChars)
        }
    }

    /** 입력 자막(inputTranscription) 조각이 자기 발화인지 판정한다. true면 자막·메모리에서 버린다. */
    @Synchronized
    fun isSelfHeard(input: String, nowMs: Long): Boolean {
        val norm = normalize(input)
        if (norm.length < MIN_MATCH_LENGTH) return false
        if (norm in SHORT_ALLOWED) return false
        if (lastModelActivityMs <= 0L || nowMs - lastModelActivityMs > windowMs) return false
        val model = recentModelText.toString()
        if (model.isEmpty()) return false
        if (model.contains(norm)) return true
        if (norm.length >= 4) {
            val grams = norm.length - 1
            var matched = 0
            for (i in 0 until grams) {
                if (model.contains(norm.substring(i, i + 2))) matched++
            }
            if (grams > 0 && matched.toDouble() / grams >= similarityThreshold) return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        recentModelText.setLength(0)
        lastModelActivityMs = 0L
    }

    companion object {
        /** 자기 발화 의심 시간 창: AI 음성/자막 뒤 4.5초. */
        const val DEFAULT_WINDOW_MS = 4_500L
        const val MAX_MODEL_CHARS = 600
        const val SIMILARITY_THRESHOLD = 0.70
        const val MIN_MATCH_LENGTH = 4

        /** 짧은 반응·제어어(정규화: 한글/영문/숫자만) — 자기 발화로 오인해 버리지 않는다. */
        val SHORT_ALLOWED: Set<String> = setOf(
            "응", "어", "아", "네", "예", "아니", "아니야", "맞아", "맞아요",
            "그만", "그만해", "멈춰", "스탑", "잠깐", "취소", "됐어", "됐어요",
            "stop", "wait", "no", "yes", "ok", "okay", "cancel", "hold"
        )

        fun normalize(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text.lowercase()) {
                if (ch in 'a'..'z' || ch in '0'..'9' || ch in '\uAC00'..'\uD7A3') sb.append(ch)
            }
            return sb.toString()
        }
    }
}
