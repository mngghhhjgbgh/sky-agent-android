package com.skyagent.app.accessibility

/**
 * v1.2.7-test (code 50): 다중 창 Z-order · 가림(occlusion) 판정 — 순수 Kotlin(Android 의존성 없음).
 *
 * 왜 필요한가 (code 49까지의 구멍):
 *  - [android.accessibilityservice.AccessibilityService.getWindows] 가 돌려주는 창 목록에는
 *    앱 창뿐 아니라 별도 창인 대화상자·팝업, 상태바·내비바·알림창·볼륨 같은 TYPE_SYSTEM 창,
 *    그리고 앱 위에 떠 있는 다른 앱의 창이 섞여 들어온다. 그런데 [android.view.accessibility.AccessibilityNodeInfo.isVisibleToUser]
 *    는 **자기 창 안에서의 가시성**만 말한다. 상위 창(대화상자·팝업·알림창)이 아래 앱 창을 덮어도
 *    아래 창의 노드는 여전히 isVisibleToUser == true 이다.
 *  - 그래서 code 49까지는 가려진 뒤 창의 버튼에도 번호 배지(tap_id)가 붙었고, 모델이 그 번호를 고르면
 *    좌표 탭은 위쪽 창(대화상자·배경)에 떨어지고, tap_text 의 ACTION_CLICK 은 **가려진 뒤 노드에 실제로 실행**됐다.
 *
 * 규칙 (Android 공식 문서 기준):
 *  1) Z-order 정렬: Windows with greater layer appear on top of windows with lesser layer.
 *     ([android.view.accessibility.AccessibilityWindowInfo.getLayer], API 21+). 같은 layer 면 active → focused 순.
 *  2) 터치 영역: [android.view.accessibility.AccessibilityWindowInfo.getRegionInScreen] (API 30+; 그 전에는
 *     bounds 로 대체). 상위 창의 터치 영역에 중심이 들어간 하위 창 노드는 탭이 그 상위 창에 먹히므로 후보에서 뺀다.
 *  3) TYPE_SYSTEM 창(상태바·내비바·알림창·볼륨 등)은 **그 창이 active 일 때만** 후보를 낸다.
 *     (평소 상태바 시계·내비바 뒤로 버튼이 ui_elements 를 차지하던 노이즈가 사라진다. 알림창을 내리면 상태바 창이 active 가 된다.)
 *  4) 상위 APP 창이 화면 면적의 [MODAL_COVER_FRACTION] 이상을 덮는 모달(예: 별도 창 대화상자·전체 화면 시트)이면
 *     그 아래 APP 창은 후보를 내지 않는다. (분할 화면 오탐을 막으려 기준을 70% 로 둔다)
 *  5) 노드의 가시 잔여 면적(자기 사각형에서 상위 창 영역을 뺀 면적)이 [MIN_VISIBLE_AREA_FRACTION] 미만이면 뺀다.
 *
 * JVM 단위 테스트(WindowOcclusionTest)로 검증한다.
 */
object WindowOcclusion {

    enum class Kind { APP, SYSTEM, IME, OTHER }

    /** 화면 픽셀 사각형 (left/top 포함, right/bottom 제외). */
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val area: Long get() = width.toLong() * height.toLong()
        val isEmpty: Boolean get() = width <= 0 || height <= 0

        fun contains(x: Int, y: Int): Boolean = x >= left && x < right && y >= top && y < bottom

        fun intersect(o: Box): Box =
            Box(maxOf(left, o.left), maxOf(top, o.top), minOf(right, o.right), minOf(bottom, o.bottom))
    }

    /** 창 하나의 메타데이터. region 은 터치 영역 사각형 목록이다(비어 있으면 bounds 로 대체). */
    data class Win(
        val index: Int,
        val layer: Int,
        val kind: Kind,
        val active: Boolean,
        val focused: Boolean = false,
        val bounds: Box,
        val region: List<Box> = emptyList(),
        val ownPackage: Boolean = false
    ) {
        /** 이 창이 (x, y)를 터치로 가리는가. */
        fun coversPoint(x: Int, y: Int): Boolean {
            val rects = if (region.isNotEmpty()) region else listOf(bounds)
            for (r in rects) if (r.contains(x, y)) return true
            return false
        }

        fun areaFraction(displayW: Int, displayH: Int): Float {
            val total = displayW.toLong() * displayH.toLong()
            if (total <= 0L) return 0f
            return bounds.area.toFloat() / total.toFloat()
        }
    }

    /** 모달로 볼 상위 APP 창의 화면 면적 비율(70% — 분할 화면 50% 오탐 방지). */
    const val MODAL_COVER_FRACTION = 0.70f

    /** 노드가 후보로 남으려면 상위 창에 가리지 않은 면적이 원래 면적의 이 비율 이상이어야 한다. */
    const val MIN_VISIBLE_AREA_FRACTION = 0.40f

    /** 위→아래 Z-order 정렬: layer 내림차순, 같으면 active → focused → index 오름차순. */
    fun order(windows: List<Win>): List<Win> =
        windows.sortedWith(
            compareByDescending<Win> { it.layer }
                .thenByDescending { it.active }
                .thenByDescending { it.focused }
                .thenBy { it.index }
        )

    /**
     * 후보(ui_elements·배지·tap 대상)를 낼 수 있는 창 index 목록 — 위→아래 순서 그대로 돌려준다.
     *  - 자기 앱 오버레이 창(ownPackage)은 제외.
     *  - IME·OTHER 창은 후보를 내지 않는다(IME 는 imeTopPx 로 따로 처리한다).
     *  - TYPE_SYSTEM 은 active 일 때만.
     *  - APP 은 그 위에 모달(면적 ≥ [MODAL_COVER_FRACTION]) APP 창이 있으면 제외.
     */
    fun eligibleWindowIndexes(windows: List<Win>, displayW: Int, displayH: Int): List<Int> {
        if (windows.isEmpty()) return emptyList()
        val ordered = order(windows)
        val out = ArrayList<Int>(ordered.size)
        var modalAppAbove = false
        for (w in ordered) {
            if (w.ownPackage) continue
            when (w.kind) {
                Kind.IME, Kind.OTHER -> continue
                Kind.SYSTEM -> {
                    if (w.active) out.add(w.index)
                }
                Kind.APP -> {
                    if (!modalAppAbove) out.add(w.index)
                    if (w.areaFraction(displayW, displayH) >= MODAL_COVER_FRACTION) modalAppAbove = true
                }
            }
        }
        return out
    }

    /** order() 기준으로 selfIndex 보다 위에 있는 창들(자기 자신 제외) — 위→아래 순서. */
    fun windowsAbove(selfIndex: Int, ordered: List<Win>): List<Win> {
        val out = ArrayList<Win>()
        for (w in ordered) {
            if (w.index == selfIndex) break
            out.add(w)
        }
        return out
    }

    /**
     * 점 (x, y)가 selfIndex 창보다 위에 있는 다른 창(터치 영역)에 가려지는가.
     * 위쪽 창은 자기 앱 오버레이(ownPackage)만 아니면 전부 가림 판정에 쓴다(상태바·IME·시스템 창 포함).
     */
    fun isPointCovered(x: Int, y: Int, selfIndex: Int, ordered: List<Win>): Boolean {
        for (w in windowsAbove(selfIndex, ordered)) {
            if (w.ownPackage) continue
            if (w.coversPoint(x, y)) return true
        }
        return false
    }

    /** box 에서 cut 을 뺀 나머지 사각형 조각들(최대 4개). */
    fun subtract(box: Box, cut: Box): List<Box> {
        if (box.isEmpty) return emptyList()
        val ix = box.intersect(cut)
        if (ix.isEmpty) return listOf(box)
        val out = ArrayList<Box>(4)
        if (ix.top > box.top) out.add(Box(box.left, box.top, box.right, ix.top))
        if (ix.bottom < box.bottom) out.add(Box(box.left, ix.bottom, box.right, box.bottom))
        if (ix.left > box.left) out.add(Box(box.left, ix.top, ix.left, ix.bottom))
        if (ix.right < box.right) out.add(Box(ix.right, ix.top, box.right, ix.bottom))
        return out
    }

    /** box 의 가시 잔여 면적 비율(0~1) — 위쪽 창들의 터치 영역을 순서대로 빼고 잰다. */
    fun visibleAreaFraction(
        box: Box,
        selfIndex: Int,
        ordered: List<Win>,
        displayW: Int = 0,
        displayH: Int = 0
    ): Float {
        val total = box.area
        if (total <= 0L) return 0f
        var pieces: List<Box> = listOf(box)
        for (w in windowsAbove(selfIndex, ordered)) {
            if (w.ownPackage) continue
            val cuts = if (w.region.isNotEmpty()) w.region else listOf(w.bounds)
            for (c in cuts) {
                if (c.isEmpty) continue
                val next = ArrayList<Box>()
                for (p in pieces) next.addAll(subtract(p, c))
                pieces = next
                if (pieces.isEmpty()) return 0f
            }
        }
        val remain = pieces.sumOf { it.area }
        if (displayW > 0 && displayH > 0) {
            val screenArea = displayW.toLong() * displayH.toLong()
            if (screenArea > 0L && total > screenArea) return remain.toFloat() / total.toFloat()
        }
        return remain.toFloat() / total.toFloat()
    }

    /**
     * 후보 사각형이 보이는가: 중심이 위쪽 창에 덮이지 않고, 가시 잔여 면적 비율이 기준 이상.
     */
    fun isCandidateVisible(
        candidate: Box,
        selfIndex: Int,
        ordered: List<Win>
    ): Boolean {
        if (candidate.isEmpty) return false
        val cx = (candidate.left + candidate.right) / 2
        val cy = (candidate.top + candidate.bottom) / 2
        if (isPointCovered(cx, cy, selfIndex, ordered)) return false
        return visibleAreaFraction(candidate, selfIndex, ordered) >= MIN_VISIBLE_AREA_FRACTION
    }

    /**
     * 후보를 낼 수 있는 창의 루트만 위→아래 순서로 남긴다.
     * @param windows 모든 창(자기 앱 오버레이 포함; ownPackage 표시)
     */
    fun candidateWindowOrder(
        windows: List<Win>,
        displayW: Int,
        displayH: Int
    ): List<Win> {
        val eligible = eligibleWindowIndexes(windows, displayW, displayH).toSet()
        return order(windows).filter { eligible.contains(it.index) }
    }

    /**
     * 창 index → 그 창보다 **위에 있는** 다른 창들의 터치 영역 사각형 목록(자기 앱 오버레이 제외).
     * 후보 판정을 빠르게 하려 미리 계산해 둔다.
     */
    fun occludersAbove(ordered: List<Win>): Map<Int, List<Box>> {
        val out = HashMap<Int, List<Box>>(ordered.size * 2)
        val acc = ArrayList<Box>()
        for (w in ordered) {
            out[w.index] = acc.toList()
            if (!w.ownPackage) {
                val rects = if (w.region.isNotEmpty()) w.region else listOf(w.bounds)
                for (r in rects) {
                    if (!r.isEmpty) acc.add(r)
                }
            }
        }
        return out
    }

    /**
     * 상위 창 터치 영역 목록(occluders)이 주어졌을 때 사각형 box 가 보이는가:
     * 중심이 상위 창에 덮이지 않고, 가려지지 않은 잔여 면적 비율이 [minFraction] 이상.
     */
    fun isBoxVisible(box: Box, occluders: List<Box>, minFraction: Float = MIN_VISIBLE_AREA_FRACTION): Boolean {
        if (box.isEmpty) return false
        if (occluders.isEmpty()) return true
        val cx = (box.left + box.right) / 2
        val cy = (box.top + box.bottom) / 2
        for (o in occluders) if (o.contains(cx, cy)) return false
        var pieces: List<Box> = listOf(box)
        for (c in occluders) {
            if (c.isEmpty) continue
            val next = ArrayList<Box>(pieces.size + 2)
            for (p in pieces) next.addAll(subtract(p, c))
            pieces = next
            if (pieces.isEmpty()) return false
        }
        val remain = pieces.sumOf { it.area }
        return remain.toFloat() / box.area.toFloat() >= minFraction
    }
}
