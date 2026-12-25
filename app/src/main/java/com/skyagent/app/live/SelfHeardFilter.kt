package com.skyagent.app.live

/**
 * v1.2.6: 스피커로 나온 AI 음성이 마이크로 되돌아와 inputTranscription(사용자 발화)으로
 * 잘못 들어오는 "자기 발화 전사"를 UI 자막·작업 메모리에서 걸러 내는 보조 필터.
 *
 * 1차 방어는 오디오 업링크 차단(FullDuplexAudioRouter/EchoGate)이 담당한다. 이 필터는 이미
 * 서버가 자기 발화를 사용자 발화로 전사해 보낸 경우에 자막에 "나 · <AI 말>" 이 한 번 더
 * 나타나거나 작업 기록이 오염되는 것을 막는 2차 방어다. (서버가 이미 받은 오디오를 되돌릴 수는 없다.)
 *
 * v1.2.6(code 44) — "제미나이가 말할 때 말하면 거의 못 알아먹는다" 대응(오탐 감소):
 *  - 사용자가 AI 에게 하는 명령("…보내줘", "…열어줘", "…눌러줘", "다음", "맞아")은 에코가 아니라
 *    사용자 발화이므로 [COMMAND_ENDINGS] 로 끝나면 절대 버리지 않는다. (AI 가 방금 같은 단어를 말했어도)
 *  - 모델 오디오가 실제로 재생 중이거나 끝난 직후 [AUDIO_TAIL_MS] 안에는 엄격하게(부분 포함·2-gram 겹침)
 *    검사하지만, 오디오가 한참 전에 끝나고 출력 자막만 남은 구간에는 [POST_AUDIO_MIN_LENGTH] 자 이상의
 *    긴 문장이 통째로 그대로 겹칠 때만 자기 발화로 본다.
 *  - "응·어·아니·그만·멈춰·스탑·stop·wait" 같은 짧은 반응/제어어는 항상 통과시킨다.
 */
class SelfHeardFilter(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxModelChars: Int = MAX_MODEL_CHARS,
    private val similarityThreshold: Double = SIMILARITY_THRESHOLD,
    private val audioTailMs: Long = AUDIO_TAIL_MS
) {

    private val recentModelText = StringBuilder()
    private var lastModelActivityMs: Long = 0L
    private var lastModelAudioMs: Long = 0L

    /** AI 오디오 청크가 재생 대기열에 들어간 시각. */
    @Synchronized
    fun recordModelAudio(nowMs: Long) {
        lastModelAudioMs = maxOf(lastModelAudioMs, nowMs)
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
        // 사용자가 AI 에게 시키는 말은 에코가 아니다 — 같은 단어를 AI 가 방금 말했어도 버리지 않는다.
        if (hasCommandEnding(norm)) return false

        val audioJustPlayed = lastModelAudioMs > 0L && nowMs - lastModelAudioMs in 0L..audioTailMs
        // 오디오 시각 정보가 없으면(테스트·구버전 호출) 기존처럼 엄격하게 검사한다.
        val strict = audioJustPlayed || lastModelAudioMs <= 0L

        if (strict) {
            if (model.contains(norm)) return true
            if (norm.length >= BIGRAM_MIN_LENGTH) {
                val grams = norm.length - 1
                var matched = 0
                for (i in 0 until grams) {
                    if (model.contains(norm.substring(i, i + 2))) matched++
                }
                if (grams > 0 && matched.toDouble() / grams >= similarityThreshold) return true
            }
            return false
        }

        // 모델 오디오가 끝나고 한참 지난 뒤(출력 자막만 남은 구간): 긴 문장이 통째로 그대로 겹칠 때만 버린다.
        if (norm.length >= POST_AUDIO_MIN_LENGTH && model.contains(norm)) return true
        return false
    }

    @Synchronized
    fun reset() {
        recentModelText.setLength(0)
        lastModelActivityMs = 0L
        lastModelAudioMs = 0L
    }

    companion object {
        /** 자기 발화 의심 시간 창: AI 음성/자막 뒤 4.5초. */
        const val DEFAULT_WINDOW_MS = 4_500L
        const val MAX_MODEL_CHARS = 600
        const val SIMILARITY_THRESHOLD = 0.70
        const val MIN_MATCH_LENGTH = 4
        const val BIGRAM_MIN_LENGTH = 4

        /** 모델 오디오가 끝난 직후 이 시간 안에는 엄격하게 자기 발화를 검사한다. */
        const val AUDIO_TAIL_MS = 800L

        /** 오디오가 끝난 뒤(자막만 남은 구간)에는 이 길이 이상의 문장이 통째로 겹칠 때만 버린다. */
        const val POST_AUDIO_MIN_LENGTH = 8

        /** 사용자가 AI 에게 명령하는 말의 끝맺음 — 에코로 버리지 않는다. */
        val COMMAND_ENDINGS: List<String> = listOf(
            "해줘", "해줘요", "해주세요", "해줄래", "주세요", "줘요", "줘",
            "열어", "열어줘", "보내", "보내줘", "눌러", "눌러줘", "켜줘", "꺼줘",
            "틀어", "틀어줘", "찾아", "찾아줘", "검색해", "검색해줘", "보여줘",
            "알려줘", "읽어줘", "말해줘", "답장해", "답장해줘", "전송해", "전송해줘",
            "그만해", "그만해줘", "취소해", "중지해", "됐어", "됐어요", "되지마", "하지마", "하지 마",
            "다시", "다음", "이전", "그만", "멈춰", "취소", "맞아", "한번더", "한번만"
        )

        /** 짧은 반응·제어어(정규화: 한글/영문/숫자만) — 자기 발화로 오인해 버리지 않는다. */
        val SHORT_ALLOWED: Set<String> = setOf(
            "응", "어", "아", "네", "예", "아니", "아니야", "아냐", "맞아", "맞아요",
            "그만", "그만해", "멈춰", "스탑", "잠깐", "취소", "됐어", "됐어요",
            "다시", "다음", "이전", "보내", "열어", "눌러",
            // v1.2.9-test (code 64): 정정·확인·지시어 답변("아니", "말고", "위에 거", "두 번째" …)이
            //  AI 가 방금 한 말과 겹쳐도 사용자 발화로 통과시킨다.
            "말고", "위에거", "아래거", "밑에거", "옆에거", "두번째", "첫번째", "세번째", "마지막",
            "그거", "저거", "그게", "아니고", "아니라", "근데", "그리고", "잠시만",
            "stop", "wait", "no", "yes", "ok", "okay", "cancel", "hold"
        )

        fun hasCommandEnding(norm: String): Boolean = COMMAND_ENDINGS.any { norm.endsWith(it) }

        fun normalize(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text.lowercase()) {
                if (ch in 'a'..'z' || ch in '0'..'9' || ch in '\uAC00'..'\uD7A3') sb.append(ch)
            }
            return sb.toString()
        }
    }
}
