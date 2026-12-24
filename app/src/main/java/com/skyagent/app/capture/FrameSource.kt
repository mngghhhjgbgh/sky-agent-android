package com.skyagent.app.capture

/**
 * v1.2.8-test (code 53): 화면 프레임 소스 공통 인터페이스.
 *  - [ScreenCapturer]: MediaProjection(전체 화면, HUD 포함) 캡처 — 폴백/기본 경로
 *  - [WindowScreenshotCapturer]: API 34+ takeScreenshotOfWindow(대상 앱 창만, HUD 제외) 캡처 — 우선 경로
 *
 * 서비스는 현재 활성 소스가 무엇이든 같은 방식으로 신선한 프레임을 요청하고 상태 키를 읽는다.
 */
interface FrameSource {

    /** 최신 화면 1장을 지금 캡처해 콜백으로 전달한다. 요청을 받을 수 없으면 false. */
    fun requestFreshFrame(onCaptured: (ByteArray, Int, Int) -> Unit): Boolean

    /** 마지막으로 실제 획득한 프레임 시점의 화면 상태 키. */
    fun frameStateKey(): String

    /** 마지막으로 전달한 프레임이 캐시 폴백이었는지. */
    fun lastDeliveredWasCache(): Boolean

    /**
     * v1.2.8-test (code 59): 마지막으로 전달한 프레임의 내용 다이제스트(테두리 16dp 글로우 영역 제외).
     * 0 이면 미제공 — 호출자는 JPEG CRC32 로 폴백한다.
     */
    fun lastDeliveredDigest(): Long = 0L
}
