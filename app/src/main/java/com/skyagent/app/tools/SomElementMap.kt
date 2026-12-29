package com.skyagent.app.tools

/**
 * Set-of-Mark(SoM) 번호표 — ui_elements 의 클릭·입력 가능 핵심 요소에 1..N 번호를
 * 부여하고 `tap_id(id)` 로 즉시 누를 수 있게 한다. 순수 Kotlin(Android 의존성 없음).
 *
 * v1.2.6 (code 47) → v1.2.7-test (code 48) 변경:
 *  - [MAX_BADGES] 24 → 16 (code 48) → 20 (code 58): 하단 탭바·CTA 버튼이 16개 밖으로 밀려 배지를 못 받지 않게 20개로 넓힌다.
 *  - [DEDUPE_NORM] 3 → 14(0~1000 정규화) + [DEDUPE_IOU] 0.7: 같은 버튼·겹치는 부모-자식 노드에
 *    배지가 중복으로 찍히지 않게 한다.
 *  - 우선순위 버킷(① 입력창·전송 → ② 상단 → ③ 본문 → ④ 하단)은 **선택**에만 쓰고,
 *    선택이 끝난 목록은 위→아래(행 묶음)·왼→오른쪽 읽기 순서로 정렬한 뒤 1..N 번호를 매긴다.
 *    (같은 행의 인접 아이콘이 [14][15][16] 처럼 연속 번호가 되어 VLM 번호↔위치 매핑이 쉬워진다.)
 *  - [update] 에 화면 상태 키를 함께 받아, `tap_id` 실행 직전에 화면이 바뀌었는지 비교한다([stateMatches]).
 *  - 매 update 마다 올라가는 [revision](som_rev)을 노출해 응답이 어느 스냅샷인지 알 수 있게 한다.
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
        val resId: String = "",
        /** v1.2.7-test (code 50): 무라벨 요소의 라이브 매칭(class+proximity)에 쓴다. */
        val className: String = "",
        /** v1.2.7-test (code 52): 동일 모양 버튼 구분 — 영역·행 맥락·같은 키 그룹 순번. */
        val zone: String = "",
        val rowContext: String = "",
        val sameKeyIndex: Int = 0,
        val sameKeyCount: Int = 1,
        val ordinal: String = ""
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
        val resId: String = "",
        val className: String = "",
        /** v1.2.7-test (code 52): 동일 모양 버튼 구분 — 영역·행 맥락·같은 키 그룹 순번. */
        val zone: String = "",
        val rowContext: String = "",
        val sameKeyIndex: Int = 0,
        val sameKeyCount: Int = 1,
        val ordinal: String = ""
    )

    private var items: List<SomItem> = emptyList()
    private var updatedAtMs: Long = Long.MIN_VALUE
    private var byElementIndex: Map<Int, Int> = emptyMap()
    private var screenStateKey: String = ""
    /** v1.2.10-test (code 77): 스냅샷을 만든 화면의 내용 지문(하드 키가 같을 때 라이브 대조 강도 결정용). */
    private var screenContentKey: String = ""
    private var revision: Long = 0L

    private enum class Bucket { INPUT_SEND, TOP, BODY, BOTTOM }

    private fun bucketOf(i: Input): Bucket = when {
        i.editable || i.type == "input" || i.action == "send" -> Bucket.INPUT_SEND
        i.centerY <= TOP_ZONE_MAX_Y -> Bucket.TOP
        i.centerY >= BOTTOM_ZONE_MIN_Y -> Bucket.BOTTOM
        else -> Bucket.BODY
    }

    /**
     * 최신 ui_elements 의 후보 목록을 받아 번호표를 새로 매긴다(이전 번호표는 교체).
     * @param stateKey 이 스냅샷을 만든 화면의 **하드(구조) 키** — tap_id 실행 직전 검증에 쓴다.
     * @param contentKey 이 스냅샷을 만든 화면의 **내용 지문** — 하드 키가 같을 때 라이브 대조 강도에만 쓴다.
     * @return elementIndex → tap_id (번호를 받지 못한 요소는 맵에 없다)
     */
    fun update(inputs: List<Input>, nowMs: Long, stateKey: String = "", contentKey: String = ""): Map<Int, Int> {
        val buckets = Array(4) { ArrayList<Input>() }
        for (inp in inputs) {
            if (!interactive(inp) || !inp.enabled) continue
            if (inp.centerX !in 0..1000 || inp.centerY !in 0..1000) continue
            buckets[bucketOf(inp).ordinal].add(inp)
        }
        val selected = ArrayList<Input>(maxBadges)
        val seen = ArrayList<Seen>()
        fun tryAdd(inp: Input): Boolean {
            if (selected.size >= maxBadges) return false
            val hasRect = inp.rectRight > inp.rectLeft && inp.rectBottom > inp.rectTop
            for (s in seen) {
                if (kotlin.math.abs(s.cx - inp.centerX) <= DEDUPE_NORM &&
                    kotlin.math.abs(s.cy - inp.centerY) <= DEDUPE_NORM
                ) {
                    return false
                }
                if (hasRect && s.hasRect && iou(inp, s) >= DEDUPE_IOU) return false
            }
            seen.add(Seen(inp.centerX, inp.centerY, inp.rectLeft, inp.rectTop, inp.rectRight, inp.rectBottom, hasRect))
            selected.add(inp)
            return true
        }
        // ① 입력창·전송 버튼을 먼저 모두 배정한다.
        for (inp in buckets[Bucket.INPUT_SEND.ordinal]) {
            if (!tryAdd(inp) && selected.size >= maxBadges) break
        }
        // ②③④ 는 라운드로빈으로 번갈아 배정해 상단·본문·하단이 골고루 번호를 받는다.
        val pos = intArrayOf(0, 0, 0, 0)
        var progressed = true
        while (selected.size < maxBadges && progressed) {
            progressed = false
            for (b in 1..3) {
                while (pos[b] < buckets[b].size && selected.size < maxBadges) {
                    val inp = buckets[b][pos[b]++]
                    if (tryAdd(inp)) {
                        progressed = true
                        break
                    }
                }
            }
        }
        // 선택이 끝난 최종 목록은 위→아래(같은 행은 왼→오른쪽) 읽기 순서로 다시 정렬해 1..N 을 매긴다.
        val ordered = readingOrder(selected)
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
                    resId = inp.resId,
                    className = inp.className,
                    zone = inp.zone,
                    rowContext = inp.rowContext,
                    sameKeyIndex = inp.sameKeyIndex,
                    sameKeyCount = inp.sameKeyCount,
                    ordinal = inp.ordinal
                )
            )
        }
        items = list
        updatedAtMs = nowMs
        byElementIndex = out
        screenStateKey = stateKey
        screenContentKey = contentKey
        revision += 1L
        return out
    }

    /** 위→아래, 같은 행(세로 중심 차이 ≤ [ROW_TOLERANCE_NORM])은 왼→오른쪽. */
    private fun readingOrder(list: List<Input>): List<Input> {
        val remaining = list.sortedWith(compareBy<Input> { it.centerY }.thenBy { it.centerX }).toMutableList()
        val out = ArrayList<Input>(list.size)
        while (remaining.isNotEmpty()) {
            val anchor = remaining.removeAt(0)
            val row = ArrayList<Input>()
            row.add(anchor)
            val it = remaining.iterator()
            while (it.hasNext()) {
                val c = it.next()
                if (kotlin.math.abs(c.centerY - anchor.centerY) <= ROW_TOLERANCE_NORM) {
                    row.add(c)
                    it.remove()
                }
            }
            row.sortBy { it.centerX }
            out.addAll(row)
        }
        return out
    }

    private data class Seen(
        val cx: Int,
        val cy: Int,
        val l: Int,
        val t: Int,
        val r: Int,
        val b: Int,
        val hasRect: Boolean
    )

    /** 정규화 좌표 박스 기준 IoU(종횡비는 양쪽에 같게 적용되므로 겹침 비율 비교에 유효). */
    private fun iou(inp: Input, s: Seen): Float {
        val iw = minOf(inp.rectRight, s.r) - maxOf(inp.rectLeft, s.l)
        val ih = minOf(inp.rectBottom, s.b) - maxOf(inp.rectTop, s.t)
        if (iw <= 0 || ih <= 0) return 0f
        val inter = iw.toLong() * ih.toLong()
        val a1 = (inp.rectRight - inp.rectLeft).toLong() * (inp.rectBottom - inp.rectTop).toLong()
        val a2 = (s.r - s.l).toLong() * (s.b - s.t).toLong()
        if (a1 <= 0 || a2 <= 0) return 0f
        val union = a1 + a2 - inter
        return if (union <= 0) 0f else inter.toFloat() / union.toFloat()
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

    /** 이 번호표가 만들어진 화면의 하드(구조) 키(없으면 ""). */
    fun stateKey(): String = screenStateKey

    /** 이 번호표가 만들어진 화면의 내용 지문(없으면 ""). */
    fun contentKey(): String = screenContentKey

    /** 지금 화면의 하드(구조) 키가 스냅샷 때와 같은가. 키가 없으면(테스트·구버전) 항상 true. */
    fun stateMatches(currentStateKey: String): Boolean =
        screenStateKey.isEmpty() || currentStateKey == screenStateKey

    /**
     * v1.2.10-test (code 77): 내용 지문이 스냅샷 때와 같은가.
     *  - 하드 키가 같아도 내용이 바뀌었으면 서비스가 라이브 대조를 strict 모드로 실행한다.
     *  - 내용 키가 저장돼 있지 않으면(구버전·테스트) "바뀌지 않음"으로 본다.
     */
    fun contentMatches(currentContentKey: String): Boolean =
        screenContentKey.isEmpty() || currentContentKey == screenContentKey

    /** 번호표 스냅샷 리비전(매 update 마다 +1, clear 로는 줄지 않음). */
    fun revision(): Long = revision

    fun clear() {
        items = emptyList()
        updatedAtMs = Long.MIN_VALUE
        byElementIndex = emptyMap()
        screenStateKey = ""
        screenContentKey = ""
    }

    companion object {
        /** 번호표 유효 시간(ms) — 이보다 오래된 ui_elements 의 번호는 만료된 것으로 본다. (v1.2.7-test code 49: 20→10초) */
        const val DEFAULT_TTL_MS = 10_000L

        /** 스크린샷에 그리는 번호 배지 최대 개수. (v1.2.7-test code 48: 24 → 16, v1.2.8-test code 58: 16 → 20) */
        const val MAX_BADGES = 20

        /** v1.2.8-test (code 58): screen_synced=false 일 때 안정 후보만 유지하는 판정의 중심 허용 오차(0~1000). */
        const val STABLE_TOLERANCE_NORM = 24

        /**
         * v1.2.8-test (code 58): 번호표 항목이 지금 화면의 라이브 후보와 같은 요소인가.
         *  - 중심이 [toleranceNorm] 이내이고
         *  - res_id 가 둘 다 있으면 같아야 하고, 아니면 라벨이 둘 다 있으면 같아야 한다(둘 다 비면 중심만).
         */
        fun matchesLive(
            item: SomItem,
            liveCenterX: Int,
            liveCenterY: Int,
            liveLabel: String = "",
            liveResId: String = "",
            toleranceNorm: Int = STABLE_TOLERANCE_NORM
        ): Boolean {
            if (kotlin.math.abs(item.centerX - liveCenterX) > toleranceNorm) return false
            if (kotlin.math.abs(item.centerY - liveCenterY) > toleranceNorm) return false
            val a = item.resId.trim()
            val b = liveResId.trim()
            if (a.isNotEmpty() && b.isNotEmpty()) return a.equals(b, ignoreCase = true)
            val la = item.label.trim()
            val lb = liveLabel.trim()
            if (la.isNotEmpty() && lb.isNotEmpty()) return la.equals(lb, ignoreCase = true)
            return true
        }

        /** 같은 요소로 볼 중심 거리(0~1000 정규화). (v1.2.7-test code 48: 3 → 14) */
        const val DEDUPE_NORM = 14

        /** 같은 요소로 볼 박스 겹침(IoU) — 부모 래퍼와 내부 버튼의 중복 배지 방지. */
        const val DEDUPE_IOU = 0.7f

        /** 같은 행으로 묶는 세로 중심 차이(0~1000 정규화). */
        const val ROW_TOLERANCE_NORM = 24

        /** 상단 내비게이션 바 영역 경계(중심 y 정규화 이하). */
        const val TOP_ZONE_MAX_Y = 240

        /** 하단 탭·FAB 영역 경계(중심 y 정규화 이상). */
        const val BOTTOM_ZONE_MIN_Y = 760
    }
}
