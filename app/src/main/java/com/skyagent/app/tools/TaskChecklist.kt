package com.skyagent.app.tools

/**
 * v1.2.6 (code 47): 로컬 작업 체크리스트 — 긴 세션에서 앞선 지시가 컨텍스트 압축으로 밀려나도
 * "남은 일"을 코드가 기억한다. 순수 Kotlin(Android·org.json 의존성 없음).
 *
 *  - `execute_actions` 배치가 등록되면 스텝 목록[completed/current/remaining]을 여기에 기록한다.
 *  - 일시정지(`paused_screen_changed` · `send_uncertain`)나 실패 뒤에도 남은 스텝을 유지한다.
 *  - 모든 toolResponse 최상단에 컴팩트한 `task_progress` JSON 으로 자동 주입된다(ToolExecutor 가 toJson).
 *  - 모든 스텝이 끝나면 한 번 완료 스냅샷을 내고 스스로 비운다.
 *  - 새 사용자 발화가 "전혀 다른 요청"이면(짧은 맞장구·계속 표현이 아니면) 깔끔하게 리셋한다.
 *
 * JVM 단위 테스트(TaskChecklistTest)로 검증한다.
 */
class TaskChecklist(private val maxSteps: Int = 16) {

    enum class Status { PENDING, CURRENT, DONE, FAILED, PAUSED }

    /**
     * v1.2.9-test (code 66): 스텝별 사후 검증 상태.
     *  - VERIFIED: 실행 후 화면에서 결과가 확인됨
     *  - ATTEMPTED_UNVERIFIED: 실행은 됐지만 결과를 화면에서 확인하지 못함
     *  - FAILED: 실행 실패(또는 검증 실패)
     */
    enum class VerifyState { PENDING, VERIFIED, ATTEMPTED_UNVERIFIED, FAILED }

    data class StepInput(val action: String, val label: String = "")

    data class Item(
        val index: Int,
        val action: String,
        val label: String,
        var status: Status = Status.PENDING,
        var verify: VerifyState = VerifyState.PENDING
    )

    /** 응답에 넣을 직렬화 전 스텝 표현. */
    data class StepView(
        val step: Int,
        val action: String,
        val label: String,
        val state: String,
        val verify: String = VerifyState.PENDING.name.lowercase()
    )

    /** 응답에 넣을 직렬화 전 진행 스냅샷. */
    data class Progress(
        val total: Int,
        val completed: Int,
        val current: StepView?,
        val remaining: List<StepView>,
        val lastVerifiedState: String,
        val allDone: Boolean,
        val verified: Int = 0,
        val unverified: Int = 0,
        val failedVerify: Int = 0
    )

    private val items = ArrayList<Item>()
    private var lastVerifiedState: String = ""

    fun isEmpty(): Boolean = items.isEmpty()

    fun size(): Int = items.size

    /**
     * v1.2.10 (code 73): 아직 끝나지 않은 단계(대기·진행·일시정지)가 남아 있는가 —
     * 배치가 paused_* 로 멈춘 뒤 모델이 말로만 턴을 끝낼 때 '남은 일 있음' 신호로 쓴다.
     */
    fun hasRemainingWork(): Boolean = items.any {
        it.status == Status.PENDING || it.status == Status.CURRENT || it.status == Status.PAUSED
    }

    /** v1.2.10 (code 73): 남은(대기·진행·일시정지) 단계 수. */
    fun remainingWorkCount(): Int = items.count {
        it.status == Status.PENDING || it.status == Status.CURRENT || it.status == Status.PAUSED
    }

    /** v1.2.8-test (code 57): 재연결 컨텍스트에 붙일 현재(또는 다음) 남은 단계 라벨. 상태를 바꾸지 않는다. */
    fun currentStepLabel(): String {
        val it = items.firstOrNull { it.status == Status.CURRENT || it.status == Status.PAUSED }
            ?: items.firstOrNull { it.status == Status.PENDING }
            ?: return ""
        return it.label.ifBlank { it.action }
    }

    /** 배치 스텝을 새로 등록한다(이전 체크리스트 교체). */
    fun registerBatch(steps: List<StepInput>) {
        items.clear()
        steps.take(maxSteps.coerceAtLeast(1)).forEachIndexed { i, s ->
            val act = s.action.trim().ifBlank { "step" }
            val label = s.label.trim().ifBlank { act }
            items.add(Item(i, act, label))
        }
        if (items.isNotEmpty()) items[0].status = Status.CURRENT
        lastVerifiedState = "registered"
    }

    /**
     * 배치 i번 스텝이 완료됐을 때(예: typed_not_sent 도 다음 스텝으로 이어졌으므로 DONE 처리).
     * v1.2.9-test (code 66): [verify] 로 사후 검증 상태를 함께 기록한다(기본 VERIFIED — 기존 호출 호환).
     */
    fun markStepDone(index: Int, verifiedState: String = "ok", verify: VerifyState = VerifyState.VERIFIED) {
        val it = items.firstOrNull { it.index == index } ?: return
        it.status = Status.DONE
        it.verify = verify
        if (verifiedState.isNotBlank()) lastVerifiedState = verifiedState
        advanceCurrent()
    }

    /** v1.2.9-test (code 66): 실행은 됐지만 화면에서 결과가 확인되지 않은 스텝(DONE + ATTEMPTED_UNVERIFIED). */
    fun markStepDoneUnverified(index: Int, reason: String = "attempted_unverified") {
        markStepDone(index, reason, VerifyState.ATTEMPTED_UNVERIFIED)
    }

    /** 배치 i번 스텝에서 일시정지(화면 변경·전송 미확인·결과 미확인). */
    fun markPaused(index: Int, reason: String, verify: VerifyState = VerifyState.ATTEMPTED_UNVERIFIED) {
        val it = items.firstOrNull { it.index == index } ?: return
        it.status = Status.PAUSED
        it.verify = verify
        if (reason.isNotBlank()) lastVerifiedState = reason
    }

    /** 배치 i번 스텝 실패. */
    fun markFailed(index: Int, reason: String, verify: VerifyState = VerifyState.FAILED) {
        val it = items.firstOrNull { it.index == index } ?: return
        it.status = Status.FAILED
        it.verify = verify
        if (reason.isNotBlank()) lastVerifiedState = reason
    }

    private fun advanceCurrent() {
        if (items.any { it.status == Status.CURRENT }) return
        val next = items.filter { it.status == Status.PENDING }.minByOrNull { it.index } ?: return
        next.status = Status.CURRENT
    }

    /**
     * 새 사용자 발화가 들어왔을 때 호출.
     *  - 체크리스트가 비어 있으면 할 일 없음(false).
     *  - 짧은 맞장구("어", "계속", "다시", "ok" …)는 같은 작업의 이어가기로 보고 유지(false).
     *  - 그 밖의 새 발화는 전혀 다른 요청으로 보고 리셋(true).
     */
    fun onUserUtterance(text: String): Boolean {
        val t = text.trim()
        if (items.isEmpty() || t.isEmpty()) return false
        if (isContinuationUtterance(t)) return false
        reset()
        return true
    }

    fun reset(): Boolean {
        val had = items.isNotEmpty()
        items.clear()
        lastVerifiedState = ""
        return had
    }

    /**
     * 모든 toolResponse 에 넣을 컴팩트 `task_progress` 스냅샷. 체크리스트가 비어 있으면 null.
     * 모든 스텝이 DONE 이면 allDone=true 스냅샷을 내고 목록을 비운다(완료 후 리셋).
     */
    fun progressFor(status: String): Progress? {
        if (items.isEmpty()) return null
        val s = status.trim().lowercase()
        if (s.isNotEmpty() && s != ToolStatus.SKIPPED) lastVerifiedState = s
        val total = items.size
        val done = items.count { it.status == Status.DONE }
        val verified = items.count { it.status == Status.DONE && it.verify == VerifyState.VERIFIED }
        val failedVerify = items.count { it.status == Status.FAILED || it.verify == VerifyState.FAILED }
        val unverified = items.count {
            it.verify == VerifyState.ATTEMPTED_UNVERIFIED ||
                (it.status == Status.DONE && it.verify != VerifyState.VERIFIED && it.verify != VerifyState.FAILED)
        }
        fun view(it: Item) = StepView(it.index, it.action, it.label, it.status.name.lowercase(), it.verify.name.lowercase())
        val current = items.firstOrNull { it.status == Status.CURRENT || it.status == Status.PAUSED }
            ?: items.firstOrNull { it.status == Status.PENDING }
        val remaining = items
            .filter {
                it.status == Status.PENDING || it.status == Status.CURRENT || it.status == Status.PAUSED ||
                    (it.status == Status.DONE && it.verify != VerifyState.VERIFIED)
            }
            .map { view(it) }
        // v1.2.9-test (code 66): 모든 스텝이 DONE 이라도 전부 검증(VERIFIED)돼야 완료로 본다.
        val allDone = total > 0 && done == total && verified == total && unverified == 0 && failedVerify == 0
        val snapshot = Progress(
            total = total,
            completed = done,
            current = current?.let { view(it) },
            remaining = remaining,
            lastVerifiedState = lastVerifiedState,
            allDone = allDone,
            verified = verified,
            unverified = unverified,
            failedVerify = failedVerify
        )
        if (allDone) {
            items.clear()
            lastVerifiedState = ""
        }
        return snapshot
    }

    companion object {

        private val CONTINUATION_WORDS: List<String> = listOf(
            "어", "응", "네", "예", "오케이", "ok", "okay", "yes", "계속", "계속해", "이어서", "이어",
            "다시", "한번더", "한 번 더", "again", "continue", "go", "next", "그래", "맞아", "좋아", "해봐", "해줘"
        )

        /** 짧은 맞장구·이어가기 표현인지 (새 체크리스트 리셋을 피한다). */
        fun isContinuationUtterance(text: String): Boolean {
            val t = text.trim().lowercase().trimEnd('.', '!', '?', '~')
            if (t.isEmpty()) return true
            if (t.length > 24) return false
            // v1.2.8-test (code 57): "하던 거 다시 해", "다시말해봐", "계속해", "응 해", "그거 해" 등도 이어가기로 본다.
            if (ActionScopeGuard.isContinuationRequest(text)) return true
            return CONTINUATION_WORDS.any { w ->
                t == w || t == "$w 해" || t == "${w}해" || t == "$w 해줘" || t == "${w}해줘" || t == "$w please"
            }
        }
    }
}
