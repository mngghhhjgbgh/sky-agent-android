package com.skyagent.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 67.1, Round 3): CornerGlowView 셰이더→뷰 선형 사상 검증.
 *  - 로컬 행렬은 항상 가역(특이 행렬이면 Skia 가 모서리 셰이더를 그리지 못한다).
 *  - 역행렬로 되돌린 시작/끝 점의 u 좌표가 pStart - phase·cycleLen, pStart + pDelta - phase·cycleLen 과 일치한다.
 */
class GlowShaderMathTest {

    private fun mapPoint(m: FloatArray, x: Float, y: Float): Pair<Float, Float> =
        Pair(m[0] * x + m[1] * y + m[2], m[3] * x + m[4] * y + m[5])

    @Test
    fun matrixIsAlwaysInvertibleForAllCornersAndPhases() {
        // 코너별 시작→끝 (순수 Kotlin — View 없이 좌표만)
        val corners = listOf(
            // startX, startY, endX, endY, pStart, pDelta
            floatArrayOf(100f, 20f, 20f, 100f, 100f, -200f),   // TOP_LEFT (pDelta 음수)
            floatArrayOf(0f, 20f, 80f, 100f, 900f, 200f),      // TOP_RIGHT
            floatArrayOf(80f, 0f, 0f, 80f, 1900f, 200f),       // BOTTOM_RIGHT
            floatArrayOf(100f, 80f, 20f, 0f, 2600f, 200f)      // BOTTOM_LEFT
        )
        val cycleLen = 2000f
        for (c in corners) {
            for (phase in listOf(0f, 0.13f, 0.5f, 0.87f, 0.999f)) {
                val m = GlowShaderMath.shaderToView(c[0], c[1], c[2], c[3], c[4], c[5], phase, cycleLen)
                val inv = GlowShaderMath.invert(m)
                assertNotNull("matrix must be invertible (phase=$phase)", inv)
                val (det, _) = Pair(m[0] * m[4] - m[1] * m[3], 0f)
                assertTrue("det > 0: $det", det > 0f)
                // 뷰 좌표 start → 셰이더 u = pStart - phase*cycleLen
                val (us, vs) = mapPoint(inv!!, c[0], c[1])
                val (ue, ve) = mapPoint(inv, c[2], c[3])
                val expectS = c[4] - phase * cycleLen
                val expectE = c[4] + c[5] - phase * cycleLen
                assertEquals("start u", expectS, us, 0.05f)
                assertEquals("end u", expectE, ue, 0.05f)
                assertEquals("v at start", 0f, vs, 0.05f)
                assertEquals("v at end", 0f, ve, 0.05f)
            }
        }
    }

    @Test
    fun topLeftWrapsByExactCycleSoEdgeSeamColorMatches() {
        // FLOW_CYCLES = 2 → cycleLen = perimeter/2 이므로 TOP_LEFT 의 pStart+pDelta = -cTL 은 perimeter-cTL 과 mod cycle 동일.
        val perimeter = 4000f
        val cycleLen = perimeter / 2f
        val cTL = 100f
        val pStart = cTL
        val pDelta = -2f * cTL
        val phase = 0.37f
        val u = pStart + pDelta - phase * cycleLen
        val wrapU = ((u % cycleLen) + cycleLen) % cycleLen
        val leftEdge = perimeter - cTL
        val leftU = ((leftEdge - phase * cycleLen) % cycleLen + cycleLen) % cycleLen
        assertEquals("seam colors must match after exact cycle wrap", leftU, wrapU, 1e-3f)
    }

    @Test
    fun degenerateGeometryFallsBackToIdentityInsteadOfSingular() {
        val m = GlowShaderMath.shaderToView(0f, 0f, 0f, 0f, 0f, 0f, 0.5f, 1000f)
        assertNotNull(GlowShaderMath.invert(m))
        assertEquals(1f, m[0], 1e-6f)
        assertEquals(1f, m[4], 1e-6f)
    }
}
