package com.skyagent.app.tools

/**
 * v1.2.6 (code 46/47): 묶음 실행 도구 `execute_actions(steps)` 의 순수 정책 — 순수 Kotlin.
 *
 * v1.2.6 (code 47) 개선:
 *  - 허용 동작에 `swipe` 추가(총 10종), 최대 스텝 6 → 8.
 *  - 판정을 [ToolStatus.batchDecision] 으로 통일:
 *      · `input_text(submit=false)`(typed_not_sent)는 배치 중간에서 멈추지 않고 다음 스텝(전송 버튼 tap 등)으로 이어간다.
 *      · `send_uncertain`(전송 미확인)은 모델에게 일시정지(PAUSE_FOR_MODEL) — 다음 턴에 모델이 화면을 보고 판단한다.
 *      · 그 밖의 실패·ambiguous·미완료는 기존처럼 즉시 중단(fail-fast).
 *  - 화면 지문 비교(v1.2.7-test code 51 확대): 앞 스텝이 화면을 바꿨는데 다음 스텝이 `tap_id`/`tap(x,y)` 처럼
 *    좌표·번호에 의존하거나, 바뀐 새 화면에서 `swipe`·`scroll`·`press_back`·`press_home`·`open_app` 을 이어 하면
 *    의도치 않은 행동이 되므로 `paused_screen_changed` 로 안전 일시정지한다([requiresFreshScreen]).
 *    `tap_text`·`input_text`·`wait` 는 실행 시점에 화면을 다시 탐색하거나 화면을 바꾸지 않으므로 계속 진행한다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(ActionBatchPolicyTest)에서 검증한다.
 */
object ActionBatchPolicy {

    /** 한 번에 실행할 수 있는 최대 스텝 수. (v1.2.6 code 47: 6 → 8) */
    const val MAX_STEPS = 8

    /**
     * execute_actions 에서 허용하는 동작(정식 이름). (v1.2.6 code 47: swipe 추가 = 10종)
     * v1.2.8-test (code 59): `wait_for_text` 로컬 조건 대기 스텝 추가 = 11종 —
     *  "앱 열기 → 검색 버튼 → 텍스트 입력 → wait_for_text → 제출" 같은 연속 작업을 클라우드 1회 호출로 처리한다.
     */
    val ALLOWED_ACTIONS: Set<String> = linkedSetOf(
        "tap", "tap_id", "tap_text", "input_text", "swipe", "press_back", "press_home", "scroll", "wait", "open_app",
        "wait_for_text"
    )

    /** 별칭을 정식 동작 이름으로 합친다. 허용 목록에 없으면 그대로 lowercase 로 돌려준다. */
    fun canonicalAction(raw: String): String = when (val n = raw.trim().lowercase()) {
        "click_text" -> "tap_text"
        "back" -> "press_back"
        "home" -> "press_home"
        "type_text" -> "input_text"
        else -> n
    }

    fun isAllowed(raw: String): Boolean = canonicalAction(raw) in ALLOWED_ACTIONS

    /**
     * v1.2.6 (code 47): 화면이 바뀌면 이전 좌표·번호표가 stale 해질 수 있어 앞 스텝 실행 후
     * 화면 지문이 달라졌을 때 실행을 멈추고 모델에게 되돌려야 하는 동작인가.
     *  - tap(x,y) · tap_id(id): 이전 화면 기준 좌표/번호 → stale 위험 있음
     *  - v1.2.7-test (code 51): swipe · scroll · press_back · press_home · open_app 도 추가 — 앞 스텝으로
     *    화면이 바뀌었는데 엉뚱한 새 화면에서 직선 제스처·뒤로/홈·앱 전환이 이어지면 의도치 않은 행동이 된다.
     *  - tap_text / input_text / wait: 제외 — 실행 시점에 텍스트·포커스로 다시 찾거나 화면을 바꾸지 않으므로,
     *    tap 입력창 → input_text → tap_text(Send) 같은 정상 배치가 중간 화면 변화로 끊기지 않는다.
     */
    fun requiresFreshScreen(raw: String): Boolean = when (canonicalAction(raw)) {
        "tap", "tap_id", "swipe", "scroll", "press_back", "press_home", "open_app" -> true
        else -> false
    }

    /** 화면 지문 두 개가 다르면 화면이 바뀐 것으로 본다(둘 중 하나라도 알 수 없으면 바뀌지 않은 것으로 본다). */
    fun screenChanged(previousFingerprint: Long, currentFingerprint: Long): Boolean =
        previousFingerprint >= 0L && currentFingerprint >= 0L && previousFingerprint != currentFingerprint

    /**
     * v1.2.10 (code 73): 최근 스텝 지문 목록([recent], 오래된 순) 뒤에 [next] 가 오면 A→B→A→B 2스텝 핑폴인가.
     * 토글 켜고 끄기·팝업 열기/뒤로가기처럼 화면이 계속 바뀌어 보여도 진전이 없는 왕복을 진전으로 세지 않기 위함이다.
     */
    fun isPingPongCycle(recent: List<Long>, next: Long): Boolean {
        if (next < 0L || recent.size < 3) return false
        val n = recent.size
        val a1 = recent[n - 1]
        val b1 = recent[n - 2]
        val a0 = recent[n - 3]
        return a1 >= 0L && b1 >= 0L && a0 == a1 && b1 == next
    }

    /**
     * v1.2.8-test (code 59): execute_actions 스텝 직전 안전 정지 판정.
     * 배치 시작 전에 고정 캡처한 [initialFingerprint] 와 지금 지문 [currentFingerprint] 를 비교한다.
     * (code 51~58 은 스텝이 끝날 때마다 기준 지문을 덮어써서, 앞 스텝이 화면을 바꿔도
     *  `prevFp == curFp` 가 되어 안전 정지가 한 번도 걸리지 않았다 — stale 좌표 오클릭 원인)
     */
    fun batchPauseForStaleScreen(
        stepIndex: Int,
        action: String,
        initialFingerprint: Long,
        currentFingerprint: Long
    ): Boolean = stepIndex > 0 && requiresFreshScreen(action) &&
        screenChanged(initialFingerprint, currentFingerprint)

    /** 한 스텝 응답의 플래그를 판정에 쓰는 형태로 요약. */
    data class StepOutcome(
        val status: String,
        val ok: Boolean,
        val ambiguous: Boolean = false,
        val notDoneYet: Boolean = false,
        val completedAction: Boolean = true,
        val executedNow: Boolean = true
    ) {
        fun verdict(): StepVerdict = evaluateStep(
            status = status,
            ok = ok,
            ambiguous = ambiguous,
            notDoneYet = notDoneYet,
            completedAction = completedAction,
            executedNow = executedNow
        )
    }

    data class StepVerdict(val decision: ToolStatus.BatchDecision, val reason: String) {
        /** 기존 호환: 계속 진행(CONTINUE)이면 true. */
        val ok: Boolean get() = decision == ToolStatus.BatchDecision.CONTINUE
        val pause: Boolean get() = decision == ToolStatus.BatchDecision.PAUSE_FOR_MODEL
        val stop: Boolean get() = decision == ToolStatus.BatchDecision.STOP
    }

    /**
     * 한 스텝의 배치 판정. 규칙은 [ToolStatus.batchDecision] 한 곳에 있다.
     *  - typed_not_sent → CONTINUE (입력만 됐어도 다음 스텝 tap 으로 이어감)
     *  - send_uncertain / paused_screen_changed → PAUSE_FOR_MODEL
     *  - error·ambiguous·not_executed·not_completed → STOP
     */
    fun evaluateStep(
        status: String,
        ok: Boolean,
        ambiguous: Boolean,
        notDoneYet: Boolean,
        completedAction: Boolean,
        executedNow: Boolean
    ): StepVerdict = StepVerdict(
        decision = ToolStatus.batchDecision(status, ok, ambiguous, notDoneYet, completedAction, executedNow),
        reason = ToolStatus.batchReason(status, ok, ambiguous, notDoneYet, completedAction, executedNow)
    )

    /** 스텝 결과 목록에서 처음으로 CONTINUE 가 아닌 곳의 인덱스(모두 이어가면 -1). */
    fun firstFailureIndex(outcomes: List<StepOutcome>): Int =
        outcomes.indexOfFirst { !it.verdict().ok }
}
