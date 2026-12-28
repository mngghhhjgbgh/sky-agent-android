package com.skyagent.app.tools

/**
 * v1.2.6(code 44): 도구 결과에 "실행됨 / 아직 완료되지 않음"을 분명히 적는 순수 Kotlin 정책.
 *
 * 사용자 피드백: "하지 않은 일을 했다고 할 때도 있어", "쓰기만 하고 안 보내고 보냈다 하고".
 *  - 실패(status=error)·모호함(ambiguous)·중복 생략(duplicate_suppressed)·캐시 재전송(replay) 결과가
 *    모두 status "ok" 처럼 보여 모델이 "이미 실행됐다 / 완료됐다"고 착각하기 쉬웠다.
 *  - 이제 모든 결과에 ok / executed_now / completed_action / not_done_yet / next_step_hint 를 담고,
 *    이 파일이 그 문구와 플래그를 만든다. Android 의존성이 없어 JVM 단위 테스트(ToolResultPolicyTest)로 검증한다.
 *
 * v1.2.9-test (code 71): "AI가 너무 모든 작업을 말로 설명하는거 같아 답답하고, 행동을 먼저하고 말을 하면 좋겠다".
 *  - 매 toolResponse 끝에 붙던 "매 스텝 짧은 결과를 말하라"는 발화 지시와 중간 단계 예시가
 *    다음 생성 토큰 바로 앞(최근성 편향)에서 매 스텝 발화 신호로 작동해 중간 중계를 유도하던 것을
 *    `SILENT_STEP_RULE`(단계 중 침묵 + 내부 필드 비낭독)로 교체했다.
 *  - 정상 진행 경로(nextStepHint·unchangedScreenHint)의 `tell the user ...` 를 거두고, 실패·차단·전송 미확인 같은
 *    종결 보고에만 1문장 발화를 허용한다.
 */
object ToolResultPolicy {

    const val STATUS_OK = "ok"

    /**
     * v1.2.9-test (code 55): 모든 다음 단계 힌트 끝에 붙이는 공통 꼬리.
     * v1.2.9-test (code 71): "매 스텝 말하라"는 지시를 "단계 중에는 말 없이 다음 도구"로 바꾼 공용 규칙(SSOT).
     *  - 내부 필드(좌표·tap_id·res_id·zone·row_context·tapped_target·도구/JSON 이름)는 판단용일 뿐 낭독 금지.
     *  - 할 일이 남았으면 **말 없이** 다음 도구를 호출하고, 발화는 최종 완료·차단·허용된 질문 때 1문장만.
     */
    const val SILENT_STEP_RULE =
        " Internal fields are for your judgment only — never read them aloud. " +
            "If steps remain, call the next tool silently with zero speech; speak 1 short sentence only when the final goal is done, blocked, or an allowlisted question is needed."

    /**
     * v1.2.8-test (code 57): 부작용 버튼이 차단됐을 때 쓰는 자연스러운 확인 문구.
     * v1.2.9-test (code 67): Action-First — "진행할까요?" 한 마디로 1회만 묻고, 짧은 긍정 1회로 끝낸다.
     */
    const val SIDE_EFFECT_CONFIRM_QUESTION_KO = "진행할까요?"

    /** 잠금·예산 힌트(질문 유도 없음) — 다른 방법 1회 시도 후 1줄 보고. */
    const val HINT_STALL_OR_BUDGET =
        "Action limit or repeated no-change reached. Try one different approach if possible; otherwise report the current state in one concise sentence without asking follow-up questions."

    /** 부작용 버튼 차단 뒤 모델에게 주는 다음 단계 힌트(영문) — 한 번만 묻고 긍정 1회에 바로 실행. */
    fun sideEffectConfirmHint(actionName: String, categoryId: String): String =
        "This tap did NOT run: '$actionName' needs confirmation ($categoryId). Do not retry it or tap alternatives in this turn. " +
            "Ask the user once briefly (Korean: \"$SIDE_EFFECT_CONFIRM_QUESTION_KO\" / English: \"Should I proceed?\"). " +
            "On any short affirmative (\"응/어/해/눌러/그래/그걸로\"), call this exact tap again right away — the confirmation unlocks it once. " +
            "Never say the user \"did not explicitly request\" it or any robotic blame." +
            SILENT_STEP_RULE

    /** 부작용 버튼 차단 안내 문구(한국어) — 모델이 쉽게 바꿔 말할 수 있는 자연스러운 한 문장. */
    fun sideEffectConfirmMessage(actionName: String, categoryId: String): String =
        "'$actionName'은(는) 확인이 필요한 동작($categoryId)이에요. 누르지 않았어요. \"$SIDE_EFFECT_CONFIRM_QUESTION_KO\"처럼 짧게 한 번만 확인하세요. 다른 버튼이나 스와이프로 우회하지 마세요."
    const val STATUS_ERROR = "error"
    const val STATUS_SKIPPED = "skipped"

    data class FailureFields(
        val ok: Boolean,
        val executedNow: Boolean,
        val completedAction: Boolean,
        val notDoneYet: Boolean,
        val hint: String,
        val nextStepHint: String
    )

    /** 실패·미발견·모호함 결과. "아직 완료되지 않음 — 완료라고 말하지 말 것"을 명시한다. */
    fun failure(retryable: Boolean): FailureFields = FailureFields(
        ok = false,
        executedNow = false,
        completedAction = false,
        notDoneYet = true,
        hint = if (retryable) {
            "get_screen_elements로 현재 화면의 버튼·입력창 center [x,y](0~1000 정규화 좌표)를 받아 tap_text 또는 tap(x, y)으로 다시 시도하세요."
        } else {
            "화면 상태를 확인한 뒤 다시 시도하세요."
        },
        nextStepHint = "This action was NOT completed (status=error, ok=false, executed_now=false, not_done_yet=true). " +
            "Do NOT tell the user it is done. Check the latest screen/ui_elements, then either try a different tool call silently " +
            "or say in one short sentence that it is not done yet." +
            (if (retryable) " A retry with a corrected approach is allowed after checking the fresh screen." else "") +
            SILENT_STEP_RULE
    )

    data class SuccessFields(
        val ok: Boolean,
        val executedNow: Boolean,
        val completedAction: Boolean,
        val notDoneYet: Boolean
    )

    /** 도구 자체는 실행됐다는 성공 표시. (목표 달성 여부는 최신 화면에서 확인해야 한다) */
    fun success(): SuccessFields = SuccessFields(
        ok = true,
        executedNow = true,
        completedAction = true,
        notDoneYet = false
    )

    data class SuppressedResult(
        val status: String,
        val ok: Boolean,
        val executedNow: Boolean,
        val completedAction: Boolean,
        val notDoneYet: Boolean,
        val duplicateSuppressed: Boolean,
        val alreadyExecuted: Boolean,
        val reason: String,
        val windowMs: Long,
        val elapsedMs: Long,
        val message: String,
        val instruction: String,
        val nextStepHint: String
    )

    /**
     * CommandDeduplicator 가 같은 명령을 건너뛴(SkipSameCommand) 경우의 합성 응답.
     * 이번 호출은 실행되지 않았고(executed_now=false), 이전 동작이 목표를 이뤘다는 보장도 없다.
     */
    fun suppressed(reason: String, windowMs: Long, elapsedMs: Long): SuppressedResult {
        val what = when (reason) {
            CommandDeduplicator.REASON_SCREEN_UNCHANGED ->
                "화면이 바뀌지 않아 같은 동작을 다시 실행하지 않았어요(중복 생략). 그 동작은 효과가 없었을 수 있어요."
            CommandDeduplicator.REASON_SAME_TURN ->
                "같은 동작을 이번 요청에서 이미 한 번 시도했을 뿐, 이번 호출은 실행되지 않았어요(중복 생략). 이전 시도가 목표를 이뤘다는 뜻은 아니에요."
            CommandDeduplicator.REASON_IN_FLIGHT ->
                "같은 동작이 아직 실행 중이라 다시 실행하지 않았어요(중복 생략)."
            CommandDeduplicator.REASON_COOLDOWN ->
                "방금 실행한 같은 동작이라 다시 실행하지 않았어요(쿨다운)."
            else ->
                "방금 같은 동작을 이미 실행해 이번 호출은 건너뛰었어요(중복 생략)."
        }
        val message = "$what 이번 호출은 실행되지 않았습니다(action_performed=false, executed_now=false, completed_action=false, not_done_yet=true). " +
            "이전 동작이 목표를 실제로 이뤘는지는 최신 화면과 ui_elements에서 직접 확인하세요. " +
            "화면에 결과가 보이지 않으면 완료라고 말하지 말고 다른 방법으로 다시 시도하거나 아직 안 됐다고 말하세요."
        val instruction = "This call was NOT executed now and no action was performed (action_performed=false, executed_now=false, completed_action=false, not_done_yet=true). " +
            "An earlier identical call was only attempted and may or may not have achieved the goal. Check the fresh screen/ui_elements before " +
            "saying anything is done. If the result is not visible on screen, do NOT claim success — try a different action " +
            "or tell the user it has not taken effect yet."
        val nextStepHint = "Duplicate call skipped — nothing ran just now. Verify the actual result on the latest screen/ui_elements. " +
            "If the goal is not visibly achieved, do not report completion; try another approach silently (different tap/tap_text/coordinate), " +
            "or say in one short sentence that it is not done yet." +
            SILENT_STEP_RULE
        return SuppressedResult(
            status = STATUS_SKIPPED,
            ok = false,
            executedNow = false,
            completedAction = false,
            notDoneYet = true,
            duplicateSuppressed = true,
            alreadyExecuted = true,
            reason = reason,
            windowMs = windowMs,
            elapsedMs = elapsedMs,
            message = message,
            instruction = instruction,
            nextStepHint = nextStepHint
        )
    }

    data class ReplayFields(
        val executedNow: Boolean,
        val replayed: Boolean,
        val nextStepHint: String
    )

    /** 같은 call.id 가 재연결 후 다시 온 경우 — 캐시 응답을 재전송하되 "지금 실행된 게 아님"을 표시한다. */
    fun replay(): ReplayFields = ReplayFields(
        executedNow = false,
        replayed = true,
        nextStepHint = "This is a replayed cached tool result from an earlier identical call (executed_now=false, replayed=true). " +
            "It did NOT run just now. Check the latest screen/ui_elements for the real current state before assuming it is done." +
            SILENT_STEP_RULE
    )

    /**
     * 기본 다음 단계 안내.
     * v1.2.9-test (code 71): 정상 진행 경로에서 발화 지시(`tell the user`, "state the short natural outcome")를 제거하고
     * "할 일이 남았으면 말 없이 다음 도구"로 바꿨다. 실패·차단은 도구가 직접 만든 종결 힌트에서 1문장으로 보고한다.
     */
    fun nextStepHint(): String =
        "Check the updated screen and ui_elements. If the user's goal is not yet visible on screen, call the next tool silently without speaking. " +
            "STOP as soon as the requested scope is done — do not scroll, tap, open apps or like/repost/share/follow anything the user did not ask for. " +
            "Continue only the steps the user actually asked for; never tap unrelated side-effect buttons (like/repost/share/follow/delete/save/pay/send) or swipe/search randomly. " +
            "If the target is not in ui_elements, re-check once, judge an English/unlabeled icon from the screenshot + icon_hint/res_id/row_context and tap its center, " +
            "or make one normal scroll/back for the requested screen; if it is still missing, say in one short sentence that you cannot find it." +
            SILENT_STEP_RULE

    /**
     * screen_changed=false 일 때의 안내.
     * v1.2.9-test (code 71): 1회 무변화는 말 없이 다른 요소/방법을 시도하고, 정말 없을 때만 1문장으로 알리게 정리.
     */
    fun unchangedScreenHint(): String =
        "screen_changed=false: the screen has not visibly changed after this action — it does NOT mean the task is complete. " +
            "Do NOT say it is done. Do not call the identical tool again right away (it will be skipped as a duplicate). " +
            "Check the latest ui_elements/screen; if the user asked to send/submit (for example text is still sitting in an input field " +
            "or the sent message is not in the conversation), do only that next needed action (such as tapping the Send/Submit button from " +
            "action_buttons/ui_elements) or call wait(duration_ms) and check again. Do NOT tap unrelated buttons or swipe. " +
            "If the requested target is not there, re-check once or make one normal navigation tap/scroll/back for the requested screen; " +
            "only if it is still missing after that, say in one short sentence that you cannot find it." +
            SILENT_STEP_RULE

    /** 탭·스와이프처럼 화면 반영 여부를 스스로 증명하지 못하는 도구 결과에 붙이는 표시. */
    fun requiresScreenVerification(toolName: String): Boolean = when (CommandDeduplicator.canonicalToolName(toolName)) {
        "tap", "tap_text", "swipe", "scroll", "press_back", "press_home" -> true
        else -> false
    }
}
