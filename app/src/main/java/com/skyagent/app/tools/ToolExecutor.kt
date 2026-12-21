package com.skyagent.app.tools

import android.util.Log
import com.skyagent.app.accessibility.SkyAccessibilityService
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
    private val onFreshFrame: suspend (toolName: String) -> Boolean = { false }
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val actionMutex = Mutex()

    /** v1.1.1: 선제 실행으로 방금 실행한 동작 키 → 실행 시각(ms). 본 AI가 같은 동작을 곧바로 다시 호출하면 건너뛴다. */
    private val recentSpeculative = ConcurrentHashMap<String, Long>()

    /**
     * v1.1.1: 선제 실행(Speculative Early Execution)으로 동작을 실행하고 결과를 기록한다.
     * 서버 toolCall 없이 바로 실행하며, 일반 toolCall 과 같은 actionMutex 로 직렬화된다.
     */
    fun notifySpeculativeExecuted(name: String, args: JSONObject) {
        val now = System.currentTimeMillis()
        synchronized(recentSpeculative) {
            recentSpeculative.entries.removeAll { now - it.value > SPECULATIVE_DEDUPE_WINDOW_MS }
            recentSpeculative[SpeculativeActionKeys.forJson(name, args)] = now
        }
    }

    private fun isRecentSpeculativeDuplicate(name: String, args: JSONObject): Boolean {
        val key = SpeculativeActionKeys.forJson(name, args)
        val now = System.currentTimeMillis()
        val ts = synchronized(recentSpeculative) {
            recentSpeculative.entries.removeAll { now - it.value > SPECULATIVE_DEDUPE_WINDOW_MS }
            recentSpeculative[key]
        } ?: return false
        return now - ts <= SPECULATIVE_DEDUPE_WINDOW_MS
    }

    fun handleToolCall(id: String, name: String, args: JSONObject) {
        // v1.1.1: 선제 실행으로 방금 이미 처리한 동작이면 다시 실행하지 않고 성공으로 응답한다.
        if (isRecentSpeculativeDuplicate(name, args)) {
            Log.i(TAG, "skip duplicate of speculative execution: $name")
            val resp = JSONObject()
                .put("status", "ok")
                .put("retryable", false)
                .put("message", "이미 선제 실행으로 방금 실행했어요. 같은 동작을 다시 실행하지 않았습니다. 지금 화면을 확인하고 다음 단계를 이어가세요.")
                .put("speculative_duplicate", true)
                .put("screen_updated", false)
            onToolFinished(name, "선제 실행 중복 생략 · $name")
            onToolResult(id, name, resp)
            return
        }
        val job = scope.launch {
            onToolStarted(name)
            val response = try {
                actionMutex.withLock {
                    val result = execute(name, args)
                    // 화면 반영 대기 → 최신 프레임 전송 → toolResponse 순서를 보장한다.
                    postProcess(name, args, result)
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

    /**
     * v1.1.1: 선제 실행용 직접 실행.
     * 서버 toolCall 없이 이름·인자로 도구를 즉시 실행하고, 화면 반영 대기·최신 프레임 전송(postProcess)까지
     * 마친 결과 JSONObject 를 돌려준다. 진행 알림(onToolStarted/Finished)과 toolResponse 전송은 호출자가 맡는다.
     */
    suspend fun runDirect(name: String, args: JSONObject): JSONObject {
        return actionMutex.withLock {
            val result = try {
                execute(name, args)
            } catch (t: Throwable) {
                Log.w(TAG, "direct tool $name failed", t)
                error("도구 실행 중 오류: ${t.message ?: t.javaClass.simpleName}", retryable = true)
            }
            postProcess(name, args, result)
        }
    }

    fun shutdown() {
        jobs.clear()
        recentSpeculative.clear()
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

            "tap_text" -> {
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
        "tap", "tap_text", "press_back", "back", "press_home", "home" -> 200L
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
            // (get_screen_elements·get_ui_tree 는 자기 결과를 그대로 돌려주므로 중복으로 붙이지 않는다)
            if (name != "get_screen_elements" && name != "get_ui_tree") {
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

        /** 선제 실행 결과와 본 AI toolCall 이 같은 동작일 때 중복 실행을 막는 시간 창(ms). */
        private const val SPECULATIVE_DEDUPE_WINDOW_MS = 8000L
    }
}
