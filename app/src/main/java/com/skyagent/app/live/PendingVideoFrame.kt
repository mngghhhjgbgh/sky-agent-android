package com.skyagent.app.live

/**
 * v1.2.10-test (code 75): 화면 프레임 **보류 슬롯** — 순수 Kotlin(JVM 단위 테스트 가능).
 *
 * 사용자 제보(2026-12-28 15:07 KST): "또 화면을 실시간으로 인식안하는거같고".
 * 코드 74까지는 `VideoFramePacer` 가 1 FPS 쿨다운(1100ms, THROTTLED 1650ms)에 걸린 프레임을 그냥 버렸다.
 *  - 창 캡처 틱(1100ms) == 페이서 쿨다운(1100ms) + 콜백/인코딩 지터 때문에 정상망에서도 체감 1.1~3.3초
 *    불규칙(THROTTLED 면 2.2초 이상).
 *  - 사용자 새 발화 시작의 FORCE 프레임(`requestImmediateFrame`, 쿨다운 무관 대체 경로 없음)도 ~50% 유실.
 *  - 도구 실행·SoM 가드·채팅 일시정지가 끝난 직후 현재 화면을 바로 밀어주지 않았다.
 *
 * 해결(Gemini Round 1 권고 — 최소 침습): 거절된 **최신 1장**을 이 슬롯에 보관하고, 쿨다운 만료 시점
 * (+30ms 마진)이나 가드 해제 시점에 서비스가 재전송한다. 슬롯 규칙:
 *  - 최신 1장만 유지(새 프레임이 오면 교체). 같은 digest 의 재시도는 재시도 카운터·원래 보관 시각을 유지.
 *  - **TTL [TTL_MS] 1800ms** — 오래된 화면(예: 복구 직후 3초 전 화면)을 뒤늦게 보내지 않는다.
 *  - rate_limited 재예약은 같은 프레임 최대 [MAX_RATE_RETRIES] 1회, socket_not_ready/backlog 재시도는
 *    [SOCKET_RETRY_DELAY_MS] 250ms 간격 최대 [MAX_SOCKET_RETRIES] 2회.
 *  - FORCE 프레임은 force 플래그로 우선순위를 보존한다(같은 digest 라도 쿨다운 만료 후 전송).
 *  - `seq` 는 offer/clear 마다 증가 — 서비스의 예약 콜백이 낡은 슬롯을 보내지 않게 대조용.
 */
class PendingVideoFrame(
    private val ttlMs: Long = TTL_MS,
    private val maxRateRetries: Int = MAX_RATE_RETRIES,
    private val maxSocketRetries: Int = MAX_SOCKET_RETRIES,
    private val socketRetryDelayMs: Long = SOCKET_RETRY_DELAY_MS
) {

    data class Frame(
        val jpeg: ByteArray,
        val cw: Int,
        val ch: Int,
        val digest: Long,
        val force: Boolean,
        val queuedAtMs: Long,
        val rateRetries: Int = 0,
        val socketRetries: Int = 0
    ) {
        fun isExpired(nowMs: Long, ttlMs: Long): Boolean = nowMs - queuedAtMs > ttlMs
    }

    private var current: Frame? = null
    private var seqCounter: Long = 0L

    @Synchronized
    fun seq(): Long = seqCounter

    @Synchronized
    fun hasPending(): Boolean = current != null

    /**
     * 최신 프레임 1장을 보관한다(교체). 같은 digest·비-FORCE·비-FORCE 보관본이면 재시도 카운터와
     * 최초 보관 시각을 유지한다(같은 화면을 같은 이유로 계속 재예약하지 않도록).
     */
    @Synchronized
    fun offer(jpeg: ByteArray, cw: Int, ch: Int, digest: Long, force: Boolean, nowMs: Long): Frame {
        val cur = current
        val next = when {
            cur != null && cur.digest == digest -> {
                when {
                    // 들어오는 프레임이 FORCE 일 때만 보관 시각·재시도 카운터를 새로 잡는다.
                    force -> Frame(jpeg, cw, ch, digest, true, nowMs, 0, 0)
                    // 스티키 FORCE(Gemini Round 2 P0): FORCE 보관 뒤 같은 화면의 정기 프레임이 와도 force 를 유지하며,
                    //  queuedAtMs·rateRetries·socketRetries 는 절대 리셋하지 않는다 — 매초 리셋되면 TTL 1800ms 와
                    //  MAX_SOCKET_RETRIES 2 가 무력화되어 250ms 무한 재전송 루프가 된다.
                    cur.force -> Frame(jpeg, cw, ch, digest, true, cur.queuedAtMs, cur.rateRetries, cur.socketRetries)
                    // 같은 화면 반복 캡처 — TTL 기준 시각·재시도 카운터를 유지해 TTL 을 무한 연장하지 않는다.
                    else -> Frame(jpeg, cw, ch, digest, false, cur.queuedAtMs, cur.rateRetries, cur.socketRetries)
                }
            }
            else -> Frame(jpeg, cw, ch, digest, force, nowMs, 0, 0)
        }
        current = next
        seqCounter += 1L
        return next
    }

    /** TTL 이 지난 보관본은 버리고 null. 살아 있으면 그대로 돌려준다(전송 전 판단용). */
    @Synchronized
    fun peek(nowMs: Long): Frame? {
        val f = current ?: return null
        if (f.isExpired(nowMs, ttlMs)) {
            current = null
            seqCounter += 1L
            return null
        }
        return f
    }

    /** rate_limited 재예약 여유가 있으면 카운터를 올리고 true. 없으면 보관본을 버리고 false. */
    @Synchronized
    fun canRetryRateLimited(): Boolean {
        val f = current ?: return false
        if (f.rateRetries >= maxRateRetries) {
            current = null
            seqCounter += 1L
            return false
        }
        current = f.copy(rateRetries = f.rateRetries + 1)
        return true
    }

    /** socket_not_ready/backlog 재시도 여유가 있으면 카운터를 올리고 true. 없으면 버리고 false. */
    @Synchronized
    fun canRetrySocket(): Boolean {
        val f = current ?: return false
        if (f.socketRetries >= maxSocketRetries) {
            current = null
            seqCounter += 1L
            return false
        }
        current = f.copy(socketRetries = f.socketRetries + 1)
        return true
    }

    /** 실제 전송(또는 폐기) 후 슬롯을 비운다. */
    @Synchronized
    fun clear() {
        if (current != null) {
            current = null
            seqCounter += 1L
        }
    }

    /**
     * v1.2.10-test (code 75, Gemini Round 2 P0): 전송 시작 전 [expectedSeq] 와 지금 seq 가 같을 때만 비우는
     * 세대 대조 clear(ABA 방지) — 전송 도중 새 프레임이 들어왔으면 그 프레임은 살린다.
     */
    @Synchronized
    fun clearIfSeq(expectedSeq: Long): Boolean {
        if (seqCounter != expectedSeq) return false
        if (current == null) return false
        current = null
        seqCounter += 1L
        return true
    }

    fun socketRetryDelay(): Long = socketRetryDelayMs

    fun ttl(): Long = ttlMs

    companion object {
        /** 보관 프레임 최대 수명(ms) — Gemini Round 1 권고 1800ms. */
        const val TTL_MS = 1_800L

        /** rate_limited 동일 프레임 재예약 최대 횟수. */
        const val MAX_RATE_RETRIES = 1

        /** socket_not_ready/backlog 재시도 간격(ms)과 최대 횟수. */
        const val SOCKET_RETRY_DELAY_MS = 250L
        const val MAX_SOCKET_RETRIES = 2
    }
}
