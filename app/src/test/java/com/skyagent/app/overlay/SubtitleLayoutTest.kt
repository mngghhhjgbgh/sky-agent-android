package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.4: SubtitleLayout 단위 테스트 — 세로 폰은 기존 폭 그대로, 넓은 화면(가로 회전·태블릿)은
 * 최대 480dp 로 제한되는지 검증한다.
 */
class SubtitleLayoutTest {

    private fun dp(px: Int, density: Float): Float = px / density

    @Test
    fun portraitPhonesKeepOriginalFullWidth() {
        // 360dp 폰 (density 3.0, 1080px): 기존 1080 - 96 = 984px 그대로
        assertEquals(984, SubtitleLayout.bubbleWidthPx(1080, 3.0f))
        // 412dp 폰 (density 2.625, 1082px): 1082 - 84 = 998px 그대로
        assertEquals(998, SubtitleLayout.bubbleWidthPx(1082, 2.625f))
        // 320dp 폰 (density 2.0, 640px): 640 - 64 = 576px 그대로
        assertEquals(576, SubtitleLayout.bubbleWidthPx(640, 2.0f))
    }

    @Test
    fun wideScreensAreCappedAt480dp() {
        // 가로 회전 840dp (density 2.5, 2100px) → 480dp = 1200px
        assertEquals(1200, SubtitleLayout.bubbleWidthPx(2100, 2.5f))
        // 태블릿 800dp (density 2.0, 1600px) → 480dp = 960px
        assertEquals(960, SubtitleLayout.bubbleWidthPx(1600, 2.0f))
        // 태블릿 1280dp (density 2.0, 2560px) → 480dp = 960px
        assertEquals(960, SubtitleLayout.bubbleWidthPx(2560, 2.0f))
        // 아주 큰 태블릿 1280dp density 1.5 → 480dp = 720px
        assertEquals(720, SubtitleLayout.bubbleWidthPx(1920, 1.5f))
    }

    @Test
    fun neverWiderThan480dpNorNarrowerThan220dp() {
        val widths = listOf(360, 412, 600, 800, 840, 1280, 1600)
        for (wDp in widths) {
            for (d in floatArrayOf(1.5f, 2.0f, 2.625f, 3.0f, 3.5f)) {
                val screenPx = (wDp * d).toInt()
                val px = SubtitleLayout.bubbleWidthPx(screenPx, d)
                val w = dp(px, d)
                assertTrue("width $w dp on $wDp dp screen", w <= SubtitleLayout.MAX_WIDTH_DP + 0.01f)
                assertTrue("width $w dp on $wDp dp screen", w >= SubtitleLayout.MIN_WIDTH_DP - 0.01f)
                assertTrue("must fit on screen", px <= screenPx)
            }
        }
    }

    @Test
    fun tinyScreenFallsBackToMinimumWidth() {
        // 200dp 화면 (density 2.0, 400px): 400-64=336 < 440 → 220dp
        assertEquals(440, SubtitleLayout.bubbleWidthPx(400, 2.0f))
    }

    @Test
    fun degenerateDensityFallsBackTo1() {
        // density 0 → 1f 로 간주: 1000 - 32 = 968 → cap 480
        assertEquals(480, SubtitleLayout.bubbleWidthPx(1000, 0f))
        assertEquals(480, SubtitleLayout.bubbleWidthPx(1000, -2f))
    }
}
