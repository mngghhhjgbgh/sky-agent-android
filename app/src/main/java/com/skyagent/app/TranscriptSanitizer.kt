package com.skyagent.app

import java.text.Normalizer

/**
 * v1.1.7: 자막(나 · Sky 말)에 그대로 나오면 안 되는 조각을 걸러 낸다.
 *  - Gemini Live 가 간혹 섞어 보내는 `<noise>`, `<|...|>` 제어 토큰
 *  - NUL·BEL 등 제어문자, 제로폭/양방향 제어문자, BOM, 깨진 유니코드(짝 없는 서로게이트)
 *  - 불완전한 마크다운 강조 기호(`**`, `__`, `` ` `` 등)
 *  - 자막 한 줄 안에서 보기 좋게 줄바꿈·연속 공백을 정리
 *
 * v1.2.3: 자모가 분리된(NFD) 한글을 완성형(NFC)으로 합쳐 자막에 받침·모음이 따로 깨져 보이지 않게 한다.
 * (예: "ㅎㅏㄴ" → "한") 정상 한국어·영어 단어는 그대로 통과한다.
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
        // v1.2.3: 자모가 풀린(NFD) 한글을 완성형(NFC)으로 합친다.
        s = toNfc(s)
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

    /** v1.2.3: 자모가 분리된 한글(NFD)을 완성형(NFC)으로 합친다. 이미 NFC 면 그대로 돌려준다. */
    fun toNfc(input: String): String {
        if (input.isEmpty()) return input
        return try {
            if (Normalizer.isNormalized(input, Normalizer.Form.NFC)) input
            else Normalizer.normalize(input, Normalizer.Form.NFC)
        } catch (_: Throwable) {
            input
        }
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
     * 조각을 기존 누적 텍스트 끝에 이어 붙일 때, 공백이 빠진 경계면 공백을 하나 넣는다.
     *  - 영문/숫자 조각끼리: "hello" + "world" → "hello world"
     *  - 한글 ↔ 영문자 경계: "유튜브" + "Music" → "유튜브 Music"
     *  - 한글 조각끼리·한글과 숫자는 붙여 쓴다: "카카오" + "톡" → "카카오톡", "3" + "개" → "3개"
     */
    fun joinDelta(existing: String, delta: String): String {
        if (delta.isEmpty()) return existing
        if (existing.isEmpty()) return delta
        if (existing.endsWith(" ") || delta.startsWith(" ")) return existing + delta
        val last = existing.last()
        val first = delta.first()
        if (last.isWhitespace() || first.isWhitespace()) return existing + delta
        val lastAsciiAlnum = last.isLetterOrDigit() && last.code < 0x80
        val firstAsciiAlnum = first.isLetterOrDigit() && first.code < 0x80
        val lastAsciiLetter = last.isLetter() && last.code < 0x80
        val firstAsciiLetter = first.isLetter() && first.code < 0x80
        val lastHangul = isHangulSyllable(last)
        val firstHangul = isHangulSyllable(first)
        val needSpace = (lastAsciiAlnum && firstAsciiAlnum) ||
            (lastHangul && firstAsciiLetter) ||
            (lastAsciiLetter && firstHangul)
        return if (needSpace) "$existing $delta" else existing + delta
    }

    private fun isHangulSyllable(c: Char): Boolean = c in '\uAC00'..'\uD7A3'
}
