package com.skyagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.skyagent.app.AgentState
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Live API의 도구 호출(open_app, tap, tap_text, swipe, input_text, press_back, press_home, get_ui_tree)을
 * 실제 안드로이드 조작으로 실행하는 AccessibilityService.
 */
class SkyAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AgentState.accessibilityConnected.value = true
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 이벤트 자체는 사용하지 않는다. 필요할 때 UI 트리를 직접 읽는다.
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        AgentState.accessibilityConnected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        AgentState.accessibilityConnected.value = false
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 전역 동작

    fun performBack(): Boolean = performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    fun performHome(): Boolean = performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    // ---------------------------------------------------------------- 제스처

    fun tap(x: Float, y: Float, durationMs: Long = 60L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchPath(path, durationMs)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatchPath(path, durationMs.coerceIn(50L, 5000L))
    }

    private fun dispatchPath(path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L)))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        val posted = mainHandler.post {
            try {
                val accepted = dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            ok = true
                            latch.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            ok = false
                            latch.countDown()
                        }
                    },
                    null
                )
                if (!accepted) {
                    ok = false
                    latch.countDown()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "dispatchGesture failed", t)
                ok = false
                latch.countDown()
            }
        }
        if (!posted) return false
        try {
            latch.await(durationMs + 1500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        return ok
    }

    // ---------------------------------------------------------------- tap_text

    fun tapText(text: String, index: Int): JSONObject {
        val root = rootInActiveWindow ?: return errorJson("활성 화면을 읽을 수 없어요. 접근성 서비스가 켜져 있는지 확인해 주세요.")
        val matches = mutableListOf<AccessibilityNodeInfo>()
        collectMatches(root, text, matches, 0, MAX_SCAN_NODES)

        if (matches.isEmpty()) {
            return errorJson("화면에서 '$text' 글자를 찾지 못했어요")
        }

        val target = matches.getOrNull(index.coerceAtLeast(0)) ?: matches.first()

        // 1) 클릭 가능한 노드 또는 가까운 클릭 가능 조상을 찾아 ACTION_CLICK
        var clickable: AccessibilityNodeInfo? = target
        var depth = 0
        while (clickable != null && depth < 6) {
            if (clickable.isClickable && clickable.isEnabled) break
            clickable = try {
                clickable.parent
            } catch (_: Throwable) {
                null
            }
            depth++
        }

        var clicked = false
        if (clickable != null && clickable.isClickable) {
            try {
                clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
            }
        }

        // 2) 실패하면 노드의 화면 좌표 중앙을 제스처로 탭
        if (!clicked) {
            val rect = Rect()
            target.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                clicked = tap(rect.exactCenterX(), rect.exactCenterY(), 60L)
            }
        }

        if (!clicked) {
            return errorJson("'$text' 항목을 눌렀지만 동작이 반영되지 않았어요")
        }
        val rect = Rect()
        target.getBoundsInScreen(rect)
        val response = okJson("'$text' 항목을 눌렀어요")
        response.put("matched", matches.size)
        response.put("index", index.coerceAtLeast(0))
        response.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
        return response
    }

    private fun collectMatches(
        node: AccessibilityNodeInfo?,
        query: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        limit: Int
    ) {
        if (node == null || out.size >= limit || depth > 40) return
        val label = buildString {
            node.text?.toString()?.let { append(it) }
            val desc = node.contentDescription?.toString()
            if (!desc.isNullOrEmpty()) {
                if (isNotEmpty()) append(' ')
                append(desc)
            }
        }
        if (label.isNotEmpty() && label.contains(query, ignoreCase = true)) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) out.add(node)
        }
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= limit) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            collectMatches(child, query, out, depth + 1, limit)
        }
    }

    // ---------------------------------------------------------------- input_text

    fun inputText(text: String): JSONObject {
        val root = rootInActiveWindow ?: return errorJson("활성 화면을 읽을 수 없어요")
        val focused = try {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Throwable) {
            null
        }
        val editable = when {
            focused != null && focused.isEditable -> focused
            else -> findFirstEditable(root, 0) ?: focused
        } ?: return errorJson("입력창을 찾지 못했어요. 먼저 입력창을 tap으로 눌러 포커스를 주세요")

        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        val ok = try {
            editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (t: Throwable) {
            Log.w(TAG, "ACTION_SET_TEXT failed", t)
            false
        }
        return if (ok) {
            okJson("입력창에 글자를 넣었어요").put("text", text)
        } else {
            errorJson("입력창에 글자를 넣지 못했어요. 입력창을 먼저 tap으로 눌러 주세요")
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            val found = findFirstEditable(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // ---------------------------------------------------------------- get_ui_tree

    fun getUiTree(maxNodes: Int): JSONObject {
        val root = rootInActiveWindow ?: return errorJson("활성 화면을 읽을 수 없어요")
        val nodes = JSONArray()
        val counter = intArrayOf(0)
        collectTree(root, nodes, counter, maxNodes.coerceIn(5, 200), 0)
        val response = okJson("UI 트리를 읽었어요")
        response.put("package", root.packageName?.toString() ?: "")
        response.put("nodeCount", nodes.length())
        response.put("nodes", nodes)
        return response
    }

    private fun collectTree(
        node: AccessibilityNodeInfo?,
        out: JSONArray,
        counter: IntArray,
        maxNodes: Int,
        depth: Int
    ) {
        if (node == null || counter[0] >= maxNodes || depth > 30) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.substringAfterLast('/') ?: ""
        val className = node.className?.toString()?.substringAfterLast('.') ?: ""

        val interesting = text.isNotEmpty() || desc.isNotEmpty() ||
            node.isClickable || node.isEditable || node.isScrollable
        if (interesting) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val o = JSONObject()
            o.put("index", counter[0])
            if (text.isNotEmpty()) o.put("text", text.take(120))
            if (desc.isNotEmpty() && desc != text) o.put("desc", desc.take(120))
            if (viewId.isNotEmpty()) o.put("id", viewId)
            if (className.isNotEmpty()) o.put("class", className)
            o.put("clickable", node.isClickable)
            if (node.isEditable) o.put("editable", true)
            if (node.isScrollable) o.put("scrollable", true)
            o.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
            o.put("center", JSONArray().put(rect.centerX()).put(rect.centerY()))
            out.put(o)
            counter[0]++
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (counter[0] >= maxNodes) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            collectTree(child, out, counter, maxNodes, depth + 1)
        }
    }

    // ---------------------------------------------------------------- open_app

    fun openApp(appName: String, packageName: String): JSONObject {
        val pm = packageManager
        var resolved: String? = null
        var label = ""

        if (packageName.isNotBlank()) {
            val pkg = packageName.trim()
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                resolved = pkg
                label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Throwable) {
                    pkg
                }
            }
        }

        if (resolved == null && appName.isNotBlank()) {
            val query = appName.trim().lowercase()
            val queryCompact = query.replace(" ", "")
            val apps = try {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
            } catch (_: Throwable) {
                emptyList<android.content.pm.ApplicationInfo>()
            }
            var bestScore = 0
            for (app in apps) {
                val pkg = app.packageName
                val lbl = try {
                    pm.getApplicationLabel(app).toString()
                } catch (_: Throwable) {
                    continue
                }
                val lowerLabel = lbl.lowercase()
                val lowerPkg = pkg.lowercase()
                val score = when {
                    lowerLabel == query || lowerPkg == query -> 3
                    lowerLabel.contains(query) -> 2
                    query.contains(lowerLabel) && lowerLabel.length >= 2 -> 2
                    lowerPkg.contains(queryCompact) -> 1
                    else -> 0
                }
                if (score > bestScore && pm.getLaunchIntentForPackage(pkg) != null) {
                    bestScore = score
                    resolved = pkg
                    label = lbl
                }
            }
        }

        val pkg = resolved ?: return errorJson("'${appName.ifBlank { packageName }}' 앱을 찾지 못했어요. 앱 이름을 정확히 말하거나 get_ui_tree로 화면을 확인해 주세요")
        val launch = pm.getLaunchIntentForPackage(pkg)
            ?: return errorJson("'$label' 앱의 실행 화면을 찾지 못했어요")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            startActivity(launch)
            okJson("'$label' 앱을 열었어요")
                .put("package", pkg)
                .put("app", label)
        } catch (t: Throwable) {
            errorJson("앱 실행 실패: ${t.message ?: "알 수 없는 오류"}")
        }
    }

    companion object {
        private const val TAG = "SkyAccessibility"
        private const val MAX_SCAN_NODES = 400

        @Volatile
        var instance: SkyAccessibilityService? = null
            private set

        fun okJson(message: String): JSONObject = JSONObject()
            .put("status", "ok")
            .put("retryable", false)
            .put("message", message)

        fun errorJson(message: String): JSONObject = JSONObject()
            .put("status", "error")
            .put("retryable", false)
            .put("message", message)
    }
}
