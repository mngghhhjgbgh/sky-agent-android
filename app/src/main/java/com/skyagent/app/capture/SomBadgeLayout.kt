package com.skyagent.app.capture

/**
 * v1.2.7-test (code 48): Set-of-Mark 번호 배지의 순수 기하 계산 (Android 의존성 없음).
 *
 *  - v1.2.6(code 47)은 배지를 요소 박스 "바깥쪽(위·왼쪽)"으로 밀어냈는데 박스 테두리를 그리지 않아,
 *    인스타 DM 처럼 아이콘이 촘촘한 화면에서 배지가 위 행·옆 버튼 위에 떠 보여 모델이 잘못된 tap_id를 골랐다.
 *  - v1.2.7-test: 배지를 요소 박스 **안쪽 왼쪽 위 모서리**에 놓아 절대 옆 요소 위로 넘어가지 않게 한다.
 *    (요소 폭/높이가 배지 지름보다 작을 때만 박스 중심 — 그래도 박스 밖으로는 나가지 않는다.)
 *  - 함께 그리는 얇은 박스 테두리([Border])가 "이 번호가 정확히 어느 버튼 박스인지"를 보여 준다.
 *    화면의 25%를 넘는 큰 컨테이너는 테두리를 생략해 시각적 노이즈를 줄인다(OmniParser 방식).
 *
 * JVM 단위 테스트(SomBadgeLayoutTest)로 검증한다.
 */
object SomBadgeLayout {

    /** 배지 반지름 — 짧은 변 × [RADIUS_FRACTION], [MIN_RADIUS_PX]..[MAX_RADIUS_PX] 로 clamp. (지름 20~26px) */
    const val RADIUS_FRACTION = 0.012f
    const val MIN_RADIUS_PX = 10f
    const val MAX_RADIUS_PX = 13f

    /** 요소 박스 테두리 두께(px) — 576×1280 캡처 기준 1.5~2px. */
    const val BOX_STROKE_MIN_PX = 1.5f
    const val BOX_STROKE_MAX_PX = 2f

    /** 이 비율보다 큰 요소(화면 대비 면적)는 테두리를 생략한다. */
    const val BORDER_MAX_AREA_FRACTION = 0.25f

    /** 배지 + 테두리 위치 계산 결과(px). */
    data class Placement(
        /** 배지 원 중심 x(px). */
        val x: Float,
        /** 배지 원 중심 y(px). */
        val y: Float,
        val boxLeft: Float,
        val boxTop: Float,
        val boxRight: Float,
        val boxBottom: Float,
        /** rect 가 있어 박스가 의미 있는가. */
        val hasBox: Boolean,
        /** 박스 테두리를 그릴 만한 크기·비중인가. */
        val drawBorder: Boolean
    )

    fun radiusPx(width: Float, height: Float): Float {
        val shortSide = minOf(width, height).coerceAtLeast(0f)
        val raw = if (shortSide > 0f) shortSide * RADIUS_FRACTION else MIN_RADIUS_PX
        return raw.coerceIn(MIN_RADIUS_PX, MAX_RADIUS_PX)
    }

    fun boxStrokeWidthPx(width: Float, height: Float): Float {
        val shortSide = minOf(width, height).coerceAtLeast(0f)
        return (shortSide * 0.0018f).coerceIn(BOX_STROKE_MIN_PX, BOX_STROKE_MAX_PX)
    }

    /**
     * 배지 중심과 박스(px)를 계산한다.
     *  - rect 가 있으면: 박스가 배지 지름(2r) 이상이면 **박스 안쪽 왼쪽 위 모서리**(l+r, t+r).
     *    박스가 그보다 작으면 박스 중심(배지가 박스 밖으로 나가지 않게).
     *  - rect 가 없으면 중심 좌표(0~1000 정규화)를 쓴다.
     *  - 마지막으로 화면 밖으로 나가지 않게 [radius, w-radius] × [radius, h-radius] 로 clamp 한다.
     */
    fun place(
        rectLeft: Int,
        rectTop: Int,
        rectRight: Int,
        rectBottom: Int,
        centerX: Int,
        centerY: Int,
        hasRect: Boolean,
        width: Float,
        height: Float,
        radius: Float
    ): Placement {
        val maxX = (width - radius).coerceAtLeast(radius)
        val maxY = (height - radius).coerceAtLeast(radius)
        val validRect = hasRect && rectRight > rectLeft && rectBottom > rectTop
        val l = rectLeft.coerceIn(0, 1000) / 1000f * width
        val t = rectTop.coerceIn(0, 1000) / 1000f * height
        val r = rectRight.coerceIn(0, 1000) / 1000f * width
        val b = rectBottom.coerceIn(0, 1000) / 1000f * height
        if (!validRect) {
            val cx = centerX.coerceIn(0, 1000) / 1000f * width
            val cy = centerY.coerceIn(0, 1000) / 1000f * height
            return Placement(
                x = cx.coerceIn(radius, maxX),
                y = cy.coerceIn(radius, maxY),
                boxLeft = 0f, boxTop = 0f, boxRight = 0f, boxBottom = 0f,
                hasBox = false,
                drawBorder = false
            )
        }
        val boxW = (r - l).coerceAtLeast(0f)
        val boxH = (b - t).coerceAtLeast(0f)
        val fits = boxW >= radius * 2f && boxH >= radius * 2f
        val ax = if (fits) l + radius else (l + r) / 2f
        val ay = if (fits) t + radius else (t + b) / 2f
        val area = boxW * boxH
        val screenArea = (width * height).coerceAtLeast(1f)
        val drawBorder = boxW >= 8f && boxH >= 8f && area / screenArea <= BORDER_MAX_AREA_FRACTION
        return Placement(
            x = ax.coerceIn(radius, maxX),
            y = ay.coerceIn(radius, maxY),
            boxLeft = l,
            boxTop = t,
            boxRight = r,
            boxBottom = b,
            hasBox = true,
            drawBorder = drawBorder
        )
    }

    /** 배지 중심(px)만 필요한 호출자를 위한 얇은 래퍼. */
    fun anchorPx(
        rectLeft: Int,
        rectTop: Int,
        rectRight: Int,
        rectBottom: Int,
        centerX: Int,
        centerY: Int,
        hasRect: Boolean,
        width: Float,
        height: Float,
        radius: Float
    ): Pair<Float, Float> {
        val p = place(rectLeft, rectTop, rectRight, rectBottom, centerX, centerY, hasRect, width, height, radius)
        return p.x to p.y
    }
}
