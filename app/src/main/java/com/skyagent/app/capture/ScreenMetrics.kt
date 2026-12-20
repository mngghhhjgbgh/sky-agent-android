package com.skyagent.app.capture

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.WindowManager

/**
 * 기기 전체 화면(상태바·내비게이션바 포함)의 해상도·밀도를 한 기준으로 계산한다.
 *
 * v1.0.1(재빌드):
 *  - Android 11(API 30)+: WindowManager.maximumWindowMetrics.bounds 를 사용한다.
 *    (멀티윈도우/분할 화면에서도 '기기 전체 화면'의 bounds를 돌려주는 공식 API)
 *  - 그 이하: Display.getRealSize()
 *  - 화면 캡처(VirtualDisplay/ImageReader)와 접근성 getBoundsInScreen 좌표 변환이 모두 이 값을 쓴다.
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
                    val displayContext = context.createDisplayContext(display)
                    val bounds = displayContext
                        .getSystemService(WindowManager::class.java)
                        .maximumWindowMetrics
                        .bounds
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        return bounds.width() to bounds.height()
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

    /** 디스플레이 밀도(dpi). VirtualDisplay 생성·재조정에 쓴다. */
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
