package com.skyagent.app.tools

/**
 * v1.2.7 (code 45): 도구 실행 후 '화면이 자리를 잡을 때까지' 기다리는 규칙 — 순수 Kotlin.
 *
 * 근본 원인: code 44 까지는 고정 delay(250~800ms) 뒤에 바로 캡처했다. 앱 전환·채팅방 이동·IME
 * 키보드 팝업은 800ms를 넘기는 경우가 흔해, 전환 도중의 반쪽 화면을 모델에게 보내 잘못된 좌표나
 * 이전 화면을 보게 만들었다. 이제 최소 대기 뒤 [pollMs](200ms) 간격으로 서비스가 화면을 즉시 1장
 * 캡처해(probeScreen) 프레임 revision(내용이 바뀔 때 증가)을 지켜보다가, 연속 [STABLE_CHECKS]회
 * 변하지 않으면 '화면이 자리를 잡았다'고 보고 캡처한다. 최대 대기([maxMs])를 넘기면 그대로 진행한다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(ScreenSettlePolicyTest)에서 검증한다.
 */
object ScreenSettlePolicy {

    /** revision 확인 간격(ms) — 한 번의 확인 주기마다 서비스가 화면을 즉시 1장 캡처해 revision 을 갱신한다. */
    const val POLL_MS = 200L

    /** 자리 잡음으로 판정하기 위한 연속 무변화 확인 횟수(2회 = 400ms). */
    const val STABLE_CHECKS = 2

    data class Spec(val minMs: Long, val maxMs: Long, val pollMs: Long = POLL_MS, val stableChecks: Int = STABLE_CHECKS) {
        val enabled: Boolean get() = maxMs > 0L
    }

    /**
     * 도구별 대기 규격.
     *  - open_app: 콜드 스타트·앱 전환 여유 — 최소 500ms, 최대 2000ms
     *  - tap/tap_text/back/home: 최소 250ms, 최대 1200ms
     *  - swipe/scroll: 최소 250ms, 최대 900ms
     *  - input_text(submit=false): 최소 250ms, 최대 900ms / submit=true: 최소 350ms, 최대 1500ms
     *  - draw_path/draw_shape: 최소 120ms, 최대 600ms
     *  - wait: 지정 시간 그대로(추가 안정화 없음)
     *  - 그 밖(읽기 전용 도구 등): 0ms
     */
    fun specFor(toolName: String, submit: Boolean = false, waitMs: Long = 800L): Spec = when (canonical(toolName)) {
        "open_app" -> Spec(500L, 2000L)
        "tap", "tap_text", "press_back", "press_home" -> Spec(250L, 1200L)
        "swipe", "scroll" -> Spec(250L, 900L)
        "input_text" -> if (submit) Spec(350L, 1500L) else Spec(250L, 900L)
        "draw_path", "draw_shape" -> Spec(120L, 600L)
        "wait" -> {
            val ms = waitMs.coerceIn(100L, 5000L)
            Spec(ms, ms, pollMs = 0L, stableChecks = 0)
        }
        else -> Spec(0L, 0L)
    }

    /**
     * 순수 판정기 — revision 시계열을 주입해 '자리 잡음'을 판정한다.
     * @param elapsedMs 최소 대기 후 흐른 시간(ms)
     * @param revs 매 폴링마다 관측한 revision 값들
     */
    fun isSettled(spec: Spec, elapsedMs: Long, revs: List<Long>): Boolean {
        if (!spec.enabled) return true
        // wait 처럼 probe·안정 확인이 없는 규격은 지정 시간을 쉬면 그것으도 끝이다.
        if (spec.pollMs <= 0L || spec.stableChecks <= 0) return true
        if (elapsedMs < spec.minMs) return false
        if (revs.size < spec.stableChecks) return false
        val tail = revs.takeLast(spec.stableChecks)
        return tail.size == spec.stableChecks && tail.all { it == tail.first() }
    }

    private fun canonical(name: String): String = when (name.trim().lowercase()) {
        "click_text" -> "tap_text"
        "back" -> "press_back"
        "home" -> "press_home"
        "type_text" -> "input_text"
        "draw_paths", "draw", "free_draw", "draw_strokes" -> "draw_path"
        "draw_shape_outline" -> "draw_shape"
        else -> name.trim().lowercase()
    }
}
