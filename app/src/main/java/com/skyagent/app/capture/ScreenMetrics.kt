package com.skyagent.app.capture

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.WindowManager

/**
 * 기기 전체 화면(상태바·내비게이션바·펀치홀 포함)의 해상도·밀도를 한 기준으로 계산한다.
 *
 * v1.0.1(재빌드):
 *  - Android 11(API 30)+: WindowManager.maximumWindowMetrics.bounds 를 사용한다.
 *    (멀티윈도우/분할 화면에서도 '기기 전체 화면'의 bounds를 돌려주는 공식 API)
 *  - 그 이하: Display.getRealSize()
 *  - 화면 캡처(VirtualDisplay/ImageReader)와 접근성 getBoundsInScreen 좌표 변환이 모두 이 값을 쓴다.
 *
 * v1.2.2 (제미나이 협업 + AOSP/공식 문서 대조 검증):
 *  - API 30+에서는 Application/AccessibilityService 기본 Context에서 WindowManager를 바로 꺼내지 않고
 *    반드시 대상 Display에 바인딩된 Context(createDisplayContext(display))로 maximumWindowMetrics.bounds를 읽는다.
 *    (비-UI Context 경고·잘못된 창 크기 반환 방지. resizeableActivity=false 앱 창 크기가 아니라 디스플레이 전체 크기)
 *  - Display.getRealSize()/getRealMetrics()는 API 31에서 deprecated이며, non-resizable 앱에서는 앱 창 크기를
 *    돌려줄 수 있으므로 API 30+에서는 maximumWindowMetrics를 1순위로만 신뢰한다.
 *  - DisplayCutout/상태바/내비게이션바 인셋은 절대 빼지 않는다. (dispatchGesture·전체 화면 MediaProjection·
 *    getBoundsInScreen 모두 전체 디스플레이 픽셀 기준)
 */
object ScreenMetrics {
    private const val TAG = "SkyScreenMetrics"

    /** 전체 화면 크기(px). 현재 회전 방향이 반영된다. */
    @Suppress("DEPRECATION")
    fun displaySize(context: Context): Pair<Int, Int> {
        try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // 1순위: 디스플레이에 바인딩된 Context의 maximumWindowMetrics (공식 권장)
                    try {
                        val displayContext = context.createDisplayContext(display)
                        val bounds = displayContext
                            .getSystemService(WindowManager::class.java)
                            .maximumWindowMetrics
                            .bounds
                        if (bounds.width() > 0 && bounds.height() > 0) {
                            return bounds.width() to bounds.height()
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "createDisplayContext maximumWindowMetrics failed", t)
                    }
                    // 2순위: API 30+ WindowContext (TYPE_APPLICATION_OVERLAY) — 일부 OEM 폴백
                    try {
                        val wc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            context.createWindowContext(
                                display,
                                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                                null
                            )
                        } else {
                            context.createDisplayContext(display).createWindowContext(
                                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                                null
                            )
                        }
                        val bounds = wc
                            .getSystemService(WindowManager::class.java)
                            .maximumWindowMetrics
                            .bounds
                        if (bounds.width() > 0 && bounds.height() > 0) {
                            return bounds.width() to bounds.height()
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "createWindowContext maximumWindowMetrics failed", t)
                    }
                }
                val point = Point()
                display.getRealSize(point)
                if (point.x > 0 && point.y > 0) return point.x to point.y
            }
        } catch (t: Throwable) {
            Log.w(TAG, "displaySize fallback", t)
        }
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    /** 디스플레이 밀도(dpi). VirtualDisplay 생성·재조정과 드로잉 속도(dp/ms) 계산에 쓴다. */
    fun densityDpi(context: Context): Int {
        try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val displayContext = context.createDisplayContext(display)
                val dpi = displayContext.resources.displayMetrics.densityDpi
                if (dpi > 0) return dpi
            }
        } catch (t: Throwable) {
            Log.w(TAG, "densityDpi fallback", t)
        }
        return context.resources.displayMetrics.densityDpi
    }
}
