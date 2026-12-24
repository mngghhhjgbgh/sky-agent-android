package com.skyagent.app.tools

/**
 * v1.2.8-test (code 61): 사용자가 말을 끊거나(바지인) 배지의 정지 버튼을 눌렀을 때
 * 진행 중인 도구 작업을 실제로 취소(job.cancel)할지 정하는 순수 정책.
 *
 *  - 한 번에 여러 스텝을 이어 실행하는 묶음 작업(execute_actions)과
 *    대기 도구(wait / wait_for_text)는 남은 동작을 즉시 멈춰야 한다.
 *    (예전에는 startedIds 에 든 작업의 응답만 버리고 job 은 계속 실행돼, 말을 끊어도 남은 스텝이 계속 눌렸다.)
 *  - 단발 제스처(tap · tap_id · tap_text · swipe · scroll · input_text 등)는 이미 OS 에 넘긴 터치가
 *    원자적으로 끝나야 하므로 취소하지 않고 기존처럼 응답만 폐기(stale)한다.
 */
object ToolCancelPolicy {

    /** 바지인 시 실제로 취소할 도구 이름(정규화 기준). */
    private val CANCELLABLE_ON_BARGE_IN = setOf(
        "execute_actions",
        "execute_action_batch",
        "wait",
        "wait_for_text",
        // v1.2.8-test (code 62): 드로잉 캔버스 앱에 dispatchGesture 로 여러 획을 긋는 중 바지인/정지하면
        // 남은 획을 즉시 멈추고 패스스루를 복구한다(오버레이 잉크 모드는 즉시 표시 후 이미 끝나 있음).
        "draw_path",
        "draw_shape"
    )

    /** 이 도구가 바지인 시 즉시 취소(cancel)할 대상인지. */
    fun shouldCancelOnBargeIn(toolName: String): Boolean {
        val canonical = try {
            CommandDeduplicator.canonicalToolName(toolName)
        } catch (_: Throwable) {
            toolName.trim().lowercase()
        }
        return canonical in CANCELLABLE_ON_BARGE_IN
    }

    /** 묶음(배치) 실행 도구인지 — 진행 스텝 표시(2/4)를 붙일 대상. */
    fun isBatch(toolName: String): Boolean {
        val canonical = try {
            CommandDeduplicator.canonicalToolName(toolName)
        } catch (_: Throwable) {
            toolName.trim().lowercase()
        }
        return canonical == "execute_actions" || canonical == "execute_action_batch"
    }
}
