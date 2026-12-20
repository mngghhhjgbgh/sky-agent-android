package com.skyagent.app.tools

import android.util.Log
import com.skyagent.app.accessibility.SkyAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Live API toolCall을 백그라운드 코루틴에서 즉시 실행하고 결과를 toolResponse 콜백으로 돌려준다.
 * 여러 functionCall이 오면 각각 별도 코루틴으로 병렬 실행되며, toolCallCancellation으로 취소할 수 있다.
 */
class ToolExecutor(
    private val onToolResult: (id: String, name: String, response: JSONObject) -> Unit,
    private val onToolStarted: (name: String) -> Unit,
    private val onToolFinished: (name: String, summary: String) -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    fun handleToolCall(id: String, name: String, args: JSONObject) {
        val job = scope.launch {
            onToolStarted(name)
            val response = try {
                execute(name, args)
            } catch (t: Throwable) {
                Log.w(TAG, "tool $name failed", t)
                error("도구 실행 중 오류: ${t.message ?: t.javaClass.simpleName}")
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

    private fun execute(name: String, args: JSONObject): JSONObject {
        val service = SkyAccessibilityService.instance
            ?: return error("접근성 서비스가 꺼져 있어요. 설정 > 접근성에서 'Sky Agent 화면 제어'를 켜 주세요")

        return when (name) {
            "open_app" -> service.openApp(
                appName = args.optString("app_name", ""),
                packageName = args.optString("package_name", "")
            )

            "tap" -> {
                val x = args.optDouble("x", Double.NaN).toFloat()
                val y = args.optDouble("y", Double.NaN).toFloat()
                if (x.isNaN() || y.isNaN()) {
                    error("tap에는 x, y 좌표가 필요해요")
                } else if (service.tap(x, y)) {
                    ok("(${x.toInt()}, ${y.toInt()})를 탭했어요")
                        .put("x", x.toInt())
                        .put("y", y.toInt())
                } else {
                    error("탭 제스처가 취소됐어요")
                }
            }

            "tap_text" -> {
                val text = args.optString("text", "")
                if (text.isBlank()) error("tap_text에는 text가 필요해요")
                else service.tapText(text, args.optInt("index", 0))
            }

            "swipe" -> {
                val x1 = args.optDouble("x1", Double.NaN).toFloat()
                val y1 = args.optDouble("y1", Double.NaN).toFloat()
                val x2 = args.optDouble("x2", Double.NaN).toFloat()
                val y2 = args.optDouble("y2", Double.NaN).toFloat()
                if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
                    error("swipe에는 x1, y1, x2, y2 좌표가 필요해요")
                } else if (service.swipe(x1, y1, x2, y2, args.optLong("duration_ms", 300L))) {
                    ok("(${x1.toInt()}, ${y1.toInt()}) → (${x2.toInt()}, ${y2.toInt()}) 스와이프했어요")
                } else {
                    error("스와이프 제스처가 취소됐어요")
                }
            }

            "input_text" -> service.inputText(args.optString("text", ""))

            "press_back" -> if (service.performBack()) ok("뒤로 갔어요") else error("뒤로 가기에 실패했어요")

            "press_home" -> if (service.performHome()) ok("홈으로 이동했어요") else error("홈 이동에 실패했어요")

            "get_ui_tree" -> service.getUiTree(args.optInt("max_nodes", 60))

            else -> error("알 수 없는 도구예요: $name")
        }
    }

    private fun ok(message: String): JSONObject = JSONObject()
        .put("status", "ok")
        .put("retryable", false)
        .put("message", message)

    private fun error(message: String): JSONObject = JSONObject()
        .put("status", "error")
        .put("retryable", false)
        .put("message", message)

    companion object {
        private const val TAG = "SkyToolExecutor"
    }
}
