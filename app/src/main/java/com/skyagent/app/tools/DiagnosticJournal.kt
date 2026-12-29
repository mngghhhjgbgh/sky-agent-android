package com.skyagent.app.tools

import com.skyagent.app.SecretRedactor
import org.json.JSONObject

/**
 * v1.2.10-test (code 77): 오클릭·맥락 버그 리포트용 진단 저널 — 순수 Kotlin(메모리 링버퍼, 디스크 저장 없음).
 *
 * 최근 [MAX_TURNS]개 사용자 턴마다 다음을 한 곳에 모은다:
 *  - 사용자 전사 / 직전 AI 응답 / 현재 목표·상태 / 호출 도구+인자(마스킹) / 결과 요약(ok·reason·executed_now·verification·stale 이유)
 *  - 실제 탭 대상(label·res_id·center·zone·row_context)과 탭 거부(stale_som_id·stale_som_moved·tap_needs_confirm 등) 이유
 *
 * 프라이버시(Gemini Round 1 P0):
 *  - `input_text` 본문과 기억 저장 본문은 원문 대신 `[TEXT len=N]` / `[CONTENT len=N]` 로만 남긴다.
 *  - API 키(SecretRedactor) · 전화번호 · 이메일 · 주민번호꼴 숫자열은 `***` 로 마스킹한다.
 *  - 직렬화(render)는 사용자가 복사/공유 버튼을 누를 때에만 호출한다.
 */
object DiagnosticJournal {

    const val MAX_TURNS = 8
    const val MAX_LINES_PER_TURN = 14
    const val MAX_FIELD_CHARS = 160

    private class Turn(val atMs: Long) {
        var userText: String = ""
        var agentText: String = ""
        var goal: String = ""
        var status: String = ""
        val lines = ArrayList<String>()
    }

    private val turns = ArrayDeque<Turn>()
    private var lastGoal: String = ""
    private var lastStatus: String = ""
    private var lastToolCall: String = ""

    private val PHONE = Regex("(?<!\\d)(0\\d{1,2})[-. ]?(\\d{3,4})[-. ]?(\\d{4})(?!\\d)")
    private val EMAIL = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val RRN = Regex("(?<!\\d)\\d{6}[- ]?\\d{7}(?!\\d)")
    // v1.2.10-test (code 77, Gemini Round 2 P1 프라이버시): 카드번호(16자리)·계좌번호꼴(하이픈 2~3군)·OTP/비밀번호 숫자.
    private val CARD = Regex("(?<!\\d)\\d{4}[- ]?\\d{4}[- ]?\\d{4}[- ]?\\d{4}(?!\\d)")
    private val ACCOUNT = Regex("(?<!\\d)\\d{2,4}-\\d{2,6}-\\d{2,7}(?!\\d)")
    private val OTP_LABELED = Regex("(?i)((?:인증\\s?번호|인증\\s?코드|비밀\\s?번호|비번|otp|password|passcode)[^0-9]{0,8})\\d{4,8}")

    @Synchronized
    fun reset() {
        turns.clear()
        lastGoal = ""
        lastStatus = ""
        lastToolCall = ""
    }

    private fun clean(text: String): String =
        sanitize(text.replace(Regex("\\s+"), " ").trim()).take(MAX_FIELD_CHARS)

    private fun sanitize(text: String): String {
        var out = SecretRedactor.redact(text)
        out = EMAIL.replace(out, "***@***")
        out = RRN.replace(out, "******-*******")
        // 전화번호(010-1234-5678)가 계좌꼴(3군 숫자)로 먼저 먹지 않게 PHONE 을 CARD·ACCOUNT 보다 먼저 적용한다.
        out = PHONE.replace(out, "***-****-****")
        out = CARD.replace(out, "****-****-****-****")
        out = ACCOUNT.replace(out, "***-***-******")
        out = OTP_LABELED.replace(out, "$1****")
        return out
    }

    private fun currentOrNew(nowMs: Long = System.currentTimeMillis()): Turn {
        var t = turns.lastOrNull()
        if (t == null) {
            t = Turn(nowMs)
            turns.addLast(t)
            trim()
        }
        return t
    }

    private fun trim() {
        while (turns.size > MAX_TURNS) turns.removeFirst()
    }

    /** 새 사용자 턴(음성 발화 시작·채팅 전송·빠른 실행 칩). */
    @Synchronized
    fun onUserTurn(text: String, independent: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        val t = Turn(nowMs)
        t.userText = clean(text)
        t.goal = lastGoal
        t.status = lastStatus
        if (independent && t.lines.size < MAX_LINES_PER_TURN) t.lines.add("chip/independent")
        turns.addLast(t)
        trim()
    }

    /** 같은 턴의 누적 전사 갱신. */
    @Synchronized
    fun onUserUtterance(fullText: String) {
        val t = currentOrNew()
        t.userText = clean(fullText)
    }

    /** 모델 응답 전사 조각. */
    @Synchronized
    fun onModelOutput(delta: String) {
        if (delta.isBlank()) return
        val t = currentOrNew()
        if (t.agentText.length < MAX_FIELD_CHARS * 2) t.agentText = clean(t.agentText + " " + delta)
    }

    /** 현재 목표·상태 변경(서비스가 턴 경계·도구 결과 뒤 호출). */
    @Synchronized
    fun onGoal(goal: String, status: String) {
        lastGoal = clean(goal)
        lastStatus = clean(status)
        val t = turns.lastOrNull() ?: return
        t.goal = lastGoal
        t.status = lastStatus
    }

    /** 도구 호출 기록 — 인자는 민감 본문을 마스킹한다. */
    @Synchronized
    fun onToolCall(name: String, args: JSONObject?) {
        val a = args ?: JSONObject()
        val sb = StringBuilder()
        val keys = a.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val raw = a.opt(k)?.toString().orEmpty()
            val v = when (k.lowercase()) {
                "text", "content", "fact", "memory", "query", "keyword" -> when (name) {
                    "input_text", "type_text", "remember_memory", "forget_memory" -> "[TEXT len=${raw.length}]"
                    else -> clean(raw).take(24)
                }
                "desc", "message", "next_step_hint" -> continue
                else -> clean(raw).take(24)
            }
            if (sb.isNotEmpty()) sb.append(", ")
            sb.append(k).append('=').append(v)
        }
        val line = "call $name" + if (sb.isNotEmpty()) " {$sb}" else ""
        lastToolCall = name
        val t = currentOrNew()
        if (t.lines.size >= MAX_LINES_PER_TURN) t.lines.removeAt(0)
        t.lines.add(line.take(200))
    }

    /** 도구 결과 요약 — 상태·이유·탭 대상·검증만 한 줄로. */
    @Synchronized
    fun onToolResult(name: String, response: JSONObject?) {
        if (response == null) return
        val sb = StringBuilder("result $name: ")
        sb.append("status=").append(response.optString("status", "?"))
        if (response.has("ok")) sb.append(" ok=").append(response.optBoolean("ok", false))
        val reason = response.optString("reason_code", "").ifBlank { response.optString("reason", "") }
        if (reason.isNotBlank()) sb.append(" reason=").append(clean(reason).take(40))
        if (response.has("executed_now")) sb.append(" executed_now=").append(response.optBoolean("executed_now", false))
        if (response.optBoolean("stale_tap_id", false)) sb.append(" stale_tap_id=true")
        if (response.optBoolean("stale_screen", false)) sb.append(" stale_screen=true")
        if (response.optBoolean("ambiguous", false)) sb.append(" ambiguous=true")
        if (response.optBoolean("paused_screen_changed", false)) sb.append(" paused_screen_changed=true")
        response.optJSONObject("verification")?.let { v ->
            val r = v.optString("result", "")
            if (r.isNotBlank()) sb.append(" verification=").append(r)
        }
        val tt = response.optJSONObject("tapped_target")
        if (tt != null) {
            val label = clean(tt.optString("label", "")).take(24)
            val resId = tt.optString("res_id", "").take(32)
            val center = tt.optJSONArray("center")
            val centerText = if (center != null) "(${center.optInt(0)},${center.optInt(1)})" else ""
            val reasonT = tt.optString("reason", "")
            if (label.isNotBlank() || resId.isNotBlank() || centerText.isNotEmpty()) {
                sb.append(" target=").append(label.ifBlank { "-" }).append("/").append(resId.ifBlank { "-" })
                    .append(centerText)
                if (reasonT.isNotBlank()) sb.append("(").append(reasonT.take(16)).append(")")
            }
        }
        val liveMatch = response.optString("live_match", "")
        if (liveMatch.isNotBlank()) sb.append(" live_match=").append(clean(liveMatch).take(24))
        val msg = response.optString("message", "")
        if (msg.isNotBlank() && response.optString("status", "") == "error") {
            sb.append(" msg=").append(clean(msg).take(60))
        }
        val t = currentOrNew()
        if (t.lines.size >= MAX_LINES_PER_TURN) t.lines.removeAt(0)
        t.lines.add(sb.toString().take(240))
    }

    /** 현재 턴 수(테스트·UI 표시용). */
    @Synchronized
    fun turnCount(): Int = turns.size

    /** 사용자가 복사/공유를 누를 때만 호출 — 전체 텍스트로 직렬화. */
    @Synchronized
    fun render(nowMs: Long = System.currentTimeMillis()): String {
        val sb = StringBuilder()
        sb.append("[Sky Agent 진단 리포트]\n")
        sb.append("생성: ").append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date(nowMs))).append('\n')
        sb.append("기억 중인 목표: ").append(lastGoal.ifBlank { "-" }).append(" / 상태: ").append(lastStatus.ifBlank { "-" }).append('\n')
        sb.append("기록 턴: ").append(turns.size).append(" / ").append(MAX_TURNS).append('\n')
        var idx = 1
        for (t in turns) {
            sb.append("\n── 턴 ").append(idx++).append(" (")
                .append(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.KOREA).format(java.util.Date(t.atMs))).append(") ──\n")
            sb.append("사용자: ").append(t.userText.ifBlank { "-" }).append('\n')
            sb.append("목표: ").append(t.goal.ifBlank { "-" })
            if (t.status.isNotBlank()) sb.append(" (").append(t.status).append(')')
            sb.append('\n')
            sb.append("AI: ").append(t.agentText.ifBlank { "-" }).append('\n')
            for (line in t.lines) sb.append("· ").append(line).append('\n')
        }
        if (turns.isEmpty()) sb.append("\n(아직 기록된 턴이 없어요)\n")
        // 마지막 방어선: 전체 문자열에 비밀값 마스킹을 한 번 더 적용한다.
        return SecretRedactor.redact(sb.toString())
    }
}
