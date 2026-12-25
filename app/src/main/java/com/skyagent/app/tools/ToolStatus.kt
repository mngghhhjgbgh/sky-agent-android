package com.skyagent.app.tools

/**
 * v1.2.6 (code 47): 도구 응답 상태 코드와 "실행 성공/배치 계속/일시정지/중단" 판정을 한 곳으로 모은
 * 순수 Kotlin 호환 헬퍼.
 *
 * 배경:
 *  - code 46 까지는 `ToolExecutor`(중복 차단 성공 기록)와 `ActionBatchPolicy`(fail-fast)가 각자
 *    `status == "ok"` 를 하드코딩해 판정했다. 이제 `input_text(submit=false)` 는
 *    `typed_not_sent`, 전송 시도 후 확인 실패는 `send_uncertain`, 배치 중 화면 변경은
 *    `paused_screen_changed` 처럼 더 정직한 상태를 돌려주므로, 두 곳이 같은 규칙을 쓰도록 통일한다.
 *
 * 상태 코드:
 *  - [OK]                   : 도구가 실행됐고 결과도 확인됨
 *  - [TYPED_NOT_SENT]       : 글자를 입력창에만 넣었고 아직 보내지 않음 (부분 완료)
 *  - [SEND_UNCERTAIN]       : 전송을 시도했지만 전송 여부를 확인하지 못함
 *  - [PAUSED_SCREEN_CHANGED]: 배치가 화면 변경을 감지해 안전하게 멈춤 (남은 스텝은 모델이 이어감)
 *  - [SKIPPED]              : 중복 차단 등으로 이번 호출은 실행되지 않음
 *  - [ERROR]                : 실패
 *
 * Android 의존성이 없어 JVM 단위 테스트(ToolStatusTest)에서 그대로 검증한다.
 */
object ToolStatus {

    const val OK = "ok"
    const val ERROR = "error"
    const val SKIPPED = "skipped"
    const val TYPED_NOT_SENT = "typed_not_sent"
    const val SEND_UNCERTAIN = "send_uncertain"
    const val PAUSED_SCREEN_CHANGED = "paused_screen_changed"

    /** v1.2.9-test (code 66): 배치 스텝이 실행됐지만 화면에서 결과를 확인하지 못해(attempted_unverified) 일시정지. */
    const val PAUSED_UNVERIFIED = "paused_unverified"

    /** 도구 결과의 큰 분류. */
    enum class ExecResult { SUCCESS, PARTIAL, UNCERTAIN, FAILED }

    /** execute_actions 배치 스텝 판정. */
    enum class BatchDecision { CONTINUE, PAUSE_FOR_MODEL, STOP }

    fun normalize(status: String): String = status.trim().lowercase()

    /**
     * 중복 차단 기록용: "이 동작은 실제로 실행됐다"로 볼 수 있는 상태인가.
     *  - ok: 실행·확인 완료
     *  - typed_not_sent: 입력만 됐지만 동작 자체는 실행됨 → 같은 입력을 같은 화면에서 또 하지 않게 기록
     *  - send_uncertain / skipped / error 는 기록하지 않아 재시도(새 call.id)를 막지 않는다.
     */
    fun isExecSucceeded(status: String): Boolean {
        val s = normalize(status)
        return s == OK || s == TYPED_NOT_SENT
    }

    /** 상태를 [ExecResult] 로 분류한다. */
    fun execResult(status: String, ok: Boolean): ExecResult {
        val s = normalize(status)
        return when {
            s == ERROR || s == SKIPPED -> ExecResult.FAILED
            s == SEND_UNCERTAIN -> ExecResult.UNCERTAIN
            !ok -> ExecResult.FAILED
            s == TYPED_NOT_SENT -> ExecResult.PARTIAL
            else -> ExecResult.SUCCESS
        }
    }

    /**
     * execute_actions 한 스텝의 다음 동작을 결정한다.
     *  - error/skipped/!ok : STOP (실패)
     *  - send_uncertain / paused_screen_changed : PAUSE_FOR_MODEL (모델이 최신 화면을 보고 이어감)
     *  - ambiguous / !executed_now : STOP
     *  - typed_not_sent : CONTINUE — 입력만 됐어도 다음 스텝(전송 버튼 tap 등)으로 이어간다
     *  - not_done_yet / !completed_action : STOP (기존 fail-fast 유지)
     *  - 그 밖(ok) : CONTINUE
     */
    fun batchDecision(
        status: String,
        ok: Boolean,
        ambiguous: Boolean = false,
        notDoneYet: Boolean = false,
        completedAction: Boolean = true,
        executedNow: Boolean = true
    ): BatchDecision {
        val s = normalize(status)
        if (s == ERROR || s == SKIPPED) return BatchDecision.STOP
        if (s == SEND_UNCERTAIN || s == PAUSED_SCREEN_CHANGED) return BatchDecision.PAUSE_FOR_MODEL
        if (!ok) return BatchDecision.STOP
        if (ambiguous) return BatchDecision.STOP
        if (!executedNow) return BatchDecision.STOP
        if (s == TYPED_NOT_SENT) return BatchDecision.CONTINUE
        if (notDoneYet || !completedAction) return BatchDecision.STOP
        return BatchDecision.CONTINUE
    }

    /** 배치 판정에 대응하는 사람이 읽을 사유 문자열. */
    fun batchReason(
        status: String,
        ok: Boolean,
        ambiguous: Boolean = false,
        notDoneYet: Boolean = false,
        completedAction: Boolean = true,
        executedNow: Boolean = true
    ): String {
        val s = normalize(status)
        val decision = batchDecision(status, ok, ambiguous, notDoneYet, completedAction, executedNow)
        return when (decision) {
            BatchDecision.CONTINUE -> if (s == TYPED_NOT_SENT) TYPED_NOT_SENT else "ok"
            BatchDecision.PAUSE_FOR_MODEL -> if (s == SEND_UNCERTAIN) SEND_UNCERTAIN else PAUSED_SCREEN_CHANGED
            BatchDecision.STOP -> when {
                s == ERROR || s == SKIPPED || !ok -> "error"
                ambiguous -> "ambiguous"
                !executedNow -> "not_executed"
                else -> "not_completed"
            }
        }
    }
}
