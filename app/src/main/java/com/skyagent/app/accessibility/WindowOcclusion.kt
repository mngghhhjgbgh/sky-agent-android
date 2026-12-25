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
 *
 * v1.2.8-test (code 58) — 실기기(One UI / Android 15)에서 일반 앱 버튼이 대거 탈락하던 원인 수정:
 *  1) TYPE_ACCESSIBILITY_OVERLAY(값 4) · TYPE_MAGNIFICATION_OVERLAY · TYPE_SPLIT_SCREEN_DIVIDER 는
 *     **소유자(root 패키지)와 무관하게** 후보·차폐(Occluder) 양쪽에서 제외한다([Kind.OVERLAY]).
 *     - 접근성 오버레이는 공식 문서상 아래 창의 접근성 탐색을 막지 않는다.
 *     - Sky Agent 하단 배지(TYPE_ACCESSIBILITY_OVERLAY, touchable)는 창 root 가 null 인 순간이 흔한데,
 *       root?.packageName 으로만 자기 창을 판별하면 이 배지 창이 "위쪽 차폐 창"으로 편입되어
 *       **배지 아래 버튼이 ui_elements·tap 후보에서 통째로 빠졌다**(제보: "제미나이가 사용중 아래있는걸 인식 못함").
 *  2) [Win.region] 은 이제 **터치 가능 영역 그 자체**다(비어 있으면 터치 영역 없음 = 차폐하지 않음).
 *     - 예전에는 region 이 비면 bounds 로 대체했는데, 터치 불가(FLAG_NOT_TOUCHABLE) 창이나 One UI
 *       시스템 컨테이너는 region 이 빈 것이 정상이다. 이를 bounds(화면 전체 크기일 수 있음)로 대체하면
 *       투명/비터치 창이 화면 전체를 막은 것처럼 오탐한다.
 *     - AOSP AccessibilityWindowInfo.getBoundsInScreen() 은 regionInScreen(터치영역) 의 외접 사각형이므로,
 *       region 이 비면 bounds 도 빈 사각형이다(읽기 실패 시에만 호출부가 bounds 로 대체해 region 을 채운다).
 *  3) 비활성 TYPE_SYSTEM 창 중 디스플레이의 [SUSPICIOUS_SYSTEM_COVER_FRACTION] 이상을 덮는 창은
 *     투명 시스템 컨테이너로 보고 차폐에서 제외한다(알림창·퀵패널은 active 상태일 때만 유지).
 *
 * 규칙:
 *  1) Z-order 정렬: layer 내림차순 → active → focused → index.
 *  2) 터치 영역: 상위 창의 터치 가능 영역(region)에 중심이 들어간 하위 창 노드는 후보에서 뺀다.
 *  3) TYPE_SYSTEM 창은 **그 창이 active 일 때만** 후보를 낸다.
 *  4) 상위 APP 창이 화면 면적의 [MODAL_COVER_FRACTION] 이상을 덮는 모달이면 그 아래 APP 창은 후보를 내지 않는다.
 *  5) 노드의 가시 잔여 면적이 [MIN_VISIBLE_AREA_FRACTION] 미만이면 뺀다.
 *
 * JVM 단위 테스트(WindowOcclusionTest)로 검증한다.
 */
object WindowOcclusion {

    enum class Kind { APP, SYSTEM, IME, OTHER, OVERLAY }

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

    /**
     * 창 하나의 메타데이터.
     * @param region 이 창의 **터치 가능 영역** 사각형 목록(비어 있으면 터치 영역이 없는 것으로 본다 — 차폐하지 않음).
     */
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
        /** 이 창이 (x, y)를 터치로 가리는가. region 이 비어 있으면 가리지 않는다. */
        fun coversPoint(x: Int, y: Int): Boolean {
            for (r in region) if (r.contains(x, y)) return true
            return false
        }

        fun areaFraction(displayW: Int, displayH: Int): Float {
            val total = displayW.toLong() * displayH.toLong()
            if (total <= 0L) return 0f
            return bounds.area.toFloat() / total.toFloat()
        }

        /** v1.2.8-test (code 58): region 사각형들의 합집합 면적(겹침은 단순 합 — 상한으로만 쓴다). */
        fun regionArea(): Long = region.sumOf { it.area }
    }

    /** 모달로 볼 상위 APP 창의 화면 면적 비율(70% — 분할 화면 50% 오탐 방지). */
    const val MODAL_COVER_FRACTION = 0.70f

    /** 노드가 후보로 남으려면 상위 창에 가리지 않은 면적이 원래 면적의 이 비율 이상이어야 한다. */
    const val MIN_VISIBLE_AREA_FRACTION = 0.40f

    /** v1.2.8-test (code 58, code 68.3: 0.60→0.50): 비활성 TYPE_SYSTEM 창이 이 비율 이상을 덮으면 투명 시스템 컨테이너로 보고 차폐에서 뺀다. */
    const val SUSPICIOUS_SYSTEM_COVER_FRACTION = 0.50f

    /** 위→아래 Z-order 정렬: layer 내림차순, 같으면 active → focused → index 오름차순. */
    fun order(windows: List<Win>): List<Win> =
        windows.sortedWith(
            compareByDescending<Win> { it.layer }
                .thenByDescending { it.active }
                .thenByDescending { it.focused }
                .thenBy { it.index }
        )

    /** v1.2.8-test (code 58): 이 창이 차폐(occluder)로 쓰이지 않아야 하는 종류인가. */
    private fun neverOccludes(w: Win): Boolean =
        w.ownPackage || w.kind == Kind.OVERLAY || w.kind == Kind.OTHER || w.kind == Kind.IME

    // v1.2.9-test (code 68) — False Occlusion 근본 수정(제보: 인스타 릴스에서 훤히 보이는 "좋아요" 버튼이
    //  "가려져 있어 바로 누를 수 없다"고 오판).
    //  1) IME 창의 region 은 차폐 목록에 넣지 않는다 — 키보드는 imeTop(실제 키보드 높이 기준) 하나로만 판정한다.
    //     클립보드·제안·손글씨 패드·플로팅 키보드처럼 낮은(화면 15% 미만) TYPE_INPUT_METHOD 보조 창이
    //     imeTop 이 -1 인데도 region 으로 후보를 가려 화면 한가운데 버튼이 "가려짐"이 되던 문제.
    //  2) 비활성 SYSTEM 창 중 디스플레이의 [SUSPICIOUS_SYSTEM_COVER_FRACTION] 이상을 덮는 창은 투명 시스템 컨테이너로 보고
    //     차폐에서 제외(기존 유지).

    /**
     * v1.2.8-test (code 58) + v1.2.9-test (code 68.3): 비활성 TYPE_SYSTEM 창이 화면의 큰 부분을 덮으면 투명 시스템 컨테이너로 본다.
     * (display 크기를 모르면 판단하지 않는다 — displayW/H <= 0 이면 false)
     *
     * code 68.3 — Deep Research 반영: **비활성 TYPE_SYSTEM 엣지·크롬 창은 차폐하지 않는다**.
     *  AOSP AccessibilityWindowManager 는 다른 앱의 TYPE_APPLICATION_OVERLAY(2038)를 AccessibilityWindowInfo
     *  에서 TYPE_SYSTEM(3)으로 보고한다. 삼성 엣지 패널·원핸드 핸들·상단 ScreenDecorOverlay·제스처 내비바
     *  같은 상시 상주 창이 바로 이 비활성 TYPE_SYSTEM 으로 올라와, 우측 액션 바 버튼(좋아요 등)이나 하단 버튼을
     *  "다른 창에 가려져"로 오판하게 만들었다(제보: 좋아요 374 가 훤히 보임).
     *  4중 AND(제조사 패키지 하드코딩 없음): kind == SYSTEM && !active && !focused && 기하 조건 중 하나.
     *  실제 팝업·권한 다이얼로그·열린 엣지 서랍은 active=true 이거나 폭 > dw×0.12 로 정상 차폐가 유지된다.
     */
    private fun suspiciousSystemContainer(w: Win, displayW: Int, displayH: Int): Boolean {
        if (w.kind != Kind.SYSTEM || w.active || w.focused) return false
        if (displayW <= 0 || displayH <= 0) return false
        val screen = displayW.toLong() * displayH.toLong()
        val covered = maxOf(w.regionArea(), w.bounds.area).toFloat() / screen.toFloat()
        if (covered >= SUSPICIOUS_SYSTEM_COVER_FRACTION) return true
        val b = w.bounds
        if (b.isEmpty) return true
        val topStripMax = (displayH * 0.055f).toInt()
        val bottomStripMax = (displayH * 0.09f).toInt()
        val edgeMaxW = (displayW * 0.12f).toInt()
        if (b.top <= 4 && b.bottom <= topStripMax) return true
        if (b.bottom >= displayH - 4 && b.height <= bottomStripMax) return true
        if (b.left <= 4 && b.width <= edgeMaxW) return true
        if (b.right >= displayW - 4 && b.width <= edgeMaxW) return true
        if (w.region.isNotEmpty() && w.region.all { r ->
                (r.left <= 4 && r.width <= edgeMaxW) ||
                    (r.right >= displayW - 4 && r.width <= edgeMaxW) ||
                    (r.top <= 4 && r.bottom <= topStripMax) ||
                    (r.bottom >= displayH - 4 && r.height <= bottomStripMax)
            }
        ) return true
        return false
    }

    /**
     * 후보(ui_elements·배지·tap 대상)를 낼 수 있는 창 index 목록 — 위→아래 순서 그대로 돌려준다.
     *  - 자기 앱 오버레이 창(ownPackage) · OVERLAY(접근성/배율/분할 구분선) · OTHER 는 제외.
     *  - IME 는 후보를 내지 않는다(IME 는 imeTopPx 로 따로 처리한다).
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
                Kind.IME, Kind.OTHER, Kind.OVERLAY -> continue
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
     * 위쪽 창은 자기 앱 오버레이(ownPackage) · OVERLAY · OTHER · IME · 비활성 대형 SYSTEM 컨테이너를 빼고 전부 가림 판정에 쓴다.
     * (v1.2.9-test code 68: IME 보조 창은 점 판정에서도 제외 — 키보드 판정은 imeTop 이 담당한다)
     */
    fun isPointCovered(
        x: Int,
        y: Int,
        selfIndex: Int,
        ordered: List<Win>,
        displayW: Int = 0,
        displayH: Int = 0
    ): Boolean {
        for (w in windowsAbove(selfIndex, ordered)) {
            if (neverOccludes(w)) continue
            if (suspiciousSystemContainer(w, displayW, displayH)) continue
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
            if (neverOccludes(w)) continue
            if (suspiciousSystemContainer(w, displayW, displayH)) continue
            for (c in w.region) {
                if (c.isEmpty) continue
                val next = ArrayList<Box>()
                for (p in pieces) next.addAll(subtract(p, c))
                pieces = next
                if (pieces.isEmpty()) return 0f
            }
        }
        val remain = pieces.sumOf { it.area }
        return remain.toFloat() / total.toFloat()
    }

    /**
     * 후보 사각형이 보이는가. v1.2.9-test (code 68.4): [isBoxVisible]/[safeTapPoint] 와 같은 기준(안전 탭 좌표 존재).
     */
    fun isCandidateVisible(
        candidate: Box,
        selfIndex: Int,
        ordered: List<Win>,
        displayW: Int = 0,
        displayH: Int = 0
    ): Boolean {
        if (candidate.isEmpty) return false
        val occ = ArrayList<Box>()
        for (w in windowsAbove(selfIndex, ordered)) {
            if (neverOccludes(w)) continue
            if (suspiciousSystemContainer(w, displayW, displayH)) continue
            for (r in w.region) if (!r.isEmpty) occ.add(r)
        }
        return isBoxVisible(candidate, occ)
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
     * 창 index → 그 창보다 **위에 있는** 다른 창들의 터치 영역 사각형 목록.
     * 자기 앱 오버레이(ownPackage) · OVERLAY · OTHER · IME · 비활성 대형 SYSTEM 컨테이너는 넣지 않는다.
     */
    fun occludersAbove(
        ordered: List<Win>,
        displayW: Int = 0,
        displayH: Int = 0
    ): Map<Int, List<Box>> {
        val out = HashMap<Int, List<Box>>(ordered.size * 2)
        val acc = ArrayList<Box>()
        for (w in ordered) {
            out[w.index] = acc.toList()
            if (neverOccludes(w)) continue
            if (suspiciousSystemContainer(w, displayW, displayH)) continue
            for (r in w.region) {
                if (!r.isEmpty) acc.add(r)
            }
        }
        return out
    }

    /**
     * v1.2.9-test (code 68.4): 가시 잔여 영역의 안전 탭 좌표(px) — Deep Research R2-02 반영.
     *  - 잔여 가시 면적 비율이 [minFraction] 미만이면 null(가림).
     *  - 박스 중심이 어떤 차폐에도 덮이지 않으면 그대로 중심을 돌려준다.
     *  - 중심이 덮였더라도 가시 잔여 영역에 가로·세로 모두 [minSpanPx] 이상인 사각형이 있으면
     *    그 중 가장 큰 사각형의 중심을 돌려준다(실제 모달·팝업 위인 중심을 오탭하지 않게).
     *    그런 사각형조차 없으면 null(가림).
     */
    data class TapPoint(val x: Int, val y: Int, val fromCenter: Boolean)

    fun safeTapPoint(
        box: Box,
        occluders: List<Box>,
        minFraction: Float = MIN_VISIBLE_AREA_FRACTION,
        minSpanPx: Int = MIN_TAP_SPAN_PX
    ): TapPoint? {
        if (box.isEmpty) return null
        var pieces: List<Box> = listOf(box)
        if (occluders.isNotEmpty()) {
            for (c in occluders) {
                if (c.isEmpty) continue
                val next = ArrayList<Box>(pieces.size + 2)
                for (p in pieces) next.addAll(subtract(p, c))
                pieces = next
                if (pieces.isEmpty()) return null
            }
        }
        val remain = pieces.sumOf { it.area }
        if (remain.toFloat() / box.area.toFloat() < minFraction) return null
        val cx = (box.left + box.right) / 2
        val cy = (box.top + box.bottom) / 2
        if (occluders.none { it.contains(cx, cy) }) return TapPoint(cx, cy, fromCenter = true)
        val best = pieces.filter { it.width >= minSpanPx && it.height >= minSpanPx }.maxByOrNull { it.area } ?: return null
        return TapPoint((best.left + best.right) / 2, (best.top + best.bottom) / 2, fromCenter = false)
    }

    /**
     * 상위 창 터치 영역 목록(occluders)이 주어졌을 때 사각형 box 가 보이는가.
     * v1.2.9-test (code 68.4): [safeTapPoint] 가 존재할 때만 보이는 것으로 본다 —
     *  중심이 실제 모달·팝업에 덮였는데 잔여 면적만 40%를 넘는다는 이유로 가림 팝업 위를 누르는 오탭을 막는다.
     *  (얇은 스트립이 중심을 스치는 경우엔 잔여 영역에 24px 이상 사각형이 남아 안전 좌표가 나오므로 여전히 보인다)
     */
    fun isBoxVisible(box: Box, occluders: List<Box>, minFraction: Float = MIN_VISIBLE_AREA_FRACTION): Boolean =
        safeTapPoint(box, occluders, minFraction) != null

    /** v1.2.9-test (code 68.4): 안전 탭 좌표의 최소 가로·세로 폭(px). */
    const val MIN_TAP_SPAN_PX = 24
}
