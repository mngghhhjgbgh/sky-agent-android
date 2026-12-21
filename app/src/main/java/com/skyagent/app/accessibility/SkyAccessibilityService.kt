package com.skyagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.skyagent.app.AgentState
import com.skyagent.app.GuardStatus
import com.skyagent.app.capture.ScreenMetrics
import com.skyagent.app.guard.GuardrailPolicy
import com.skyagent.app.guard.GuardrailRuntime
import com.skyagent.app.i18n.L
import com.skyagent.app.service.SkyForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Live API의 도구 호출(open_app, tap, tap_text, swipe, input_text, press_back, press_home, get_ui_tree)을
 * 실제 안드로이드 조작으로 실행하는 AccessibilityService.
 *
 * 좌표계 규칙 (v1.0.1):
 *  - 모델에게는 항상 0~1000 정규화 좌표를 요구한다. (x: 왼쪽 0 → 오른쪽 1000, y: 위 0 → 아래 1000)
 *  - 실제 화면 픽셀로 변환할 때 (size - 1) 기준으로 환산하고 [0, width-1] / [0, height-1]로 clamp 한다.
 *  - get_ui_tree가 돌려주는 centerNorm도 같은 0~1000 정규화 좌표다.
 *
 * 제스처 안정화:
 *  - 모든 제스처는 Mutex로 직렬화해 동시 dispatch로 인한 onCancelled를 막는다.
 *  - dispatchGesture 결과를 GestureResultCallback(onCompleted/onCancelled) + 타임아웃으로 정확히 기다린다.
 *  - dispatchGesture는 합성 터치 스트로크를 주입만 할 뿐 사용자의 실제 터치 입력을 잡거나 잠그지 않는다.
 *    (사용자가 그 사이 화면을 터치하면 시스템이 합성 제스처를 onCancelled로 취소하고 사용자 터치는 그대로 처리된다.)
 *  - v1.0.5: 모든 오버레이 창이 FLAG_NOT_TOUCHABLE + alpha 0.75f라 제스처 전/후에도 오버레이가 터치를 가로채지 않는다.
 *    탭 스트로크도 기본 50ms로 짧게 유지해 제스처 시간을 최소화한다.
 */
class SkyAccessibilityService : AccessibilityService() {

    private val gestureMutex = Mutex()

    // ---- v1.2.0: 안전 가드레일 판정 (비밀번호 입력창 · 민감 앱)
    private val guardHandler = Handler(Looper.getMainLooper())
    private var guardEvalScheduled = false
    private var guardRecheckScheduled = false
    private var lastGuardEvalAt = 0L

    @Volatile
    private var lastEventWindowPackage: String = ""

    private val guardEvalRunnable = Runnable {
        guardEvalScheduled = false
        try {
            evaluateGuardNow()
        } catch (t: Throwable) {
            Log.w(TAG, "guard evaluate failed", t)
        }
    }

    private val guardRecheckRunnable = Runnable {
        guardRecheckScheduled = false
        try {
            // evaluateGuardNow 가 여전히 보호 중이면 스스로 다음 재확인을 예약한다.
            evaluateGuardNow()
        } catch (t: Throwable) {
            Log.w(TAG, "guard recheck failed", t)
        }
    }

    /** v1.2.0: 세션이 실행 중일 때만 가벼운 주기 점검 — 이벤트 없이 드러나는 비밀번호 입력창까지 놓치지 않는다. */
    private val guardPollRunnable = object : Runnable {
        override fun run() {
            try {
                if (SkyForegroundService.instance?.isSessionRunning == true) {
                    scheduleGuardEval(0L)
                }
            } catch (_: Throwable) {
            }
            guardHandler.postDelayed(this, GUARD_POLL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AgentState.accessibilityConnected.value = true
        Log.i(TAG, "Accessibility service connected")
        try {
            GuardrailPolicy.reload(this)
        } catch (_: Throwable) {
        }
        guardHandler.removeCallbacks(guardPollRunnable)
        guardHandler.postDelayed(guardPollRunnable, GUARD_POLL_MS)
        requestGuardEvaluation()
        // v1.0.6: 이제 오버레이 창을 이 서비스의 WindowManager(TYPE_ACCESSIBILITY_OVERLAY 신뢰 창)로
        // 만들 수 있으므로, 세션 중이면 오버레이를 신뢰 창으로 다시 붙인다.
        notifyOverlayHostChanged()
    }

    private fun notifyOverlayHostChanged() {
        try {
            SkyForegroundService.instance?.onOverlayHostChanged()
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.0: 화면 변화 이벤트로 가드레일 상태를 갱신한다.
     *  - 다른 앱 창이 바뀌거나 포커스·내용이 변하면 잠깐(80ms) 뒤 비밀번호 입력창/민감 앱을 판정한다.
     *  - 빈번한 contentChanged 이벤트는 최소 [GUARD_EVAL_MIN_INTERVAL_MS] 간격으로 조절한다.
     *  - 우리 앱(오버레이 채팅 입력창 등)의 이벤트는 보호 판정 대상이 아니다.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            val ev = event ?: return
            val pkg = ev.packageName?.toString().orEmpty()
            if (pkg.isNotEmpty() && pkg != packageName) lastEventWindowPackage = pkg
            val type = ev.eventType
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                type == AccessibilityEvent.TYPE_VIEW_FOCUSED
            ) {
                if (pkg == packageName) return
                val now = SystemClock.uptimeMillis()
                val delayMs = if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    20L
                } else {
                    (GUARD_EVAL_MIN_INTERVAL_MS - (now - lastGuardEvalAt)).coerceAtLeast(0L)
                }
                scheduleGuardEval(delayMs)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        AgentState.accessibilityConnected.value = false
        guardHandler.removeCallbacksAndMessages(null)
        guardEvalScheduled = false
        guardRecheckScheduled = false
        try {
            GuardrailRuntime.clear()
        } catch (_: Throwable) {
        }
        // 접근성 창은 서비스 해제와 함께 시스템이 제거하므로, 일반 오버레이 창으로 다시 붙이게 알린다.
        notifyOverlayHostChanged()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        AgentState.accessibilityConnected.value = false
        guardHandler.removeCallbacksAndMessages(null)
        guardEvalScheduled = false
        guardRecheckScheduled = false
        notifyOverlayHostChanged()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- v1.2.0 안전 가드레일 판정

    private fun scheduleGuardEval(delayMs: Long) {
        if (guardEvalScheduled) return
        guardEvalScheduled = true
        guardHandler.postDelayed(guardEvalRunnable, delayMs.coerceAtLeast(0L))
    }

    private fun scheduleGuardRecheck() {
        if (guardRecheckScheduled) return
        guardRecheckScheduled = true
        guardHandler.postDelayed(guardRecheckRunnable, GUARD_RECHECK_MS)
    }

    private fun cancelGuardRecheck() {
        guardRecheckScheduled = false
        guardHandler.removeCallbacks(guardRecheckRunnable)
    }

    /** v1.2.0: 설정 변경·세션 시작 등에서 즉시 보호 상태를 다시 판정한다. */
    fun requestGuardEvaluation() {
        guardHandler.post {
            try {
                evaluateGuardNow()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * v1.2.0: 지금 화면 기준으로 안전 가드레일 상태를 다시 판정한다.
     *  - 포커스되었거나 화면에 보이는 isPassword 입력창이 있으면 비밀번호 보호
     *  - 보호 대상 금융·인증 앱이 포그라운드면 민감 앱 보호
     * 결과는 AgentState.guardStatus 에 반영되고 SkyForegroundService 가 캡처 정지·배지·상태를 갱신한다.
     */
    fun evaluateGuardNow(): GuardStatus {
        lastGuardEvalAt = SystemClock.uptimeMillis()
        try {
            GuardrailPolicy.ensureLoaded(this)
            if (!GuardrailPolicy.guardrailsEnabled(this)) {
                GuardrailRuntime.setEvalResult(false, "", "")
                cancelGuardRecheck()
                return AgentState.guardStatus.value
            }
            val fgPkg = currentForegroundPackage()
            var sensitivePkg = ""
            var sensitiveLabel = ""
            if (GuardrailPolicy.sensitiveAppGuardEnabled(this) &&
                fgPkg.isNotEmpty() &&
                GuardrailPolicy.isSensitivePackage(fgPkg, this)
            ) {
                sensitivePkg = fgPkg
                sensitiveLabel = GuardrailPolicy.sensitiveLabel(this, fgPkg)
            }
            val password = if (sensitivePkg.isEmpty()) detectPasswordField() else false
            GuardrailRuntime.setEvalResult(password, sensitivePkg, sensitiveLabel)
            val blocked = password || sensitivePkg.isNotEmpty()
            if (blocked) scheduleGuardRecheck() else cancelGuardRecheck()
            return AgentState.guardStatus.value
        } catch (t: Throwable) {
            Log.w(TAG, "evaluateGuardNow failed", t)
            return AgentState.guardStatus.value
        }
    }

    /** 현재 포그라운드 앱의 패키지명(우리 앱 오버레이 제외). 모르면 빈 문자열. */
    private fun currentForegroundPackage(): String {
        try {
            val active = rootInActiveWindow
            val p = active?.packageName?.toString().orEmpty()
            if (p.isNotEmpty() && p != packageName) return p
        } catch (_: Throwable) {
        }
        try {
            val wins = windows
            if (wins != null) {
                for (w in wins) {
                    try {
                        if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive) {
                            val p = w.root?.packageName?.toString().orEmpty()
                            if (p.isNotEmpty() && p != packageName) return p
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val last = lastEventWindowPackage
        return if (last.isNotEmpty() && last != packageName) last else ""
    }

    /**
     * v1.2.0: 비밀번호 입력창 감지.
     *  1) 포커스된 입력 노드가 isPassword
     *  2) 화면에 보이는(visibleToUser) 노드 중 isPassword 인 입력창이 있음
     */
    private fun detectPasswordField(): Boolean {
        val roots = collectWindowRoots()
        if (roots.isEmpty()) return false
        for (root in roots) {
            try {
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.isPassword) return true
            } catch (_: Throwable) {
            }
        }
        val counter = intArrayOf(0)
        for (root in roots) {
            if (scanPasswordNode(root, 0, counter)) return true
        }
        return false
    }

    private fun scanPasswordNode(node: AccessibilityNodeInfo?, depth: Int, counter: IntArray): Boolean {
        if (node == null || depth > 30 || counter[0] >= MAX_GUARD_SCAN_NODES) return false
        counter[0]++
        try {
            if (node.isPassword && node.isVisibleToUser) return true
        } catch (_: Throwable) {
        }
        val count = try {
            node.childCount
        } catch (_: Throwable) {
            0
        }
        for (i in 0 until count) {
            if (counter[0] >= MAX_GUARD_SCAN_NODES) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (scanPasswordNode(child, depth + 1, counter)) return true
        }
        return false
    }

    /**
     * v1.2.0: 0~1000 정규화 좌표 (nx, ny)에 있는 UI 요소의 글자·설명 목록.
     * 확인 카드(고위험 동작) 판별용 — tap 좌표가 어느 버튼을 누르는지 로컬에서 확인한다.
     */
    fun targetLabelsAtNormalized(nx: Float, ny: Float): List<String> {
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return emptyList()
        val px = normToPx(nx.coerceIn(0f, 1000f), w)
        val py = normToPx(ny.coerceIn(0f, 1000f), h)
        val roots = collectWindowRoots()
        val out = ArrayList<String>()
        val counter = intArrayOf(0)
        for (root in roots) {
            collectLabelsAtPoint(root, px, py, out, 0, counter)
            if (out.size >= 24) break
        }
        return out.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(24)
    }

    private fun collectLabelsAtPoint(
        node: AccessibilityNodeInfo?,
        px: Int,
        py: Int,
        out: MutableList<String>,
        depth: Int,
        counter: IntArray
    ) {
        if (node == null || depth > 32 || counter[0] >= MAX_GUARD_SCAN_NODES || out.size >= 24) return
        counter[0]++
        try {
            if (node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.contains(px, py)) {
                    node.text?.toString()?.let { if (it.isNotBlank()) out.add(it) }
                    node.contentDescription?.toString()?.let { if (it.isNotBlank()) out.add(it) }
                }
            }
        } catch (_: Throwable) {
        }
        val count = try {
            node.childCount
        } catch (_: Throwable) {
            0
        }
        for (i in 0 until count) {
            if (counter[0] >= MAX_GUARD_SCAN_NODES || out.size >= 24) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            collectLabelsAtPoint(child, px, py, out, depth + 1, counter)
        }
    }

    /** v1.2.0: 포커스된 입력창(또는 첫 입력창)의 힌트·설명·주변 라벨. type_text 위험 판별용. */
    fun focusedInputLabels(): List<String> {
        val roots = collectWindowRoots()
        if (roots.isEmpty()) return emptyList()
        var target: AccessibilityNodeInfo? = null
        for (root in roots) {
            val focused = try {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (_: Throwable) {
                null
            }
            if (focused != null && focused.isEditable) {
                target = focused
                break
            }
            val first = findFirstEditable(root, 0)
            if (first != null) {
                target = first
                break
            }
        }
        val node = target ?: return emptyList()
        val out = ArrayList<String>()
        try {
            node.hintText?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            node.text?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            node.contentDescription?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            var p = try {
                node.parent
            } catch (_: Throwable) {
                null
            }
            var depth = 0
            while (p != null && depth < 3) {
                p.text?.toString()?.let { if (it.isNotBlank()) out.add(it) }
                p.contentDescription?.toString()?.let { if (it.isNotBlank()) out.add(it) }
                p = try {
                    p.parent
                } catch (_: Throwable) {
                    null
                }
                depth++
            }
        } catch (_: Throwable) {
        }
        return out.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
    }

    /** v1.2.0: 비밀번호 입력창/민감 앱 보호 중이면 도구 실행을 막는 공통 응답을 돌려준다. */
    private fun guardBlockedJson(): JSONObject? {
        val g = AgentState.guardStatus.value
        if (!g.blocked) return null
        val reason = if (g.passwordProtected) "guardrail_password" else "guardrail_sensitive_app"
        val msg = if (g.passwordProtected) L.guardBlockedPasswordMessage()
        else L.guardBlockedSensitiveMessage(g.sensitiveAppLabel.ifBlank { g.sensitivePackage })
        return errorJson(msg, retryable = false)
            .put("status", "blocked")
            .put("guardrail", true)
            .put("reason", reason)
            .put("hint", L.guardBlockedHint())
            .put("next_step_hint", L.guardBlockedHint())
    }

    // ---------------------------------------------------------------- 화면 크기 · 좌표 변환

    /**
     * 실제 화면 해상도(px). ScreenCapturer·MediaProjection 캡처와 같은 기준(기기 전체 화면, 상태바·내비게이션바 포함)을 쓴다.
     * ScreenMetrics.displaySize = WindowManager.maximumWindowMetrics.bounds (API 30+) / Display.getRealSize().
     */
    fun screenSize(): Pair<Int, Int> = ScreenMetrics.displaySize(this)

    /** 0~1000 정규화 좌표 → 실제 화면 픽셀 [0, size-1]. */
    private fun normToPx(normalized: Float, size: Int): Int {
        if (size <= 0) return 0
        if (size == 1) return 0
        val v = normalized.coerceIn(0f, 1000f) / 1000f
        return (v * (size - 1)).roundToInt().coerceIn(0, size - 1)
    }

    /** 실제 화면 픽셀 → 0~1000 정규화 좌표. */
    private fun pxToNorm(pixel: Float, size: Int): Int {
        if (size <= 1) return 0
        val v = (pixel / (size - 1) * 1000f).roundToInt()
        return v.coerceIn(0, 1000)
    }

    // ---------------------------------------------------------------- 전역 동작

    fun performBack(): Boolean {
        if (AgentState.guardStatus.value.blocked || GuardrailRuntime.isConfirmPending) return false
        return performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    fun performHome(): Boolean {
        if (AgentState.guardStatus.value.blocked || GuardrailRuntime.isConfirmPending) return false
        return performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    // ---------------------------------------------------------------- 커서 이동 대기

    /**
     * 화면의 상시 커서를 목표 픽셀 (x, y)까지 durationMs 동안 부드럽게 미끄러뜨리고,
     * 도착할 때까지 기다린다. (오버레이/서비스가 없으면 즉시 반환)
     */
    private suspend fun awaitCursorAt(x: Float, y: Float, durationMs: Long) {
        val svc = SkyForegroundService.instance ?: return
        withTimeoutOrNull(durationMs + 600L) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Unit> { cont ->
                    svc.moveCursorTo(x, y, durationMs) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 제스처 (정규화 좌표)

    data class GestureOutcome(val ok: Boolean, val reason: String)

    /**
     * 0~1000 정규화 좌표 (nx, ny)를 실제 화면 픽셀로 변환해 탭한다.
     * 결과 JSON에는 실제 픽셀 좌표(x, y)와 사용한 정규화 좌표(normalizedX/Y), 실패 시 원인(reason)이 담긴다.
     */
    suspend fun tapNormalized(nx: Float, ny: Float, durationMs: Long = DEFAULT_TAP_MS): JSONObject {
        guardBlockedJson()?.let { return it }
        val (w, h) = screenSize()
        val wasClamped = nx < 0f || nx > 1000f || ny < 0f || ny > 1000f
        val cx = nx.coerceIn(0f, 1000f)
        val cy = ny.coerceIn(0f, 1000f)
        val x = normToPx(cx, w)
        val y = normToPx(cy, h)
        val duration = durationMs.coerceIn(MIN_STROKE_MS, MAX_TAP_MS)
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        // 1) 커서가 현재 위치에서 목표 지점까지 미끄러져 이동(≈220ms)한 뒤
        awaitCursorAt(x.toFloat(), y.toFloat(), CURSOR_TAP_MOVE_MS)
        // 2) 클릭 순간 커서가 톡 눌리는 바운스 + 원형 리플 (커서는 그 자리에 남는다)
        SkyForegroundService.instance?.showTapPulse(x.toFloat(), y.toFloat())
        // 3) 실제 탭 제스처
        val outcome = dispatchPath(path, duration)
        if (!outcome.ok) {
            return errorJson(
                "탭 실패: ${outcome.reason}. 요청 정규화 좌표 (${cx.roundToInt()}, ${cy.roundToInt()}) → 화면 픽셀 ($x, $y, ${w}×${h}). " +
                    "get_ui_tree로 노드의 centerNorm을 확인한 뒤 tap_text 또는 tap으로 다시 시도해 주세요.",
                retryable = true
            )
                .put("reason", outcome.reason)
                .put("requestedX", cx.roundToInt())
                .put("requestedY", cy.roundToInt())
                .put("x", x)
                .put("y", y)
                .put("screenWidth", w)
                .put("screenHeight", h)
        }
        val clampedNote = if (wasClamped) " (입력 좌표가 0~1000 범위를 벗어나 0~1000으로 보정했어요)" else ""
        val r = okJson("화면 픽셀 ($x, $y)를 ${duration}ms 탭했어요. 정규화 좌표 (${cx.roundToInt()}, ${cy.roundToInt()})$clampedNote.")
        r.put("x", x)
        r.put("y", y)
        r.put("normalizedX", cx.roundToInt())
        r.put("normalizedY", cy.roundToInt())
        r.put("screenWidth", w)
        r.put("screenHeight", h)
        r.put("durationMs", duration)
        r.put("clamped", wasClamped)
        return r
    }

    /** 0~1000 정규화 좌표로 스와이프한다. */
    suspend fun swipeNormalized(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 300L
    ): JSONObject {
        guardBlockedJson()?.let { return it }
        val (w, h) = screenSize()
        val wasClamped = x1 < 0f || x1 > 1000f || y1 < 0f || y1 > 1000f ||
            x2 < 0f || x2 > 1000f || y2 < 0f || y2 > 1000f
        val nx1 = x1.coerceIn(0f, 1000f)
        val ny1 = y1.coerceIn(0f, 1000f)
        val nx2 = x2.coerceIn(0f, 1000f)
        val ny2 = y2.coerceIn(0f, 1000f)
        val sx = normToPx(nx1, w)
        val sy = normToPx(ny1, h)
        val ex = normToPx(nx2, w)
        val ey = normToPx(ny2, h)
        val duration = durationMs.coerceIn(MIN_STROKE_MS, MAX_SWIPE_MS)
        val path = Path().apply {
            moveTo(sx.toFloat(), sy.toFloat())
            lineTo(ex.toFloat(), ey.toFloat())
        }
        // 1) 커서를 스와이프 시작점까지 이동(≈150ms)
        awaitCursorAt(sx.toFloat(), sy.toFloat(), CURSOR_SWIPE_PREP_MS)
        // 2) 시작점 터치 다운 → 끝점까지 실제 스와이프 시간에 맞춰 커서가 드래그(궤적 표시)
        SkyForegroundService.instance?.showSwipeEffect(
            sx.toFloat(), sy.toFloat(), ex.toFloat(), ey.toFloat(), duration
        )
        val outcome = dispatchPath(path, duration)
        if (!outcome.ok) {
            return errorJson(
                "스와이프 실패: ${outcome.reason}. 요청 정규화 좌표 (${nx1.roundToInt()}, ${ny1.roundToInt()})→(${nx2.roundToInt()}, ${ny2.roundToInt()}) " +
                    "→ 화면 픽셀 ($sx, $sy)→($ex, $ey, ${w}×${h}). 화면 상태를 확인한 뒤 다시 시도해 주세요.",
                retryable = true
            )
                .put("reason", outcome.reason)
                .put("startX", sx).put("startY", sy)
                .put("endX", ex).put("endY", ey)
                .put("screenWidth", w).put("screenHeight", h)
        }
        val clampedNote = if (wasClamped) " (입력 좌표가 0~1000 범위를 벗어나 보정했어요)" else ""
        val r = okJson("화면 픽셀 ($sx, $sy)→($ex, $ey)를 ${duration}ms 스와이프했어요$clampedNote.")
        r.put("startX", sx).put("startY", sy)
        r.put("endX", ex).put("endY", ey)
        r.put("normalizedStartX", nx1.roundToInt()).put("normalizedStartY", ny1.roundToInt())
        r.put("normalizedEndX", nx2.roundToInt()).put("normalizedEndY", ny2.roundToInt())
        r.put("screenWidth", w).put("screenHeight", h)
        r.put("durationMs", duration)
        r.put("clamped", wasClamped)
        return r
    }

    /** 실제 픽셀 좌표를 [0, size-1]로 clamp해 탭 제스처를 보낸다. */
    private suspend fun tapPx(x: Float, y: Float, durationMs: Long): GestureOutcome {
        val (w, h) = screenSize()
        val cx = x.coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat())
        val cy = y.coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat())
        val path = Path().apply { moveTo(cx, cy) }
        return dispatchPath(path, durationMs.coerceIn(MIN_STROKE_MS, MAX_TAP_MS))
    }

    /**
     * 경로 그대로 GestureDescription을 만들어 dispatchGesture하고 onCompleted/onCancelled를 기다린다.
     * - 제스처를 Mutex로 직렬화해 AI 제스처끼리 동시 dispatch로 인한 취소를 방지한다. (사용자 터치와는 별개)
     * - v1.1.7: 하단 AI 배지·채팅 입력창은 사용자 터치를 받는 창이 됐으므로, AI 제스처 직전에
     *   setAiGesturePassThrough(true) 로 두 창에 FLAG_NOT_TOUCHABLE 을 즉시 걸어(sync) AI 가 배지를
     *   누를 수 없게 하고 터치가 100% 뒤쪽 앱 화면으로 통과하게 한다. 제스처 완료 150~200ms 뒤 복원한다.
     */
    private suspend fun dispatchPath(path: Path, durationMs: Long): GestureOutcome {
        val strokeMs = durationMs.coerceIn(MIN_STROKE_MS, MAX_STROKE_MS)
        // v1.2.0: 사용자 확인 카드 대기 중이거나 보호(비밀번호·민감 앱) 상태면 AI 제스처를 하드 차단한다.
        // (확인 카드 버튼을 AI 가 스스로 누르는 것도 여기서 막힌다 — ui_elements 제외와 이중 방어)
        if (GuardrailRuntime.isConfirmPending) {
            return GestureOutcome(
                false,
                L.t("사용자 확인 카드 대기 중이라 자동 조작을 멈췄어요", "Automated touch is paused while waiting for user confirmation")
            )
        }
        if (GuardrailRuntime.isBlocked) {
            return GestureOutcome(
                false,
                L.t("보호 중인 화면이라 자동 조작을 멈췄어요", "Automated touch is paused on a protected screen")
            )
        }
        return gestureMutex.withLock {
            SkyForegroundService.instance?.setAiGesturePassThrough(true)
            val outcome = try {
                val result = withContext(Dispatchers.Main.immediate) {
                    dispatchGestureAndAwait(path, strokeMs)
                }
                if (result.ok) {
                    // 제스처 완료 후 UI가 반영될 짧은 여유
                    delay(ACTION_SETTLE_MS)
                }
                result
            } finally {
                // 제스처 완료 뒤 잠깐(총 ACTION_SETTLE_MS + HOLD ≈ 180ms) 더 통과 상태를 유지한 뒤 복원한다.
                withContext(NonCancellable) {
                    try {
                        delay(GESTURE_PASS_THROUGH_HOLD_MS)
                    } catch (_: Throwable) {
                    }
                }
                SkyForegroundService.instance?.setAiGesturePassThrough(false)
            }
            outcome
        }
    }

    private suspend fun dispatchGestureAndAwait(path: Path, strokeMs: Long): GestureOutcome {
        val gesture = try {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, strokeMs))
                .build()
        } catch (t: Throwable) {
            Log.w(TAG, "GestureDescription build failed", t)
            return GestureOutcome(false, "제스처 생성 실패: ${t.message ?: t.javaClass.simpleName}")
        }

        val timeoutMs = strokeMs + CALLBACK_TIMEOUT_MS
        val result: GestureOutcome? = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<GestureOutcome> { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(GestureOutcome(true, "onCompleted"))
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) {
                            cont.resume(
                                GestureOutcome(
                                    false,
                                    "시스템이 제스처를 취소했어요(onCancelled). 화면이 잠겼거나 다른 제스처·시스템 동작이 진행 중일 수 있어요"
                                )
                            )
                        }
                    }
                }
                val accepted = try {
                    dispatchGesture(gesture, callback, null)
                } catch (t: Throwable) {
                    Log.w(TAG, "dispatchGesture threw", t)
                    if (cont.isActive) {
                        cont.resume(GestureOutcome(false, "dispatchGesture 예외: ${t.message ?: t.javaClass.simpleName}"))
                    }
                    false
                }
                if (!accepted && cont.isActive) {
                    cont.resume(
                        GestureOutcome(
                            false,
                            "dispatchGesture가 요청을 거부했어요(접근성 서비스가 활성 상태가 아니거나 다른 제스처 실행 중)"
                        )
                    )
                }
            }
        }
        return result ?: GestureOutcome(
            false,
            "제스처 완료 콜백 시간 초과(${timeoutMs}ms). 화면 전환이나 애니메이션 중일 수 있어요"
        )
    }

    // ---------------------------------------------------------------- tap_text

    private data class NodeMatch(
        val node: AccessibilityNodeInfo,
        val rect: Rect,
        val score: Int,
        val clickableAncestor: Boolean,
        val label: String
    )

    /**
     * text 뿐 아니라 contentDescription까지 검색해 일치/포함 노드를 찾고,
     * 1) visibleToUser인 노드 또는 클릭 가능한 부모까지 타고 올라가 ACTION_CLICK 시도
     * 2) 실패하거나 클릭 가능한 부모가 없으면 boundsInScreen 중심 좌표에 dispatchGesture(60ms) 폴백
     */
    suspend fun tapText(query: String, index: Int): JSONObject {
        guardBlockedJson()?.let { return it }
        val q = query.trim()
        if (q.isEmpty()) return errorJson("tap_text에는 text가 필요해요", retryable = false)

        val roots = collectWindowRoots()
        if (roots.isEmpty()) {
            return errorJson("활성 화면을 읽을 수 없어요. 접근성 서비스가 켜져 있는지 확인해 주세요.", retryable = true)
        }

        val (w, h) = screenSize()
        val screenRect = Rect(0, 0, w, h)
        val matches = mutableListOf<NodeMatch>()
        val counter = intArrayOf(0)

        // 1차: visibleToUser 노드만
        for (root in roots) {
            collectMatches(root, q, matches, 0, counter, screenRect, requireVisible = true)
            if (matches.size >= MAX_MATCHES) break
        }
        // 2차: 화면에 보이는 노드가 없으면 visible 필터 없이 한 번 더 (일부 앱의 접근성 플래그 오류 대비)
        if (matches.isEmpty()) {
            counter[0] = 0
            for (root in roots) {
                collectMatches(root, q, matches, 0, counter, screenRect, requireVisible = false)
                if (matches.size >= MAX_MATCHES) break
            }
        }

        if (matches.isEmpty()) {
            return errorJson(
                "화면에서 '$q' 글자/내용 설명을 찾지 못했어요. get_ui_tree로 현재 화면의 텍스트와 centerNorm을 확인한 뒤 다시 시도해 주세요.",
                retryable = true
            ).put("query", q)
        }

        val sorted = matches.sortedWith(
            compareByDescending<NodeMatch> { it.score }
                .thenByDescending { it.clickableAncestor }
                .thenBy { it.rect.width().toLong() * it.rect.height().toLong() }
                .thenBy { it.rect.top }
                .thenBy { it.rect.left }
        )
        val idx = index.coerceAtLeast(0)
        val target = sorted.getOrNull(idx) ?: sorted.first()
        val effectiveIdx = if (sorted.getOrNull(idx) != null) idx else 0
        val rect = target.rect
        val centerX = rect.exactCenterX().coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat())
        val centerY = rect.exactCenterY().coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat())

        // 커서가 목표 지점까지 미끄러져 이동한 뒤, 실제로 누르는 위치에서 바운스 + 리플을 보여 준다.
        awaitCursorAt(centerX, centerY, CURSOR_TAP_MOVE_MS)
        SkyForegroundService.instance?.showTapPulse(centerX, centerY)

        // 1) ACTION_CLICK: target 또는 클릭 가능한 부모를 타고 올라가 시도
        var method = ""
        var actionReason = ""
        val clickable = findClickableSelfOrAncestor(target.node)
        if (clickable != null) {
            val clicked = try {
                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (t: Throwable) {
                Log.w(TAG, "ACTION_CLICK threw", t)
                false
            }
            if (clicked) {
                method = "ACTION_CLICK"
            } else {
                actionReason = "클릭 가능한 노드에 ACTION_CLICK이 false를 반환"
            }
        } else {
            actionReason = "클릭 가능한 노드/부모를 찾지 못함"
        }

        // 2) 실패 시 boundsInScreen 중심 좌표에 60ms 탭 제스처 폴백
        var gestureReason = ""
        if (method.isEmpty()) {
            val outcome = tapPx(centerX, centerY, DEFAULT_TAP_MS)
            if (outcome.ok) {
                method = "GESTURE_FALLBACK"
            } else {
                gestureReason = outcome.reason
                return errorJson(
                    "'$q' 항목을 탭하지 못했어요. ACTION_CLICK 실패($actionReason), 중심 좌표 탭(${centerX.roundToInt()}, ${centerY.roundToInt()})도 실패($gestureReason). " +
                        "get_ui_tree로 노드의 centerNorm을 확인한 뒤 tap_text 또는 tap(x, y)으로 다시 시도해 주세요.",
                    retryable = true
                )
                    .put("query", q)
                    .put("matched", sorted.size)
                    .put("index", effectiveIdx)
                    .put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
                    .put("x", centerX.roundToInt())
                    .put("y", centerY.roundToInt())
                    .put("centerNorm", JSONArray().put(pxToNorm(centerX, w)).put(pxToNorm(centerY, h)))
                    .put("actionClickResult", actionReason)
                    .put("reason", gestureReason)
            }
        }

        if (method == "ACTION_CLICK") {
            delay(ACTION_SETTLE_MS)
        }

        val response = okJson("'$q' 항목을 눌렀어요 (방식: $method, ${sorted.size}개 중 ${effectiveIdx}번)")
        response.put("method", method)
        response.put("matched", sorted.size)
        response.put("index", effectiveIdx)
        response.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
        response.put("x", centerX.roundToInt())
        response.put("y", centerY.roundToInt())
        response.put("centerNorm", JSONArray().put(pxToNorm(centerX, w)).put(pxToNorm(centerY, h)))
        response.put("screenWidth", w)
        response.put("screenHeight", h)
        target.node.text?.toString()?.let { if (it.isNotBlank()) response.put("nodeText", it.take(120)) }
        target.node.contentDescription?.toString()?.let { if (it.isNotBlank()) response.put("nodeDesc", it.take(120)) }
        if (actionReason.isNotEmpty()) response.put("actionClickNote", actionReason)
        if (gestureReason.isNotEmpty()) response.put("gestureNote", gestureReason)

        // 모델이 다른 후보를 고르거나 좌표를 보정할 수 있게 상위 후보 몇 개를 돌려준다.
        val candidates = JSONArray()
        val maxCandidates = minOf(sorted.size, 5)
        for (i in 0 until maxCandidates) {
            val m = sorted[i]
            val o = JSONObject()
            o.put("index", i)
            if (m.label.isNotBlank()) o.put("label", m.label.take(80))
            o.put("score", m.score)
            o.put("clickable", m.clickableAncestor)
            o.put("bounds", JSONArray().put(m.rect.left).put(m.rect.top).put(m.rect.right).put(m.rect.bottom))
            o.put(
                "centerNorm",
                JSONArray().put(pxToNorm(m.rect.exactCenterX(), w)).put(pxToNorm(m.rect.exactCenterY(), h))
            )
            candidates.put(o)
        }
        response.put("candidates", candidates)
        return response
    }

    private fun collectWindowRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            // v1.1.7: 채팅 입력창이 포커스를 받으면 rootInActiveWindow 가 우리 오버레이 창을 가리킬 수 있으므로
            // 우리 앱의 플로팅 오버레이(배지·채팅 입력창) 루트는 ui_elements / ui_tree / tap_text 대상에서 뺀다.
            val active = rootInActiveWindow
            if (active != null && !isOwnOverlayWindowRoot(active)) {
                roots.add(active)
            }
        } catch (_: Throwable) {
        }
        try {
            val wins = windows
            if (wins != null) {
                for (win in wins) {
                    val root = try {
                        win.root
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    // 우리 앱의 플로팅 오버레이 창(시스템 창)은 UI 트리·탭 검색 대상에서 제외한다.
                    val isOwnOverlay = try {
                        win.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                            root.packageName?.toString() == packageName
                    } catch (_: Throwable) {
                        false
                    }
                    if (isOwnOverlay || isOwnOverlayWindowRoot(root)) continue
                    if (roots.none { it == root }) roots.add(root)
                }
            }
        } catch (_: Throwable) {
        }
        return roots
    }

    /** v1.1.7: 이 노드가 우리 앱(com.skyagent.app)의 플로팅 오버레이 창(배지·채팅 입력창 등)의 루트인지. */
    private fun isOwnOverlayWindowRoot(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        return try {
            if (root.packageName?.toString() != packageName) return false
            val wins = windows ?: return false
            wins.any { w ->
                try {
                    w.type != AccessibilityWindowInfo.TYPE_APPLICATION && w.root == root
                } catch (_: Throwable) {
                    false
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun matchScore(node: AccessibilityNodeInfo, query: String): Int {
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        fun scoreOf(s: String): Int = when {
            s.isEmpty() -> 0
            s.equals(query, ignoreCase = true) -> 100
            s.startsWith(query, ignoreCase = true) -> 80
            s.contains(query, ignoreCase = true) -> 60
            else -> 0
        }
        return maxOf(scoreOf(text), scoreOf(desc))
    }

    private fun collectMatches(
        node: AccessibilityNodeInfo?,
        query: String,
        out: MutableList<NodeMatch>,
        depth: Int,
        counter: IntArray,
        screenRect: Rect,
        requireVisible: Boolean
    ) {
        if (node == null || depth > 40 || out.size >= MAX_MATCHES || counter[0] >= MAX_SCAN_NODES) return
        counter[0]++

        val visible = try {
            node.isVisibleToUser
        } catch (_: Throwable) {
            true
        }
        if (!requireVisible || visible) {
            val score = matchScore(node, query)
            if (score > 0) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val onScreen = rect.width() > 0 && rect.height() > 0 && Rect.intersects(rect, screenRect)
                if (onScreen) {
                    val label = node.text?.toString()?.trim().orEmpty().ifEmpty {
                        node.contentDescription?.toString()?.trim().orEmpty()
                    }
                    out.add(
                        NodeMatch(
                            node = node,
                            rect = rect,
                            score = score,
                            clickableAncestor = findClickableSelfOrAncestor(node) != null,
                            label = label
                        )
                    )
                }
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= MAX_MATCHES || counter[0] >= MAX_SCAN_NODES) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            collectMatches(child, query, out, depth + 1, counter, screenRect, requireVisible)
        }
    }

    /** 자신 또는 부모(최대 8단계) 중 clickable && enabled && visibleToUser 노드를 찾는다. */
    private fun findClickableSelfOrAncestor(node: AccessibilityNodeInfo?, maxDepth: Int = 8): AccessibilityNodeInfo? {
        var current = node
        var depth = 0
        while (current != null && depth <= maxDepth) {
            val clickable = try {
                current.isClickable && current.isEnabled && current.isVisibleToUser
            } catch (_: Throwable) {
                false
            }
            if (clickable) return current
            current = try {
                current.parent
            } catch (_: Throwable) {
                null
            }
            depth++
        }
        return null
    }

    // ---------------------------------------------------------------- input_text

    /**
     * 현재 포커스된 입력창의 글자를 text로 덮어쓴다.
     * v1.0.5: submit=true 면 입력 후 검색/엔터(IME 검색·이동 액션, 불가 시 화면의 '검색/검색 버튼' 클릭)를 누른다.
     */
    suspend fun inputText(text: String, submit: Boolean = false): JSONObject {
        guardBlockedJson()?.let { return it }
        val roots = collectWindowRoots()
        if (roots.isEmpty()) return errorJson("활성 화면을 읽을 수 없어요", retryable = true)
        var editable: AccessibilityNodeInfo? = null
        for (root in roots) {
            val focused = try {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (_: Throwable) {
                null
            }
            if (focused != null && focused.isEditable) {
                editable = focused
                break
            }
            val first = findFirstEditable(root, 0)
            if (first != null) {
                editable = first
                break
            }
        }
        val target = editable ?: return errorJson(
            "입력창을 찾지 못했어요. 먼저 입력창을 tap_text 또는 tap으로 눌러 포커스를 주세요",
            retryable = true
        )

        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        val ok = try {
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (t: Throwable) {
            Log.w(TAG, "ACTION_SET_TEXT failed", t)
            false
        }
        if (!ok) {
            return errorJson("입력창에 글자를 넣지 못했어요. 입력창을 먼저 tap으로 눌러 포커스를 준 뒤 다시 시도해 주세요", retryable = true)
        }
        val response = okJson("입력창에 글자를 넣었어요").put("text", text)
        if (submit) {
            // 입력이 반영된 뒤 검색/엔터를 누른다.
            delay(180L)
            val method = submitInput(target)
            if (method.isNotEmpty()) {
                response.put("submitted", true)
                response.put("submit_method", method)
                response.put("message", "입력창에 글자를 넣고 검색/엔터를 눌렀어요 (${method})")
            } else {
                response.put("submitted", false)
                response.put(
                    "hint",
                    "글자는 넣었지만 검색/엔터 버튼을 자동으로 누르지 못했어요. get_ui_tree로 '검색' 버튼을 찾아 tap_text('검색') 또는 tap으로 직접 누르세요."
                )
            }
        }
        return response
    }

    /**
     * 입력 후 검색/엔터를 실행한다.
     *  1) API 30+: AccessibilityNodeInfo.ACTION_IME_ENTER (imeOptions=actionSearch/Go/Done 처리)
     *  2) 불가하면 화면에서 클릭 가능한 '검색/Search/확인/Go' 버튼을 찾아 ACTION_CLICK
     */
    private suspend fun submitInput(target: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // AccessibilityAction.ACTION_IME_ENTER (API 30+) — imeOptions=actionSearch/Go/Done 입력창에 엔터/검색을 보낸다.
            val imeEnterActionId = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            val ok = try {
                target.performAction(imeEnterActionId)
            } catch (_: Throwable) {
                false
            }
            if (ok) return "ACTION_IME_ENTER"
            val focused = try {
                rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (_: Throwable) {
                null
            }
            if (focused != null) {
                val ok2 = try {
                    focused.performAction(imeEnterActionId)
                } catch (_: Throwable) {
                    false
                }
                if (ok2) return "ACTION_IME_ENTER"
            }
        }
        // 폴백: 화면에서 클릭 가능한 검색/확인 버튼을 찾아 클릭 (입력창 자체는 제외)
        val labels = listOf("검색", "search", "확인", "enter", "go", "이동", "완료")
        for (root in collectWindowRoots()) {
            val hit = findClickableByLabels(root, labels, 0) ?: continue
            val rawLabel = hit.text?.toString() ?: hit.contentDescription?.toString() ?: "버튼"
            val label = rawLabel.trim().ifBlank { "버튼" }
            val clicked = try {
                hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) {
                false
            }
            if (clicked) return "검색 버튼 클릭: $label"
        }
        return ""
    }

    /** 화면 트리에서 클릭 가능하고 편집 가능하지 않은(입력창이 아닌) 노드 중 라벨이 일치하는 첫 노드를 찾는다. */
    private fun findClickableByLabels(node: AccessibilityNodeInfo?, labels: List<String>, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        try {
            val editable = node.isEditable
            val clickable = node.isClickable && node.isEnabled && !editable
            if (clickable) {
                val text = node.text?.toString()?.trim().orEmpty().lowercase()
                val desc = node.contentDescription?.toString()?.trim().orEmpty().lowercase()
                if (labels.any { text == it || desc == it || text.contains(it) || desc.contains(it) }) {
                    return node
                }
            }
        } catch (_: Throwable) {
        }
        val count = try {
            node.childCount
        } catch (_: Throwable) {
            0
        }
        for (i in 0 until count) {
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            val found = findClickableByLabels(child, labels, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /**
     * 현재 포그라운드 앱의 (패키지명, 앱 이름)을 돌려준다. (toolResponse의 foreground_app/foreground_package 용)
     * 알 수 없거나 우리 앱이면 null.
     */
    fun foregroundAppInfo(): Pair<String, String>? {
        return try {
            var pkg = rootInActiveWindow?.packageName?.toString().orEmpty()
            if (pkg.isEmpty() || pkg == packageName) {
                val wins = windows
                if (wins != null) {
                    for (w in wins) {
                        try {
                            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive) {
                                val p = w.root?.packageName?.toString().orEmpty()
                                if (p.isNotEmpty() && p != packageName) {
                                    pkg = p
                                    break
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            if (pkg.isEmpty() || pkg == packageName) return null
            val label = try {
                val pm = packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Throwable) {
                pkg
            }
            pkg to label
        } catch (_: Throwable) {
            null
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (node.isEditable && node.isVisibleToUser) return node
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

    // ---------------------------------------------------------------- get_screen_elements (v1.0.6)

    /**
     * v1.0.6: 현재 화면에서 누를 수 있는 버튼·입력창·항목을 최대 [maxElements] 개까지 뽑아
     * 각 요소의 정확한 0~1000 정규화 중심 좌표(center / centerNorm [x, y])를 돌려준다.
     *  - 1차 패스: 편집 가능(input) 또는 자체 클릭 가능(button) 노드 중 글자·설명이 있는 것
     *  - 1차 결과가 8개 미만이면 2차 패스: 클릭 가능한 부모 안의 글자 노드나 일반 텍스트까지 포함
     *  - 같은 중심(3px 이내)의 중복은 하나만 남긴다.
     * 모델은 이 center [x, y]를 tap(x, y)에 그대로 넣어 눈대중 없이 정확히 누를 수 있다.
     */
    fun uiElementsArray(maxElements: Int = 28): JSONArray {
        val elements = JSONArray()
        // v1.2.0: 보호(비밀번호 입력창·민감 앱) 상태에서는 UI 요소를 모델·후속 응답에 노출하지 않는다.
        if (AgentState.guardStatus.value.blocked) return elements
        val roots = collectWindowRoots()
        if (roots.isEmpty()) return elements
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return elements
        val limit = maxElements.coerceIn(5, 40)
        val counter = intArrayOf(0)
        val centers = ArrayList<Pair<Int, Int>>()
        for (root in roots) {
            collectElements(root, elements, counter, limit, 0, w, h, centers, mode = 0)
            if (elements.length() >= limit) break
        }
        // 조작 가능한 요소가 적으면(예: 웹뷰·게임 등) 글자 있는 요소까지 채워 넣는다.
        if (elements.length() < minOf(8, limit)) {
            counter[0] = 0
            for (root in roots) {
                collectElements(root, elements, counter, limit, 0, w, h, centers, mode = 1)
                if (elements.length() >= limit) break
            }
        }
        return elements
    }

    /** get_screen_elements 도구 응답. */
    fun dumpUiElements(maxElements: Int = 24): JSONObject {
        guardBlockedJson()?.let { return it }
        val roots = collectWindowRoots()
        if (roots.isEmpty()) {
            return errorJson("활성 화면을 읽을 수 없어요. 접근성 서비스가 켜져 있는지 확인해 주세요.", retryable = true)
        }
        val (w, h) = screenSize()
        val elements = uiElementsArray(maxElements)
        if (elements.length() == 0) {
            return errorJson("화면에서 조작 가능한 UI 요소를 찾지 못했어요. get_ui_tree로 화면을 확인해 주세요.", retryable = true)
        }
        val activePkg = try {
            rootInActiveWindow?.packageName?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
        val (capW, capH) = try {
            SkyForegroundService.instance?.currentCaptureSize() ?: (w to h)
        } catch (_: Throwable) {
            w to h
        }
        val response = okJson(
            "화면의 주요 조작 가능 UI 요소 ${elements.length()}개를 찾았어요. 각 요소의 center [x, y]는 0~1000 정규화 좌표라 tap(x, y)에 그대로 넣으면 정확히 그 요소를 누릅니다. w·h는 그 요소 바운딩 박스의 0~1000 정규화 너비·높이이고, rect [left, top, right, bottom]도 0~1000 정규화 좌표입니다. highlight_screen으로 표시할 때는 center [x, y]와 w·h를 그대로 width·height에 넣으면 요소에 딱 맞게 그려집니다. 글자가 있는 요소는 tap_text(text)도 사용할 수 있어요."
        )
        response.put("package", activePkg)
        response.put("screenWidth", w)
        response.put("screenHeight", h)
        response.put("captureWidth", capW)
        response.put("captureHeight", capH)
        response.put("coordinateSystem", "normalized_0_1000")
        response.put("count", elements.length())
        response.put("ui_elements", elements)
        return response
    }

    private fun collectElements(
        node: AccessibilityNodeInfo?,
        out: JSONArray,
        counter: IntArray,
        maxElements: Int,
        depth: Int,
        screenW: Int,
        screenH: Int,
        centers: MutableList<Pair<Int, Int>>,
        mode: Int
    ) {
        if (node == null || depth > 40 || out.length() >= maxElements || counter[0] >= MAX_ELEMENT_SCAN_NODES) return
        counter[0]++

        val visible = try {
            node.isVisibleToUser
        } catch (_: Throwable) {
            true
        }
        if (visible) {
            val text = try {
                node.text?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val desc = try {
                node.contentDescription?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val editable = try {
                node.isEditable
            } catch (_: Throwable) {
                false
            }
            val clickableSelf = try {
                node.isClickable && node.isEnabled
            } catch (_: Throwable) {
                false
            }
            val hasLabel = text.isNotEmpty() || desc.isNotEmpty()
            val clickableAncestor = if (clickableSelf) true else {
                try {
                    findClickableSelfOrAncestor(node, 3) != null
                } catch (_: Throwable) {
                    false
                }
            }
            val interesting = when (mode) {
                0 -> (editable || clickableSelf) && (hasLabel || editable)
                else -> editable || clickableSelf || (clickableAncestor && hasLabel) || hasLabel
            }
            if (interesting && (hasLabel || editable)) {
                val rect = Rect()
                try {
                    node.getBoundsInScreen(rect)
                } catch (_: Throwable) {
                }
                val onScreen = rect.width() > 0 && rect.height() > 0 &&
                    rect.right > 0 && rect.bottom > 0 && rect.left < screenW && rect.top < screenH
                if (onScreen) {
                    val cx = rect.exactCenterX().coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
                    val cy = rect.exactCenterY().coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
                    val px = cx.roundToInt()
                    val py = cy.roundToInt()
                    var dup = false
                    for (c in centers) {
                        if (kotlin.math.abs(c.first - px) <= 3 && kotlin.math.abs(c.second - py) <= 3) {
                            dup = true
                            break
                        }
                    }
                    if (!dup) {
                        centers.add(px to py)
                        val nx = pxToNorm(cx, screenW)
                        val ny = pxToNorm(cy, screenH)
                        val o = JSONObject()
                        o.put("i", out.length())
                        if (text.isNotEmpty()) o.put("text", text.take(80))
                        if (desc.isNotEmpty() && desc != text) o.put("desc", desc.take(80))
                        o.put(
                            "type",
                            when {
                                editable -> "input"
                                clickableSelf || clickableAncestor -> "button"
                                else -> "text"
                            }
                        )
                        o.put("clickable", clickableSelf || clickableAncestor)
                        if (editable) o.put("editable", true)
                        o.put("center", JSONArray().put(nx).put(ny))
                        o.put("centerNorm", JSONArray().put(nx).put(ny))
                        // v1.0.10: 0~1000 정규화 바운딩 박스 크기(w·h)와 rect [l, t, r, b].
                        // 모델이 highlight_screen의 width·height에 그대로 넣어 대상 크기에 딱 맞게 표시할 수 있다.
                        // (x축은 화면 가로, y축은 화면 세로 기준으로 각각 정규화한다.)
                        val lNorm = pxToNorm(rect.left.toFloat(), screenW)
                        val tNorm = pxToNorm(rect.top.toFloat(), screenH)
                        val rNorm = pxToNorm(rect.right.toFloat(), screenW)
                        val bNorm = pxToNorm(rect.bottom.toFloat(), screenH)
                        val wNorm = ((rect.width().toFloat() / screenW.coerceAtLeast(1)) * 1000f).roundToInt().coerceIn(1, 1000)
                        val hNorm = ((rect.height().toFloat() / screenH.coerceAtLeast(1)) * 1000f).roundToInt().coerceIn(1, 1000)
                        o.put("w", wNorm)
                        o.put("h", hNorm)
                        o.put("rect", JSONArray().put(lNorm).put(tNorm).put(rNorm).put(bNorm))
                        o.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
                        out.put(o)
                    }
                }
            }
        }

        val count = try {
            node.childCount
        } catch (_: Throwable) {
            0
        }
        for (i in 0 until count) {
            if (out.length() >= maxElements || counter[0] >= MAX_ELEMENT_SCAN_NODES) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            collectElements(child, out, counter, maxElements, depth + 1, screenW, screenH, centers, mode)
        }
    }

    // ---------------------------------------------------------------- get_ui_tree

    fun getUiTree(maxNodes: Int): JSONObject {
        guardBlockedJson()?.let { return it }
        val roots = collectWindowRoots()
        if (roots.isEmpty()) return errorJson("활성 화면을 읽을 수 없어요", retryable = true)
        val (w, h) = screenSize()
        val limit = maxNodes.coerceIn(5, 200)
        val nodes = JSONArray()
        val counter = intArrayOf(0)

        for (root in roots) {
            collectTree(root, nodes, counter, limit, 0, w, h, onlyVisible = true)
            if (counter[0] >= limit) break
        }
        if (nodes.length() == 0) {
            counter[0] = 0
            for (root in roots) {
                collectTree(root, nodes, counter, limit, 0, w, h, onlyVisible = false)
                if (counter[0] >= limit) break
            }
        }
        if (nodes.length() == 0) return errorJson("화면에서 읽을 수 있는 UI 노드를 찾지 못했어요", retryable = true)

        val activePkg = try {
            rootInActiveWindow?.packageName?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
        val response = okJson("UI 트리를 읽었어요. centerNorm [x, y]은 현재 화면 전체 기준 0~1000 정규화 좌표로 tap(x, y)에 그대로 넣을 수 있어요.")
        response.put("package", activePkg)
        response.put("screenWidth", w)
        response.put("screenHeight", h)
        val (capW, capH) = try {
            SkyForegroundService.instance?.currentCaptureSize() ?: (w to h)
        } catch (_: Throwable) {
            w to h
        }
        response.put("captureWidth", capW)
        response.put("captureHeight", capH)
        response.put("nodeCount", nodes.length())
        response.put("coordinateSystem", "normalized_0_1000")
        response.put("nodes", nodes)
        return response
    }

    private fun collectTree(
        node: AccessibilityNodeInfo?,
        out: JSONArray,
        counter: IntArray,
        maxNodes: Int,
        depth: Int,
        screenW: Int,
        screenH: Int,
        onlyVisible: Boolean
    ) {
        if (node == null || counter[0] >= maxNodes || depth > 30) return
        val visible = try {
            node.isVisibleToUser
        } catch (_: Throwable) {
            true
        }
        if (!onlyVisible || visible) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast('/') ?: ""
            val className = node.className?.toString()?.substringAfterLast('.') ?: ""

            val interesting = text.isNotEmpty() || desc.isNotEmpty() ||
                node.isClickable || node.isEditable || node.isScrollable
            if (interesting) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    val o = JSONObject()
                    o.put("index", counter[0])
                    if (text.isNotEmpty()) o.put("text", text.take(120))
                    if (desc.isNotEmpty() && desc != text) o.put("desc", desc.take(120))
                    if (viewId.isNotEmpty()) o.put("id", viewId)
                    if (className.isNotEmpty()) o.put("class", className)
                    o.put("clickable", node.isClickable)
                    if (node.isEditable) o.put("editable", true)
                    if (node.isScrollable) o.put("scrollable", true)
                    o.put("visible", visible)
                    o.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
                    o.put("center", JSONArray().put(rect.centerX()).put(rect.centerY()))
                    o.put(
                        "centerNorm",
                        JSONArray()
                            .put(pxToNorm(rect.exactCenterX(), screenW))
                            .put(pxToNorm(rect.exactCenterY(), screenH))
                    )
                    out.put(o)
                    counter[0]++
                }
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (counter[0] >= maxNodes) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            collectTree(child, out, counter, maxNodes, depth + 1, screenW, screenH, onlyVisible)
        }
    }

    // ---------------------------------------------------------------- open_app

    fun openApp(appName: String, packageName: String): JSONObject {
        // v1.2.0: 보호 중인 화면(비밀번호 입력창·민감 앱)에서는 다른 앱 열기도 자동 조작으로 막는다.
        guardBlockedJson()?.let { return it }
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

        val pkg = resolved ?: return errorJson(
            "'${appName.ifBlank { packageName }}' 앱을 찾지 못했어요. 앱 이름을 정확히 말하거나 get_ui_tree로 화면을 확인해 주세요",
            retryable = false
        )
        // v1.2.0: 민감 앱(금융·인증·결제) 보호가 켜져 있으면 보호 대상 앱을 여는 것도 막는다.
        if (GuardrailPolicy.guardrailsEnabled(this) &&
            GuardrailPolicy.sensitiveAppGuardEnabled(this) &&
            GuardrailPolicy.isSensitivePackage(pkg, this)
        ) {
            val label = GuardrailPolicy.sensitiveLabel(this, pkg)
            return errorJson(L.guardBlockedSensitiveMessage(label), retryable = false)
                .put("status", "blocked")
                .put("guardrail", true)
                .put("reason", "guardrail_sensitive_app")
                .put("hint", L.guardBlockedHint())
                .put("next_step_hint", L.guardBlockedHint())
        }
        val launch = pm.getLaunchIntentForPackage(pkg)
            ?: return errorJson("'$label' 앱의 실행 화면을 찾지 못했어요", retryable = false)
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            startActivity(launch)
            okJson("'$label' 앱을 열었어요")
                .put("package", pkg)
                .put("app", label)
        } catch (t: Throwable) {
            errorJson("앱 실행 실패: ${t.message ?: "알 수 없는 오류"}", retryable = true)
        }
    }

    companion object {
        private const val TAG = "SkyAccessibility"
        private const val MAX_SCAN_NODES = 600
        private const val MAX_MATCHES = 60
        private const val MAX_ELEMENT_SCAN_NODES = 900

        /** v1.2.0: 안전 가드레일 판정 — 노드 스캔 한도 · 재확인 주기 · 이벤트 판정 최소 간격(ms) */
        private const val MAX_GUARD_SCAN_NODES = 500
        private const val GUARD_RECHECK_MS = 600L
        private const val GUARD_EVAL_MIN_INTERVAL_MS = 300L
        private const val GUARD_POLL_MS = 1500L

        // 탭 스트로크는 짧게(기본 50ms) 유지해 합성 제스처가 화면 입력을 점유하는 시간을 최소화한다.
        const val DEFAULT_TAP_MS = 50L
        private const val CURSOR_TAP_MOVE_MS = 220L
        private const val CURSOR_SWIPE_PREP_MS = 150L
        private const val MIN_STROKE_MS = 20L
        private const val MAX_TAP_MS = 200L
        private const val MAX_SWIPE_MS = 4000L
        private const val MAX_STROKE_MS = 10_000L
        private const val CALLBACK_TIMEOUT_MS = 1500L
        private const val ACTION_SETTLE_MS = 100L
        /** v1.1.7: AI 제스처 완료 뒤 터치 통과 상태 유지 시간 (100ms + 80ms = 180ms 뒤 복원) */
        private const val GESTURE_PASS_THROUGH_HOLD_MS = 80L

        @Volatile
        var instance: SkyAccessibilityService? = null
            private set

        fun okJson(message: String): JSONObject = JSONObject()
            .put("status", "ok")
            .put("retryable", false)
            .put("message", message)

        fun errorJson(message: String, retryable: Boolean = false): JSONObject = JSONObject()
            .put("status", "error")
            .put("retryable", retryable)
            .put("message", message)
    }
}
