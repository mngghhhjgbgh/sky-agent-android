package com.skyagent.app.tools

/**
 * v1.2.6 (code 46): Set-of-Mark(SoM) 번호표 — ui_elements 의 클릭·입력 가능 핵심 요소에 1..N 번호를
 * 부여하고 `tap_id(id)` 로 즉시 누를 수 있게 한다. 순수 Kotlin(Android 의존성 없음).
 *
 * v1.2.6 (code 47) 개선:
 *  - [MAX_BADGES] 12 → 24: 하단 내비게이션·우측 아이콘 열·FAB 의 버튼도 번호를 받는다.
 *  - 우선순위 버킷: ① 입력창·전송 버튼 → ② 상단 내비/뒤로/검색 → ③ 본문 버튼/스위치 → ④ 하단 탭/FAB
 *    순으로, ①을 먼저 배정한 뒤 ②③④를 번갈아(라운드로빈) 배정해 특정 영역만 몰리지 않게 한다.
 *  - 중심 거리 중복 제거 임계값 8 → 3: 촘촘한 툴바 아이콘들이 서로 탈락하지 않게 한다.
 *  - [Input.resId]·[SomItem.resId] 추가 — 전송 버튼(res_id 에 send/submit/post 등) 식별에 쓴다.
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
        val enabled: Boolean = true,
        val resId: String = ""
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
        val action: String = "",
        val resId: String = ""
    )

    private var items: List<SomItem> = emptyList()
    private var updatedAtMs: Long = Long.MIN_VALUE
    private var byElementIndex: Map<Int, Int> = emptyMap()

    private enum class Bucket { INPUT_SEND, TOP, BODY, BOTTOM }

    private fun bucketOf(i: Input): Bucket = when {
        i.editable || i.type == "input" || i.action == "send" -> Bucket.INPUT_SEND
        i.centerY <= TOP_ZONE_MAX_Y -> Bucket.TOP
        i.centerY >= BOTTOM_ZONE_MIN_Y -> Bucket.BOTTOM
        else -> Bucket.BODY
    }

    /**
     * 최신 ui_elements 의 후보 목록을 받아 번호표를 새로 매긴다(이전 번호표는 교체).
     * @return elementIndex → tap_id (번호를 받지 못한 요소는 맵에 없다)
     */
    fun update(inputs: List<Input>, nowMs: Long): Map<Int, Int> {
        val buckets = Array(4) { ArrayList<Input>() }
        for (inp in inputs) {
            if (!interactive(inp) || !inp.enabled) continue
            if (inp.centerX !in 0..1000 || inp.centerY !in 0..1000) continue
            buckets[bucketOf(inp).ordinal].add(inp)
        }
        val ordered = ArrayList<Input>(maxBadges)
        val seenCenters = ArrayList<Pair<Int, Int>>()
        fun tryAdd(inp: Input): Boolean {
            if (ordered.size >= maxBadges) return false
            for (p in seenCenters) {
                if (kotlin.math.abs(p.first - inp.centerX) <= DEDUPE_NORM &&
                    kotlin.math.abs(p.second - inp.centerY) <= DEDUPE_NORM
                ) {
                    return false
                }
            }
            seenCenters.add(inp.centerX to inp.centerY)
            ordered.add(inp)
            return true
        }
        // ① 입력창·전송 버튼을 먼저 모두 배정한다.
        for (inp in buckets[Bucket.INPUT_SEND.ordinal]) {
            if (!tryAdd(inp) && ordered.size >= maxBadges) break
        }
        // ②③④ 는 라운드로빈으로 번갈아 배정해 상단·본문·하단이 골고루 번호를 받는다.
        val pos = intArrayOf(0, 0, 0, 0)
        var progressed = true
        while (ordered.size < maxBadges && progressed) {
            progressed = false
            for (b in 1..3) {
                while (pos[b] < buckets[b].size && ordered.size < maxBadges) {
                    val inp = buckets[b][pos[b]++]
                    if (tryAdd(inp)) {
                        progressed = true
                        break
                    }
                }
            }
        }
        val out = LinkedHashMap<Int, Int>()
        val list = ArrayList<SomItem>(ordered.size)
        for (i in ordered.indices) {
            val inp = ordered[i]
            val id = i + 1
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
                    action = inp.action,
                    resId = inp.resId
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

        /** 스크린샷에 그리는 번호 배지 최대 개수. (v1.2.6 code 47: 12 → 24) */
        const val MAX_BADGES = 24

        /** 같은 요소로 볼 중심 거리(0~1000 정규화). (v1.2.6 code 47: 8 → 3) */
        const val DEDUPE_NORM = 3

        /** 상단 내비게이션 바 영역 경계(중심 y 정규화 이하). */
        const val TOP_ZONE_MAX_Y = 240

        /** 하단 탭·FAB 영역 경계(중심 y 정규화 이상). */
        const val BOTTOM_ZONE_MIN_Y = 760
    }
}
