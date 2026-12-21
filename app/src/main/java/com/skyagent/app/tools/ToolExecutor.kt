package com.skyagent.app.tools

import android.util.Log
import com.skyagent.app.AgentState
import com.skyagent.app.SkyAgentApp
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.guard.GuardrailPolicy
import com.skyagent.app.i18n.L
import com.skyagent.app.memory.AgentMemoryStore
import com.skyagent.app.service.SkyForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Live API toolCall을 백그라운드 코루틴에서 실행하고 결과를 toolResponse 콜백으로 돌려준다.
 * v1.0.1: 도구 실행을 Mutex로 직렬화해, 동시에 dispatchGesture가 나가 서로를 취소(onCancelled)하는 문제를 막는다.
 * toolCallCancellation이 오면 대기/실행 중인 작업을 취소한다.
 *
 * v1.0.5 다단계 작업 완수 개선:
 *  - 도구 실행 후 화면 전환이 반영될 만큼 잠깐 기다린다. 그다음 최신 화면 캡처 1장을 즉시 Live API로 먼저 보내고(onFreshFrame),
 *    그 직후에 toolResponse를 보낸다. → 모델이 방금 바뀐 화면(예: 네이버지도)을 바로 보고 다음 도구를 연달아 호출한다.
 * v1.1.2 속도 개선:
 *  - 고정 대기 시간을 대폭 줄였다(tap·tap_text·back·home 200ms, swipe·input_text 280ms, open_app 550ms).
 *  - 화면 캡처 주기도 700ms 로 줄이고, 도구 실행 직후 requestFreshFrame 으로 최신 프레임을 곧바로 보낸다.
 *  - toolResponse에 next_step_hint 와 foreground_app/foreground_package 를 담아 목표가 실제로 완료될 때까지
 *    멈추지 않고 도구를 계속 호출하도록 안내한다.
 */
class ToolExecutor(
    private val onToolResult: (id: String, name: String, response: JSONObject) -> Unit,
    private val onToolStarted: (name: String) -> Unit,
    private val onToolFinished: (name: String, summary: String) -> Unit,
    /** v1.0.5: 도구 실행 후 최신 화면 프레임 1장을 Live API로 보내고 전송 완료를 기다린다. (성공 시 true) */
    private val onFreshFrame: suspend (toolName: String) -> Boolean = { false },
    /** v1.2.0: 고위험 동작(결제·송금·삭제·전송·로그인 등) 실행 전에 사용자 확인 카드를 띄우고 승인을 기다린다. */
    private val onConfirmRequired: suspend (detail: String) -> Boolean = { false }
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val actionMutex = Mutex()

    fun handleToolCall(id: String, name: String, args: JSONObject) {
        val job = scope.launch {
            onToolStarted(name)
            val response = try {
                actionMutex.withLock {
                    // v1.2.0: 1) 비밀번호 입력창·민감 앱 보호 중이면 화면 도구를 하드 차단한다.
                    val blocked = guardBlockedResponse(name)
                    if (blocked != null) {
                        blocked
                    } else {
                        // 2) 고위험 동작으로 판별되면 실행 전에 사용자 확인 카드(승인/취소)를 띄운다.
                        val risk = assessRisk(name, args)
                        if (risk != null) {
                            val approved = try {
                                onConfirmRequired(risk)
                            } catch (t: Throwable) {
                                Log.w(TAG, "confirmation failed", t)
                                false
                            }
                            if (approved) {
                                val result = execute(name, args)
                                postProcess(name, args, result)
                            } else {
                                deniedResponse()
                            }
                        } else {
                            val result = execute(name, args)
                            // 화면 반영 대기 → 최신 프레임 전송 → toolResponse 순서를 보장한다.
                            postProcess(name, args, result)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "tool $name failed", t)
                error("도구 실행 중 오류: ${t.message ?: t.javaClass.simpleName}", retryable = true)
            }
            onToolFinished(name, response.optString("status", "?") + " · " + response.optString("message", ""))
            onToolResult(id, name, response)
        }
        jobs[id] = job
        job.invokeOnCompletion { jobs.remove(id) }
    }

    fun cancel(ids: List<String>) {
        for (id in ids) {
            jobs.remove(id)?.cancel()
        }
    }

    fun shutdown() {
        jobs.clear()
        scope.cancel()
    }

    private suspend fun execute(name: String, args: JSONObject): JSONObject {
        // v1.0.7: 화면 하이라이트 표시는 오버레이 창만 쓰므로 접근성 서비스가 없어도 동작한다.
        when (name) {
            "highlight_screen", "highlight", "show_highlight" -> return handleHighlight(args)
            "clear_highlights", "clear_highlight" -> {
                val cleared = try {
                    SkyForegroundService.instance?.clearHighlights() ?: false
                } catch (_: Throwable) {
                    false
                }
                return if (cleared) ok("화면에 표시 중인 하이라이트를 모두 지웠어요")
                else error("하이라이트를 지울 수 없어요. 세션이 실행 중인지 확인해 주세요", retryable = false)
            }
            // v1.1.4: 영구 메모리 도구 — 접근성 서비스 없이도 동작한다.
            "remember_memory", "remember", "save_memory" -> return handleRememberMemory(args)
            "forget_memory", "forget", "delete_memory" -> return handleForgetMemory(args)
        }

        val service = SkyAccessibilityService.instance
            ?: return error(
                "접근성 서비스가 꺼져 있어요. 설정 > 접근성에서 'Sky Agent 화면 제어'를 켜 주세요",
                retryable = true
            )

        return when (name) {
            "open_app" -> service.openApp(
                appName = args.optString("app_name", ""),
                packageName = args.optString("package_name", "")
            )

            "tap" -> {
                val nx = args.optDouble("x", Double.NaN)
                val ny = args.optDouble("y", Double.NaN)
                if (nx.isNaN() || ny.isNaN()) {
                    error("tap에는 x, y(0~1000 정규화 좌표)가 필요해요. 예: 화면 정중앙은 x=500, y=500", retryable = true)
                } else {
                    // 0~1000 정규화 좌표 → 서비스에서 실제 화면 픽셀로 변환·clamp 후 탭
                    service.tapNormalized(nx.toFloat(), ny.toFloat())
                }
            }

            "tap_text", "click_text" -> {
                val text = args.optString("text", "")
                if (text.isBlank()) error("tap_text에는 text가 필요해요", retryable = false)
                else service.tapText(text, args.optInt("index", 0))
            }

            "swipe" -> {
                val x1 = args.optDouble("x1", Double.NaN)
                val y1 = args.optDouble("y1", Double.NaN)
                val x2 = args.optDouble("x2", Double.NaN)
                val y2 = args.optDouble("y2", Double.NaN)
                if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
                    error("swipe에는 x1, y1, x2, y2(0~1000 정규화 좌표)가 필요해요", retryable = true)
                } else {
                    service.swipeNormalized(
                        x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(),
                        args.optLong("duration_ms", 300L)
                    )
                }
            }

            "input_text", "type_text" -> service.inputText(
                text = args.optString("text", ""),
                submit = args.optBoolean("submit", false)
            )

            "press_back", "back" -> if (service.performBack()) ok("뒤로 갔어요") else error("뒤로 가기에 실패했어요", retryable = true)

            "press_home", "home" -> if (service.performHome()) ok("홈으로 이동했어요") else error("홈 이동에 실패했어요", retryable = true)

            "wait" -> {
                val ms = args.optLong("duration_ms", 800L).coerceIn(100L, 5000L)
                ok("${ms}ms 기다렸어요")
            }

            "get_ui_tree" -> service.getUiTree(args.optInt("max_nodes", 60))

            // v1.0.6: 누를 수 있는 버튼·입력창의 정확한 0~1000 정규화 중심 좌표 목록
            "get_screen_elements" -> service.dumpUiElements(args.optInt("max_elements", 24))

            else -> error("알 수 없는 도구예요: $name", retryable = false)
        }
    }

    /** v1.1.4: AI가 대화 중 장기 기억을 스스로 저장한다. (remember_memory) */
    private fun handleRememberMemory(args: JSONObject): JSONObject {
        val content = args.optString("content", "")
            .ifBlank { args.optString("text", "") }
            .ifBlank { args.optString("fact", "") }
            .ifBlank { args.optString("memory", "") }
            .trim()
        if (content.isBlank()) {
            return error("remember_memory에는 content(기억할 내용)가 필요해요", retryable = true)
        }
        val store = try {
            AgentMemoryStore.get(SkyAgentApp.instance)
        } catch (t: Throwable) {
            Log.w(TAG, "remember_memory store unavailable", t)
            return error("메모리 저장소를 열지 못했어요", retryable = false)
        }
        val saved = store.rememberFact(content)
            ?: return error("메모리가 꺼져 있어 저장하지 못했어요. 설정에서 '영구 메모리'를 켜 주세요.", retryable = false)
        return ok("기억해 뒀어요: ${saved.content.take(80)}")
            .put("memory", saved.content)
            .put("total_count", store.totalCount())
    }

    /** v1.1.4: AI가 대화 중 장기 기억·최근 작업 기록을 지운다. (forget_memory) */
    private fun handleForgetMemory(args: JSONObject): JSONObject {
        val query = args.optString("query", "")
            .ifBlank { args.optString("content", "") }
            .ifBlank { args.optString("text", "") }
            .ifBlank { args.optString("keyword", "") }
            .trim()
        if (query.isBlank()) {
            return error("forget_memory에는 query(찾을 내용)가 필요해요", retryable = true)
        }
        val removed = try {
            AgentMemoryStore.get(SkyAgentApp.instance).forget(query)
        } catch (t: Throwable) {
            Log.w(TAG, "forget_memory failed", t)
            0
        }
        return if (removed > 0) {
            ok("'$query' 관련 기억 ${removed}건을 지웠어요").put("removed", removed)
        } else {
            ok("'$query'와 일치하는 기억을 찾지 못했어요").put("removed", 0)
        }
    }

    // ---------------------------------------------------------------- v1.2.0 안전 가드레일

    private fun canonicalName(name: String): String = when (name) {
        "click_text" -> "tap_text"
        "type_text" -> "input_text"
        "back" -> "press_back"
        "home" -> "press_home"
        else -> name
    }

    private fun isScreenTool(canonical: String): Boolean = when (canonical) {
        "open_app", "tap", "tap_text", "swipe", "input_text",
        "press_back", "press_home", "get_ui_tree", "get_screen_elements" -> true
        else -> false
    }

    /**
     * v1.2.0: 비밀번호 입력창·민감 앱 보호 중인지 지금 시점의 화면으로 다시 판정하고
     * 보호 중이면 도구 실행을 막는 응답(status="blocked")을 돌려준다.
     */
    private suspend fun guardBlockedResponse(name: String): JSONObject? {
        val ctx = SkyAgentApp.instance
        try {
            GuardrailPolicy.ensureLoaded(ctx)
        } catch (_: Throwable) {
        }
        if (!GuardrailPolicy.guardrailsEnabled(ctx)) return null
        val canonical = canonicalName(name)
        if (!isScreenTool(canonical)) return null
        val service = SkyAccessibilityService.instance
        if (service != null) {
            try {
                withContext(Dispatchers.Main.immediate) { service.evaluateGuardNow() }
            } catch (_: Throwable) {
            }
        }
        val g = AgentState.guardStatus.value
        if (!g.blocked) return null
        val reason = if (g.passwordProtected) "guardrail_password" else "guardrail_sensitive_app"
        val message = if (g.passwordProtected) L.guardBlockedPasswordMessage()
        else L.guardBlockedSensitiveMessage(g.sensitiveAppLabel.ifBlank { g.sensitivePackage })
        return JSONObject()
            .put("status", "blocked")
            .put("retryable", false)
            .put("guardrail", true)
            .put("reason", reason)
            .put("message", message)
            .put("hint", L.guardBlockedHint())
            .put("next_step_hint", L.guardBlockedHint())
    }

    /**
     * v1.2.0: 고위험 동작 판별.
     *  - 모델이 도구 인자에 risk_level="high" / confirm_reason 을 넣었거나
     *  - 로컬 휴리스틱: 누르려는 대상(tap 좌표의 UI 요소, tap_text 대상, 입력창 주변 라벨)에
     *    결제·송금·주문·구매·삭제·전송·탈퇴·로그인 같은 고위험 키워드가 있을 때.
     * 확인 카드에 표시할 사유 문자열을 돌려주고, 고위험이 아니면 null.
     */
    private suspend fun assessRisk(name: String, args: JSONObject): String? {
        val ctx = SkyAgentApp.instance
        try {
            GuardrailPolicy.ensureLoaded(ctx)
        } catch (_: Throwable) {
        }
        if (!GuardrailPolicy.guardrailsEnabled(ctx)) return null
        val canonical = canonicalName(name)
        if (canonical != "tap" && canonical != "tap_text" && canonical != "input_text") return null

        val riskLevel = args.optString("risk_level", "").trim().lowercase()
        val confirmReason = args.optString("confirm_reason", "").trim().take(120)
        val explicit = riskLevel in RISK_HIGH_LEVELS || confirmReason.isNotEmpty()

        val labels = ArrayList<String>()
        val service = SkyAccessibilityService.instance
        when (canonical) {
            "tap_text" -> {
                args.optString("text", "").let { if (it.isNotBlank()) labels.add(it.trim()) }
            }
            "tap" -> {
                val nx = args.optDouble("x", Double.NaN)
                val ny = args.optDouble("y", Double.NaN)
                if (service != null && !nx.isNaN() && !ny.isNaN()) {
                    try {
                        labels.addAll(
                            withContext(Dispatchers.Main.immediate) {
                                service.targetLabelsAtNormalized(nx.toFloat(), ny.toFloat())
                            }
                        )
                    } catch (_: Throwable) {
                    }
                }
            }
            "input_text" -> {
                args.optString("text", "").let { if (it.isNotBlank()) labels.add(it.trim()) }
                if (service != null) {
                    try {
                        labels.addAll(withContext(Dispatchers.Main.immediate) { service.focusedInputLabels() })
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        if (explicit) {
            val target = labels.firstOrNull { it.isNotBlank() }?.trim()?.take(60).orEmpty()
            return when {
                confirmReason.isNotEmpty() && target.isNotEmpty() -> "$confirmReason — $target"
                confirmReason.isNotEmpty() -> confirmReason
                target.isNotEmpty() -> target
                else -> L.t("고위험 동작", "High-risk action")
            }
        }

        for (raw in labels) {
            val label = raw.trim()
            if (label.isEmpty()) continue
            val hit = GuardrailPolicy.matchRiskKeyword(label) ?: continue
            val shown = label.take(60)
            return L.t("\u2018$shown\u2019 (위험 키워드: $hit)", "\u201c$shown\u201d (risk keyword: $hit)")
        }
        return null
    }

    /** v1.2.0: 사용자가 확인 카드에서 승인하지 않았을 때의 응답. */
    private fun deniedResponse(): JSONObject = JSONObject()
        .put("status", "cancelled")
        .put("retryable", false)
        .put("reason", "user_not_approved")
        .put(
            "message",
            L.t(
                "사용자가 확인 카드에서 승인하지 않아 실행하지 않았어요. 다시 시도하지 말고 사용자에게 알려 주세요.",
                "The user did not approve, so the action was not executed. Don't retry; let the user know."
            )
        )
        .put(
            "next_step_hint",
            L.t(
                "실행하지 않았어요. 같은 동작을 다시 시도하지 말고 지금 멈춘 상태를 사용자에게 짧게 알려 주세요.",
                "Nothing was executed. Don't retry; briefly tell the user it was stopped."
            )
        )

    /**
     * v1.0.10: highlight_screen — 화면의 특정 버튼·위치·항목을 누르지 않고 빛나는 도형으로 표시한다.
     *  - shape: "circle"(동그라미/타원 링) · "box"(둥근 박스) · "underline"(밑줄 바) · "dot"(작은 포인터 점)
     *  - (x, y)는 항상 표시 도형의 중심(0~1000 정규화). width·height 는 0~1000 정규화 크기 그대로 반영한다.
     *    · ui_elements의 center [x, y]와 w·h를 그대로 넣으면 요소에 딱 맞는다.
     *    · circle·dot 은 하나만 주면 화면 픽셀 기준 정원(세로로 늘어나지 않음), 둘 다 주면 타원/박스 크기.
     *  - clear_previous(기본 false): 기존 표시를 유지한 채 최대 6개까지 동시에 쌓는다. true 면 기존 표시를 모두 지우고 새로 표시.
     *  - 좌표는 tap·swipe 와 같은 0~1000 정규화 좌표. duration_ms 후 자동 사라짐(기본 5초, 최대 15초).
     */
    private fun handleHighlight(args: JSONObject): JSONObject {
        val svc = SkyForegroundService.instance
            ?: return error("세션이 실행 중이 아니어서 화면에 표시할 수 없어요", retryable = false)
        val nx = args.optDouble("x", Double.NaN)
        val ny = args.optDouble("y", Double.NaN)
        if (nx.isNaN() || ny.isNaN()) {
            return error(
                "highlight_screen에는 x, y(0~1000 정규화 좌표)가 필요해요. 예: 화면 정중앙은 x=500, y=500",
                retryable = true
            )
        }
        // v1.0.10: 세밀한 크기 지정 — 0보다 큰 값이면 그대로 반영한다. (화면 px 변환·모양별 정원/타원·최소 8dp 보장은 OverlayController)
        val widthNorm = args.optDouble("width", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }?.toFloat()?.coerceIn(0.5f, 1000f)
        val heightNorm = args.optDouble("height", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }?.toFloat()?.coerceIn(0.5f, 1000f)
        val shape = canonicalHighlightShape(args.optString("shape", "circle"))
        val label = args.optString("label", "").trim().take(24)
        val durationMs = args.optLong("duration_ms", 5000L).coerceIn(300L, 15000L)
        val clearPrevious = args.optBoolean("clear_previous", false)
        val x = nx.toFloat().coerceIn(0f, 1000f)
        val y = ny.toFloat().coerceIn(0f, 1000f)
        val shown = try {
            svc.showHighlight(x, y, widthNorm, heightNorm, shape, label, durationMs, clearPrevious)
        } catch (t: Throwable) {
            Log.w(TAG, "showHighlight failed", t)
            false
        }
        if (!shown) {
            return error("화면에 표시하지 못했어요. 세션이 실행 중인지 확인해 주세요", retryable = false)
        }
        val keepNote = if (clearPrevious) "기존 표시는 지우고 새로 표시했어요."
            else "기존 표시는 유지되며, 최대 6개까지 동시에 표시할 수 있어요."
        val result = ok(
            "화면 ($nx, $ny) 위치를 중심으로 ${shape} 하이라이트를 ${durationMs}ms 동안 표시했어요. $keepNote"
        )
            .put("x", x.toInt())
            .put("y", y.toInt())
            .put("shape", shape)
            .put("label", label)
            .put("duration_ms", durationMs)
            .put("clear_previous", clearPrevious)
            .put("hint", "사라질 때까지 기다리지 말고 바로 사용자에게 어디를 표시했는지 짧게 말해 주세요. 크기를 다시 조절할 필요가 없으면 ui_elements의 center [x, y]와 w·h를 그대로 width·height에 넣으세요. 더 표시할 곳이 있으면 clear_previous=false로 highlight_screen을 연달아 호출하세요. 모두 지우려면 clear_highlights를 쓰세요.")
        if (widthNorm != null) result.put("width", widthNorm.toInt())
        if (heightNorm != null) result.put("height", heightNorm.toInt())
        return result
    }

    /** highlight_screen 의 shape 문자열을 circle·box·underline·dot 중 하나로 정규화한다. */
    private fun canonicalHighlightShape(raw: String): String = when (raw.trim().lowercase()) {
        "box", "rect", "rectangle", "square" -> "box"
        "underline", "line", "bar" -> "underline"
        "dot", "point", "pointer" -> "dot"
        "circle", "ring", "oval", "ellipse" -> "circle"
        else -> "circle"
    }

    /** 도구별로 화면 전환·반영을 기다리는 시간(ms). v1.1.2: 빠른 연속 처리 위해 대폭 축소. */
    private fun settleDelayMs(name: String, args: JSONObject): Long = when (name) {
        "open_app" -> 550L
        "tap", "tap_text", "click_text", "press_back", "back", "press_home", "home" -> 200L
        "swipe" -> 280L
        "input_text", "type_text" -> if (args.optBoolean("submit", false)) 380L else 260L
        "wait" -> args.optLong("duration_ms", 800L).coerceIn(100L, 5000L)
        else -> 0L
    }

    /**
     * v1.0.5: 도구 실행 후처리.
     *  1) 화면 전환이 반영되도록 잠깐 대기
     *  2) 최신 화면 캡처 1장을 즉시 Live API로 먼저 전송 (onFreshFrame → GeminiLiveClient.sendVideoFrame)
     *  3) toolResponse에 다음 단계 안내(next_step_hint)·현재 포그라운드 앱(foreground_app)을 담는다.
     */
    private suspend fun postProcess(name: String, args: JSONObject, response: JSONObject): JSONObject {
        // v1.1.4: 메모리 도구는 화면을 바꾸지 않으므로 화면 대기·재캡처 없이 바로 돌려준다.
        if (isMemoryTool(name)) {
            try {
                response.put(
                    "next_step_hint",
                    "Check the newly updated screen and continue calling tools until the user's entire multi-step request is completed."
                )
            } catch (_: Throwable) {
            }
            return response
        }
        val waitMs = settleDelayMs(name, args)
        if (waitMs > 0L) {
            try {
                delay(waitMs)
            } catch (_: Throwable) {
            }
        }
        val frameSent = try {
            onFreshFrame(name)
        } catch (t: Throwable) {
            Log.w(TAG, "fresh frame failed after $name", t)
            false
        }
        try {
            response.put("screen_updated", frameSent)
            response.put(
                "next_step_hint",
                "Check the newly updated screen and continue calling tools until the user's entire multi-step request is completed."
            )
            val fg = try {
                SkyAccessibilityService.instance?.foregroundAppInfo()
            } catch (_: Throwable) {
                null
            }
            if (fg != null) {
                response.put("foreground_package", fg.first)
                response.put("foreground_app", fg.second)
            }
            // v1.0.6: 지금 막 갱신된 화면의 조작 가능 UI 요소(상위 14개)를 toolResponse에 함께 넣어
            // 모델이 눈대중 없이 정확한 center [x, y]로 바로 다음 tap을 할 수 있게 한다.
            // v1.2.0: 보호(비밀번호 입력창·민감 앱) 중에는 ui_elements를 노출하지 않는다.
            // (get_screen_elements·get_ui_tree 는 자기 결과를 그대로 돌려주므로 중복으로 붙이지 않는다)
            if (name != "get_screen_elements" && name != "get_ui_tree" && !AgentState.guardStatus.value.blocked) {
                try {
                    val elements = SkyAccessibilityService.instance?.uiElementsArray(14)
                    if (elements != null && elements.length() > 0) {
                        response.put("ui_elements", elements)
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        return response
    }

    private fun isMemoryTool(name: String): Boolean = when (name) {
        "remember_memory", "remember", "save_memory", "forget_memory", "forget", "delete_memory" -> true
        else -> false
    }

    private fun ok(message: String): JSONObject = JSONObject()
        .put("status", "ok")
        .put("retryable", false)
        .put("message", message)

    private fun error(message: String, retryable: Boolean = false): JSONObject = JSONObject()
        .put("status", "error")
        .put("retryable", retryable)
        .put("message", message)
        .put(
            "hint",
            if (retryable) "get_screen_elements로 현재 화면의 버튼·입력창 center [x,y](0~1000 정규화 좌표)를 받아 tap_text 또는 tap(x, y)으로 다시 시도하세요."
            else "화면 상태를 확인한 뒤 다시 시도하세요."
        )
        .put(
            "next_step_hint",
            "Check the newly updated screen and continue calling tools until the user's entire multi-step request is completed."
        )

    companion object {
        private const val TAG = "SkyToolExecutor"

        /** v1.2.0: 모델이 넘긴 risk_level 값 중 고위험으로 인정하는 값 */
        private val RISK_HIGH_LEVELS = setOf("high", "critical", "danger", "risky", "confirm")
    }
}
