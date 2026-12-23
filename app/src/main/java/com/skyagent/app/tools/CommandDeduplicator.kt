package com.skyagent.app.tools

/**
 * v1.2.6: 한 번의 사용자 명령이 여러 번 실행되는 문제를 막는 순수 Kotlin 중복 판정기.
 *
 * v1.2.5 의 짧은(800~1500ms) 시간 창만으로는 도구 실행 + 화면 반영 대기 + 캡처 + 모델 추론까지
 * 걸리는 1.5~3.5초 사이에 모델이 같은 도구를 다시 부르는 경우를 막지 못했다. 이 버전은 세 겹으로 막는다.
 *
 *  1) `call.id` 캐시(TTL [CALL_ID_TTL_MS] = 120초, 최대 [MAX_ENTRIES]개 LRU)
 *     - 같은 toolCall id 가 실행 중에 다시 들어오면 [Decision.SkipInFlight] → 실행하지 않고 무시(원래 요청이 응답).
 *     - 같은 id 가 이미 완료된 뒤 다시 들어오면 [Decision.Replay] → 다시 실행하지 않고 저장해 둔 기존 응답을 재전송.
 *  2) 사용자 턴 단위 중복 차단(turn-scoped, v1.2.6 code 47: 화면 상태 해시 포함 + 단기 TTL)
 *     - 서비스가 새 사용자 발화/채팅을 받을 때마다 [newUserTurn] 을 호출해 턴 번호가 올라간다.
 *     - 명령 키는 `(tool, normalizedArgs, screenStateToken)` 이다 — 화면이 바뀌면(다른 stateToken)
 *       키가 달라져 `press_back` 두 번, 다음 페이지에서 같은 좌표 tap 같은 정상 반복 동작이 바로 허용된다.
 *     - 같은 사용자 턴 + 같은 화면 상태에서 이미 성공한 같은 명령은 [SAME_STATE_TURN_TTL_MS](12초) 동안만
 *       [Decision.SkipSameCommand] 로 막는다(예전의 턴 내내 120초 차단 → 오탐 제거, v1.2.6 의 4초 완화 →
 *       v1.2.7-test 는 같은 화면에서 같은 엉뚱한 버튼을 연속으로 누르는 오클릭 루프를 막기 위해 12초로 보강).
 *       화면 해시(stateToken)가 바뀌면 키가 달라져 즉시 허용되는 장점은 그대로다.
 *     - 사용자가 새 턴에서 명시적으로 "다시/한 번 더/again" 등 반복을 요청하면 [newUserTurn] 의
 *       repeatAllowed=true 로 이전 명령 기록을 비워 정상 재실행을 허용한다.
 *  3) 도구별 쿨다운 + 동일 화면 상태 가드
 *     - 턴이 바뀌어도 [DEFAULT_COOLDOWNS_MS] 안의 동일 명령(같은 화면 상태 키)은 막는다(인터럽트·재연결 롤백으로 서버가
 *       같은 call을 다른 id로 재발행하는 알려진 버그 대응).
 *     - scroll·swipe([DEFAULT_STATEFUL_TOOLS])는 정상적인 연속 동작이 필요하므로 턴 단위로 막지 않고,
 *       기본 쿨다운이 지났더라도 호출자가 넘긴 화면 상태 토큰(stateToken)이 그대로면 [STATE_UNCHANGED_COOLDOWN_MS]
 *       동안 막는다. 화면이 바뀌었으면 바로 다음 scroll/swipe 를 허용한다.
 *     - 같은 call.id 의 in-flight 차단과 120초 응답 재사용(Replay)은 그대로 유지한다.
 *
 * 모든 메서드는 동기화되어 있고, 시간(nowMs)은 호출자가 넘긴다 — JVM 단위 테스트에서 가짜 시계로 검증할 수 있다.
 * Android 의존성이 없어 `./gradlew testDebugUnitTest` 에서 그대로 실행된다.
 */
class CommandDeduplicator(
    private val callIdTtlMs: Long = CALL_ID_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val cooldownsMs: Map<String, Long> = DEFAULT_COOLDOWNS_MS,
    private val turnScopedTools: Set<String> = DEFAULT_TURN_SCOPED_TOOLS,
    private val sameStateTurnTtlMs: Long = SAME_STATE_TURN_TTL_MS,
    private val statefulTools: Set<String> = DEFAULT_STATEFUL_TOOLS,
    private val stateUnchangedCooldownMs: Long = STATE_UNCHANGED_COOLDOWN_MS
) {

    sealed class Decision {
        /** 정상 실행 대상. */
        object Execute : Decision()

        /** 같은 call.id 가 아직 실행 중 — 원래 요청이 응답하므로 이번 것은 버린다. */
        object SkipInFlight : Decision()

        /** 같은 call.id 가 이미 완료됨 — 다시 실행하지 말고 [response] 를 그대로 재전송한다. */
        data class Replay(val response: String) : Decision()

        /** 다른 call.id 이지만 같은 도구·같은 인자가 이미 실행됨 — 실행하지 말고 합성 응답을 보낸다. */
        data class SkipSameCommand(val reason: String, val windowMs: Long, val elapsedMs: Long) : Decision()
    }

    private class InFlightEntry(val acceptedAtMs: Long, val commandKey: String?, val turnId: Long) {
        var executed: Boolean = false
    }

    private class CompletedEntry(val response: String, val expiresAtMs: Long)

    private class CommandRecord(
        val acceptedAtMs: Long,
        val turnId: Long,
        val stateToken: Long
    ) {
        var resultOk: Boolean = false
    }

    private val inFlight = LinkedHashMap<String, InFlightEntry>()
    private val activeCommands = LinkedHashMap<String, Long>()
    private val completed = LinkedHashMap<String, CompletedEntry>()
    private val commandRecords = LinkedHashMap<String, CommandRecord>()

    private var turnId: Long = 0L

    /**
     * toolCall 이 도착한 순간(큐에 넣기 전) 동기적으로 호출한다.
     * 반환된 Decision 이 [Decision.Execute] 일 때만 실제로 실행하고, 끝나면 반드시 [complete] 를 호출한다.
     * @param stateToken 호출 시점의 화면 상태 구분값(예: 프레임 revision). 모르면 -1.
     * @param instanceKey 같은 도구·같은 인자라도 **다른 인스턴스(다른 행 같은 버튼)** 면 실행을 허용하기 위한 키.
     *                    예: tap_text 의 라벨이 정확히 1개일 때 그 요소의 zone|row_context|위치, tap_id 의 번호표 요소 키.
     *                    빈 문자열이면 예전처럼 도구+인자 만으로 차단한다.
     */
    @Synchronized
    fun begin(
        id: String,
        name: String,
        canonicalArgs: String,
        nowMs: Long,
        stateToken: Long = -1L,
        instanceKey: String = ""
    ): Decision {
        pruneLocked(nowMs)

        val cleanId = id.trim()
        if (cleanId.isNotEmpty()) {
            val running = inFlight[cleanId]
            if (running != null) {
                if (nowMs - running.acceptedAtMs < callIdTtlMs) {
                    return Decision.SkipInFlight
                }
                inFlight.remove(cleanId)
                running.commandKey?.let { key ->
                    if (activeCommands[key] == running.acceptedAtMs) activeCommands.remove(key)
                }
            }
            val done = completed[cleanId]
            if (done != null) {
                if (nowMs < done.expiresAtMs) {
                    // LRU 갱신: 최근 사용으로 이동
                    completed.remove(cleanId)
                    completed[cleanId] = done
                    return Decision.Replay(done.response)
                }
                completed.remove(cleanId)
            }
        }

        val tool = canonicalToolName(name)
        val cooldown = cooldownsMs[tool] ?: 0L
        val turnScoped = tool in turnScopedTools
        val stateful = tool in statefulTools
        val tracked = cooldown > 0L || turnScoped || stateful
        // v1.2.6 (code 47): 명령 키에 화면 상태 토큰을 포함한다 — 화면이 바뀌면 다른 명령이 된다.
        // v1.2.7-test (code 52): 인스턴스 키(다른 행의 같은 버튼)를 키에 포함해 다른 버튼의 연속 탭을 허용한다.
        val commandKey = if (tracked) CommandDeduplicator.commandKey(tool, canonicalArgs, stateToken, instanceKey) else null

        if (commandKey != null) {
            // 1) 같은 명령이 아직 실행 중이면(긴 draw_path·swipe 등) 창이 지났어도 끝날 때까지 막는다.
            val runningAt = activeCommands[commandKey]
            if (runningAt != null && nowMs - runningAt < callIdTtlMs) {
                return Decision.SkipSameCommand(REASON_IN_FLIGHT, cooldown, nowMs - runningAt)
            }
            if (runningAt != null) activeCommands.remove(commandKey)

            val record = commandRecords[commandKey]
            if (record != null && record.resultOk) {
                val elapsed = nowMs - record.acceptedAtMs
                // 2) 같은 사용자 턴 + 같은 화면 상태에서 이미 성공한 같은 명령 — 단기 TTL(12초) 동안만 막는다.
                //    (화면이 바뀌면 키가 달라 이 검사에 걸리지 않으므로 press_back 두 번·다음 페이지 같은 좌표 tap 이 허용된다)
                if (turnScoped && record.turnId == turnId && elapsed in 0 until sameStateTurnTtlMs) {
                    return Decision.SkipSameCommand(REASON_SAME_TURN, sameStateTurnTtlMs, elapsed)
                }
                // 3) 턴이 바뀌어도 짧은 쿨다운 동안은 같은 명령을 다시 실행하지 않는다.
                if (cooldown > 0L && elapsed in 0 until cooldown) {
                    return Decision.SkipSameCommand(REASON_COOLDOWN, cooldown, elapsed)
                }
                // 4) scroll·swipe: 화면 상태가 그대로면 같은 동작을 반복하지 않는다.
                if (stateful && stateToken >= 0L && record.stateToken == stateToken &&
                    elapsed in 0 until stateUnchangedCooldownMs
                ) {
                    return Decision.SkipSameCommand(REASON_SCREEN_UNCHANGED, stateUnchangedCooldownMs, elapsed)
                }
            }
        }

        if (cleanId.isNotEmpty()) {
            inFlight[cleanId] = InFlightEntry(nowMs, commandKey, turnId)
        }
        if (commandKey != null) {
            activeCommands.remove(commandKey)
            activeCommands[commandKey] = nowMs
            commandRecords.remove(commandKey)
            commandRecords[commandKey] = CommandRecord(nowMs, turnId, stateToken)
            trimOldestLocked(commandRecords, maxEntries)
        }
        return Decision.Execute
    }

    /** 실행이 실제로 시작됐음(OS 제스처/입력 단계 진입)을 표시한다. 취소 시 이미 실행됐는지 구분하는 데 쓴다. */
    @Synchronized
    fun markExecuted(id: String) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        inFlight[cleanId]?.executed = true
    }

    /**
     * 실행이 끝났을 때(성공·오류 응답 모두) 응답 JSON 문자열과 함께 호출한다.
     * [succeeded] 가 false(status=error)면 같은 명령 기록을 지워 모델이 곧바로 다른 방법·같은 좌표로 재시도할 수 있게 한다.
     * (같은 call.id 중복은 응답이 무엇이든 계속 막는다.)
     * @param commandKey call.id 가 비어 있는 경우 호출자가 계산한 명령 키(없으면 null).
     */
    @Synchronized
    fun complete(
        id: String,
        response: String,
        nowMs: Long,
        succeeded: Boolean = true,
        commandKey: String? = null
    ) {
        val cleanId = id.trim()
        val finished = if (cleanId.isNotEmpty()) inFlight.remove(cleanId) else null
        val key = finished?.commandKey ?: commandKey
        if (key != null) {
            val acceptedAt = finished?.acceptedAtMs ?: activeCommands[key]
            if (acceptedAt != null && activeCommands[key] == acceptedAt) activeCommands.remove(key)
            val record = commandRecords[key]
            if (record != null) {
                if (succeeded) record.resultOk = true else commandRecords.remove(key)
            }
        }
        if (cleanId.isNotEmpty()) {
            completed.remove(cleanId)
            completed[cleanId] = CompletedEntry(response, nowMs + callIdTtlMs)
            trimOldestLocked(completed, maxEntries)
        }
    }

    /** 중복 차단으로 합성 응답을 보낸 call.id 를 완료 캐시에 기억해 같은 id 재도착 시 같은 응답을 돌려준다. */
    @Synchronized
    fun rememberSuppressed(id: String, response: String, nowMs: Long) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        completed.remove(cleanId)
        completed[cleanId] = CompletedEntry(response, nowMs + callIdTtlMs)
        trimOldestLocked(completed, maxEntries)
    }

    /**
     * toolCallCancellation — 실행 중이던 id 를 정리한다.
     * 아직 실행 전이었으면 명령 기록을 지워 같은 명령이 다시 실행될 수 있게 하고,
     * 이미 실행된 뒤 취소된 호출이면 명령 기록을 남겨(성공으로 간주) 다른 id로 재발행돼도 중복 실행되지 않게 한다.
     */
    @Synchronized
    fun cancel(ids: List<String>) {
        for (raw in ids) {
            val cleanId = raw.trim()
            if (cleanId.isEmpty()) continue
            val entry = inFlight.remove(cleanId) ?: continue
            val key = entry.commandKey ?: continue
            if (activeCommands[key] == entry.acceptedAtMs) activeCommands.remove(key)
            if (entry.executed) {
                commandRecords[key]?.resultOk = true
            } else {
                commandRecords.remove(key)
            }
        }
    }

    /**
     * 서비스가 새 사용자 요청(채팅 전송·새 음성 발화 시작)을 받았을 때 호출한다.
     * 턴 번호를 올려 같은 명령이 같은 턴으로 취급되지 않게 한다.
     * @param repeatAllowed 사용자가 "다시/한 번 더/again"처럼 명시적 반복을 요청했으면 true —
     *                      이전 명령 기록을 비워 쿨다운·상태 가드 없이 한 번 정상 실행되게 한다.
     */
    @Synchronized
    fun newUserTurn(repeatAllowed: Boolean = false) {
        turnId += 1L
        if (repeatAllowed) commandRecords.clear()
    }

    @Synchronized
    fun currentTurnId(): Long = turnId

    /** 테스트·진단용: 현재 기억 중인 항목 수 (in-flight, completed, commandRecords). */
    @Synchronized
    fun snapshotCounts(): Triple<Int, Int, Int> = Triple(inFlight.size, completed.size, commandRecords.size)

    private fun pruneLocked(nowMs: Long) {
        val expired = completed.entries.iterator()
        while (expired.hasNext()) {
            val e = expired.next()
            if (nowMs >= e.value.expiresAtMs) expired.remove()
        }
        val staleBefore = nowMs - callIdTtlMs
        val staleInflight = inFlight.entries.iterator()
        while (staleInflight.hasNext()) {
            val e = staleInflight.next()
            if (e.value.acceptedAtMs <= staleBefore) {
                e.value.commandKey?.let { key ->
                    if (activeCommands[key] == e.value.acceptedAtMs) activeCommands.remove(key)
                }
                staleInflight.remove()
            }
        }
        val staleActive = activeCommands.entries.iterator()
        while (staleActive.hasNext()) {
            val e = staleActive.next()
            if (e.value <= staleBefore) staleActive.remove()
        }
        val maxRecordAge = maxOf(
            sameStateTurnTtlMs,
            stateUnchangedCooldownMs,
            cooldownsMs.values.maxOrNull() ?: 0L
        )
        val staleRecords = commandRecords.entries.iterator()
        while (staleRecords.hasNext()) {
            val e = staleRecords.next()
            if (nowMs - e.value.acceptedAtMs >= maxRecordAge) staleRecords.remove()
        }
    }

    private fun <K, V> trimOldestLocked(map: LinkedHashMap<K, V>, max: Int) {
        while (map.size > max) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    companion object {
        /** 최근 처리된 call.id 를 기억하는 시간: 120초. */
        const val CALL_ID_TTL_MS = 120_000L

        /** call.id·명령 캐시 최대 항목 수(LRU). */
        const val MAX_ENTRIES = 128

        /**
         * 같은 사용자 턴 + 같은 화면 상태에서 같은 명령을 다시 막는 시간(ms).
         * v1.2.6 (code 47): 턴 내내 120초 차단 → 4초로 완화.
         * v1.2.7-test (code 48): 같은 화면에서 같은 오클릭 버튼을 연달아 누르는 루프를 막기 위해 4초 → 12초.
         *  화면 해시(stateToken)가 바뀌면 키가 달라져 즉시 허용된다.
         */
        const val SAME_STATE_TURN_TTL_MS = 12_000L

        /** 화면 상태가 바뀌지 않았을 때 scroll·swipe 동일 명령을 막는 시간. */
        const val STATE_UNCHANGED_COOLDOWN_MS = 4_000L

        const val REASON_IN_FLIGHT = "in_flight"
        const val REASON_SAME_TURN = "same_turn"
        const val REASON_COOLDOWN = "cooldown"
        const val REASON_SCREEN_UNCHANGED = "screen_unchanged"

        /**
         * 턴이 바뀌어도 같은 도구+같은 인자를 다시 실행하지 않는 쿨다운(ms).
         * — 모델/서버가 인터럽트·재연결 직후 같은 도구를 다른 id로 재발행하거나, 화면 변경을 기다리며
         *   재시도하는 간격(1.5~3.5초)을 덮는다.
         * — open_app 은 앱 콜드 스타트(2~3초)를 고려해 5초, input_text 4초, tap/tap_text 2.5초로 둔다.
         * — scroll 1.2초·swipe 1.5초는 정상적인 연속 스크롤을 막지 않을 만큼 짧고, 화면 상태 가드가 추가로 받친다.
         * — get_ui_tree·get_screen_elements·wait(읽기 전용·대기)는 쿨다운 없음(call.id 중복만 검사).
         */
        val DEFAULT_COOLDOWNS_MS: Map<String, Long> = linkedMapOf(
            "open_app" to 5000L,
            "input_text" to 4000L,
            "remember_memory" to 3000L,
            "forget_memory" to 3000L,
            "press_back" to 3000L,
            "press_home" to 3000L,
            "draw_path" to 3000L,
            "draw_shape" to 3000L,
            "tap" to 2500L,
            "tap_id" to 2500L,
            "tap_text" to 2500L,
            "highlight_screen" to 2000L,
            "clear_highlights" to 2000L,
            "swipe" to 1500L,
            "scroll" to 1200L
        )

        /** 같은 사용자 턴에서는 한 번만 실행하는 도구들(단발성·비반복 동작). */
        val DEFAULT_TURN_SCOPED_TOOLS: Set<String> = linkedSetOf(
            "open_app",
            "input_text",
            "remember_memory",
            "forget_memory",
            "press_back",
            "press_home",
            "draw_path",
            "draw_shape",
            "tap",
            "tap_id",
            "tap_text",
            "highlight_screen",
            "clear_highlights"
        )

        /** 정상적인 연속 호출이 필요한 상태 기반 도구들 — 화면 상태가 바뀌면 바로 허용한다. */
        val DEFAULT_STATEFUL_TOOLS: Set<String> = linkedSetOf("scroll", "swipe")

        /** 도구 별칭(ToolExecutor.execute 가 받아 주는 이름)을 정식 이름 하나로 합친다 — 별칭으로 다시 불러도 같은 명령으로 본다. */
        val TOOL_ALIASES: Map<String, String> = mapOf(
            "click_text" to "tap_text",
            "back" to "press_back",
            "home" to "press_home",
            "type_text" to "input_text",
            "draw_paths" to "draw_path",
            "draw" to "draw_path",
            "free_draw" to "draw_path",
            "draw_strokes" to "draw_path",
            "draw_shape_outline" to "draw_shape",
            "highlight" to "highlight_screen",
            "show_highlight" to "highlight_screen",
            "clear_highlight" to "clear_highlights",
            "remember" to "remember_memory",
            "save_memory" to "remember_memory",
            "forget" to "forget_memory",
            "delete_memory" to "forget_memory"
        )

        fun canonicalToolName(name: String): String {
            val n = name.trim().lowercase()
            return TOOL_ALIASES[n] ?: n
        }

        /** ToolExecutor 가 complete() 에 넘길 명령 키를 미리 계산할 때 쓴다. (화면 상태 토큰·인스턴스 키 포함) */
        fun commandKey(
            name: String,
            canonicalArgs: String,
            stateToken: Long = -1L,
            instanceKey: String = ""
        ): String = canonicalToolName(name) + "|" + canonicalArgs + "|" + stateKey(stateToken) +
            if (instanceKey.isNotBlank()) "|inst=" + instanceKey.trim() else ""

        /** 화면 상태 토큰을 키 조각으로 바꾼다(모르면 "*" — 예전과 같은 단일 키). */
        fun stateKey(stateToken: Long): String = if (stateToken >= 0L) stateToken.toString() else "*"

        /**
         * 인자 맵을 순서·숫자 표기·공백 차이와 무관한 하나의 문자열 키로 만든다.
         *  - 키 순서 정렬, 문자열 trim, 숫자 500 / 500.0 / 500.00 동일 처리(소수는 셋째 자리 반올림)
         *  - null/Boolean/리스트/중첩 맵 지원
         */
        fun canonicalizeArgs(args: Map<String, Any?>): String = canonicalValue(args)

        private fun canonicalValue(v: Any?): String = when (v) {
            null -> "null"
            is Boolean -> if (v) "true" else "false"
            is Number -> canonicalNumber(v.toDouble())
            is String -> quote(v.trim())
            is Map<*, *> -> {
                val parts = v.entries
                    .map { (k, value) -> quote(k?.toString() ?: "null") to canonicalValue(value) }
                    .sortedBy { it.first }
                parts.joinToString(separator = ",", prefix = "{", postfix = "}") { "${it.first}:${it.second}" }
            }
            is Iterable<*> -> v.joinToString(separator = ",", prefix = "[", postfix = "]") { canonicalValue(it) }
            is Array<*> -> v.joinToString(separator = ",", prefix = "[", postfix = "]") { canonicalValue(it) }
            else -> quote(v.toString())
        }

        private fun canonicalNumber(d: Double): String {
            if (d.isNaN()) return "nan"
            if (d.isInfinite()) return if (d > 0) "inf" else "-inf"
            val rounded = kotlin.math.round(d * 1000.0) / 1000.0
            val asLong = kotlin.math.round(rounded).toLong()
            return if (rounded == asLong.toDouble()) asLong.toString() else rounded.toString()
        }

        private fun quote(s: String): String = buildString {
            append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch < ' ') append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
                }
            }
            append('"')
        }
    }
}

/**
 * v1.2.5: 채팅·알림 RemoteInput 으로 보낸 같은 텍스트가 짧은 시간 안에 두 번 전송되는 것(전송 버튼 연타,
 * IME_ACTION_SEND 와 Enter KeyEvent 이중 발생, RemoteInput 브로드캐스트 중복)을 막는 순수 Kotlin 게이트.
 *
 * `isDuplicate` 로 먼저 확인만 하고, 실제 전송이 성공했을 때만 `record` 한다 — 연결 대기 등으로 전송에 실패한
 * 경우에는 사용자가 바로 다시 눌러 재시도할 수 있게 한다.
 */
class TextSubmitGate(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxEntries: Int = 16
) {
    private val acceptedAt = LinkedHashMap<String, Long>()

    @Synchronized
    fun isDuplicate(text: String, nowMs: Long): Boolean {
        val key = text.trim()
        if (key.isEmpty()) return true
        val last = acceptedAt[key] ?: return false
        if (nowMs - last in 0 until windowMs) return true
        acceptedAt.remove(key)
        return false
    }

    @Synchronized
    fun record(text: String, nowMs: Long) {
        val key = text.trim()
        if (key.isEmpty()) return
        acceptedAt.remove(key)
        acceptedAt[key] = nowMs
        while (acceptedAt.size > maxEntries) {
            val it = acceptedAt.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    companion object {
        /** 같은 텍스트 중복 차단 창: 1500ms. */
        const val DEFAULT_WINDOW_MS = 1500L
    }
}
