package com.skyagent.app.live

import org.json.JSONObject

/**
 * v1.2.8-test (code 53): 전송 방식(WebRTC / BidiGenerateContent WebSocket / Live Interactions WebSocket)과
 * 무관하게 서비스가 쓰는 공통 Live 세션 인터페이스.
 *
 * 기존 [GeminiLiveClient] 가 이 인터페이스를 구현하고, [DualTransportLiveClient] 가 모델별 정책으로
 * WebRTC(우선) → WebSocket(폴백)을 투명하게 전환한다. 서비스의 도구·가드 계층은 이 인터페이스만 본다.
 */
interface LiveSessionClient {

    fun connect(apiKey: String, setupMessage: JSONObject)

    fun isReady(): Boolean

    fun disconnect()

    /** 16kHz 16-bit mono PCM 한 조각. WebRTC 경로에서는 RTP 마이크 트랙이 대신하므로 no-op. */
    fun sendAudio(pcm16k: ByteArray)

    /** 화면 JPEG 1장. 큐에 수락되면 true. */
    fun sendVideoFrame(jpeg: ByteArray): Boolean

    fun sendAudioStreamEnd()

    fun sendText(text: String)

    fun sendTextMessage(text: String): Boolean

    fun sendClientContent(text: String, turnComplete: Boolean = true): Boolean

    fun sendToolResponse(
        id: String,
        name: String,
        response: JSONObject,
        screenshotJpeg: ByteArray? = null
    ): Boolean

    /** WebRTC 마이크 트랙 on/off (음소거). 다른 전송에서는 no-op. */
    fun setMicrophoneEnabled(enabled: Boolean) {}

    /** 송신 적체 추정 바이트(OkHttp queueSize + 우선순위 큐 대기량). 적응형 네트워크 판정용. */
    fun sampleBacklogBytes(): Long = 0L

    /** 최근 비디오 프레임이 큐에서 실제 전송되기까지 기다린 ms. */
    fun lastVideoWaitMs(): Long = 0L

    /** 진단 카드에 표시할 현재 전송 방식 이름. */
    val transportLabel: String
        get() = "WebSocket"

    fun isWebRtc(): Boolean = false
}
