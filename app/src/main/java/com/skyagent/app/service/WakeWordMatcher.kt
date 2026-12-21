package com.skyagent.app.service

/**
 * v1.1.3: 호출 이름(웨이크 워드) 매칭 유틸.
 *  - "스카이", "스카이야", "구름아", "스카이님", "헤이 스카이", "스카이, 카메라 열어"처럼
 *    이름 뒤에 조사(야/아/이/님/이야…)가 붙거나 앞뒤에 다른 말·문장부호가 있어도 인식한다.
 *  - 인식 문장에서 이름 뒤에 남은 명령(예: "카메라 열어줘")을 함께 돌려주어, 에이전트가 이어서 처리하게 한다.
 *  - "스카이프", "스카이림"처럼 이름이 다른 단어의 일부로만 들어간 경우는 조사가 붙지 않았으므로 무시한다.
 */
object WakeWordMatcher {

    data class Match(val name: String, val remainder: String)

    private fun normalize(text: String): String = buildString {
        for (c in text.lowercase()) {
            if (c.isLetterOrDigit()) append(c)
        }
    }

    private fun hasBatchim(ch: Char): Boolean {
        val code = ch.code
        if (code !in 0xAC00..0xD7A3) return false
        return (code - 0xAC00) % 28 != 0
    }

    /** 이름 끝 글자의 받침에 맞는 조사 후보(긴 것부터). 예: 스카이 → 야, 구름 → 아 */
    private fun particlesFor(name: String): List<String> {
        val last = name.lastOrNull() ?: return emptyList()
        return if (last in '\uAC00'..'\uD7A3' && hasBatchim(last)) {
            listOf("님아", "이야", "아야", "님", "아", "이", "씨")
        } else {
            listOf("님아", "이야", "님", "야", "아", "씨")
        }
    }

    private fun isSeparator(c: Char): Boolean =
        c.isWhitespace() || c in ",.!?~…·'\"`()[]{}<>-_:;"

    /**
     * text 안에서 names 중 하나가 불렸는지 확인한다.
     * 일치하면 그 이름과, 이름 뒤에 남은 명령(원문 기준)을 돌려준다. 아니면 null.
     */
    fun match(text: String, names: List<String>): Match? {
        if (text.isBlank()) return null
        val original = text.lowercase()
        val compact = normalize(original)
        if (compact.isEmpty()) return null

        // 정규화 문자열의 각 글자가 원문의 어느 위치에서 왔는지 기록한다.
        val origIndices = IntArray(compact.length)
        var n = 0
        for (i in original.indices) {
            if (original[i].isLetterOrDigit()) {
                if (n < origIndices.size) origIndices[n] = i
                n++
            }
        }

        // 더 긴 이름을 먼저 확인해 "스카이"와 "스카이님" 같은 이름이 겹쳐도 긴 쪽을 택한다.
        val ordered = names.map { it.trim() }.filter { it.isNotEmpty() }.sortedByDescending { it.length }
        for (rawName in ordered) {
            val nameNorm = normalize(rawName)
            if (nameNorm.isEmpty()) continue
            var searchFrom = 0
            while (true) {
                val at = compact.indexOf(nameNorm, searchFrom)
                if (at < 0) break
                val lastCompact = at + nameNorm.length - 1
                val endIndex = if (lastCompact in origIndices.indices) origIndices[lastCompact] + 1 else original.length
                var rest = original.substring(endIndex)

                if (rest.isNotEmpty() && !isSeparator(rest[0])) {
                    // 이름에 바로 붙여 말한 경우에만 조사를 떼어 낸다. (예: "스카이야", "구름아")
                    val particle = particlesFor(nameNorm).firstOrNull { rest.startsWith(it) }
                    if (particle == null) {
                        // "스카이프", "스카이림"처럼 다른 단어의 일부 — 이 위치는 건너뛴다.
                        searchFrom = at + 1
                        continue
                    }
                    rest = rest.substring(particle.length)
                }
                var start = 0
                while (start < rest.length && isSeparator(rest[start])) start++
                val remainder = rest.substring(start).trim()
                return Match(rawName, remainder)
            }
        }
        return null
    }
}
