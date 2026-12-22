package com.skyagent.app.overlay

import kotlin.math.roundToInt

/**
 * v1.2.5: 오버레이 자막 버블의 폭 계산(순수 Kotlin — JVM 단위 테스트 대상).
 *
 *  - 세로 폰에서는 기존(v1.1.7)과 똑같이 "화면 폭 - 좌우 여백 32dp"로 화면에 맞춰 꽉 차게 둔다.
 *  - 태블릿·폴더블·가로 회전처럼 넓은 화면에서는 최대 [MAX_WIDTH_DP]로 제한해
 *    자막창이 양옆으로 과하게 늘어나지 않게 한다. (창은 Gravity.BOTTOM | CENTER_HORIZONTAL 로 중앙 정렬)
 *  - 어떤 화면에서도 [MIN_WIDTH_DP] 보다 좁아지지 않는다.
 *
 * 폭(px)은 480dp·220dp·32dp 를 각각 density 로 환산해 계산하므로,
 * 기존 코드의 `(widthPixels - dp(32)).coerceAtLeast(dp(220))` 와 같은 반올림 방식을 쓴다.
 */
object SubtitleLayout {
    /** 자막 버블의 좌우 여백 합계(dp) — 기존 v1.1.7 값 그대로(좌우 16dp씩). */
    const val SIDE_MARGIN_TOTAL_DP = 32

    /** 넓은 화면에서 자막 버블이 이보다 넓어지지 않도록 하는 최대 폭(dp). */
    const val MAX_WIDTH_DP = 480

    /** 아주 좁은 화면에서도 이 폭은 유지하는 최소 폭(dp). */
    const val MIN_WIDTH_DP = 220

    /**
     * 현재 화면 폭(px)과 밀도로 자막 버블 창의 폭(px)을 계산한다.
     * @param screenWidthPx 현재 회전·폴더블 상태가 반영된 디스플레이 전체 폭(px)
     * @param density 디스플레이 밀도(px/dp). 0 이하이면 1f 로 본다.
     */
    fun bubbleWidthPx(screenWidthPx: Int, density: Float): Int {
        val d = if (density > 0f) density else 1f
        fun dp(value: Int): Int = (value * d).roundToInt()
        val gap = dp(SIDE_MARGIN_TOTAL_DP)
        val maxW = dp(MAX_WIDTH_DP)
        val minW = dp(MIN_WIDTH_DP)
        return minOf(screenWidthPx - gap, maxW).coerceAtLeast(minW)
    }
}
