package com.skyagent.app.tools

/**
 * v1.2.5-test: 한 번의 사용자 명령이 여러 번 실행되는 문제를 막는 순수 Kotlin 중복 판정기.
 *
 * 두 겹으로 막는다.
 *  1) `call.id` 캐시(TTL [CALL_ID_TTL_MS] = 120초, 최대 [MAX_ENTRIES]개 LRU)
 *     - 같은 toolCall id 가 실행 중에 다시 들어오면 [Decision.SkipInFlight] → 실행하지 않고 무시(원래 요청이 응답).
 *     - 같은 id 가 이미 완료된 뒤 다시 들어오면 [Decision.Replay] → 다시 실행하지 않고 저장해 둔 기존 응답을 재전송.
 *       (세션 재개(sessionResumption)·재연결 중 서버가 같은 toolCall 을 다시 내려보낸 경우 모델이 기다리지 않게 한다.)
 *  2) 같은 도구 + 같은 인자(`canonicalToolName` + `canonicalizeArgs`)가 짧은 시간 안에 다시 들어오는 경우
 *     - 도구별 창([DEFAULT_WINDOWS_MS]) 안의 동일 호출은 [Decision.SkipSameCommand] → 실행하지 않고
 *       "이미 실행했다"는 합성 응답을 돌려준다. (다른 call.id 로 모델이 같은 동작을 다시 호출해도 한 번만 실행)
 *     - `scroll` 등 정상적인 연속 호출은 창이 짧아(800ms) 화면을 다시 본 뒤 이어서 호출하는 정상 흐름을 깨지 않는다.
 *     - 읽기 전용 도구(get_ui_tree·get_screen_elements·wait)는 창 대신 call.id 중복만 검사한다.
 *
 * 모든 메서드는 동기화되어 있고, 시간(nowMs)은 호출자가 넘긴다 — JVM 단위 테스트에서 가짜 시계로 검증할 수 있다.
 * Android 의존성이 없어 `./gradlew testDebugUnitTest` 에서 그대로 실행된다.
 */
class CommandDeduplicator(
    private val callIdTtlMs: Long = CALL_ID_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val windowsMs: Map<String, Long> = DEFAULT_WINDOWS_MS
) {

    sealed class Decision {
        /** 정상 실행 대상. */
        object Execute : Decision()

        /** 같은 call.id 가 아직 실행 중 — 원래 요청이 응답하므로 이번 것은 버린다. */
        object SkipInFlight : Decision()

        /** 같은 call.id 가 이미 완료됨 — 다시 실행하지 말고 [response] 를 그대로 재전송한다. */
        data class Replay(val response: String) : Decision()

        /** 다른 call.id 이지만 같은 도구·같은 인자가 [windowMs] 안에 다시 호출됨 — 실행하지 말고 합성 응답을 보낸다. */
        data class SkipSameCommand(val windowMs: Long, val elapsedMs: Long) : Decision()
    }

    private class InFlightEntry(val acceptedAtMs: Long, val commandKey: String?)

    private class CompletedEntry(val response: String, val expiresAtMs: Long)

    private val inFlight = LinkedHashMap<String, InFlightEntry>()
    private val inFlightCommandAt = LinkedHashMap<String, Long>()
    private val completed = LinkedHashMap<String, CompletedEntry>()
    private val lastAcceptedAt = LinkedHashMap<String, Long>()

    /**
     * toolCall 이 도착한 순간(큐에 넣기 전) 동기적으로 호출한다.
     * 반환된 Decision 이 [Decision.Execute] 일 때만 실제로 실행하고, 끝나면 반드시 [complete] 를 호출한다.
     */
    @Synchronized
    fun begin(id: String, name: String, canonicalArgs: String, nowMs: Long): Decision {
        pruneLocked(nowMs)

        val cleanId = id.trim()
        if (cleanId.isNotEmpty()) {
            val running = inFlight[cleanId]
            if (running != null) {
                // TTL 을 넘긴 비정상적으로 오래 걸린 in-flight 는 끊긴 것으로 보고 정리한다.
                if (nowMs - running.acceptedAtMs < callIdTtlMs) {
                    return Decision.SkipInFlight
                }
                inFlight.remove(cleanId)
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
        val window = windowsMs[tool] ?: 0L
        val commandKey = if (window > 0L) tool + "|" + canonicalArgs else null
        if (commandKey != null) {
            // 같은 명령이 아직 실행 중이면(긴 draw_path·swipe 등) 짧은 시간 창이 지났어도 끝날 때까지 중복을 막는다.
            val runningAt = inFlightCommandAt[commandKey]
            if (runningAt != null && nowMs - runningAt < callIdTtlMs) {
                return Decision.SkipSameCommand(window, nowMs - runningAt)
            }
            val last = lastAcceptedAt[commandKey]
            if (last != null && nowMs - last in 0 until window) {
                return Decision.SkipSameCommand(window, nowMs - last)
            }
        }

        if (cleanId.isNotEmpty()) {
            inFlight[cleanId] = InFlightEntry(nowMs, commandKey)
            if (commandKey != null) inFlightCommandAt[commandKey] = nowMs
        }
        if (commandKey != null) {
            lastAcceptedAt.remove(commandKey)
            lastAcceptedAt[commandKey] = nowMs
            trimOldestLocked(lastAcceptedAt, maxEntries)
        }
        return Decision.Execute
    }

    /**
     * 실행이 끝났을 때(성공·오류 응답 모두) 응답 JSON 문자열과 함께 호출한다.
     * [succeeded] 가 false(status=error)면 같은 명령 창을 풀어 모델이 곧바로 다른 방법·같은 좌표로 재시도할 수 있게 한다.
     * (같은 call.id 중복은 응답이 무엇이든 계속 막는다.)
     */
    @Synchronized
    fun complete(id: String, response: String, nowMs: Long, succeeded: Boolean = true) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        val finished = inFlight.remove(cleanId)
        val finishedKey = finished?.commandKey
        if (finishedKey != null) {
            inFlightCommandAt.remove(finishedKey)
            if (!succeeded && finished != null && lastAcceptedAt[finishedKey] == finished.acceptedAtMs) {
                lastAcceptedAt.remove(finishedKey)
            }
        }
        completed.remove(cleanId)
        completed[cleanId] = CompletedEntry(response, nowMs + callIdTtlMs)
        trimOldestLocked(completed, maxEntries)
    }

    /** toolCallCancellation — 실행 중이던 id 를 정리해 같은 id·같은 명령이 곧바로 다시 실행될 수 있게 한다. (완료 캐시는 유지) */
    @Synchronized
    fun cancel(ids: List<String>) {
        for (raw in ids) {
            val cleanId = raw.trim()
            if (cleanId.isEmpty()) continue
            val entry = inFlight.remove(cleanId) ?: continue
            val key = entry.commandKey ?: continue
            inFlightCommandAt.remove(key)
            if (lastAcceptedAt[key] == entry.acceptedAtMs) lastAcceptedAt.remove(key)
        }
    }

    /** 테스트·진단용: 현재 기억 중인 항목 수. */
    @Synchronized
    fun snapshotCounts(): Triple<Int, Int, Int> = Triple(inFlight.size, completed.size, lastAcceptedAt.size)

    private fun pruneLocked(nowMs: Long) {
        val it = completed.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs >= e.value.expiresAtMs) it.remove()
        }
        val staleBefore = nowMs - callIdTtlMs
        val it2 = inFlight.entries.iterator()
        while (it2.hasNext()) {
            val e = it2.next()
            if (e.value.acceptedAtMs <= staleBefore) {
                e.value.commandKey?.let { inFlightCommandAt.remove(it) }
                it2.remove()
            }
        }
        val itCmd = inFlightCommandAt.entries.iterator()
        while (itCmd.hasNext()) {
            val e = itCmd.next()
            if (e.value <= staleBefore) itCmd.remove()
        }
        val maxWindow = windowsMs.values.maxOrNull() ?: 0L
        val it3 = lastAcceptedAt.entries.iterator()
        while (it3.hasNext()) {
            val e = it3.next()
            if (nowMs - e.value >= maxWindow) it3.remove()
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
         * 같은 도구 + 같은 인자 중복을 차단하는 도구별 창(ms).
         * — 중복 수신은 보통 같은 시점(수 ms 차이)에 도착하고, 정상적인 다음 호출은 toolResponse 왕복 뒤(대개 1초 이상) 온다.
         * — scroll 은 800ms: 정상적인 연속 스크롤(toolResponse → 최신 화면 확인 → 다시 호출)을 막지 않을 만큼 짧게.
         * — tap/tap_text/swipe/highlight_screen/clear_highlights 1000ms, press_back/press_home/draw_* 1200ms,
         *   open_app/input_text/remember_memory/forget_memory 1500ms.
         * — get_ui_tree·get_screen_elements·wait(읽기 전용·대기)는 창 없음(call.id 중복만 검사).
         */
        val DEFAULT_WINDOWS_MS: Map<String, Long> = linkedMapOf(
            "open_app" to 1500L,
            "input_text" to 1500L,
            "remember_memory" to 1500L,
            "forget_memory" to 1500L,
            "press_back" to 1200L,
            "press_home" to 1200L,
            "draw_path" to 1200L,
            "draw_shape" to 1200L,
            "tap" to 1000L,
            "tap_text" to 1000L,
            "swipe" to 1000L,
            "scroll" to 800L,
            "highlight_screen" to 800L,
            "clear_highlights" to 800L
        )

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
 * v1.2.5-test: 채팅·알림 RemoteInput 으로 보낸 같은 텍스트가 짧은 시간 안에 두 번 전송되는 것(전송 버튼 연타,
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
