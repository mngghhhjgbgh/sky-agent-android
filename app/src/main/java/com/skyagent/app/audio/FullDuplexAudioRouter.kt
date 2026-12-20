package com.skyagent.app.audio

/**
 * 마이크 입력 라우터 (v1.0.7: 기본 바지인/barge-in 방식).
 *
 * - 모델이 말하는 중이든 평상시든, AudioStreamer가 올려 준 마이크 20ms 프레임을
 *   게이팅·버퍼링·리플레이 없이 지연 없이 그대로 실시간으로 GeminiLiveClient.sendAudio()에 전달한다.
 * - 모델이 말하는 중에 사용자가 말을 시작하면 서버 자동 VAD(activityHandling=START_OF_ACTIVITY_INTERRUPTS)가
 *   이를 감지해 serverContent.interrupted=true를 보내고, SkyForegroundService가 AudioPlayer.flush()로
 *   재생을 즉시 멈추고 사용자의 새 발화를 듣는다.
 * - 통화 모드(MODE_IN_COMMUNICATION)는 사용하지 않는다(AudioStreamer/AudioPlayer 참고).
 */
class FullDuplexAudioRouter(
    private val sendAudio: (ByteArray) -> Unit
) {

    @Volatile
    private var running: Boolean = false

    fun start() {
        running = true
    }

    fun stop() {
        running = false
    }

    /** 새 WebSocket 세션(재연결) 시작 시 초기화할 버퍼가 없다. */
    fun resetForNewSession() {
    }

    /** 서버가 모델 응답을 만들고 있음. 바지인 모드에서는 별도로 게이팅하지 않는다. */
    fun onModelActivity() {
    }

    /** 서버 turnComplete 수신. */
    fun onTurnComplete() {
    }

    /** 사용자 음소거 등으로 비울 대기 프레임이 없다. */
    fun clearPending() {
    }

    /** 바지인 모드에서는 모델 발화 중 버퍼링하지 않으므로 항상 false. */
    fun hasBufferedSpeech(): Boolean = false

    /** 마이크에서 올라온 20ms(640바이트) 프레임. AudioStreamer의 마이크 스레드에서 호출된다. */
    fun onAudioChunkFromMic(frame: ByteArray) {
        if (!running || frame.isEmpty()) return
        try {
            sendAudio(frame)
        } catch (_: Throwable) {
        }
    }
}
