package com.skyagent.app.tools

/**
 * v1.2.6(code 44): 도구 결과에 "실행됨 / 아직 완료되지 않음"을 분명히 적는 순수 Kotlin 정책.
 *
 * 사용자 피드백: "하지 않은 일을 했다고 할 때도 있어", "쓰기만 하고 안 보내고 보냈다 하고".
 *  - 실패(status=error)·모호함(ambiguous)·중복 생략(duplicate_suppressed)·캐시 재전송(replay) 결과가
 *    모두 status "ok" 처럼 보여 모델이 "이미 실행됐다 / 완료됐다"고 착각하기 쉬웠다.
 *  - 이제 모든 결과에 ok / executed_now / completed_action / not_done_yet / next_step_hint 를 담고,
 *    이 파일이 그 문구와 플래그를 만든다. Android 의존성이 없어 JVM 단위 테스트(ToolResultPolicyTest)로 검증한다.
 */
object ToolResultPolicy {

    const val STATUS_OK = "ok"

    /**
     * v1.2.8-test (code 55): 사용자 피드백 "AI가 어디 좌표에 있는 어떤 걸 클릭했다고 말한다" 대응.
     * 결과에 담긴 좌표(x, y)·tap_id·res_id·zone·row_context·tapped_target·도구/JSON 필드명은 모델의
     * 내부 판단용일 뿐이며, 사용자에게는 결과만 짧고 자연스럽게 말해야 한다. 모든 다음 단계 힌트 끝에 붙인다.
     */
    const val NO_INTERNAL_TERMS_SPEECH_RULE =
        " These fields (coordinates, tap_id, res_id, zone, row_context, tapped_target, tool/JSON names) " +
            "are for your own judgment only — never say them aloud to the user; " +
            "state only the short natural outcome (e.g. \"Opened your DMs.\", \"Sent it.\")."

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
            NO_INTERNAL_TERMS_SPEECH_RULE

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
            "Do NOT tell the user it is done. Check the latest screen/ui_elements, then either try a different tool call " +
            "or tell the user plainly that it is not done yet." +
            (if (retryable) " A retry with a corrected approach is allowed after checking the fresh screen." else "") +
            NO_INTERNAL_TERMS_SPEECH_RULE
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
            "If the goal is not visibly achieved, do not report completion; try another approach (different tap/tap_text/coordinate) or tell the user." +
            NO_INTERNAL_TERMS_SPEECH_RULE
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
            "It did NOT run just now. Check the latest screen/ui_elements for the real current state before assuming it is done " +
            "or telling the user." +
            NO_INTERNAL_TERMS_SPEECH_RULE
    )

    /**
     * 기본 다음 단계 안내. (v1.2.7-test code 51) "끝까지 연달아 호출" 대신 범위 경계를 함께 알려
     * 목표를 못 찾았을 때 주변 버튼·스와이프로 새지 않게 한다.
     * (v1.2.8-test code 54) 못 찾으면 곧바로 멈추라는 표현을 Action-First 로 조정 — 같은 화면 1회 재확인,
     * 영문·무라벨 아이콘 판단 후 탭, 정상 경로 스크롤/뒤로 1회는 허용한다.
     */
    fun nextStepHint(): String =
        "Check the newly updated screen and ui_elements and continue only the steps the user actually asked for " +
            "until the request is completed and visible on screen, without asking permission first. Never tap unrelated " +
            "side-effect buttons (like/repost/share/follow/delete/save/pay/send) or swipe/search randomly. If the requested " +
            "target is not in the latest ui_elements, re-check once, judge an English/unlabeled navigation icon from the " +
            "screenshot + icon_hint/res_id/row_context and tap its center, or make one normal scroll/back for the requested " +
            "screen; if still missing, tell the user you cannot find it." +
            NO_INTERNAL_TERMS_SPEECH_RULE

    /**
     * screen_changed=false 일 때의 안내. 이전 문구("다시 시도하지 말고 다른 방법을 시도하세요")는
     * 입력만 된 상태·전송 버튼 미클릭 상태를 '완료'로 오해하게 만들 수 있어 정교하게 다듬었다.
     * (v1.2.7-test code 51) 무관한 다음 버튼을 추측으로 누르지 않도록 범위 문장을 보강했다.
     */
    fun unchangedScreenHint(): String =
        "screen_changed=false: the screen has not visibly changed after this action — it does NOT mean the task is complete. " +
            "Do NOT say it is done. Do not call the identical tool again right away (it will be skipped as a duplicate). " +
            "Check the latest ui_elements/screen; if the user asked to send/submit (for example text is still sitting in an input field " +
            "or the sent message is not in the conversation), do only that next needed action (such as tapping the Send/Submit button from " +
            "action_buttons/ui_elements) or call wait(duration_ms) and check again before claiming anything. " +
            "Do NOT tap unrelated buttons or swipe. If the requested target is not there, you may re-check once or make one " +
            "normal navigation tap/scroll/back for the requested screen (never an unrelated side-effect button); " +
            "if still missing, tell the user plainly." +
            NO_INTERNAL_TERMS_SPEECH_RULE

    /** 탭·스와이프처럼 화면 반영 여부를 스스로 증명하지 못하는 도구 결과에 붙이는 표시. */
    fun requiresScreenVerification(toolName: String): Boolean = when (CommandDeduplicator.canonicalToolName(toolName)) {
        "tap", "tap_text", "swipe", "scroll", "press_back", "press_home" -> true
        else -> false
    }
}
