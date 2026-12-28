package com.skyagent.app.live

/**
 * v1.2.8-test (code 53): WebSocket(BidiGenerateContent) 경로의 적응형 네트워크 모드 — 순수 Kotlin.
 *
 * 원칙(v1.2.8-test code 60 — 정확도 우선, code 59 의 960px/MEDIUM 되돌림):
 *  - 평소/빠른 망에서는 `1280px / JPEG 80 / MEDIA_RESOLUTION_HIGH / 1100ms` 를 기준으로 쓴다.
 *    (화면 글자·SoM 번호 배지 인식을 위해 code 58 의 화질을 복원하되, VirtualDisplay 직접 생성·
 *     단일 JPEG 인코딩 같은 무손실 속도 최적화는 유지한다)
 *  - 송신 큐 적체(OkHttp WebSocket queueSize + 우선순위 큐 대기 바이트)나 비디오 프레임 전송 대기 시간이
 *    임계값을 연속 [enterSamples]회 넘길 때만 일시적으로 JPEG 품질과 전송 간격을 낮춘다.
 *    화면 캡처 픽셀 크기(1280px)는 좌표 매핑(프롬프트의 captureWidth)을 흔들지 않도록 유지한다.
 *  - 망이 회복되면(적체·대기 시간이 임계값 아래로 연속 [exitSamples]회) 즉시 기준값으로 되돌린다.
 *
 * 히스테리시스(진입 2회 / 복귀 2회)로 임계값 근처에서 깜빡이지 않는다.
 */
class AdaptiveNetworkPolicy(
    // v1.2.10-test (code 75, Gemini Round 1): 300_000 → 600_000(약 2프레임분). 576×1280 JPEG80 한 장의
    // base64 가 107~333KB 라 단발 큰 프레임 1장만으로 THROTTLED(JPEG64·1650ms → ~0.45 FPS)에 빠졌다.
    // 연속 enterSamples(2)회 유지 시에만 진입하는 기존 히스테리시스와 함께 진짜 적체만 잡는다.
    private val enterBacklogBytes: Long = 600_000L,
    private val enterWaitMs: Long = 700L,
    private val exitBacklogBytes: Long = 60_000L,
    private val exitWaitMs: Long = 150L,
    private val enterSamples: Int = 2,
    private val exitSamples: Int = 2
) {

    enum class Mode { NORMAL, THROTTLED }

    data class Params(
        val maxLongSide: Int,
        val jpegQuality: Int,
        val videoIntervalMs: Long,
        val mediaResolution: String
    )

    var mode: Mode = Mode.NORMAL
        private set

    private var congestedStreak: Int = 0
    private var clearStreak: Int = 0

    fun reset() {
        mode = Mode.NORMAL
        congestedStreak = 0
        clearStreak = 0
    }

    fun onSample(backlogBytes: Long, videoWaitMs: Long): Mode {
        val congested = backlogBytes >= enterBacklogBytes || videoWaitMs >= enterWaitMs
        val clear = backlogBytes <= exitBacklogBytes && videoWaitMs <= exitWaitMs
        if (mode == Mode.NORMAL) {
            clearStreak = 0
            if (congested) {
                congestedStreak++
                if (congestedStreak >= enterSamples) {
                    mode = Mode.THROTTLED
                    congestedStreak = 0
                    clearStreak = 0
                }
            } else {
                congestedStreak = 0
            }
        } else {
            congestedStreak = 0
            if (clear) {
                clearStreak++
                if (clearStreak >= exitSamples) {
                    mode = Mode.NORMAL
                    clearStreak = 0
                    congestedStreak = 0
                }
            } else {
                clearStreak = 0
            }
        }
        return mode
    }

    fun params(): Params = if (mode == Mode.NORMAL) BASELINE else THROTTLED

    /** 진단 카드용 한 줄 요약. */
    fun networkLabel(): String = if (mode == Mode.NORMAL) {
        "Network: normal (1280px/JPEG80/1100ms/HIGH)"
    } else {
        "Network: throttled (1280px/JPEG64/1650ms/HIGH, recovering)"
    }

    companion object {
        /** v1.2.8-test (code 60) 기준값 — 긴 변 1280px·JPEG 80·MEDIA_RESOLUTION_HIGH·1100ms (code 58 값 복원). */
        val BASELINE = Params(1280, 80, 1100L, "MEDIA_RESOLUTION_HIGH")

        /** 일시 저하 모드 — 품질·간격만 낮추고 픽셀 크기(1280px)와 MEDIA_RESOLUTION_HIGH 는 유지. */
        val THROTTLED = Params(1280, 64, 1650L, "MEDIA_RESOLUTION_HIGH")
    }
}
