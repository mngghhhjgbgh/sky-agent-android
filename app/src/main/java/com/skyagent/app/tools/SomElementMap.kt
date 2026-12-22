package com.skyagent.app.tools

/**
 * v1.2.8 (code 46): Set-of-Mark(SoM) 번호표 — ui_elements 의 클릭·입력 가능 핵심 요소에 1..N 번호를
 * 부여하고 `tap_id(id)` 로 즉시 누를 수 있게 한다. 순수 Kotlin(Android 의존성 없음).
 *
 *  - 번호는 최신 ui_elements 의 순서(입력창 → 전송 버튼 → 버튼 → 글자 순)대로 매긴다.
 *  - 클릭 가능(clickable/editable/type=input/button)하고 활성(enabled)이며 화면 안(0~1000)에 있는
 *    요소만 번호를 받는다. 중심이 8(0~1000 정규화) 이내로 겹치는 요소는 중복 번호를 주지 않는다.
 *  - 번호는 최대 [MAX_BADGES]개까지 — AI 에게 보내는 스크린샷 사본에 작은 번호 배지로 그려진다.
 *    (사용자 화면에는 그리지 않는다 — SomOverlayRenderer 가 JPEG 사본만 변환)
 *  - [ttlMs] 가 지나면(화면이 바뀌었을 수 있음) 모든 번호가 만료되어 resolve 가 null 을 돌려준다.
 *
 * JVM 단위 테스트(SomElementMapTest)에서 가짜 시계로 검증한다.
 */
class SomElementMap(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxBadges: Int = MAX_BADGES
) {

    /** ui_elements 요소 하나에서 번호표를 만들기 위한 입력값(좌표는 모두 0~1000 정규화). */
    data class Input(
        val elementIndex: Int,
        val centerX: Int,
        val centerY: Int,
        val rectLeft: Int,
        val rectTop: Int,
        val rectRight: Int,
        val rectBottom: Int,
        val label: String = "",
        val type: String = "",
        val action: String = "",
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val enabled: Boolean = true
    )

    /** 번호표 하나(id = 1..N). */
    data class SomItem(
        val id: Int,
        val elementIndex: Int,
        val centerX: Int,
        val centerY: Int,
        val rectLeft: Int,
        val rectTop: Int,
        val rectRight: Int,
        val rectBottom: Int,
        val label: String = "",
        val type: String = "",
        val action: String = ""
    )

    private var items: List<SomItem> = emptyList()
    private var updatedAtMs: Long = Long.MIN_VALUE
    private var byElementIndex: Map<Int, Int> = emptyMap()

    /**
     * 최신 ui_elements 의 후보 목록을 받아 번호표를 새로 매긴다(이전 번호표는 교체).
     * @return elementIndex → tap_id (번호를 받지 못한 요소는 맵에 없다)
     */
    fun update(inputs: List<Input>, nowMs: Long): Map<Int, Int> {
        val out = LinkedHashMap<Int, Int>()
        val list = ArrayList<SomItem>()
        val seenCenters = ArrayList<Pair<Int, Int>>()
        for (inp in inputs) {
            if (list.size >= maxBadges) break
            if (!interactive(inp) || !inp.enabled) continue
            if (inp.centerX !in 0..1000 || inp.centerY !in 0..1000) continue
            var dup = false
            for (p in seenCenters) {
                if (kotlin.math.abs(p.first - inp.centerX) <= DEDUPE_NORM &&
                    kotlin.math.abs(p.second - inp.centerY) <= DEDUPE_NORM
                ) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            seenCenters.add(inp.centerX to inp.centerY)
            val id = list.size + 1
            out[inp.elementIndex] = id
            list.add(
                SomItem(
                    id = id,
                    elementIndex = inp.elementIndex,
                    centerX = inp.centerX,
                    centerY = inp.centerY,
                    rectLeft = inp.rectLeft,
                    rectTop = inp.rectTop,
                    rectRight = inp.rectRight,
                    rectBottom = inp.rectBottom,
                    label = inp.label,
                    type = inp.type,
                    action = inp.action
                )
            )
        }
        items = list
        updatedAtMs = nowMs
        byElementIndex = out
        return out
    }

    private fun interactive(i: Input): Boolean =
        i.clickable || i.editable || i.type == "input" || i.type == "button"

    /** id 로 번호표를 찾는다. 없거나 만료됐으면 null. */
    fun resolve(id: Int, nowMs: Long): SomItem? {
        if (id <= 0) return null
        if (updatedAtMs == Long.MIN_VALUE) return null
        if (nowMs < updatedAtMs || nowMs - updatedAtMs > ttlMs) return null
        return items.firstOrNull { it.id == id }
    }

    /** 지금 유효한(만료 전) 번호표 목록. 만료됐으면 빈 목록. */
    fun activeItems(nowMs: Long): List<SomItem> {
        if (updatedAtMs == Long.MIN_VALUE) return emptyList()
        if (nowMs < updatedAtMs || nowMs - updatedAtMs > ttlMs) return emptyList()
        return items
    }

    /** 이 elementIndex 에 매긴 번호(없으면 0). */
    fun idForElement(elementIndex: Int): Int = byElementIndex[elementIndex] ?: 0

    fun clear() {
        items = emptyList()
        updatedAtMs = Long.MIN_VALUE
        byElementIndex = emptyMap()
    }

    companion object {
        /** 번호표 유효 시간(ms) — 이보다 오래된 ui_elements 의 번호는 만료된 것으로 본다. */
        const val DEFAULT_TTL_MS = 20_000L

        /** 스크린샷에 그리는 번호 배지 최대 개수. */
        const val MAX_BADGES = 12

        /** 같은 요소로 볼 중심 거리(0~1000 정규화). */
        const val DEDUPE_NORM = 8
    }
}
