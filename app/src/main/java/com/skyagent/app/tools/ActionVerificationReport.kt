package com.skyagent.app.tools

/**
 * v1.2.9-test (code 64): "했어요" 조기 보고·오탭 검증 신호 — 순수 Kotlin.
 *
 * 프롬프트 글자 수를 쓰지 않고 도구 결과 JSON 에 검증 신호를 더한다.
 *  - target_match: 모델이 요청한 글자(tap_text 의 text)와 실제로 눌린 요소(tapped_target 의 label·res_id)의
 *    일치 정도 — EXACT / PARTIAL / MISMATCH / UNVERIFIED.
 *  - ui_fingerprint_changed: 상위 20개 ui_elements 의 (text|desc|zone) + foreground_app + 포커스 입력창 길이로
 *    만든 구조 해시가 직전 스냅샷과 달라졌는지. 시계·배터리·광고 배너 애니메이션 때문에 screen_changed 만 true 가
 *    되는 거짓 양성을 걸러 낸다.
 *  - 두 신호가 나쁘면(오탭 또는 UI 구조 그대로) next_step_hint 뒤에 짧은 경고 문장을 동적으로 붙인다.
 */
object ActionVerificationReport {

    const val EXACT = "EXACT"
    const val PARTIAL = "PARTIAL"
    const val MISMATCH = "MISMATCH"
    const val UNVERIFIED = "UNVERIFIED"

    /** 지문에 넣는 최대 요소 수. */
    const val MAX_ELEMENTS = 20

    const val WARNING_TARGET_MISMATCH =
        " WARNING: target_match=MISMATCH — the element that was actually tapped does not match what the user asked for. " +
            "Do NOT report success. Check the fresh screen: undo it (press_back) or find and tap the right element."

    const val WARNING_UI_UNCHANGED =
        " WARNING: ui_fingerprint_changed=false — the visible UI structure did not change after this action. " +
            "Do NOT claim the goal is done; check the latest ui_elements and take the next needed step or say it is not done yet."

    data class Element(val text: String = "", val desc: String = "", val zone: String = "")

    private fun norm(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun compact(s: String): String = norm(s).replace(" ", "")

    /**
     * 요청 글자(requested)와 실제 누른 요소(tappedLabel·tappedResId)의 일치 정도.
     *  - 한쪽이 비었으면 UNVERIFIED(판정 불가)
     *  - 같은 글자 → EXACT, 포함 관계(2자 이상) → PARTIAL, 겹치는 낱말(2자 이상) → PARTIAL, 그 밖 → MISMATCH
     */
    fun targetMatch(requested: String, tappedLabel: String, tappedResId: String = ""): String {
        val r = compact(requested)
        if (r.isEmpty()) return UNVERIFIED
        val labels = listOf(compact(tappedLabel), compact(tappedResId)).filter { it.isNotEmpty() }
        if (labels.isEmpty()) return UNVERIFIED
        for (l in labels) {
            if (l == r) return EXACT
        }
        for (l in labels) {
            if (r.length >= 2 && l.length >= 2 && (l.contains(r) || r.contains(l))) return PARTIAL
        }
        val rt = norm(requested).split(" ").filter { it.length >= 2 }
        if (rt.isNotEmpty() && labels.any { l -> rt.any { l.contains(compact(it)) } }) return PARTIAL
        return MISMATCH
    }

    /** 상위 20개 요소 + 포그라운드 앱 + 포커스 입력창 길이의 구조 해시. */
    fun uiFingerprint(elements: List<Element>, foregroundApp: String, focusedInputLength: Int): Long {
        var h = 1125899906842597L
        val top = elements.take(MAX_ELEMENTS)
        h = 31L * h + norm(foregroundApp).hashCode()
        h = 31L * h + focusedInputLength
        h = 31L * h + top.size
        for (e in top) {
            val key = norm(e.text) + "|" + norm(e.desc) + "|" + norm(e.zone)
            h = 31L * h + key.hashCode()
        }
        return h
    }

    /** 이전 지문과 비교한 "구조가 바뀌었는지" — 이전 지문을 모르면 null. */
    fun fingerprintChanged(previous: Long?, current: Long): Boolean? {
        if (previous == null) return null
        return previous != current
    }

    /**
     * 도구 결과의 next_step_hint 끝에 붙일 경고. (둘 다 나쁘면 오탭 경고를 우선)
     * @param targetMatch 이번 호출의 target_match 값(없으면 빈 문자열)
     * @param fingerprintChanged null(비교 불가) / false(구조 그대로) / true(바뀜)
     */
    fun warningFor(targetMatch: String, fingerprintChanged: Boolean?): String {
        if (targetMatch == MISMATCH) return WARNING_TARGET_MISMATCH
        if (fingerprintChanged == false) return WARNING_UI_UNCHANGED
        return ""
    }
}
