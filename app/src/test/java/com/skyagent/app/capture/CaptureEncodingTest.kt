package com.skyagent.app.capture

import com.skyagent.app.live.AdaptiveNetworkPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v1.2.8-test (code 60): 화면 캡처 기본 화질 복원 테스트.
 * code 59 의 960px·JPEG 70·MEDIA_RESOLUTION_MEDIUM 조합이 작은 한글·SoM 번호 배지 인식을 떨어뜨려
 * code 58 의 1280px·JPEG 80·MEDIA_RESOLUTION_HIGH 로 되돌렸다(직접 VirtualDisplay 생성이라는 속도 이점은 유지).
 */
class CaptureEncodingTest {

    @Test
    fun captureDefaultsAreRestoredTo1280Jpeg80() {
        assertEquals(1280, ScreenCapturer.DEFAULT_MAX_LONG_SIDE)
        assertEquals(80, ScreenCapturer.DEFAULT_JPEG_QUALITY)
        // 적응형 네트워크 정책의 기준값과 캡처 기본값이 어긋나지 않아야 한다.
        assertEquals(AdaptiveNetworkPolicy.BASELINE.maxLongSide, ScreenCapturer.DEFAULT_MAX_LONG_SIDE)
        assertEquals(AdaptiveNetworkPolicy.BASELINE.jpegQuality, ScreenCapturer.DEFAULT_JPEG_QUALITY)
    }

    @Test
    fun outputSizeKeepsAspectRatioAt1280LongSide() {
        assertEquals(576 to 1280, ScreenCapturer.outputSizeFor(1440, 3200, ScreenCapturer.DEFAULT_MAX_LONG_SIDE))
        assertEquals(1280 to 576, ScreenCapturer.outputSizeFor(3200, 1440, ScreenCapturer.DEFAULT_MAX_LONG_SIDE))
        // 이미 1280 이하인 화면은 그대로 둔다.
        assertEquals(720 to 1280, ScreenCapturer.outputSizeFor(720, 1280, ScreenCapturer.DEFAULT_MAX_LONG_SIDE))
        // 960px 로 낮추면 같은 화면이 432x960 이 된다 — code 59 에서 글자가 작아지던 값.
        assertEquals(432 to 960, ScreenCapturer.outputSizeFor(1440, 3200, 960))
    }
}
