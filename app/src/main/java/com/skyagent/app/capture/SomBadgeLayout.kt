package com.skyagent.app.capture

/**
 * v1.2.6 (code 47): Set-of-Mark 번호 배지의 순수 기하 계산 (Android 의존성 없음).
 *
 *  - 기존에는 배지 지름이 크고(≈56px) 요소 박스 왼쪽 위 "안쪽"에 놓여 아이콘 그림을 가렸다.
 *  - 이제는 더 작고 선명한 반투명 배지(지름 약 24~30px, 해상도 비례 상한 clamp)를
 *    요소 박스의 "바깥쪽" 모서리에 놓고 화면 경계 안으로 clamp 한다.
 *
 * JVM 단위 테스트(SomBadgeLayoutTest)로 검증한다.
 */
object SomBadgeLayout {

    /** 배지 반지름 — 짧은 변 × [RADIUS_FRACTION], [MIN_RADIUS_PX]..[MAX_RADIUS_PX] 로 clamp. */
    const val RADIUS_FRACTION = 0.012f
    const val MIN_RADIUS_PX = 8f
    const val MAX_RADIUS_PX = 15f

    /** 바깥 모서리로 내미는 비율(반지름 대비). */
    const val OUTER_OFFSET_FACTOR = 0.45f

    fun radiusPx(width: Float, height: Float): Float {
        val shortSide = minOf(width, height).coerceAtLeast(0f)
        val raw = if (shortSide > 0f) shortSide * RADIUS_FRACTION else MIN_RADIUS_PX
        return raw.coerceIn(MIN_RADIUS_PX, MAX_RADIUS_PX)
    }

    /**
     * 배지 중심(px).
     *  - rect 가 있으면 왼쪽 위 모서리에서 바깥쪽(위·왼쪽)으로 [OUTER_OFFSET_FACTOR]×반지름 만큼 내민 위치.
     *  - rect 가 없으면 중심 좌표(0~1000 정규화)를 쓴다.
     *  - 화면 밖으로 나가지 않게 [radius, w-radius] × [radius, h-radius] 로 clamp.
     */
    fun anchorPx(
        rectLeft: Int,
        rectTop: Int,
        centerX: Int,
        centerY: Int,
        hasRect: Boolean,
        width: Float,
        height: Float,
        radius: Float
    ): Pair<Float, Float> {
        val nx = (if (hasRect) rectLeft else centerX).coerceIn(0, 1000)
        val ny = (if (hasRect) rectTop else centerY).coerceIn(0, 1000)
        val edgeX = nx / 1000f * width
        val edgeY = ny / 1000f * height
        val out = radius * OUTER_OFFSET_FACTOR
        val px = if (hasRect) edgeX - out else edgeX
        val py = if (hasRect) edgeY - out else edgeY
        val maxX = (width - radius).coerceAtLeast(radius)
        val maxY = (height - radius).coerceAtLeast(radius)
        return px.coerceIn(radius, maxX) to py.coerceIn(radius, maxY)
    }
}
