package com.skyagent.app.accessibility

import com.skyagent.app.accessibility.WindowOcclusion.Box
import com.skyagent.app.accessibility.WindowOcclusion.Kind
import com.skyagent.app.accessibility.WindowOcclusion.Win
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 68): False Occlusion 회귀 테스트.
 *
 * 제보: 인스타그램 릴스 화면에서 우측 하트(좋아요 374)가 **훤히 보이는데** 앱이
 * "좋아요 버튼이 가려져 있어 바로 누를 수 없다"고 오판했다.
 *  - IME 보조 창(클립보드·제안·플로팅 키보드)이 차폐로 들어오지 않는다.
 *  - 얇은 스트립·일부만 겹친 오버레이가 버튼 중심을 스쳐도 가시 면적이 40% 이상이면 보이는 것으로 본다.
 *  - 자기 패키지 창은 종류와 무관하게 차폐하지 않는다.
 */
class WindowOcclusionCode68Test {

    private val dw = 1080
    private val dh = 2400
    private val full = Box(0, 0, dw, dh)

    // 인스타 릴스 우측 하트 위치(정규화 920, 470 → 픽셀 약 994, 1128), 크기 약 90x90
    private val heartBox = Box(949, 1083, 1039, 1173)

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
    fun imeAuxiliaryWindowsNeverOccludeTheMiddleOfTheScreen() {
        // 삼성 키보드 클립보드/제안/손글씨 패드 같은 낮은 TYPE_INPUT_METHOD 보조 창이
        // 화면 중앙을 덮는 region 을 들고 있어도 후보를 가리지 않는다(키보드는 imeTop 이 판단).
        val app = win(1, 10, Kind.APP, full, active = true, focused = true)
        val imeStrip = win(
            2, 30, Kind.IME, Box(0, 900, dw, 1400),
            active = true, region = listOf(Box(0, 900, dw, 1400))
        )
        val ordered = WindowOcclusion.order(listOf(app, imeStrip))
        val occ = WindowOcclusion.occludersAbove(ordered, dw, dh)
        assertTrue((occ[1] ?: emptyList()).isEmpty())
        assertTrue(WindowOcclusion.isCandidateVisible(heartBox, 1, ordered, dw, dh))
        assertFalse(WindowOcclusion.isPointCovered(994, 1128, 1, ordered, dw, dh))
        assertTrue(WindowOcclusion.isBoxVisible(heartBox, occ[1] ?: emptyList()))
    }

    @Test
    fun thinStripTouchingBoxCenterDoesNotHideTheButton() {
        // 화면을 가로지르는 얇은 시스템 스트립(높이 16px)이 하트 박스 중심(994, 1128)을 스친다.
        //  → 예전에는 중심이 덮였다는 이유만으로 "가려짐"이었다(가시 면적은 80%+).
        val app = win(1, 10, Kind.APP, full, active = true)
        val hairline = win(
            2, 20, Kind.SYSTEM, Box(0, 1120, dw, 1136),
            active = true, region = listOf(Box(0, 1120, dw, 1136))
        )
        val ordered = WindowOcclusion.order(listOf(app, hairline))
        assertTrue(WindowOcclusion.isPointCovered(994, 1128, 1, ordered, dw, dh)) // 스트립이 중심을 실제로 덮음
        assertTrue(WindowOcclusion.isCandidateVisible(heartBox, 1, ordered, dw, dh)) // 그러나 80% 이상 보임
        assertTrue(WindowOcclusion.isBoxVisible(heartBox, WindowOcclusion.occludersAbove(ordered, dw, dh)[1] ?: emptyList()))
        // 진짜로 60% 이상 덮는 다른 앱 창은 여전히 가림
        val cover = win(3, 20, Kind.APP, full, active = true, region = listOf(Box(900, 1083, 1039, 1141)))
        val ordered2 = WindowOcclusion.order(listOf(app, cover))
        assertFalse(WindowOcclusion.isCandidateVisible(heartBox, 1, ordered2, dw, dh))
    }

    @Test
    fun ownPackageWindowNeverOccludesEvenIfClassifiedAsApp() {
        // 자기 패키지 창은 kind 가 무엇이든(예: 창 타입 판정이 어긋난 경우) 차폐하지 않는다.
        val app = win(1, 10, Kind.APP, full, active = true)
        val ownOverlay = win(
            2, 50, Kind.OTHER, full,
            active = false, region = listOf(full), own = true
        )
        val ownAsApp = win(3, 50, Kind.APP, full, active = false, region = listOf(full), own = true)
        val ordered = WindowOcclusion.order(listOf(app, ownOverlay, ownAsApp))
        val occ = WindowOcclusion.occludersAbove(ordered, dw, dh)
        assertTrue((occ[1] ?: emptyList()).isEmpty())
        assertTrue(WindowOcclusion.isCandidateVisible(heartBox, 1, ordered, dw, dh))
    }

    @Test
    fun inactiveSystemEdgePanelAndStatusBarDoNotOccludeTheRightActionBar() {
        // Deep Research: AOSP 는 다른 앱의 TYPE_APPLICATION_OVERLAY 를 TYPE_SYSTEM 으로 보고한다.
        //  삼성 엣지 패널·원핸드 핸들(비활성 TYPE_SYSTEM, 우측 엣지 폭 120px)이 상시 상주한다.
        val app = win(1, 10, Kind.APP, full, active = true, focused = true)
        val rightHeart = Box(900, 400, 1044, 544) // 144x144, 중심 (972, 472)
        val edgePanel = win(
            2, 30, Kind.SYSTEM, Box(960, 350, dw, 850),
            active = false, focused = false, region = listOf(Box(960, 350, dw, 850))
        )
        val statusBar = win(3, 35, Kind.SYSTEM, Box(0, 0, dw, 121), active = false, region = listOf(Box(0, 0, dw, 121)))
        val navBar = win(4, 35, Kind.SYSTEM, Box(0, 2273, dw, dh), active = false, region = listOf(Box(0, 2273, dw, dh)))
        val ordered = WindowOcclusion.order(listOf(app, edgePanel, statusBar, navBar))
        val occ = WindowOcclusion.occludersAbove(ordered, dw, dh)
        assertTrue("edge panel must be skipped: ${occ[1]}", (occ[1] ?: emptyList()).isEmpty())
        assertTrue(WindowOcclusion.isCandidateVisible(rightHeart, 1, ordered, dw, dh))
        assertTrue(WindowOcclusion.isCandidateVisible(Box(100, 40, 300, 100), 1, ordered, dw, dh))
        assertTrue(WindowOcclusion.isCandidateVisible(Box(400, 2280, 600, 2360), 1, ordered, dw, dh))
        // 사용자가 엣지 서랍을 실제로 연 경우(active + 폭 400px)는 정상 차폐한다.
        val openDrawer = win(5, 30, Kind.SYSTEM, Box(680, 200, dw, 2200), active = true, region = listOf(Box(680, 200, dw, 2200)))
        val ordered2 = WindowOcclusion.order(listOf(app, openDrawer))
        assertFalse(WindowOcclusion.isCandidateVisible(Box(900, 400, 1044, 544), 1, ordered2, dw, dh))
        // 반투명 대형 컨테이너(55% ≥ 50%)도 비활성이면 차폐 제외
        val bigGhost = win(6, 30, Kind.SYSTEM, Box(0, 540, dw, 1860), active = false, region = listOf(Box(0, 540, dw, 1860)))
        val occ3 = WindowOcclusion.occludersAbove(WindowOcclusion.order(listOf(app, bigGhost)), dw, dh)
        assertTrue((occ3[1] ?: emptyList()).isEmpty())
    }

    @Test
    fun centerCoveredByRealModalReturnsSafeTapPointOrBlocks() {
        // R2-02: 중심이 실제 모달에 55% 덮였더라도 남은 영역에 24px 이상 사각형이 있으면 안전 탭 좌표를 돌려준다.
        val button = Box(100, 100, 300, 300) // 200x200 중심 (200,200)
        val partial = listOf(Box(100, 190, 300, 300))
        assertTrue(WindowOcclusion.isBoxVisible(button, partial))
        val point = WindowOcclusion.safeTapPoint(button, partial)
        assertTrue(point != null)
        assertTrue(point!!.fromCenter.not())
        assertTrue(point.x in 100 until 300 && point.y in 100 until 190)
        // 남은 영역이 얇은 조각(높이 10px < 24px)으로만 남으면 가림 — 중심(모달 위)을 오탭하지 않는다.
        val sliver = listOf(Box(100, 110, 300, 290))
        assertFalse(WindowOcclusion.isBoxVisible(button, sliver))
        assertTrue(WindowOcclusion.safeTapPoint(button, sliver) == null)
        // 차폐가 없으면 중심 그대로
        val center = WindowOcclusion.safeTapPoint(button, emptyList())
        assertTrue(center != null && center.fromCenter && center.x == 200 && center.y == 200)
    }

    @Test
    fun safeTapPointOverridesCandidateCenterUsedForTapCoordinates() {
        // R3-02: 중심이 모달에 덮인 후보의 center 는 잔여 가시 영역의 안전 좌표를 쓴다.
        val plain = UiReadPolicy.UiCandidate(left = 100, top = 100, right = 300, bottom = 300)
        assertEquals(200, plain.centerX)
        assertEquals(200, plain.centerY)
        val shifted = UiReadPolicy.UiCandidate(
            left = 100, top = 100, right = 300, bottom = 300, tapCenterX = 200, tapCenterY = 145
        )
        assertEquals(200, shifted.centerX)
        assertEquals(145, shifted.centerY)
    }

    @Test
    fun visibleAreaFractionBoundaryAtFortyPercent() {
        // 하트 박스의 약 64%를 덮으면 가림(잔여 <40%), 55%를 덮으면 보임
        val app = win(1, 10, Kind.APP, full, active = true)
        val sixty = win(2, 20, Kind.APP, Box(949, 1000, 1039, 1141), active = true, region = listOf(Box(949, 1000, 1039, 1141)))
        val fiftyFive = win(3, 20, Kind.APP, Box(949, 1000, 1039, 1133), active = true, region = listOf(Box(949, 1000, 1039, 1133)))
        assertFalse(WindowOcclusion.isCandidateVisible(heartBox, 1, WindowOcclusion.order(listOf(app, sixty)), dw, dh))
        assertTrue(WindowOcclusion.isCandidateVisible(heartBox, 1, WindowOcclusion.order(listOf(app, fiftyFive)), dw, dh))
    }
}
