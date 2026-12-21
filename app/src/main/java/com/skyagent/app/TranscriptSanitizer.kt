package com.skyagent.app

/**
 * v1.1.7: 자막(나 · Sky 말)에 그대로 나오면 안 되는 조각을 걸러 낸다.
 *  - Gemini Live 가 간혹 섞어 보내는 `<noise>`, `<|...|>` 제어 토큰
 *  - NUL·BEL 등 제어문자, 제로폭/양방향 제어문자, BOM, 깨진 유니코드(짝 없는 서로게이트)
 *  - 불완전한 마크다운 강조 기호(`**`, `__`, `` ` `` 등)
 *  - 자막 한 줄 안에서 보기 좋게 줄바꿈·연속 공백을 정리
 */
object TranscriptSanitizer {

    private val ANGLE_TAG_RE = Regex("<\\|[^|<>]{0,48}\\|>|<noise>|</noise>|<\\s*noise\\s*>", RegexOption.IGNORE_CASE)
    private val CONTROL_RE = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F-\\u009F]")
    private val INVISIBLE_RE = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF]")
    private val MARKDOWN_RE = Regex("\\*\\*|__|~~|`{1,3}")
    private val SPACE_RUN_RE = Regex("[ \\t\\u00A0]{2,}")

    /** 수신 조각(delta)용: 제어 토큰·제어문자·깨진 유니코드·마크다운 기호를 제거한다. (문장부호·줄바꿈은 유지) */
    fun cleanDelta(raw: String): String {
        if (raw.isEmpty()) return ""
        var s = fixSurrogates(raw)
        s = ANGLE_TAG_RE.replace(s, "")
        s = CONTROL_RE.replace(s, "")
        s = INVISIBLE_RE.replace(s, "")
        s = s.replace('\u00A0', ' ')
        s = MARKDOWN_RE.replace(s, "")
        // 조각 사이 공백 정리 (줄바꿈은 보존)
        s = s.replace(SPACE_RUN_RE, " ")
        return s
    }

    /** 누적된 전체 자막용: delta 정리 + 줄바꿈·연속 공백을 공백 하나로 접고 양끝을 다듬는다. */
    fun cleanDisplay(raw: String): String {
        if (raw.isEmpty()) return ""
        var s = cleanDelta(raw)
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    /** 짝 없는(깨진) UTF-16 서로게이트를 제거한다. */
    fun fixSurrogates(input: String): String {
        var needsFix = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < input.length && Character.isLowSurrogate(input[i + 1])) {
                    i += 2
                    continue
                }
                needsFix = true
                break
            } else if (Character.isLowSurrogate(c)) {
                needsFix = true
                break
            }
            i++
        }
        if (!needsFix) return input
        val sb = StringBuilder(input.length)
        i = 0
        while (i < input.length) {
            val c = input[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < input.length && Character.isLowSurrogate(input[i + 1])) {
                    sb.append(c).append(input[i + 1])
                    i += 2
                    continue
                }
                // 짝 없는 상위 서로게이트 — 버린다.
                i++
                continue
            }
            if (Character.isLowSurrogate(c)) {
                i++
                continue
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /**
     * 조각을 기존 누적 텍스트 끝에 이어 붙일 때, 영문/숫자 조각 사이에 공백이 빠져 있으면 하나 넣는다.
     * (예: "hello" + "world" → "hello world", 한국어 조각은 그대로 이어 붙인다)
     */
    fun joinDelta(existing: String, delta: String): String {
        if (delta.isEmpty()) return existing
        if (existing.isEmpty()) return delta
        val last = existing.last()
        val first = delta.first()
        val needSpace = (last.isLetterOrDigit() && last.code < 0x80) &&
            (first.isLetterOrDigit() && first.code < 0x80) &&
            !existing.endsWith(" ") && !delta.startsWith(" ")
        return if (needSpace) "$existing $delta" else existing + delta
    }
}
