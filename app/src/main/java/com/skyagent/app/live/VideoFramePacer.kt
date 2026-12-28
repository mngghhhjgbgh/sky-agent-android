package com.skyagent.app.live

import java.util.concurrent.atomic.AtomicLong

/**
 * v1.2.7 (code 45): 화면 프레임(realtimeInput.video) 전송 페이싱 정책 — 순수 Kotlin.
 *
 * 근본 원인: Gemini Live API는 비디오 프레임을 최대 1 FPS로 처리하며, 1 FPS를 넘겨 보낸 프레임은
 * 에러 없이 조용히 버려진다. code 44 까지는 700ms 주기(≈1.43 FPS)로 캡처 프레임을 보내고 도구 실행
 * 직후에는 그 위에 '최신 프레임 1장'을 추가로 보내, 정작 모델이 꼭 봐야 할 '행동 직후 화면'이
 * 1초 간격 제한에 걸려 드롭될 수 있었다. 또 화면(CRC)이 바뀌지 않으면 프레임을 아예 보내지 않아
 * 컨텍스트 윈도우 압축(slidingWindow)이 오래된 턴을 지우면 모델이 화면을 전혀 못 보는 상태가 됐다.
 *
 * 이 클래스는 그 규칙을 한 곳에서 결정한다.
 *  - 모든 비디오 전송 사이에 최소 [minIntervalMs](1100ms) 쿨다운을 강제한다(1 FPS 초과 원천 차단).
 *  - PERIODIC: 화면이 바뀌었거나(changed) 마지막 전송 후 [keyframeIntervalMs](8초)가 지났을 때만 보낸다.
 *  - FRESH(도구 직후): 정기 프레임보다 우선한다. 쿨다운이 남았으면 건너뛴다 —
 *    이때의 최신 스크린샷은 toolResponse.functionResponses[].parts[].inlineData 로 원자 첨부된다.
 *  - FORCE(재연결·세션 재개 직후): 내용이 같아도 한 장 보낸다(새 세션에는 이전에 보낸 화면이 없다).
 *
 * Android 의존성이 없어 JVM 단위 테스트(VideoFramePacerTest)에서 그대로 검증된다.
 */
class VideoFramePacer(
    minIntervalMs: Long = MIN_INTERVAL_MS,
    private val keyframeIntervalMs: Long = KEYFRAME_INTERVAL_MS
) {

    /** v1.2.8-test (code 53): 적응형 네트워크 모드가 전송 간격을 잠시 늘릴 수 있다(기준 1100ms). */
    var minIntervalMs: Long = minIntervalMs
        private set

    /** v1.2.8-test (code 59): 4개 스레드에서 동시에 변이되므로 모든 멤버 접근을 동기화한다. */
    @Synchronized
    fun setMinIntervalMs(ms: Long) {
        minIntervalMs = ms.coerceIn(MIN_INTERVAL_MS, MAX_MIN_INTERVAL_MS)
    }

    @Synchronized
    fun resetMinIntervalMs() {
        minIntervalMs = MIN_INTERVAL_MS
    }

    enum class Kind { PERIODIC, FRESH, FORCE }

    /**
     * v1.2.10-test (code 75): rate_limited 일 때 **남은 쿨다운 + [RETRY_MARGIN_MS] 마진**을 돌려준다.
     * 서비스는 이 값으로 보류 슬롯([PendingVideoFrame])의 재전송을 예약해, 쿨다운 만료 직후 1장을 보낸다.
     */
    data class Decision(val send: Boolean, val reason: String, val retryAfterMs: Long = 0L)

    private var hasSent: Boolean = false
    private var lastSentAtMs: Long = 0L
    private var lastSentDigest: Long = 0L
    private val totalSent = AtomicLong(0L)

    /** 새 소켓/세션 재개: 이전 세션에 보낸 프레임 기억을 버린다(같은 화면이라도 다시 보내야 한다). */
    @Synchronized
    fun onNewSession() {
        hasSent = false
        lastSentAtMs = 0L
        lastSentDigest = 0L
    }

    @Synchronized
    fun hasSentFrame(): Boolean = hasSent

    @Synchronized
    fun lastSentDigestValue(): Long = lastSentDigest

    @Synchronized
    fun msSinceLastSend(nowMs: Long): Long = if (hasSent) (nowMs - lastSentAtMs).coerceAtLeast(0L) else Long.MAX_VALUE

    fun totalSentCount(): Long = totalSent.get()

    /**
     * 지금 이 프레임을 realtimeInput.video 로 보낼지 결정한다.
     * @param kind PERIODIC(정기) / FRESH(도구 직후) / FORCE(재연결 직후)
     * @param nowMs 단조 시계(elapsedRealtime)
     * @param digest 이번 프레임의 내용 다이제스트(테두리 16dp 제외)
     * @param changed 마지막으로 **본** 프레임과 다른지 — 참고용. 전송 판정은 마지막으로 **전송한**
     *              프레임의 다이제스트([lastSentDigest]) 로만 한다(v1.2.8-test code 59).
     */
    @Synchronized
    fun decide(kind: Kind, nowMs: Long, digest: Long, changed: Boolean): Decision {
        // 1) 1 FPS 하드 쿨다운: 어떤 종류든 마지막 전송 후 minIntervalMs 안에는 보내지 않는다.
        //    v1.2.10-test (code 75): 버리지 않고 얼마 뒤에 다시 보내면 되는지(retryAfterMs)를 함께 돌려준다.
        //    (메인 핸들러·타이머 지터를 고려해 RETRY_MARGIN_MS 마진을 더한다 — Gemini Round 1)
        if (hasSent) {
            val elapsed = nowMs - lastSentAtMs
            if (elapsed < minIntervalMs) {
                val remaining = (minIntervalMs - elapsed).coerceAtLeast(0L)
                return Decision(false, "rate_limited", retryAfterMs = remaining + RETRY_MARGIN_MS)
            }
        }
        // 2) 재연결/세션 재개 직후 강제 1장.
        if (kind == Kind.FORCE) {
            return Decision(true, if (hasSent) "reconnect" else "first")
        }
        // 3) 도구 직후 최신 화면 — 쿨다운이 지났으면 정기 프레임보다 먼저 보낸다.
        if (kind == Kind.FRESH) {
            return Decision(true, if (!hasSent) "first" else "fresh")
        }
        // 4) 정기 프레임 — 마지막으로 **전송된** 프레임과 비교한다.
        //    v1.2.8-test (code 59): rate_limited 등으로 전송되지 못한 프레임의 다이제스트를 기준으로
        //    삼으면(서비스의 lastFrameDigest 덮어쓰기 버그), 쿨다운이 끝난 뒤 같은 새 화면이 와도
        //    '변경 없음'으로 오판되어 키프레임(8초)까지 새 화면이 전송되지 않았다.
        if (!hasSent) return Decision(true, "first")
        val sameAsSent = digest == lastSentDigest
        if (!sameAsSent) return Decision(true, "changed")
        // 화면이 그대로여도 키프레임 주기가 지났으면 다시 보낸다(컨텍스트 압축으로 사라진 화면 복구).
        if (nowMs - lastSentAtMs >= keyframeIntervalMs) return Decision(true, "keyframe")
        return Decision(false, "unchanged")
    }

    /** 실제로 전송에 성공했을 때만 호출한다. */
    @Synchronized
    fun onSent(nowMs: Long, digest: Long) {
        hasSent = true
        lastSentAtMs = nowMs
        lastSentDigest = digest
        totalSent.incrementAndGet()
    }

    companion object {
        /** 1 FPS 제한(+여유) — 모든 realtimeInput.video 전송 사이의 최소 간격. */
        const val MIN_INTERVAL_MS = 1_100L

        /** 화면이 그대로여도 최신 화면을 컨텍스트 꼬리에 유지하기 위해 다시 보내는 주기. */
        const val KEYFRAME_INTERVAL_MS = 8_000L

        /** 적응형 네트워크 모드에서 허용하는 최대 최소 간격(상한). */
        const val MAX_MIN_INTERVAL_MS = 3_000L

        /** v1.2.10-test (code 75): rate_limited 재예약 지연에 더하는 지터 마진(ms). */
        const val RETRY_MARGIN_MS = 30L
    }
}
