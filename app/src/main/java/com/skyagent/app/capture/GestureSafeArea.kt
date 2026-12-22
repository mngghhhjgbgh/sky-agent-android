package com.skyagent.app.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v1.2.4: 스와이프·스크롤 제스처가 시스템 제스처 영역을 건드리지 않도록 좌표를 보정하는 안전 영역 계산.
 *
 * 배경:
 *  - Android 제스처 내비게이션에서 화면 맨 아래(하단 내비게이션 바·제스처 바 주변)에서 손가락을 위로 밀면
 *    앱이 그 스와이프를 받지 못하고 OS가 '홈' 제스처로 가로채 앱이 백그라운드로 내려간다(최근 앱/홈으로 튕김).
 *  - 좌우 가장자리에서 시작하는 스와이프는 '뒤로 가기' 제스처에, 맨 위 상태바·컷아웃에서 아래로 미는 스와이프는
 *    알림창(퀵 설정)에 가로채인다.
 *  - 기존 swipeNormalized는 0~1000 범위만 clamp해 모델이 y=950 같은 좌표를 보내면 그대로 화면 하단 제스처 영역을
 *    터치했다.
 *
 * 해결 (제미나이 협업 + AOSP/Android 공식 문서 대조):
 *  - 실제 WindowInsets(statusBars·navigationBars·systemGestures·mandatorySystemGestures·displayCutout)을
 *    getInsetsIgnoringVisibility 로 읽어(전체화면 앱에서도 유지) 각 변의 안전 여백을 구하고,
 *    실제 인셋이 있을 때는 경계에 8dp 여유를 더한다. 인셋이 0이거나 더 작은 기기에서는 항상 아래 fallback
 *    최소 여백을 보장한다.
 *        좌우: max(인셋 + 8dp, 화면 폭 8%, 40dp)   — 뒤로가기 제스처 가장자리 제외
 *              (AOSP 기본 뒤로가기 엣지 20dp, config_backGestureInset·OEM 고감도 설정은 그보다 넓을 수 있어 40dp)
 *        상단: max(인셋 + 8dp, 화면 높이 10%, 48dp) — 상태바·컷아웃·알림창 끌어내리기 제외
 *        하단: max(인셋 + 8dp, 화면 높이 15%, 120dp) — 홈/최근앱 제스처 바 제외
 *              (가로 회전 시에는 화면 높이가 짧으므로 dp 하한을 56dp로 낮추고 15% 하한은 유지)
 *    비정상적으로 큰 인셋으로 안전 영역이 사라지지 않도록 좌우 20%, 상단 22%, 하단 30% 상한을 둔다.
 *  - 소프트 키보드(IME) 창이 떠 있으면 키보드 상단에서 16dp 위까지를 하단 경계로 삼는다.
 *    (키보드가 화면 아래 35~45%를 덮으므로 그 위에서만 스와이프·스크롤해 키 입력·글라이드 타이핑을 막는다.)
 *  - swipe 도구의 시작·끝 좌표는 이 안전 영역 안으로 자동 clamp한다. (명시적으로 allow_edge=true를 준 경우만 예외)
 *  - scroll 도구는 안전 영역 안의 표준 밴드(세로 24~76%, 가로 14~86%)에서 시작·종료한다.
 *        down(아래로 스크롤): y 760 → 240   (손가락이 아래→위)
 *        up  (위로 스크롤):   y 240 → 760   (손가락이 위→아래)
 *        left : x 860 → 140, right : x 140 → 860
 *  - tap 좌표와 draw_path·draw_shape 자유 그리기 좌표는 이 보정을 적용하지 않는다(버튼·그림 왜곡 방지).
 *    (탭은 시스템 제스처 인셋 안이라도 '단순 탭'은 창에 전달된다 — Android 공식 WindowInsets 문서)
 */
object GestureSafeArea {
    private const val TAG = "SkyGestureSafeArea"

    /** 최소 안전 여백 — 실제 인셋이 더 크면 그 값을 쓴다. */
    const val MIN_SIDE_FRACTION = 0.08f
    const val MIN_TOP_FRACTION = 0.10f
    const val MIN_BOTTOM_FRACTION = 0.15f
    const val MIN_SIDE_DP = 40f
    const val MIN_TOP_DP = 48f
    const val MIN_BOTTOM_DP = 120f
    const val MIN_BOTTOM_LANDSCAPE_DP = 56f
    /** 실제 인셋 경계에 더하는 여유. */
    const val INSET_BUFFER_DP = 8f
    /** 키보드 상단과 제스처 사이 간격. */
    const val IME_GAP_DP = 16f

    /** 안전 영역이 사라지지 않도록 하는 상한. */
    const val MAX_SIDE_FRACTION = 0.20f
    const val MAX_TOP_FRACTION = 0.22f
    const val MAX_BOTTOM_FRACTION = 0.30f

    /** 표준 스크롤 밴드 (0~1000 정규화). */
    const val SCROLL_BAND_LEFT = 140f
    const val SCROLL_BAND_RIGHT = 860f
    const val SCROLL_BAND_TOP = 240f
    const val SCROLL_BAND_BOTTOM = 760f

    data class Insets(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        companion object {
            val ZERO = Insets(0, 0, 0, 0)
        }
    }

    /**
     * 스와이프·스크롤이 머물러야 하는 안전 영역.
     * 픽셀 경계(leftPx..rightPx, topPx..bottomPx)와 0~1000 정규화 경계(leftNorm..rightNorm, topNorm..bottomNorm)를 함께 갖는다.
     * imeOpen이면 bottomNorm이 키보드 상단(imeTopNorm)보다 위로 줄어든다.
     */
    data class Area(
        val widthPx: Int,
        val heightPx: Int,
        val leftPx: Int,
        val topPx: Int,
        val rightPx: Int,
        val bottomPx: Int,
        val leftNorm: Float,
        val topNorm: Float,
        val rightNorm: Float,
        val bottomNorm: Float,
        val insets: Insets,
        val fromWindowInsets: Boolean,
        val imeOpen: Boolean = false,
        val imeTopPx: Int = -1,
        val imeTopNorm: Float = -1f
    )

    data class SwipePoints(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val adjusted: Boolean
    )

    /** 실제 디스플레이 WindowInsets에서 시스템 제스처·바·컷아웃 인셋(px)을 읽는다. API 30 미만이면 0. */
    fun readSystemInsets(context: Context): Insets {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Insets.ZERO
        return try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY) ?: return Insets.ZERO
            val displayContext = context.createDisplayContext(display)
            val wm = displayContext.getSystemService(WindowManager::class.java) ?: return Insets.ZERO
            val windowInsets = wm.maximumWindowMetrics.windowInsets
            val types = WindowInsets.Type.statusBars() or
                WindowInsets.Type.navigationBars() or
                WindowInsets.Type.systemGestures() or
                WindowInsets.Type.mandatorySystemGestures() or
                WindowInsets.Type.displayCutout()
            val i = windowInsets.getInsetsIgnoringVisibility(types)
            Insets(
                i.left.coerceAtLeast(0),
                i.top.coerceAtLeast(0),
                i.right.coerceAtLeast(0),
                i.bottom.coerceAtLeast(0)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "readSystemInsets failed — fallback margins only", t)
            Insets.ZERO
        }
    }

    /**
     * 화면 크기(px)·밀도·시스템 인셋·키보드 상단(px, 없으면 -1)으로 안전 영역을 계산한다. (순수 함수 — 단위 테스트 대상)
     */
    fun compute(
        width: Int,
        height: Int,
        density: Float,
        insets: Insets,
        imeTopPx: Int = -1
    ): Area {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val d = if (density > 0f && density.isFinite()) density else 1f
        val buffer = (INSET_BUFFER_DP * d).roundToInt()

        val sideFloor = max((MIN_SIDE_DP * d).roundToInt(), (w * MIN_SIDE_FRACTION).roundToInt())
        val topFloor = max((MIN_TOP_DP * d).roundToInt(), (h * MIN_TOP_FRACTION).roundToInt())
        val landscape = w > h
        val bottomDpFloor = if (landscape) MIN_BOTTOM_LANDSCAPE_DP else MIN_BOTTOM_DP
        val bottomFloor = max((bottomDpFloor * d).roundToInt(), (h * MIN_BOTTOM_FRACTION).roundToInt())

        val leftPx = min(max(insetWithBuffer(insets.left, buffer), sideFloor), (w * MAX_SIDE_FRACTION).roundToInt())
        val rightPx = min(max(insetWithBuffer(insets.right, buffer), sideFloor), (w * MAX_SIDE_FRACTION).roundToInt())
        val topPx = min(max(insetWithBuffer(insets.top, buffer), topFloor), (h * MAX_TOP_FRACTION).roundToInt())
        val bottomPx = min(max(insetWithBuffer(insets.bottom, buffer), bottomFloor), (h * MAX_BOTTOM_FRACTION).roundToInt())

        val leftNorm = ceil(leftPx * 1000f / w).coerceIn(0f, 1000f)
        val topNorm = ceil(topPx * 1000f / h).coerceIn(0f, 1000f)
        val rightNorm = floor((w - rightPx) * 1000f / w).coerceIn(0f, 1000f)
        var bottomNorm = floor((h - bottomPx) * 1000f / h).coerceIn(0f, 1000f)

        // 소프트 키보드(IME)가 화면 아래를 덮으면 키보드 상단(16dp 위)까지를 하단 경계로 삼는다.
        val imeOpen = imeTopPx in 1 until h && imeTopPx >= (h * 0.15f).roundToInt()
        var imeTopNorm = -1f
        if (imeOpen) {
            val boundPx = (imeTopPx - (IME_GAP_DP * d).roundToInt()).coerceAtLeast(0)
            imeTopNorm = floor(boundPx * 1000f / h).coerceIn(0f, 1000f)
            bottomNorm = max(topNorm + 20f, min(bottomNorm, imeTopNorm)).coerceAtMost(1000f)
        }

        return Area(
            widthPx = w,
            heightPx = h,
            leftPx = leftPx,
            topPx = topPx,
            rightPx = rightPx,
            bottomPx = bottomPx,
            leftNorm = leftNorm,
            topNorm = topNorm,
            rightNorm = rightNorm,
            bottomNorm = bottomNorm,
            insets = insets,
            fromWindowInsets = insets.left > 0 || insets.top > 0 || insets.right > 0 || insets.bottom > 0,
            imeOpen = imeOpen,
            imeTopPx = if (imeOpen) imeTopPx else -1,
            imeTopNorm = imeTopNorm
        )
    }

    private fun insetWithBuffer(inset: Int, buffer: Int): Int =
        if (inset > 0) inset + buffer else inset

    /** swipe 시작·끝 좌표(0~1000 정규화)를 안전 영역 안으로 clamp한다. */
    fun clampSwipe(x1: Float, y1: Float, x2: Float, y2: Float, area: Area): SwipePoints {
        val cx1 = x1.coerceIn(area.leftNorm, area.rightNorm)
        val cy1 = y1.coerceIn(area.topNorm, area.bottomNorm)
        val cx2 = x2.coerceIn(area.leftNorm, area.rightNorm)
        val cy2 = y2.coerceIn(area.topNorm, area.bottomNorm)
        val adjusted = cx1 != x1 || cy1 != y1 || cx2 != x2 || cy2 != y2
        return SwipePoints(cx1, cy1, cx2, cy2, adjusted)
    }

    /** 안전 영역 안의 스크롤 밴드 [left, top, right, bottom] (0~1000 정규화). */
    fun scrollBand(area: Area): FloatArray {
        val left = max(area.leftNorm, SCROLL_BAND_LEFT)
        val top = max(area.topNorm, SCROLL_BAND_TOP)
        val right = min(area.rightNorm, SCROLL_BAND_RIGHT)
        val bottom = min(area.bottomNorm, SCROLL_BAND_BOTTOM)
        // 극단적인 인셋에서도 밴드가 뒤집히지 않도록 최소 폭을 보장한다.
        val safeRight = max(right, left + 20f)
        val safeBottom = max(bottom, top + 20f)
        return floatArrayOf(left, top, safeRight, safeBottom)
    }

    /** 방향 문자열을 down·up·left·right 중 하나로 정규화한다. (한국어 별칭 허용) */
    fun canonicalDirection(raw: String): String? = when (raw.trim().lowercase()) {
        "down", "아래", "아래로" -> "down"
        "up", "위", "위로" -> "up"
        "left", "왼쪽", "왼쪽으로" -> "left"
        "right", "오른쪽", "오른쪽으로" -> "right"
        else -> null
    }

    /**
     * scroll 도구의 direction(내용이 움직이는/보고 싶은 방향) → 스와이프 시작·끝 좌표.
     *  - down : 아래쪽 내용을 보기 위해 손가락을 아래→위로 (y 760 → 240)
     *  - up   : 위쪽 내용을 보기 위해 손가락을 위→아래로 (y 240 → 760)
     *  - left : 손가락을 오른쪽→왼쪽으로 (x 860 → 140)
     *  - right: 손가락을 왼쪽→오른쪽으로 (x 140 → 860)
     */
    fun scrollPoints(direction: String, area: Area): SwipePoints? {
        val b = scrollBand(area)
        val left = b[0]
        val top = b[1]
        val right = b[2]
        val bottom = b[3]
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        return when (canonicalDirection(direction)) {
            "down" -> SwipePoints(cx, bottom, cx, top, adjusted = false)
            "up" -> SwipePoints(cx, top, cx, bottom, adjusted = false)
            "left" -> SwipePoints(right, cy, left, cy, adjusted = false)
            "right" -> SwipePoints(left, cy, right, cy, adjusted = false)
            else -> null
        }
    }

    fun areaJson(area: Area): JSONObject = JSONObject()
        .put("left", area.leftNorm.roundToInt())
        .put("top", area.topNorm.roundToInt())
        .put("right", area.rightNorm.roundToInt())
        .put("bottom", area.bottomNorm.roundToInt())
        .put("left_px", area.leftPx)
        .put("top_px", area.topPx)
        .put("right_px", area.rightPx)
        .put("bottom_px", area.bottomPx)
        .put("from_window_insets", area.fromWindowInsets)
        .put("ime_open", area.imeOpen)
        .put("ime_top", if (area.imeOpen) area.imeTopNorm.roundToInt() else -1)
        .put(
            "insets_px",
            JSONObject()
                .put("left", area.insets.left)
                .put("top", area.insets.top)
                .put("right", area.insets.right)
                .put("bottom", area.insets.bottom)
        )
}
