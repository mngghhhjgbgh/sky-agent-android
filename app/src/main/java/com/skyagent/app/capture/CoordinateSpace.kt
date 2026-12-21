package com.skyagent.app.capture

import android.content.Context
import kotlin.math.roundToInt

/**
 * v1.2.2: 캡처 이미지(0~1000 정규화 좌표) ↔ 실제 화면 픽셀(dispatchGesture·getBoundsInScreen)의
 * 단일 좌표 변환 기준.
 *
 * 배경(제미나이 협업 + AOSP 직접 조사로 검증):
 *  - MediaProjection 전체 화면 캡처, AccessibilityService.dispatchGesture, AccessibilityNodeInfo.getBoundsInScreen
 *    세 시스템이 공유하는 유일한 절대 기준은 '현재 회전 기준 전체 디스플레이 물리 픽셀 [0, W) × [0, H)'다.
 *    상태바·내비게이션바·펀치홀(DisplayCutout) 인셋은 빼지 않는다. (전체 화면 캡처와 dispatchGesture 모두 포함 기준)
 *  - 캡처 이미지는 이 전체 화면(또는 Android 14+ '앱 하나만 공유' 시 그 앱 창 영역)을 비율 유지 축소한 것이므로
 *    영역 크기(regionW×regionH)와 원점(originX, originY)만 알면 정확히 역변환된다.
 *    · 전체 화면 공유: origin=(0,0), region=(displayW, displayH) → 항상 정확.
 *    · 단일 앱 공유: onCapturedContentResize가 크기만 주고 원점 API가 없으므로,
 *      AccessibilityWindowInfo(TYPE_APPLICATION)의 boundsInScreen 크기와 ±2px 일치하는 창이 정확히 하나일 때
 *      그 (left, top)을 원점으로 추정한다. 추정 불가면 reliable=false로 표시하고 경고를 모델에 전달한다.
 *  - 픽셀 중심(pixel-center) 대칭 공식:
 *      norm→px : clamp(norm/1000 × S − 0.5, 0, S−1)
 *      px→norm : clamp(round((px + 0.5) / S × 1000), 0, 1000)
 *    VLM이 이미지 영역 [0,S]를 [0,1000]에 연속 매핑하는 기준과 일치하며 왕복 오차를 1px 이하로 만든다.
 *    (v1.2.1까지는 (size-1) 엔드포인트 매핑이라 최대 1px 어긋났다.)
 */
object CoordinateSpace {

    data class Mapping(
        /** 현재 회전 기준 전체 디스플레이 크기(px) */
        val displayW: Int,
        val displayH: Int,
        /** 캡처 영역의 화면 픽셀 원점 (전체 화면이면 0,0) */
        val originX: Int,
        val originY: Int,
        /** 캡처 영역의 화면 픽셀 크기(전체 화면이면 displayW×displayH) */
        val regionW: Int,
        val regionH: Int,
        /** 전체 화면 공유 여부 */
        val fullDisplay: Boolean,
        /** 캡처 영역 원점까지 신뢰할 수 있는지(단일 앱 공유에서 원점 추정 실패 시 false) */
        val reliable: Boolean
    )

    @Volatile
    private var mapping: Mapping? = null

    fun update(m: Mapping) {
        mapping = m
    }

    fun clear() {
        mapping = null
    }

    /**
     * 현재 사용할 좌표 매핑. 디스플레이 회전·해상도 변경으로 저장된 매핑의 display 크기와
     * 현재 ScreenMetrics 크기가 다르면 아직 콜백이 오지 않은 순간이므로 전체 화면 매핑으로 폴백한다.
     */
    fun current(context: Context): Mapping {
        val (dw, dh) = ScreenMetrics.displaySize(context)
        val m = mapping
        if (m != null && m.displayW == dw && m.displayH == dh && m.regionW > 0 && m.regionH > 0) {
            return m
        }
        val w = dw.coerceAtLeast(1)
        val h = dh.coerceAtLeast(1)
        return Mapping(w, h, 0, 0, w, h, fullDisplay = true, reliable = true)
    }

    /** 0~1000 정규화 x → 화면 픽셀 x (Float, 픽셀 중심 기준). */
    fun pxX(norm: Float, m: Mapping): Float {
        if (m.regionW <= 1 || m.displayW <= 1) return 0f
        val v = m.originX + (norm.coerceIn(0f, 1000f) / 1000f) * m.regionW - 0.5f
        return v.coerceIn(0f, (m.displayW - 1).toFloat())
    }

    /** 0~1000 정규화 y → 화면 픽셀 y (Float, 픽셀 중심 기준). */
    fun pxY(norm: Float, m: Mapping): Float {
        if (m.regionH <= 1 || m.displayH <= 1) return 0f
        val v = m.originY + (norm.coerceIn(0f, 1000f) / 1000f) * m.regionH - 0.5f
        return v.coerceIn(0f, (m.displayH - 1).toFloat())
    }

    /** 화면 픽셀 x → 0~1000 정규화 x. */
    fun normX(px: Float, m: Mapping): Int {
        if (m.regionW <= 1) return 0
        val v = ((px + 0.5f - m.originX) / m.regionW) * 1000f
        return v.roundToInt().coerceIn(0, 1000)
    }

    /** 화면 픽셀 y → 0~1000 정규화 y. */
    fun normY(px: Float, m: Mapping): Int {
        if (m.regionH <= 1) return 0
        val v = ((px + 0.5f - m.originY) / m.regionH) * 1000f
        return v.roundToInt().coerceIn(0, 1000)
    }

    /** 픽셀 길이(가로) → 0~1000 정규화 길이 */
    fun normLenX(px: Float, m: Mapping): Int {
        if (m.regionW <= 1) return 0
        return ((px / m.regionW) * 1000f).roundToInt().coerceIn(1, 1000)
    }

    /** 픽셀 길이(세로) → 0~1000 정규화 길이 */
    fun normLenY(px: Float, m: Mapping): Int {
        if (m.regionH <= 1) return 0
        return ((px / m.regionH) * 1000f).roundToInt().coerceIn(1, 1000)
    }
}
