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
        // 절반만 가려진 사각형: 가시 면적 50% ≥ 40% 이지만 중심이 덮였으면 제외.
        assertFalse(WindowOcclusion.isCandidateVisible(Box(300, 700, 600, 900), 1, ordered))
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
        val statusBar = win(2, 20, Kind.SYSTEM, Box(0, 0, dw, 90))
        val ime = win(3, 20, Kind.IME, Box(0, 1500, dw, dh))
        val own = win(4, 50, Kind.OTHER, Box(0, 0, 200, 200), own = true)
        val ordered = WindowOcclusion.order(listOf(app, statusBar, ime, own))
        val occ = WindowOcclusion.occludersAbove(ordered)
        // 앱 창 위에는 상태바·IME 영역이 있고 자기 오버레이는 빠진다.
        val appOcc = occ[1] ?: emptyList()
        assertTrue(appOcc.any { it == Box(0, 0, dw, 90) })
        assertTrue(appOcc.any { it == Box(0, 1500, dw, dh) })
        assertFalse(appOcc.any { it == Box(0, 0, 200, 200) })
        // 최상단 창은 위에 아무것도 없다.
        assertTrue((occ[4] ?: emptyList()).isEmpty())
        // 앱 창 밖(상태바 밖·IME 밖)의 사각형은 보인다.
        assertTrue(WindowOcclusion.isBoxVisible(Box(100, 300, 500, 600), appOcc))
        assertFalse(WindowOcclusion.isBoxVisible(Box(100, 1520, 500, 1700), appOcc))
    }
}
