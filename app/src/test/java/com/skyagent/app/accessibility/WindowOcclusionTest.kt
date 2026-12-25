package com.skyagent.app.accessibility

import com.skyagent.app.accessibility.WindowOcclusion.Box
import com.skyagent.app.accessibility.WindowOcclusion.Kind
import com.skyagent.app.accessibility.WindowOcclusion.Win
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 50): WindowOcclusion 단위 테스트.
 *  - Z-order(layer 내림차순) · TYPE_SYSTEM 은 active 일 때만 · IME/자기 오버레이 제외
 *  - 모달 APP 창(면적 70% 이상) 아래 APP 창 제외(분할 화면 50% 는 유지)
 *  - 상위 창 터치 영역에 중심이 덮이면 가림 · 가시 잔여 면적 40% 미만 제외
 */
class WindowOcclusionTest {

    private val dw = 1080
    private val dh = 2400
    private val full = Box(0, 0, dw, dh)

    private fun win(
        index: Int,
        layer: Int,
        kind: Kind,
        bounds: Box,
        active: Boolean = false,
        focused: Boolean = false,
        region: List<Box> = emptyList(),
        own: Boolean = false
    ) = Win(index, layer, kind, active, focused, bounds, region, own)

    @Test
    fun orderIsByLayerDescThenActiveThenFocused() {
        val a = win(1, 10, Kind.APP, full)
        val b = win(2, 30, Kind.SYSTEM, Box(0, 0, dw, 90))
        val c = win(3, 30, Kind.SYSTEM, Box(0, 0, dw, 90), active = true)
        val d = win(4, 30, Kind.APP, full, focused = true)
        val ordered = WindowOcclusion.order(listOf(a, b, c, d)).map { it.index }
        assertEquals(listOf(3, 4, 2, 1), ordered)
    }

    @Test
    fun onlyActiveSystemAndAppWindowsAreEligible() {
        val app = win(1, 10, Kind.APP, full, active = true, focused = true)
        val statusBar = win(2, 20, Kind.SYSTEM, Box(0, 0, dw, 90))
        val shade = win(3, 25, Kind.SYSTEM, Box(0, 0, dw, dh), active = false)
        val ime = win(4, 20, Kind.IME, Box(0, 1400, dw, dh))
        val ownOverlay = win(5, 40, Kind.OTHER, Box(0, 2000, dw, 2200), own = true)
        // 평소: 상태바(비활성)·IME·자기 오버레이는 후보를 내지 않는다.
        assertEquals(listOf(1), WindowOcclusion.eligibleWindowIndexes(listOf(app, statusBar, shade, ime, ownOverlay), dw, dh))
        // 알림창이 내려오면 그 TYPE_SYSTEM 창이 active 가 되어 후보를 낸다.
        val shadeActive = shade.copy(active = true)
        assertEquals(
            listOf(3, 1),
            WindowOcclusion.eligibleWindowIndexes(listOf(app, statusBar, shadeActive, ime, ownOverlay), dw, dh)
        )
    }

    @Test
    fun modalAppWindowHidesLowerAppWindowButSplitScreenDoesNot() {
        val lower = win(1, 10, Kind.APP, full)
        val dialogFull = win(2, 20, Kind.APP, full, active = true, focused = true)
        // 상위 APP 창이 화면 100% → 모달: 아래 창 제외.
        assertEquals(listOf(2), WindowOcclusion.eligibleWindowIndexes(listOf(lower, dialogFull), dw, dh))
        // 분할 화면(상위 창 50%): 아래 창도 후보 유지.
        val split = win(3, 20, Kind.APP, Box(0, 0, dw, dh / 2), active = true)
        assertEquals(listOf(3, 1), WindowOcclusion.eligibleWindowIndexes(listOf(lower, split), dw, dh))
    }

    @Test
    fun dialogCoverPointAndAreaAreFiltered() {
        // 위쪽 대화상자(layer 20)가 화면 가운데 Box(200,800,880,1200) 만 터치 영역으로 가진다.
        val app = win(1, 10, Kind.APP, full)
        val dialog = win(2, 20, Kind.APP, full, active = true, region = listOf(Box(200, 800, 880, 1200)))
        val ordered = WindowOcclusion.order(listOf(app, dialog))
        // 대화상자 안의 점은 아래 앱 창에서 가림.
        assertTrue(WindowOcclusion.isPointCovered(540, 1000, 1, ordered))
        // 대화상자 밖(위쪽)은 가리지 않는다.
        assertFalse(WindowOcclusion.isPointCovered(540, 300, 1, ordered))
        // 대화상자 자신의 점은 가림 아님.
        assertFalse(WindowOcclusion.isPointCovered(540, 1000, 2, ordered))
        // 아래 앱 창 후보: 대화상자에 완전히 덮인 사각형은 보이지 않음, 밖은 보임.
        assertFalse(WindowOcclusion.isCandidateVisible(Box(300, 900, 600, 1100), 1, ordered))
        assertTrue(WindowOcclusion.isCandidateVisible(Box(300, 200, 600, 400), 1, ordered))
        // 절반만 가려진 사각형: v1.2.9-test (code 68) 부터는 가시 면적 50% ≥ 40% 라 보이는 것으로 본다
        //  (중심 1점이 스치기만 해도 가려짐으로 판정하던 False Occlusion 제거).
        assertTrue(WindowOcclusion.isCandidateVisible(Box(300, 700, 600, 900), 1, ordered))
        // 60% 이상 덮이면 가림(불가시 잔여 40% 미만) — 대화상자 y≥800 이 박스 y 750~900 의 2/3 를 덮는다.
        assertFalse(WindowOcclusion.isCandidateVisible(Box(300, 750, 600, 900), 1, ordered))
    }

    @Test
    fun visibleAreaFractionCountsResidualArea() {
        val app = win(1, 10, Kind.APP, full)
        val dialog = win(2, 20, Kind.APP, full, active = true, region = listOf(Box(0, 0, 1080, 1200)))
        val ordered = WindowOcclusion.order(listOf(app, dialog))
        val frac = WindowOcclusion.visibleAreaFraction(Box(0, 0, 1080, 2400), 1, ordered)
        assertEquals(0.5f, frac, 0.001f)
        val all = WindowOcclusion.visibleAreaFraction(Box(0, 0, 1080, 1000), 1, ordered)
        assertEquals(0f, all, 0.001f)
    }

    @Test
    fun subtractSplitsBoxAroundCut() {
        val box = Box(0, 0, 100, 100)
        // 완전히 덮지 않는 위쪽 절반 컷 → 아래 절반 조각.
        val pieces = WindowOcclusion.subtract(box, Box(0, 0, 100, 40))
        assertEquals(1, pieces.size)
        assertEquals(Box(0, 40, 100, 100), pieces[0])
        assertEquals(6000L, pieces.sumOf { it.area })
        // 가운데 구멍 → 4조각(위·아래·왼·오른)으로 나뉘고 면적이 정확하다.
        val pieces2 = WindowOcclusion.subtract(box, Box(30, 30, 70, 70))
        assertEquals(4, pieces2.size)
        assertEquals(10000L - 1600L, pieces2.sumOf { it.area })
        // 겹치지 않으면 원본 하나.
        assertEquals(listOf(box), WindowOcclusion.subtract(box, Box(200, 200, 300, 300)))
    }

    @Test
    fun occludersAboveCollectsHigherWindowRegionsOnly() {
        val app = win(1, 10, Kind.APP, full)
        val statusBar = win(2, 20, Kind.SYSTEM, Box(0, 0, dw, 90), region = listOf(Box(0, 0, dw, 90)))
        val ime = win(3, 20, Kind.IME, Box(0, 1500, dw, dh), region = listOf(Box(0, 1500, dw, dh)))
        val own = win(4, 50, Kind.OTHER, Box(0, 0, 200, 200), own = true, region = listOf(Box(0, 0, 200, 200)))
        val ordered = WindowOcclusion.order(listOf(app, statusBar, ime, own))
        val occ = WindowOcclusion.occludersAbove(ordered)
        // 앱 창 위에는 상태바 영역이 있고, 자기 오버레이는 빠진다.
        val appOcc = occ[1] ?: emptyList()
        assertTrue(appOcc.any { it == Box(0, 0, dw, 90) })
        assertFalse(appOcc.any { it == Box(0, 0, 200, 200) })
        // v1.2.9-test (code 68): IME 영역은 차폐 목록에 넣지 않는다 — 키보드 판정은 imeTop 하나로만 한다.
        //  (낮은 클립보드·제안·손글씨 보조 IME 창이 후보를 가려 "가려짐" 오판을 만들던 문제)
        assertFalse(appOcc.any { it == Box(0, 1500, dw, dh) })
        // 최상단 창은 위에 아무것도 없다.
        assertTrue((occ[4] ?: emptyList()).isEmpty())
        // 앱 창 밖(상태바 밖)의 사각형은 보인다.
        assertTrue(WindowOcclusion.isBoxVisible(Box(100, 300, 500, 600), appOcc))
        // IME 영역도 이제 창 차폐로는 보이지 않음(키보드는 imeTop 판정에서 막힌다)
        assertTrue(WindowOcclusion.isBoxVisible(Box(100, 1520, 500, 1700), appOcc))
        assertFalse(WindowOcclusion.isBoxVisible(Box(100, 10, 500, 80), appOcc))
    }

    // ---------------------------------------------------------------- v1.2.8-test (code 58)

    @Test
    fun accessibilityOverlayNeverOccludesEvenWithoutOwnerInfo() {
        // 제보: 하단 "제미나이가 사용 중" 배지(TYPE_ACCESSIBILITY_OVERLAY, touchable)는 창 root 가 null 인
        // 순간이 흔해 ownPackage 판정이 실패했다. 소유자와 무관하게 OVERLAY 는 후보·차폐 양쪽에서 빠져야 한다.
        val app = win(1, 10, Kind.APP, full, active = true, focused = true)
        val badgeBox = Box(380, 2180, 700, 2280)
        val badge = win(
            5, 50, Kind.OVERLAY, badgeBox,
            active = true, focused = false, region = listOf(badgeBox), own = false
        )
        val windows = listOf(app, badge)
        // 후보 창에서 배지가 빠진다.
        assertEquals(listOf(1), WindowOcclusion.eligibleWindowIndexes(windows, dw, dh))
        // 차폐 목록에도 들어가지 않는다 → 배지 아래 버튼이 보인다.
        val ordered = WindowOcclusion.order(windows)
        val occ = WindowOcclusion.occludersAbove(ordered, dw, dh)
        assertTrue((occ[1] ?: emptyList()).isEmpty())
        assertTrue(WindowOcclusion.isBoxVisible(Box(400, 2200, 680, 2260), occ[1] ?: emptyList()))
        assertTrue(WindowOcclusion.isCandidateVisible(Box(400, 2200, 680, 2260), 1, ordered, dw, dh))
    }

    @Test
    fun emptyTouchableRegionDoesNotOcclude() {
        // FLAG_NOT_TOUCHABLE 창·제스처 모드 내비바는 region 이 빈 것이 정상 — bounds 로 대체하면 안 된다.
        val app = win(1, 10, Kind.APP, full)
        val untouchable = win(2, 30, Kind.SYSTEM, full, region = emptyList())
        val ordered = WindowOcclusion.order(listOf(app, untouchable))
        assertFalse(WindowOcclusion.isPointCovered(500, 1200, 1, ordered))
        assertEquals(1f, WindowOcclusion.visibleAreaFraction(full, 1, ordered), 0.001f)
        val occ = WindowOcclusion.occludersAbove(ordered, dw, dh)
        assertTrue((occ[1] ?: emptyList()).isEmpty())
    }

    @Test
    fun inactiveFullscreenSystemContainerIsSkippedButActiveShadeIsKept() {
        val app = win(1, 10, Kind.APP, full)
        // 비활성 SYSTEM 창이 화면 전체를 덮음(투명 시스템 컨테이너 의심) → 차폐에서 제외.
        val ghost = win(2, 40, Kind.SYSTEM, full, active = false, region = listOf(full))
        val orderedGhost = WindowOcclusion.order(listOf(app, ghost))
        val occGhost = WindowOcclusion.occludersAbove(orderedGhost, dw, dh)
        assertTrue((occGhost[1] ?: emptyList()).isEmpty())
        assertTrue(WindowOcclusion.isCandidateVisible(Box(100, 100, 400, 300), 1, orderedGhost, dw, dh))
        // 알림창이 실제로 내려와 active 가 되면 그대로 차폐한다.
        val shade = ghost.copy(active = true)
        val orderedShade = WindowOcclusion.order(listOf(app, shade))
        val occShade = WindowOcclusion.occludersAbove(orderedShade, dw, dh)
        assertTrue(occShade[1]?.contains(full) == true)
        assertFalse(WindowOcclusion.isCandidateVisible(Box(100, 100, 400, 300), 1, orderedShade, dw, dh))
        // v1.2.9-test (code 68.3): 비활성 상태바(상단 크롬)도 이제 차폐에서 제외된다(Deep Research: 상시 상주 TYPE_SYSTEM 엣지·크롬).
        val status = win(3, 40, Kind.SYSTEM, Box(0, 0, dw, 90), active = false, region = listOf(Box(0, 0, dw, 90)))
        val occStatus = WindowOcclusion.occludersAbove(WindowOcclusion.order(listOf(app, status)), dw, dh)
        assertTrue((occStatus[1] ?: emptyList()).isEmpty())
        // 반대로 active 가 된 SYSTEM(알림창 등)은 그대로 차폐한다.
        val statusActive = status.copy(active = true)
        val occStatusActive = WindowOcclusion.occludersAbove(WindowOcclusion.order(listOf(app, statusActive)), dw, dh)
        assertTrue(occStatusActive[1]?.contains(Box(0, 0, dw, 90)) == true)
    }
}
