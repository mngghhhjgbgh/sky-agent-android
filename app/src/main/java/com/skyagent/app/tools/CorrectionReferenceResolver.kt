package com.skyagent.app.tools

import kotlin.math.abs

/**
 * v1.2.9-test (code 64): 정정·구어체 지시어("아니 그거 말고 두 번째", "거기 말고 위에 거") 해석 — 순수 Kotlin.
 *
 * 왜 필요한가: 사용자가 방금 누른(또는 후보로 제시된) 대상을 "그거/저거/위에 거/두 번째"로 가리키거나
 * "아니 말고…"로 정정할 때, 그 대상을 화면의 후보·요소에서 기계적으로 찾아 주지 않으면 모델이
 * 엉뚱한 동작을 이어 받는다.
 *
 * 이 클래스는 최근 1~2턴의 화면 스냅샷(직전에 누른 대상, tap_text 동점 후보, 최신 ui_elements)을 들고
 *  1) 정정 트리거(아니/아냐/말고/그게 아니라/아니라 …)와 순수 취소(아니야 취소/됐어/그만)를 구분하고,
 *  2) 순번(첫 번째/두 번째/마지막) → 직전 후보(없으면 요소) 읽기 순서,
 *  3) 상대 위치(위에 거/아래 거/옆에 거) → 직전에 누른 대상의 좌표 기준 같은 열·행의 최근접 요소
 *  로 후보를 좁힌다. 후보가 0개이거나 2개 이상 동률이면 clarify=true + 짧은 되묻기 힌트를 만든다.
 */
class CorrectionReferenceResolver {

    /** 화면 요소 하나(0~1000 정규화 중심 좌표). */
    data class Candidate(
        val tapId: Int = 0,
        val label: String = "",
        val zone: String = "",
        val rowContext: String = "",
        val cx: Int = 0,
        val cy: Int = 0,
        val ordinal: String = ""
    )

    /** 최근 화면 스냅샷 — 툴 결과 JSON에서 갱신한다. */
    data class Snapshot(
        val lastTapped: Candidate? = null,
        val candidates: List<Candidate> = emptyList(),
        val elements: List<Candidate> = emptyList()
    )

    /** 해석 결과. */
    data class Resolution(
        val isCorrection: Boolean = false,
        val isPureCancel: Boolean = false,
        val targetPhrase: String = "",
        val resolved: List<Candidate> = emptyList(),
        val clarify: Boolean = false,
        val clarifyHint: String = "",
        val clarifyNextStepHint: String = ""
    )

    /** 정정 트리거(compact). */
    private val CORRECTION_CUES: List<String> = listOf(
        "아니", "아냐", "말고", "그게아니라", "그게아니야", "아니라", "틀렸", "틀렷", "잘못"
    )

    /** 순수 취소(compact). */
    private val CANCEL_WORDS: Set<String> = setOf(
        "취소", "취소해", "그만", "그만해", "그만둬", "그만해줘", "됐어", "됐어요", "됐다", "멈춰", "멈춰줘",
        "중지", "중지해", "하지마", "하지마요", "하지마세요", "스탑", "stop", "cancel", "아니야취소", "아니취소", "아니취소해"
    )

    /** 상대 위치 표현(compact). */
    private val UP_CUES: List<String> = listOf("위에거", "위에꺼", "위의거", "위에있는거", "위거", "윗거", "바로위", "위쪽", "위에", "위로")
    private val DOWN_CUES: List<String> = listOf("아래거", "아래에거", "아래꺼", "아래의거", "아래에있는거", "밑에거", "밑에있는거", "밑거", "바로아래", "아래쪽", "아래에", "아래로", "밑에")
    private val RIGHT_CUES: List<String> = listOf("오른쪽거", "오른쪽에거", "오른쪽꺼", "오른쪽에있는거", "옆에거", "옆거", "옆에있는거", "옆에꺼")
    private val LEFT_CUES: List<String> = listOf("왼쪽거", "왼쪽에거", "왼쪽꺼", "왼쪽에있는거")

    /** 순번 표현(compact) → 읽기 순서 인덱스(음수 = 끝에서). */
    private val ORDINALS: List<Pair<String, Int>> = listOf(
        "첫번째" to 0, "첫째" to 0, "1번째" to 0, "1번" to 0, "맨처음" to 0,
        "두번째" to 1, "둘째" to 1, "2번째" to 1, "2번" to 1,
        "세번째" to 2, "셋째" to 2, "3번째" to 2, "3번" to 2,
        "네번째" to 3, "넷째" to 3, "4번째" to 3, "4번" to 3,
        "다섯번째" to 4, "다섯째" to 4, "5번째" to 4, "5번" to 4,
        "마지막" to -1, "맨마지막" to -1, "맨끝" to -1, "끝에거" to -1
    )

    private fun compact(text: String): String =
        text.trim().lowercase().replace(Regex("\\s+"), "").trimEnd('.', '!', '?', '~', '…', ',')

    /** "아니/아냐/말고/그게 아니라/아니라/틀렸어" 같은 정정인가. */
    fun isCorrection(text: String): Boolean {
        val c = compact(text)
        if (c.isEmpty()) return false
        return CORRECTION_CUES.any { c.contains(it) }
    }

    /** "아니야 취소", "됐어", "그만" 같은 순수 취소인가. */
    fun isPureCancel(text: String): Boolean {
        val c = compact(text)
        if (c.isEmpty()) return false
        if (c in CANCEL_WORDS) return true
        if (c.startsWith("아니") && CANCEL_WORDS.any { it != "아니야취소" && it != "아니취소" && c.contains(it) }) return true
        return false
    }

    /** 정정문에서 "말고/아니라" 뒤에 남는 대상 구(句). 없으면 앞쪽 "아니/아냐"를 뗀 나머지. */
    fun targetPhraseOf(text: String): String {
        val t = text.trim()
        val spaced = t.replace(Regex("\\s+"), " ")
        for (marker in listOf("말고", "아니라", "아니고")) {
            val idx = spaced.lastIndexOf(marker)
            if (idx >= 0) return spaced.substring(idx + marker.length).trim().trimStart(',', ' ')
        }
        for (lead in listOf("아니야", "아니", "아냐")) {
            if (spaced.startsWith(lead)) return spaced.removePrefix(lead).trim().trimStart(',', ' ')
        }
        return spaced
    }

    private fun readingOrder(list: List<Candidate>): List<Candidate> =
        list.sortedWith(compareBy<Candidate> { it.cy }.thenBy { it.cx }.thenBy { it.tapId })

    private fun ordinalIndex(compact: String): Int? {
        var best: Pair<String, Int>? = null
        for ((cue, idx) in ORDINALS) {
            if (compact.contains(cue) && (best == null || cue.length > best.first.length)) best = cue to idx
        }
        return best?.second
    }

    /**
     * 발화 + 스냅샷으로 지시어 대상을 해석한다.
     *  - 순번: 직전 후보(candidates) 우선, 없으면 elements 를 읽기 순서로 정렬해 고른다.
     *  - 상대 위치: 직전에 누른 대상(lastTapped) 기준 같은 열(|Δx|≤140)·위/아래 최근접, 같은 행(|Δy|≤80)·좌/우 최근접.
     *  - 결과가 0개이거나 2개 이상 동률이면 clarify=true 와 짧은 되묻기 힌트.
     */
    fun resolve(utterance: String, snapshot: Snapshot): Resolution {
        val correction = isCorrection(utterance)
        if (isPureCancel(utterance)) {
            return Resolution(isCorrection = true, isPureCancel = true)
        }
        if (!correction) return Resolution(isCorrection = false)
        val phrase = targetPhraseOf(utterance)
        val c = compact(phrase)
        if (c.isEmpty()) return Resolution(isCorrection = true)

        // 1) 순번
        ordinalIndex(c)?.let { idx ->
            val source = readingOrder(if (snapshot.candidates.isNotEmpty()) snapshot.candidates else snapshot.elements)
            if (source.isEmpty()) {
                return Resolution(isCorrection = true, targetPhrase = phrase, clarify = true, clarifyHint = "", clarifyNextStepHint = "")
            }
            val pick = if (idx < 0) source.last() else source.getOrNull(idx)
            return if (pick != null) Resolution(isCorrection = true, targetPhrase = phrase, resolved = listOf(pick))
            else Resolution(isCorrection = true, targetPhrase = phrase, clarify = true)
        }

        // 2) 상대 위치
        val dir = when {
            UP_CUES.any { c.contains(it) } -> "up"
            DOWN_CUES.any { c.contains(it) } -> "down"
            RIGHT_CUES.any { c.contains(it) } -> "right"
            LEFT_CUES.any { c.contains(it) } -> "left"
            else -> ""
        }
        if (dir.isNotEmpty()) {
            val anchor = snapshot.lastTapped ?: return Resolution(isCorrection = true, targetPhrase = phrase, clarify = true)
            val pool = snapshot.elements.filter { it !== anchor && !(it.tapId > 0 && it.tapId == anchor.tapId) }
            val found = when (dir) {
                "up" -> pool.filter { abs(it.cx - anchor.cx) <= X_TOL && it.cy <= anchor.cy - MIN_DELTA }
                    .sortedByDescending { it.cy }
                "down" -> pool.filter { abs(it.cx - anchor.cx) <= X_TOL && it.cy >= anchor.cy + MIN_DELTA }
                    .sortedBy { it.cy }
                "right" -> pool.filter { abs(it.cy - anchor.cy) <= Y_TOL && it.cx >= anchor.cx + MIN_DELTA }
                    .sortedBy { it.cx }
                else -> pool.filter { abs(it.cy - anchor.cy) <= Y_TOL && it.cx <= anchor.cx - MIN_DELTA }
                    .sortedByDescending { it.cx }
            }
            if (found.isEmpty()) {
                return Resolution(isCorrection = true, targetPhrase = phrase, clarify = true)
            }
            val first = found.first()
            val tied = found.filter {
                if (dir == "up" || dir == "down") abs(it.cy - first.cy) <= TIE_DELTA else abs(it.cx - first.cx) <= TIE_DELTA
            }
            if (tied.size == 1) return Resolution(isCorrection = true, targetPhrase = phrase, resolved = listOf(first))
            return Resolution(isCorrection = true, targetPhrase = phrase, resolved = tied.take(2), clarify = true)
        }

        return Resolution(isCorrection = true, targetPhrase = phrase)
    }

    /** 해석 결과로 도구 결과에 넣을 짧은 안내(한국어 message / 영어 next_step_hint). */
    fun clarifyMesages(r: Resolution): Pair<String, String> {
        val labels = r.resolved.take(2).map { it.label.ifBlank { "번호표 ${it.tapId}" } }
        val ko = if (labels.isEmpty()) {
            "'${r.targetPhrase.ifBlank { "그거" }}'가 가리키는 대상을 확정하지 못했어요. 핵심 1개만 짧게 물어보세요."
        } else {
            "'${r.targetPhrase}' 후보가 둘 이상이라 확정하지 못했어요(${labels.joinToString(" / ")}). 핵심 1개만 짧게 물어보세요."
        }
        val en = if (labels.isEmpty()) {
            "Could not resolve what the user's reference '${r.targetPhrase}' points to. Ask exactly one short clarifying question naming what you think they meant, then act."
        } else {
            "The user's reference '${r.targetPhrase}' matches more than one element (${labels.joinToString(" / ")}). Ask exactly one short clarifying question naming those candidates, then tap the one they confirm."
        }
        return ko to en
    }

    companion object {
        /** 같은 열로 보는 x 오차(0~1000). */
        const val X_TOL = 140
        /** 같은 행으로 보는 y 오차. */
        const val Y_TOL = 80
        /** 위·아래·좌·우로 인정하는 최소 간격. */
        const val MIN_DELTA = 30
        /** 두 후보가 동률로 보이는 간격. */
        const val TIE_DELTA = 30
    }
}
