package com.skyagent.app.tools

/**
 * v1.2.8 (code 46): 묶음 실행 도구 `execute_actions(steps)` 의 순수 정책 — 순수 Kotlin.
 *
 * 서버 왕복 1회로 앱 안에서 최대 [MAX_STEPS]개 동작을 순서대로 실행하되,
 * 한 스텝이라도 ok=false / ambiguous / 미완료(not_done_yet, completed_action=false, executed_now=false)면
 * 그 스텝에서 즉시 멈춘다(fail-fast). 어느 스텝까지 성공했고 어느 스텝에서 멈췄는지는
 * ToolExecutor 가 completed_steps·failed_step 으로 돌려준다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(ActionBatchPolicyTest)에서 검증한다.
 */
object ActionBatchPolicy {

    /** 한 번에 실행할 수 있는 최대 스텝 수. */
    const val MAX_STEPS = 6

    /** execute_actions 에서 허용하는 동작(정식 이름). */
    val ALLOWED_ACTIONS: Set<String> = linkedSetOf(
        "tap", "tap_id", "tap_text", "input_text", "press_back", "press_home", "scroll", "wait", "open_app"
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

    /** 한 스텝 응답의 플래그를 fail-fast 판정에 쓰는 형태로 요약. */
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

    data class StepVerdict(val ok: Boolean, val reason: String)

    /**
     * 한 스텝이 '완료'인지 판정한다.
     *  - status=ok 이고 ok=true 여야 한다.
     *  - ambiguous=true(예: open_app 후보 여러 개)면 멈춘다.
     *  - executed_now=false(중복 생략·미실행)면 멈춘다.
     *  - not_done_yet=true 또는 completed_action=false(예: input_text 입력만 됨)면 멈춘다.
     */
    fun evaluateStep(
        status: String,
        ok: Boolean,
        ambiguous: Boolean,
        notDoneYet: Boolean,
        completedAction: Boolean,
        executedNow: Boolean
    ): StepVerdict = when {
        status != ToolResultPolicy.STATUS_OK || !ok -> StepVerdict(false, "error")
        ambiguous -> StepVerdict(false, "ambiguous")
        !executedNow -> StepVerdict(false, "not_executed")
        notDoneYet || !completedAction -> StepVerdict(false, "not_completed")
        else -> StepVerdict(true, "ok")
    }

    /** 스텝 결과 목록에서 처음 실패하는 인덱스(모두 성공이면 -1). fail-fast 중단 지점. */
    fun firstFailureIndex(outcomes: List<StepOutcome>): Int =
        outcomes.indexOfFirst { !it.verdict().ok }
}
