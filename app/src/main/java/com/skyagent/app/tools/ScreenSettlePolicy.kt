package com.skyagent.app.tools

/**
 * v1.2.8 (code 46): 도구 실행 후 '화면이 자리를 잡을 때까지' 기다리는 규칙 — 순수 Kotlin.
 *
 * v1.2.7 (code 45)는 고정 delay 대신 200ms 간격 revision 폴링(STABLE_CHECKS=2 → 약 400ms+)만 썼다.
 * 이제 [lastUiEventMs] 기반 이벤트 판정을 먼저 본다:
 *  - 액션 이후 접근성 UI 이벤트(typeWindowStateChanged/typeWindowContentChanged)가 들어오고
 *    [EVENT_QUIET_MS](code 49: 240ms) 동안 추가 변화가 없으면 즉시 '자리 잡음'으로 판정해 캡처한다.
 *  - 이벤트가 전혀 오지 않는 앱(게임·캔버스 등)은 기존 revision 폴백([isSettled])으로 안전하게 돌아간다.
 *
 * 입력창 도구(input_text)는 SkyAccessibilityService 가 입력 글자(text_verified)와 전송 후
 * 입력창 비움(field_cleared)을 이미 폴링으로 확인하므로, 뒤따르는 화면 안정화 대기 규격을
 * v1.2.7(code 45) 250~900 / 350~1500ms → 120~500 / 150~900ms 로 줄였다(검증 단계는 그대로 유지).
 *
 * Android 의존성이 없어 JVM 단위 테스트(ScreenSettlePolicyTest)에서 검증한다.
 */
object ScreenSettlePolicy {

    /** revision 확인 간격(ms) — 한 번의 확인 주기마다 서비스가 화면을 즉시 1장 캡처해 revision 을 갱신한다. */
    const val POLL_MS = 120L

    /** 자리 잡음으로 판정하기 위한 연속 무변화 확인 횟수(2회 = 400ms). */
    const val STABLE_CHECKS = 2

    /**
     * v1.2.8 (code 46): 액션 이후 UI 이벤트가 들어온 뒤 이 시간(ms) 동안 추가 변화가 없으면
     * 화면이 자리 잡은 것으로 본다.
     * v1.2.8-test (code 60): code 59 의 96ms 는 안드로이드 페이지 전환·슬라이드(250~300ms) 도중에
     * 캡처해 반쪽/로딩 화면과 엇박자 배지를 모델에 넘겼다. 이벤트 푸시 대기(awaitUiEventAfter)는 유지하고
     * 조용 시간만 240ms 로 복원한다 — 폴링 지연 없이 전환이 끝났을 때만 캡처한다.
     */
    const val EVENT_QUIET_MS = 240L

    /**
     * v1.2.7-test (code 49): 캡처↔UI 스캔 일관성 재시도 — 캡처 전 화면 상태 키와 스캔 스냅샷 키가
     * 다르면(애니메이션·스크롤 중) 이 간격만큼 쉬고 다시 캡처·스캔한다.
     */
    const val CAPTURE_RETRY_DELAY_MS = 100L

    /** v1.2.7-test (code 49): 캡처↔스캔 일관성 재시도 최대 횟수. */
    const val CAPTURE_MAX_RETRIES = 2

    /**
     * v1.2.6 (code 47): open_app 이 화면에 자리를 잡았다고 보기 위한 최소 상호작용 요소 수.
     * 스플래시/로딩 화면처럼 버튼·입력창이 거의 없는 정적 화면에서는 maxMs 까지 기다린다(최대 2초).
     */
    const val OPEN_APP_MIN_INTERACTIVE_ELEMENTS = 2

    data class Spec(
        val minMs: Long,
        val maxMs: Long,
        val pollMs: Long = POLL_MS,
        val stableChecks: Int = STABLE_CHECKS,
        /** v1.2.6 (code 47): 이벤트 기반 판정에서도 최소 이만큼은 기다린다(0 이면 기존처럼 즉시). */
        val eventMinMs: Long = 0L,
        /** v1.2.6 (code 47): 화면에 상호작용 요소가 준비돼야 자리 잡음으로 본다(스플래시 대기). */
        val requireContentReady: Boolean = false
    ) {
        val enabled: Boolean get() = maxMs > 0L
    }

    /**
     * 도구별 대기 규격.
     *  - open_app: 콜드 스타트·앱 전환 여유 — 최소 500ms, 최대 2000ms
     *    (v1.2.8-test code 60: code 59 의 150ms 는 스플래시·전환 도중 캡처를 유발해 500ms 로 복원. 상호작용 요소 2개 이상이면 이벤트 푸시로 통과)
     *    (v1.2.6 code 47: 스플래시/로딩 과도기에는 상호작용 요소가 준비될 때까지 최대 2초까지 대기)
     *  - tap/tap_id/tap_text/back/home: 최소 250ms, 최대 1200ms
     *  - swipe/scroll: 최소 250ms, 최대 900ms
     *  - input_text(submit=false): 최소 120ms, 최대 500ms / submit=true: 최소 150ms, 최대 900ms
     *  - draw_path/draw_shape: 최소 120ms, 최대 600ms
     *  - wait: 지정 시간 그대로(추가 안정화 없음)
     *  - execute_actions: 스텝마다 ToolExecutor 가 자체 대기 — 추가 대기 없음
     *  - 그 밖(읽기 전용 도구 등): 0ms
     */
    fun specFor(toolName: String, submit: Boolean = false, waitMs: Long = 800L): Spec = when (canonical(toolName)) {
        "open_app" -> Spec(500L, 2000L, eventMinMs = 500L, requireContentReady = true)
        // v1.2.10 (code 73): 고정 최소 대기 축소(250→120ms) — 이벤트가 오면 이벤트 판정이 먼저이고,
        //  이벤트가 없는 화면(게임·캔버스)의 revision 폴백도 POLL_MS 120ms 라 약 0.36초에 정착한다.
        "tap", "tap_id", "tap_text", "press_back", "press_home" -> Spec(120L, 1200L)
        "swipe", "scroll" -> Spec(120L, 900L)
        "input_text" -> if (submit) Spec(100L, 900L) else Spec(80L, 500L)
        "draw_path", "draw_shape" -> Spec(80L, 600L)
        "wait" -> {
            val ms = waitMs.coerceIn(100L, 5000L)
            Spec(ms, ms, pollMs = 0L, stableChecks = 0)
        }
        "execute_actions" -> Spec(0L, 0L)
        else -> Spec(0L, 0L)
    }

    /**
     * 순수 판정기(기존 revision 폴백) — revision 시계열을 주입해 '자리 잡음'을 판정한다.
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

    /**
     * v1.2.8 (code 46) + v1.2.6 (code 47) 이벤트 기반 안정화 판정.
     *  - 액션 이후 UI 이벤트가 들어왔고(sawUiEvent), 마지막 이벤트로부터 [quietMs] 이상 추가 변화가 없으면 true.
     *  - 이벤트가 없으면 false — 호출자는 기존 revision 폴백([isSettled])을 계속 쓴다.
     *  - v1.2.6 (code 47): [Spec.eventMinMs] 전에는 이벤트가 조용해도 완료로 보지 않는다(open_app 은 500ms).
     *    [Spec.requireContentReady] 이면 [contentReady] 가 true 여야 한다(open_app 스플래시 대기).
     *  - wait·execute_actions 처럼 probe 가 없는 규격, 쓰지 않는 도구는 항상 true.
     */
    fun isSettledByEvents(
        spec: Spec,
        elapsedMs: Long,
        sawUiEvent: Boolean,
        sinceLastEventMs: Long,
        quietMs: Long = EVENT_QUIET_MS,
        contentReady: Boolean = true
    ): Boolean {
        if (!spec.enabled) return true
        if (spec.pollMs <= 0L || spec.stableChecks <= 0) return true
        if (!sawUiEvent) return false
        if (elapsedMs < 0L || sinceLastEventMs < 0L) return false
        if (elapsedMs < spec.eventMinMs) return false
        if (spec.requireContentReady && !contentReady) return false
        return sinceLastEventMs >= quietMs
    }

    /**
     * v1.2.6 (code 47): open_app 직후 화면에 상호작용 요소가 충분한지(스플래시·로딩 과도기가 아닌지).
     * interactiveCount < 0 이면 알 수 없는 값 → 막지 않는다(준비된 것으로 본다).
     */
    fun openAppContentReady(interactiveCount: Int): Boolean =
        interactiveCount < 0 || interactiveCount >= OPEN_APP_MIN_INTERACTIVE_ELEMENTS

    /**
     * v1.2.7-test (code 49): 캡처 전 화면 상태 키(stateBefore)와 그 뒤 ui_elements 스캔이 만든
     * 스냅샷 키(stateAfter)가 같은가. 한쪽이라도 비어 있으면(알 수 없음) 막지 않는다.
     *  - 다르면 캡처 JPEG(T1)와 번호표 좌표(T2)가 서로 다른 화면 순간에서 나온 것이라
     *    "배지가 엉뚱한 요소 위에 그려진" 스크린샷이 모델에 전달된다 → 다시 찍어야 한다.
     */
    fun captureConsistent(stateBefore: String, stateAfter: String): Boolean {
        if (stateBefore.isBlank() || stateAfter.isBlank()) return true
        return stateBefore == stateAfter
    }

    /** 캡처↔스캔 일관성 재시도를 더 해야 하는가(attempt = 지금까지 재시도한 횟수). */
    fun shouldRetryCapture(attempt: Int, stateBefore: String, stateAfter: String): Boolean =
        attempt < CAPTURE_MAX_RETRIES && !captureConsistent(stateBefore, stateAfter)

    private fun canonical(name: String): String = when (name.trim().lowercase()) {
        "click_text" -> "tap_text"
        "back" -> "press_back"
        "home" -> "press_home"
        "type_text" -> "input_text"
        "draw_paths", "draw", "free_draw", "draw_strokes" -> "draw_path"
        "draw_shape_outline" -> "draw_shape"
        "execute_action_batch" -> "execute_actions"
        else -> name.trim().lowercase()
    }
}
