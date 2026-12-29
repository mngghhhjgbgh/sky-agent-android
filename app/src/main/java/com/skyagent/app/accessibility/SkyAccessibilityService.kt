package com.skyagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.skyagent.app.AgentState
import com.skyagent.app.capture.CoordinateSpace
import com.skyagent.app.capture.GestureSafeArea
import com.skyagent.app.capture.ScreenMetrics
import com.skyagent.app.capture.WindowCapturePolicy
import com.skyagent.app.drawing.DrawingEngine
import com.skyagent.app.drawing.DrawingModePolicy
import com.skyagent.app.drawing.InkStyle
import com.skyagent.app.overlay.InkStrokeSpec
import com.skyagent.app.service.SkyForegroundService
import com.skyagent.app.tools.ActionScopeGuard
import com.skyagent.app.tools.ScreenSettlePolicy
import com.skyagent.app.tools.SendVerificationPolicy
import com.skyagent.app.tools.SomElementMap
import com.skyagent.app.tools.SomStatePolicy
import com.skyagent.app.tools.TapDiagnosticLog
import com.skyagent.app.tools.TapSnapshotGuard
import com.skyagent.app.tools.TapTargetSnap
import com.skyagent.app.tools.ToolStatus
import com.skyagent.app.tools.UiDuplicateDisambiguator
import kotlinx.coroutines.CancellationException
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
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.hypot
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
 *  - v1.2.4: swipe·scroll 좌표는 항상 시스템 제스처 안전 영역(GestureSafeArea) 안으로 제한한다.
 *    (하단 홈/최근앱 제스처 바, 좌우 뒤로가기 가장자리, 상단 상태바·컷아웃 영역을 건드리지 않는다.)
 *    tap 좌표와 draw_path·draw_shape 자유 그리기 좌표는 이 보정을 적용하지 않는다.
 */
class SkyAccessibilityService : AccessibilityService() {

    private val gestureMutex = Mutex()

    /** v1.2.8 (code 46): 화면 안정화 판정용 — 마지막 접근성 UI 이벤트 시각(uptimeMillis). */
    private val lastUiEventMs = AtomicLong(0L)

    /** v1.2.10 (code 73): 단조 증가 UI 이벤트 세대 — 스냅샷 캐시 재사용의 엄격한 무효화 비교용(Gemini Round 2 P0). */
    private val uiEventGen = AtomicLong(0L)

    /**
     * v1.2.9-test (code 66): 사후 검증용 경량 이벤트 링버퍼(최근 32건).
     *  - 토스트(TYPE_NOTIFICATION_STATE_CHANGED)·시스템 오류 이벤트·스크롤/윈도우 전이를 잡아
     *    "실행 직후 오류가 떴는지"를 결정론적으로기 위해 onAccessibilityEvent 에서 최소 비용으로 기록한다.
     *  - 여기서 트리 순회·노드 읽기 같은 무거운 작업은 절대 하지 않는다.
     */
    data class UiEventRecord(
        val type: Int,
        val className: String,
        val text: String,
        val pkg: String,
        val atMs: Long
    )

    private val uiEventRing = ArrayDeque<UiEventRecord>()
    private val uiEventRingLock = Any()

    /** v1.2.9-test (code 66): [sinceUptime] 이후에 기록된 최근 접근성 이벤트(최대 32건). */
    fun recentUiEvents(sinceUptime: Long): List<UiEventRecord> = synchronized(uiEventRingLock) {
        val out = ArrayList<UiEventRecord>()
        for (e in uiEventRing) {
            if (e.atMs >= sinceUptime) out.add(e)
        }
        out
    }

    /** v1.2.8-test (code 59) #6: 이벤트 푸시 대기자(awaitUiEventAfter) — onAccessibilityEvent 가 즉시 깨운다. */
    private val uiEventLock = Any()
    private val uiEventWaiters = ArrayList<kotlinx.coroutines.CompletableDeferred<Long>>()

    /** v1.2.8-test (code 59) #5: 패스스루 해제를 gestureMutex 밖 비동기 타이머로 돌리기 위한 세대 카운터. */
    private val passThroughGen = AtomicLong(0L)
    private val gestureMainHandler = Handler(Looper.getMainLooper())

    /** v1.2.8 (code 46): 최신 ui_elements 의 Set-of-Mark 번호표(tap_id) 매핑. */
    private val somMap = SomElementMap()

    /**
     * v1.2.7-test (code 51): 의도-범위 가드 — 대상 요소가 사용자가 요청하지 않은 부작용 버튼이거나
     * 관찰 전용 요청의 탭이면 제스처·ACTION_CLICK 전에 차단 JSON을 돌려준다. 통과면 null.
     */
    private fun scopeBlockJson(
        profile: ActionScopeGuard.Profile?,
        label: String,
        desc: String,
        resId: String,
        iconHint: String = "",
        zone: String = "",
        rowContext: String = ""
    ): JSONObject? {
        if (profile == null || profile.empty) return null
        val hint = iconHint.ifBlank { UiReadPolicy.iconHint(resId) }
        val block = try {
            ActionScopeGuard.evaluateTargetTap(
                profile,
                ActionScopeGuard.Target(
                    label = label, desc = desc, resId = resId, iconHint = hint,
                    // v1.2.7-test (code 52): zone·row_context 는 대상 설명에만 쓰고 부작용 분류에는 쓰지 않는다.
                    zone = zone, rowContext = rowContext
                )
            )
        } catch (_: Throwable) {
            null
        } ?: return null
        Log.i(
            TAP_TAG,
            "scope blocked: ${block.reasonCode} target='${label.take(40)}' res=$resId hint=$hint category=${block.category} zone=$zone"
        )
        val out = errorJson(block.message, retryable = false)
            .put("reason", block.reasonCode.lowercase())
            .put("reason_code", block.reasonCode)
            .put("scope_blocked", true)
            .put("blocked", true)
            .put("stop_turn", block.stopTurn)
            .put("next_action", block.nextAction)
            .put("blocked_target", block.blockedTarget.ifBlank { label }.take(60))
            .put("blocked_res_id", resId.take(60))
            .put("category", block.category)
            .put("executed_now", false)
            .put("completed_action", false)
            .put("not_done_yet", true)
            .put("next_step_hint", block.nextStepHint)
        if (zone.isNotBlank()) out.put("blocked_zone", zone)
        if (rowContext.isNotBlank()) out.put("blocked_row_context", rowContext.take(60))
        return out
    }

    /** v1.2.7-test (code 50): tap(x,y) 스냅샷 대조 가드용 — 마지막 uiElementsArray 가 모델에게 준 요소 목록. */
    private class TapSnapshot(
        val elements: List<TapSnapshotGuard.El>,
        val pkg: String,
        val imeTop: Int,
        val limit: Int
    )

    @Volatile
    private var lastTapSnapshot: TapSnapshot? = null

    /**
     * v1.2.6 (code 47): 마지막 input_text(submit=false) 초안 — tap/tap_id/tap_text 로 전송 버튼을
     * 눌렀을 때 3중 전송 검증을 자동으로 실행하기 위한 기록.
     */
    private class DraftState(
        val text: String,
        val node: AccessibilityNodeInfo,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val atUptimeMs: Long
    )

    private val lastDraft = AtomicReference<DraftState?>(null)

    /** tap 전송 검증을 위한 전송 전 스냅샷. */
    private class SendPreState(
        val draft: DraftState,
        val beforeTexts: List<String>,
        val beforeButtons: List<Boolean>
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        somMap.clear()
        AgentState.accessibilityConnected.value = true
        Log.i(TAG, "Accessibility service connected")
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

    /** v1.2.8-test (code 62): 앱 전환 잉크 자동 정리용 — 마지막으로 본 (비시스템) 포그라운드 패키지. */
    @Volatile
    private var lastInkForegroundPackage: String? = null

    /** SystemUI·IME·자기 자신 창 전환은 앱 전환으로 치지 않는다. */
    private fun isInkClearIgnoredPackage(pkg: String): Boolean {
        if (pkg == packageName) return true
        if (pkg == "com.android.systemui") return true
        return try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.any { it.packageName == pkg } == true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // v1.2.8 (code 46): 화면 안정화(ScreenSettlePolicy.isSettledByEvents) 판정용으로 마지막 UI 이벤트
        //  시각만 가볍게 기록한다. 여기서 트리 순회·노드 읽기 같은 무거운 작업은 절대 하지 않는다.
        val now = SystemClock.uptimeMillis()
        lastUiEventMs.set(now)
        uiEventGen.incrementAndGet()
        // v1.2.9-test (code 66): 사후 검증용 경량 이벤트 링버퍼(토스트·오류·윈도우/콘텐츠 전이).
        try {
            val type = event?.eventType ?: 0
            if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                type == AccessibilityEvent.TYPE_VIEW_SCROLLED
            ) {
                val text = event?.text?.joinToString(" ") { it?.toString().orEmpty() }?.trim().orEmpty().take(120)
                val cls = event?.className?.toString().orEmpty().take(80)
                val pkg = event?.packageName?.toString().orEmpty().take(60)
                if (text.isNotEmpty() || type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                    synchronized(uiEventRingLock) {
                        uiEventRing.addLast(UiEventRecord(type, cls, text, pkg, now))
                        while (uiEventRing.size > MAX_UI_EVENT_RING) uiEventRing.removeFirst()
                    }
                }
            }
        } catch (_: Throwable) {
        }
        // v1.2.8-test (code 62): 다른 앱(특히 은행·인증 앱)으로 넘어가면 화면 위 잉크를 즉시 정리한다.
        //  (남아 있으면 setFilterTouchesWhenObscured 등으로 터치가 막힐 수 있어 오버레이 창까지 1×1 로 접는다)
        try {
            if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val pkg = event.packageName?.toString().orEmpty()
                if (pkg.isNotEmpty() && !isInkClearIgnoredPackage(pkg)) {
                    val prev = lastInkForegroundPackage
                    lastInkForegroundPackage = pkg
                    if (prev != null && prev != pkg) {
                        SkyForegroundService.instance?.clearInkOnAppSwitch()
                    }
                }
            }
        } catch (_: Throwable) {
        }
        // v1.2.8-test (code 59) #6: 40ms 폴링 대신 이벤트가 오면 즉시 대기자를 깨운다(푸시).
        try {
            synchronized(uiEventLock) {
                if (uiEventWaiters.isNotEmpty()) {
                    val list = uiEventWaiters.toList()
                    uiEventWaiters.clear()
                    for (d in list) {
                        if (d.isActive) d.complete(now)
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.8 (code 46): 마지막 UI 이벤트 시각(uptimeMillis). 이벤트가 없었으면 0. */
    fun lastUiEventAt(): Long = lastUiEventMs.get()

    /** v1.2.10 (code 73): UI 이벤트 세대(단조 증가). 스캔 전/후 값이 같을 때만 스냅샷을 캐시로 인정한다. */
    fun uiEventGen(): Long = uiEventGen.get()

    /**
     * v1.2.8-test (code 59) #6: [baselineUptime] 이후의 다음 접근성 UI 이벤트를 기다린다.
     * 이미 이벤트가 있었으면 그 시각을 즉시 돌려주고, [timeoutMs] 안에 없으면 0.
     */
    suspend fun awaitUiEventAfter(baselineUptime: Long, timeoutMs: Long): Long {
        val now = SystemClock.uptimeMillis()
        val last = lastUiEventMs.get()
        if (last > baselineUptime && last <= now) return last
        val d = kotlinx.coroutines.CompletableDeferred<Long>()
        // v1.2.8-test (code 60): 등록 직후 다시 확인해 '확인→등록' 사이에 도착한 이벤트를 놓치지 않는다
        // (예전에는 그 이벤트를 놓쳐 타임아웃까지 괜히 기다렸다).
        synchronized(uiEventLock) {
            val again = lastUiEventMs.get()
            if (again > baselineUptime && again <= SystemClock.uptimeMillis()) return again
            uiEventWaiters.add(d)
        }
        return try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { d.await() } ?: 0L
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            0L
        } finally {
            synchronized(uiEventLock) { uiEventWaiters.remove(d) }
        }
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        somMap.clear()
        AgentState.accessibilityConnected.value = false
        // 접근성 창은 서비스 해제와 함께 시스템이 제거하므로, 일반 오버레이 창으로 다시 붙이게 알린다.
        notifyOverlayHostChanged()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        somMap.clear()
        AgentState.accessibilityConnected.value = false
        notifyOverlayHostChanged()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 화면 크기 · 좌표 변환

    /**
     * 실제 화면 해상도(px). ScreenCapturer·MediaProjection 캡처와 같은 기준(기기 전체 화면, 상태바·내비게이션바 포함)을 쓴다.
     * ScreenMetrics.displaySize = WindowManager.maximumWindowMetrics.bounds (API 30+) / Display.getRealSize().
     */
    fun screenSize(): Pair<Int, Int> = ScreenMetrics.displaySize(this)

    /** v1.2.2: 현재 캡처 영역↔화면 픽셀 좌표 매핑 (전체 화면이면 origin 0,0 · region = 디스플레이 전체). */
    private fun mapping(): CoordinateSpace.Mapping = CoordinateSpace.current(this)

    /** v1.2.2: 0~1000 정규화 좌표 → 실제 화면 픽셀(Float, 픽셀 중심 보정·클램프 포함). */
    private fun normToPxX(normalized: Float, m: CoordinateSpace.Mapping): Float = CoordinateSpace.pxX(normalized, m)
    private fun normToPxY(normalized: Float, m: CoordinateSpace.Mapping): Float = CoordinateSpace.pxY(normalized, m)

    /** v1.2.2: 실제 화면 픽셀 → 0~1000 정규화 좌표. */
    private fun pxToNormX(pixel: Float, m: CoordinateSpace.Mapping): Int = CoordinateSpace.normX(pixel, m)
    private fun pxToNormY(pixel: Float, m: CoordinateSpace.Mapping): Int = CoordinateSpace.normY(pixel, m)

    private fun mappingJson(m: CoordinateSpace.Mapping): JSONObject = JSONObject()
        .put("full_display", m.fullDisplay)
        .put("origin_x", m.originX)
        .put("origin_y", m.originY)
        .put("region_w", m.regionW)
        .put("region_h", m.regionH)
        .put("reliable", m.reliable)

    /**
     * v1.2.2: Android 14+ '앱 하나만 공유'에서 캡처 영역(regionW×regionH)의 화면 원점을
     * AccessibilityWindowInfo(TYPE_APPLICATION)의 boundsInScreen 으로 역추정한다.
     *  - 크기가 ±2px 일치하는 앱 창이 정확히 하나일 때만 그 (left, top)을 돌려준다.
     *  - 후보가 없거나 둘 이상(같은 크기 분할 창 등)이면 null — 호출부가 reliable=false 로 둔다.
     */
    fun findCapturedRegionOrigin(regionW: Int, regionH: Int): Pair<Int, Int>? {
        if (regionW <= 0 || regionH <= 0) return null
        val wins = try {
            windows
        } catch (_: Throwable) {
            null
        } ?: return null
        var found: Pair<Int, Int>? = null
        var matches = 0
        for (w in wins) {
            var root: AccessibilityNodeInfo? = null
            try {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                root = w.root ?: continue
                if (root.packageName?.toString() == packageName) continue
                val rect = Rect()
                w.getBoundsInScreen(rect)
                val dw = kotlin.math.abs(rect.width() - regionW)
                val dh = kotlin.math.abs(rect.height() - regionH)
                if (dw <= 2 && dh <= 2) {
                    matches++
                    if (matches == 1) found = rect.left to rect.top
                }
            } catch (_: Throwable) {
            } finally {
                recycleNodeCompat(root)
                recycleWindowCompat(w)
            }
        }
        return if (matches == 1) found else null
    }

    // ---------------------------------------------------------------- 전역 동작

    fun performBack(): Boolean {
        return performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    fun performHome(): Boolean {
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

    /**
     * v1.2.8 (code 46): 커서 이동 애니메이션(≈220ms) 완료를 기다리지 않고 비동기로 띄운다.
     * 탭 제스처(ACTION_CLICK / dispatchGesture)는 이 호출 직후 병렬로 즉시 실행된다 — 커서는 뒤따라 미끄러져
     * 도착한 뒤 그 자리에서 톡 눌리는 바운스 + 리플을 보여 준다(OverlayController.moveCursorForTap).
     */
    private fun startCursorMove(x: Float, y: Float, durationMs: Long) {
        try {
            SkyForegroundService.instance?.moveCursorForTap(x, y, durationMs)
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 제스처 (정규화 좌표)

    data class GestureOutcome(val ok: Boolean, val reason: String)

    /**
     * 0~1000 정규화 좌표 (nx, ny)를 실제 화면 픽셀로 변환해 탭한다.
     * 결과 JSON에는 실제 픽셀 좌표(x, y)와 사용한 정규화 좌표(normalizedX/Y), 실패 시 원인(reason)이 담긴다.
     *
     * v1.2.7-test (code 50): 직접 tap(x, y) 가드 (allowSnap=true 일 때 — tapById 는 false)
     *  1) 스냅샷 대조([TapSnapshotGuard]): 마지막 ui_elements 스냅샷과 라이브 스캔을 같은 지점에서 비교해
     *     패키지·IME·그 지점의 요소가 바뀌었으면 **탭하지 않고** error(reason=stale_*)로 돌려준다.
     *  2) 보수적 확인([TapTargetSnap]): 자동 스냅 제거. 빈 여백인데 반경 21.6px 안에 작은 버튼이 있으면
     *     **탭하지 않고** error(reason=tap_needs_confirm / ambiguous) + 가까운 후보(tap_id·center)를 안내한다.
     *     정말 빈 곳을 눌러야 하면 force=true 로 통과한다.
     *  3) 통과하면 모델이 요청한 좌표를 한 픽셀도 옮기지 않고 그대로 탭한다.
     */
    suspend fun tapNormalized(
        nx: Float,
        ny: Float,
        durationMs: Long = DEFAULT_TAP_MS,
        allowSnap: Boolean = true,
        force: Boolean = false,
        scopeProfile: ActionScopeGuard.Profile? = null
    ): JSONObject {
        val (w, h) = screenSize()
        val m = mapping()
        val wasClamped = nx < 0f || nx > 1000f || ny < 0f || ny > 1000f
        val cx = nx.coerceIn(0f, 1000f)
        val cy = ny.coerceIn(0f, 1000f)
        val xf = normToPxX(cx, m)
        val yf = normToPxY(cy, m)
        val reqNx = pxToNormX(xf, m)
        val reqNy = pxToNormY(yf, m)
        var resolution: TapTargetSnap.Resolution? = null
        var guard: TapSnapshotGuard.Result? = null
        if (allowSnap) {
            val g = try {
                evaluateDirectTapGuard(xf, yf, w, h, m, force)
            } catch (_: Throwable) {
                null
            }
            resolution = g?.resolution
            guard = g?.snapshot
        }
        // 1) 스냅샷 대조: 화면·요소가 바뀌어 있으면 누르지 않는다.
        if (guard != null && guard.stale) {
            Log.i(
                TAP_TAG,
                "tap rejected: ${guard.reason} req=($reqNx,$reqNy) snap=${guard.snapshotEl?.label.orEmpty()}/${guard.snapshotEl?.resId.orEmpty()} " +
                    "live=${guard.liveEl?.label.orEmpty()}/${guard.liveEl?.resId.orEmpty()}"
            )
            val msg = when (guard.verdict) {
                TapSnapshotGuard.Verdict.STALE_SCREEN ->
                    "화면이 바뀌어(${guard.reason}) 요청 좌표 ($reqNx, $reqNy)를 누르지 않았어요. 첨부된 최신 ui_elements 와 스크린샷에서 다시 골라 주세요."
                TapSnapshotGuard.Verdict.STALE_TARGET_GONE ->
                    "요청 좌표 ($reqNx, $reqNy)에 있던 요소가 지금은 없어요 — 누르지 않았어요. 첨부된 최신 ui_elements 로 다시 골라 주세요."
                TapSnapshotGuard.Verdict.STALE_TARGET_CHANGED ->
                    "요청 좌표 ($reqNx, $reqNy)에 다른 요소가 들어와 있어요 — 누르지 않았어요. 첨부된 최신 ui_elements 의 tap_id·center 로 다시 눌러 주세요."
                else ->
                    "요청 좌표 ($reqNx, $reqNy)는 비어 있다가 새 요소가 생겼어요 — 누르지 않았어요. 첨부된 최신 ui_elements 의 tap_id·center 로 다시 눌러 주세요."
            }
            return errorJson(msg, retryable = true)
                .put("reason", guard.reason)
                .put("stale_screen", true)
                .put("executed_now", false)
                .put("requested_norm", JSONArray().put(reqNx).put(reqNy))
                .put("normalizedX", reqNx)
                .put("normalizedY", reqNy)
                .put("screenWidth", w)
                .put("screenHeight", h)
                .put("captureRegion", mappingJson(m))
                .put("snapshot_target", snapshotElJson(guard.snapshotEl, m))
                .put("live_target", snapshotElJson(guard.liveEl, m))
                .put("live_tap_id", guard.liveTapId)
                .put(
                    "next_step_hint",
                    "The screen changed after the snapshot, so tap did not run (${guard.reason}). " +
                        "Choose the target again from the fresh ui_elements in this response (tap_id or center) and call tap_id/tap."
                )
        }
        // v1.2.7-test (code 51): 의도-범위 가드 — 요청하지 않은 부작용 버튼(리포스트·좋아요·삭제·결제·전송 등)이나
        //  관찰 전용 요청의 탭은 제스처를 보내기 전에 차단한다. 탭 대상은 요청 좌표 아래 가장 안쪽 클릭 요소.
        val scopeRes = resolution
        if (scopeRes != null && scopeRes.reason != "ime" && scopeRes.reason != "nav") {
            val t = scopeRes.target
            if (t != null) {
                scopeBlockJson(scopeProfile, t.label, "", t.resId, t.iconHint)?.let { return it }
            }
        }
        // 2) 빈 여백 + 가까운 버튼: 조용히 옮겨 누르지 않고 확인을 요청한다.
        if (resolution != null && resolution.blocked) {
            val sug = resolution.suggested ?: resolution.target
            val sugTapId = findTapIdForCandidate(sug)
            Log.i(
                TAP_TAG,
                "tap blocked: ${resolution.reason} req=($reqNx,$reqNy) suggest=${sug?.label.orEmpty()}/${sug?.resId.orEmpty()} tap_id=$sugTapId"
            )
            val sugName = sug?.let { it.label.ifBlank { it.resId.ifBlank { it.iconHint } } } ?: ""
            val resp = errorJson(
                "요청 좌표 ($reqNx, $reqNy)는 버튼 바로 옆 빈 여백이에요 — 누르지 않았어요(${resolution.reason}). " +
                    (if (sugName.isNotBlank()) "가장 가까운 버튼 '$sugName'을(를) 노린 거라면 안내된 center 로 tap 하거나 " else "") +
                    "tap_id" + (if (sugTapId > 0) "($sugTapId)" else "") + " 로 누르세요. " +
                    "정말 빈 곳을 눌러야 하면 tap(force=true)로 다시 호출하세요.",
                retryable = true
            )
                .put("reason", "tap_needs_confirm")
                .put("blocked", true)
                .put("executed_now", false)
                .put("requested_norm", JSONArray().put(reqNx).put(reqNy))
                .put("normalizedX", reqNx)
                .put("normalizedY", reqNy)
                .put("screenWidth", w)
                .put("screenHeight", h)
                .put("captureRegion", mappingJson(m))
                .put("suggested_tap_id", sugTapId)
                .put("suggested", sug?.let { candidateJson(it, sugTapId, m) })
                .put("tapped_target", tapTargetJson(sug, snapped = false, reason = resolution.reason, mp = m))
            resp.put(
                "next_step_hint",
                "tap did NOT run: the point is blank space next to a button. If you meant that button, call tap_id(${if (sugTapId > 0) sugTapId else "id"}) " +
                    "or tap its center; to tap a truly blank area, call tap(x, y, force=true)."
            )
            return resp
        }
        val x = xf.roundToInt().coerceIn(0, (w - 1).coerceAtLeast(0))
        val y = yf.roundToInt().coerceIn(0, (h - 1).coerceAtLeast(0))
        val finalNx = reqNx
        val finalNy = reqNy
        val duration = durationMs.coerceIn(MIN_STROKE_MS, MAX_TAP_MS)
        val path = Path().apply { moveTo(xf, yf) }
        // v1.2.6 (code 47): 대기 중인 초안이 있고 이 지점이 전송 버튼으로 보이면 전송 전 스냅샷을 찍어 둔다.
        val sendPre = try { captureSendPreState(nx = finalNx, ny = finalNy) } catch (_: Throwable) { null }
        // 1) v1.2.8 (code 46): 커서 이동(≈220ms)을 기다리지 않고 비동기로 띄우고, 탭은 즉시 병렬 실행한다.
        startCursorMove(x.toFloat(), y.toFloat(), CURSOR_TAP_MOVE_MS)
        // 2) 실제 탭 제스처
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
                .put("captureRegion", mappingJson(m))
        }
        val clampedNote = if (wasClamped) " (입력 좌표가 0~1000 범위를 벗어나 0~1000으로 보정했어요)" else ""
        val forcedNote = if (resolution?.reason == "force") " (빈 곳 강제 탭 force=true)" else ""
        // v1.2.8-test (code 55): message 는 모델이 읽는 내부용 요약 — 좌표를 사용자에게 말하지 않도록 명시한다.
        val r = okJson(
            "탭했어요 (${duration}ms). 내부용 좌표: 화면 픽셀 ($x, $y) · 정규화 (${finalNx}, ${finalNy})$clampedNote$forcedNote. " +
                "이 좌표는 사용자에게 말하지 말고 결과만 짧게 말하세요."
        )
        r.put("x", x)
        r.put("y", y)
        r.put("normalizedX", finalNx)
        r.put("normalizedY", finalNy)
        r.put("requested_norm", JSONArray().put(cx.roundToInt()).put(cy.roundToInt()))
        r.put("screenWidth", w)
        r.put("screenHeight", h)
        r.put("captureRegion", mappingJson(m))
        r.put("durationMs", duration)
        r.put("clamped", wasClamped)
        r.put("snapped", false)
        r.put("forced_blank", resolution?.reason == "force")
        r.put(
            "tapped_target",
            tapTargetJson(resolution?.target, snapped = false, reason = resolution?.reason ?: "unknown", mp = m)
        )
        Log.i(
            TAP_TAG,
            "tap req=(${cx.roundToInt()},${cy.roundToInt()}) pixel=($x,$y) reason=${resolution?.reason ?: "none"} " +
                "target=${resolution?.target?.label.orEmpty()}/${resolution?.target?.resId.orEmpty()}"
        )
        // v1.2.6 (code 47): 전송 버튼 tap 이었으면 입력창 소거·내용/화면 변화·오류 여부로 3중 검증한다.
        if (sendPre != null) verifyAndApplySendTap(r, sendPre)
        return r
    }

    /** v1.2.7-test (code 49): tapped_target JSON — 실제 누른(또는 누르려던) 요소 정보. */
    private fun tapTargetJson(
        t: TapTargetSnap.Candidate?,
        snapped: Boolean,
        reason: String,
        mp: CoordinateSpace.Mapping
    ): JSONObject {
        val o = JSONObject()
        o.put("found", t != null)
        o.put("snapped", snapped)
        o.put("reason", reason)
        if (t != null) {
            if (t.label.isNotBlank()) o.put("label", t.label.take(60))
            if (t.resId.isNotBlank()) o.put("res_id", t.resId.take(60))
            if (t.iconHint.isNotBlank()) o.put("icon_hint", t.iconHint)
            o.put("center", JSONArray().put(pxToNormX(t.centerX, mp)).put(pxToNormY(t.centerY, mp)))
            o.put("bounds", JSONArray().put(t.left).put(t.top).put(t.right).put(t.bottom))
        }
        return o
    }

    /** v1.2.7-test (code 50): tap 확인 안내용 후보 JSON(tap_id·center 포함). */
    private fun candidateJson(c: TapTargetSnap.Candidate, tapId: Int, mp: CoordinateSpace.Mapping): JSONObject {
        val o = JSONObject()
        if (c.label.isNotBlank()) o.put("label", c.label.take(60))
        if (c.resId.isNotBlank()) o.put("res_id", c.resId.take(60))
        if (c.iconHint.isNotBlank()) o.put("icon_hint", c.iconHint)
        o.put("center", JSONArray().put(pxToNormX(c.centerX, mp)).put(pxToNormY(c.centerY, mp)))
        o.put("bounds", JSONArray().put(c.left).put(c.top).put(c.right).put(c.bottom))
        if (tapId > 0) o.put("tap_id", tapId)
        return o
    }

    /** v1.2.7-test (code 50): TapSnapshotGuard.El JSON(스냅샷/라이브 대상 설명용). */
    private fun snapshotElJson(e: TapSnapshotGuard.El?, mp: CoordinateSpace.Mapping): JSONObject? {
        if (e == null) return null
        val o = JSONObject()
        if (e.label.isNotBlank()) o.put("label", e.label.take(60))
        if (e.resId.isNotBlank()) o.put("res_id", e.resId.take(60))
        if (e.className.isNotBlank()) o.put("class", e.className.take(40))
        o.put("center", JSONArray().put((e.left + e.right) / 2).put((e.top + e.bottom) / 2))
        o.put("rect", JSONArray().put(e.left).put(e.top).put(e.right).put(e.bottom))
        if (e.tapId > 0) o.put("tap_id", e.tapId)
        return o
    }

    /**
     * v1.2.7-test (code 50): 이 후보가 지금 somMap 의 몇 번 tap_id 인가(없으면 0).
     * res_id 가 있으면 res_id 우선, 없으면 라벨+중심 근접으로 찾는다.
     */
    private fun findTapIdForCandidate(c: TapTargetSnap.Candidate?): Int {
        if (c == null) return 0
        return try {
            val mp = mapping()
            val cx = pxToNormX(c.centerX, mp)
            val cy = pxToNormY(c.centerY, mp)
            val lbl = c.label.trim().take(40)
            val rid = c.resId.trim()
            val items = somMap.activeItems(SystemClock.uptimeMillis())
            var best = 0
            var bestDist = Int.MAX_VALUE
            for (s in items) {
                val d = kotlin.math.abs(s.centerX - cx) + kotlin.math.abs(s.centerY - cy)
                if (d > TAP_ID_MATCH_NORM) continue
                val ridMatch = rid.isNotEmpty() && s.resId.trim().equals(rid, ignoreCase = true)
                val lblMatch = lbl.isNotEmpty() && s.label.trim().take(40).equals(lbl, ignoreCase = true)
                if (rid.isNotEmpty() && lbl.isNotEmpty()) {
                    if (!(ridMatch && lblMatch)) continue
                } else if (rid.isNotEmpty()) {
                    if (!ridMatch) continue
                } else if (lbl.isNotEmpty()) {
                    if (!lblMatch) continue
                }
                if (d < bestDist) {
                    bestDist = d
                    best = s.id
                }
            }
            best
        } catch (_: Throwable) {
            0
        }
    }

    /** 직접 tap 가드 결과 묶음. */
    private class DirectTapGuard(
        val resolution: TapTargetSnap.Resolution?,
        val snapshot: TapSnapshotGuard.Result?
    )

    /**
     * v1.2.7-test (code 50): 직접 tap(x, y) 직전 가드.
     *  - 현재 창 스캔(Z-order·가림 필터)으로 TapTargetSnap 후보(무라벨 포함)를 만들고 보수적 확인 판정.
     *  - 마지막 uiElementsArray 스냅샷과 "지금 ui_elements 가 될 목록"을 같은 지점에서 대조한다.
     */
    private fun evaluateDirectTapGuard(
        xf: Float,
        yf: Float,
        w: Int,
        h: Int,
        mp: CoordinateSpace.Mapping,
        force: Boolean
    ): DirectTapGuard {
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return DirectTapGuard(null, null)
        val cands = collectCandidates(scan, w, h)
        val tapCands = tapCandidatesFrom(cands)
        val navTop = try {
            val insetBottom = GestureSafeArea.readSystemInsets(this).bottom
            if (insetBottom > 0) h - insetBottom - (8f * resources.displayMetrics.density).roundToInt() else -1
        } catch (_: Throwable) {
            -1
        }
        val resolution = if (tapCands.isEmpty()) {
            null
        } else {
            TapTargetSnap.resolve(
                tapCands, xf, yf, w, h,
                keyboardTopPx = scan.imeTop, navBarTopPx = navTop, force = force
            )
        }
        val snap = lastTapSnapshot
        val guard = if (snap != null) {
            try {
                val nx = pxToNormX(xf, mp)
                val ny = pxToNormY(yf, mp)
                val liveEls = snapshotElsFromSorted(visibleSortedForSnapshot(cands, scan, scan.imeTop, w, h, snap.limit), mp)
                val samePkg = snap.pkg.isBlank() || scan.rootPackage.isBlank() || snap.pkg == scan.rootPackage
                val imeDelta = when {
                    snap.imeTop <= 0 && scan.imeTop <= 0 -> 0
                    snap.imeTop <= 0 || scan.imeTop <= 0 -> 9999
                    else -> kotlin.math.abs(scan.imeTop - snap.imeTop)
                }
                TapSnapshotGuard.compare(nx, ny, snap.elements, liveEls, samePackage = samePkg, imeTopDeltaPx = imeDelta)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        return DirectTapGuard(resolution, guard)
    }

    /** v1.2.7-test (code 50): uiElementsArray 와 같은 파이프라인으로 "지금 ui_elements 가 될 후보"를 만든다. */
    private fun visibleSortedForSnapshot(
        cands: List<NodeCandidate>,
        scan: WindowScan,
        imeTop: Int,
        w: Int,
        h: Int,
        limit: Int
    ): List<UiReadPolicy.UiCandidate> {
        val visibleUi = if (imeTop > 0) {
            cands.map { it.ui }.filter { c -> (c.top + c.bottom) / 2 < imeTop }
        } else {
            cands.map { it.ui }
        }
        val sorted = UiReadPolicy.sortAndLimit(visibleUi, limit, w, h)
        // v1.2.7-test (code 52): 스냅샷과 같은 파이프라인으로 zone·row_context·동일 키 순번을 채운다.
        val nodes = HashMap<Int, AccessibilityNodeInfo>(cands.size)
        for (nc in cands) nodes[nc.ui.index] = nc.node
        return annotateCandidates(sorted, nodes, scan, w, h)
    }

    /**
     * v1.2.7-test (code 52): 동일 모양 버튼 구분 메타 — 후보마다
     *  1) zone(영역) — 상단바·하단바·좌우 레일·본문·대화상자/시트
     *  2) row_context — 가장 가까운 행·카드 조상의 짧은 대표 글자(서비스가 60자 이하 유용한 글자만 수집)
     *  3) same_key_index/count · duplicate_group · ordinal — 같은 모양 키(res_id+라벨+icon_hint) 그룹 순번
     * 을 계산해 후보에 채운다. 후보 index(수집 당시 순번)로 원본 노드를 찾는다.
     */
    private fun annotateCandidates(
        sorted: List<UiReadPolicy.UiCandidate>,
        nodes: Map<Int, AccessibilityNodeInfo>,
        scan: WindowScan,
        screenW: Int,
        screenH: Int
    ): List<UiReadPolicy.UiCandidate> {
        if (sorted.isEmpty()) return sorted
        val mp = try {
            mapping()
        } catch (_: Throwable) {
            return sorted
        }
        try {
            val items = ArrayList<UiDuplicateDisambiguator.Item>(sorted.size)
            for (c in sorted) {
                val nl = pxToNormX(c.left.toFloat(), mp)
                val nt = pxToNormY(c.top.toFloat(), mp)
                val nr = pxToNormX(c.right.toFloat(), mp)
                val nb = pxToNormY(c.bottom.toFloat(), mp)
                val modal = isModalWindow(scan, c.windowIndex, screenW, screenH)
                val zone = UiDuplicateDisambiguator.zoneOf(nl, nt, nr, nb, modal)
                val ctx = try {
                    rowContextFor(nodes[c.index], c.text, c.desc, screenW, screenH)
                } catch (_: Throwable) {
                    ""
                }
                items.add(
                    UiDuplicateDisambiguator.Item(
                        resId = c.viewId,
                        label = UiReadPolicy.displayLabel(c),
                        iconHint = UiReadPolicy.iconHint(c),
                        centerX = pxToNormX(c.centerX.toFloat(), mp),
                        centerY = pxToNormY(c.centerY.toFloat(), mp),
                        zone = zone,
                        rowContext = ctx
                    )
                )
            }
            val metas = UiDuplicateDisambiguator.annotate(items)
            return sorted.mapIndexed { i, c ->
                val m = metas[i]
                c.copy(
                    zone = m.zone,
                    rowContext = m.rowContext,
                    sameKeyIndex = m.sameKeyIndex,
                    sameKeyCount = m.sameKeyCount,
                    duplicateGroup = m.duplicateGroup,
                    ordinal = m.ordinal
                )
            }
        } catch (_: Throwable) {
            return sorted
        }
    }

    /** v1.2.7-test (code 52): 이 후보가 속한 창이 대화상자·바텀시트·SYSTEM 창인가. */
    private fun isModalWindow(scan: WindowScan, windowIndex: Int, screenW: Int, screenH: Int): Boolean {
        if (windowIndex < 0) return false
        val win = scan.ordered.firstOrNull { it.index == windowIndex } ?: return false
        if (win.kind == WindowOcclusion.Kind.SYSTEM) return true
        if (win.kind != WindowOcclusion.Kind.APP) return false
        // 화면을 꽉 채우지 않는 APP 창은 대화상자·바텀시트로 본다(분할 화면은 예외적으로 시트로 분류될 수 있음).
        return win.areaFraction(screenW, screenH) < 0.85f
    }

    /**
     * v1.2.7-test (code 52): 가장 가까운 의미 있는 행·카드 조상의 짧은 대표 글자(작성자·제목·
     * 항목명 등)를 찾는다. 후보 노드에서 부모로 올라가며 **형제 서브트리**의 글자만 모으고,
     * 비밀번호·60자 초과·시간/상태어 같은 잡음은 UiReadPolicy.isUsefulNeighborLabel 로 걸러낸다.
     * 스크롤 컨테이너나 화면 지적 80% 이상을 덮는 조상은 넘지 않는다.
     */
    private fun rowContextFor(
        node: AccessibilityNodeInfo?,
        selfText: String,
        selfDesc: String,
        screenW: Int,
        screenH: Int
    ): String {
        if (node == null || screenW <= 0 || screenH <= 0) return ""
        val total = screenW.toLong() * screenH.toLong()
        var child: AccessibilityNodeInfo = node
        var depth = 0
        var visited = 0
        try {
            while (depth < ROW_CONTEXT_MAX_DEPTH && visited < ROW_CONTEXT_MAX_NODES) {
                val parent = child.parent ?: break
                depth++
                val cls = try {
                    parent.className?.toString()?.substringAfterLast('.').orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                if (cls in UiReadPolicy.SCROLL_CONTAINER_CLASSES) break
                val pr = Rect()
                try {
                    parent.getBoundsInScreen(pr)
                } catch (_: Throwable) {
                    pr.setEmpty()
                }
                val pArea = pr.width().toLong() * pr.height().toLong()
                if (pArea <= 0L) {
                    child = parent
                    continue
                }
                if (pArea >= total * 80L / 100L) break
                val count = try {
                    parent.childCount.coerceAtMost(ROW_CONTEXT_MAX_SIBLINGS)
                } catch (_: Throwable) {
                    0
                }
                var best = ""
                for (i in 0 until count) {
                    if (visited >= ROW_CONTEXT_MAX_NODES) break
                    val sib = try {
                        parent.getChild(i)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    if (sib == child) continue
                    val found = ArrayList<String>(4)
                    collectShortTexts(sib, found, 0, ROW_CONTEXT_MAX_TEXT_DEPTH, selfText, selfDesc)
                    visited += 4
                    for (raw in found) {
                        val s = raw.trim()
                        if (s.isEmpty() || s.length > UiDuplicateDisambiguator.ROW_CONTEXT_MAX_CHARS) continue
                        if (!UiReadPolicy.isUsefulNeighborLabel(s)) continue
                        if (best.isEmpty() || s.length < best.length) best = s
                    }
                }
                if (best.isNotEmpty()) return best.take(UiDuplicateDisambiguator.ROW_CONTEXT_MAX_CHARS)
                child = parent
            }
        } catch (_: Throwable) {
        }
        return ""
    }

    /** v1.2.7-test (code 50): 후보 목록 → tap 스냅샷 요소(정규화 rect) — 무라벨 클릭 요소도 포함한다. */
    private fun snapshotElsFromSorted(
        sorted: List<UiReadPolicy.UiCandidate>,
        mp: CoordinateSpace.Mapping
    ): List<TapSnapshotGuard.El> {
        if (sorted.isEmpty()) return emptyList()
        val som = try {
            somMap.activeItems(SystemClock.uptimeMillis())
        } catch (_: Throwable) {
            emptyList()
        }
        val out = ArrayList<TapSnapshotGuard.El>(sorted.size)
        for (c in sorted) {
            val label = UiReadPolicy.displayLabel(c).take(40)
            val resId = c.viewId.take(60)
            val l = pxToNormX(c.left.toFloat(), mp)
            val t = pxToNormY(c.top.toFloat(), mp)
            val r = pxToNormX(c.right.toFloat(), mp)
            val b = pxToNormY(c.bottom.toFloat(), mp)
            val cx = (l + r) / 2
            val cy = (t + b) / 2
            var tid = 0
            var best = Int.MAX_VALUE
            for (s in som) {
                val d = kotlin.math.abs(s.centerX - cx) + kotlin.math.abs(s.centerY - cy)
                if (d > TAP_ID_MATCH_NORM || d >= best) continue
                val ridMatch = resId.isNotEmpty() && s.resId.trim().equals(resId, ignoreCase = true)
                val lblMatch = label.isNotEmpty() && s.label.trim().take(40).equals(label, ignoreCase = true)
                if (ridMatch || lblMatch) {
                    best = d
                    tid = s.id
                }
            }
            out.add(
                TapSnapshotGuard.El(
                    label = label,
                    resId = resId,
                    className = c.className,
                    left = l, top = t, right = r, bottom = b,
                    clickable = c.clickableSelf || c.clickableAncestor || c.checkable || c.longClickable || c.editable,
                    editable = c.editable,
                    tapId = tid,
                    zone = c.zone,
                    rowContext = c.rowContext
                )
            )
        }
        return out
    }

    /** v1.2.7-test (code 50): NodeCandidate 목록 → TapTargetSnap.Candidate 목록(무라벨 포함 — "정확히 1개" 판정 정확도). */
    private fun tapCandidatesFrom(cands: List<NodeCandidate>): List<TapTargetSnap.Candidate> {
        val out = ArrayList<TapTargetSnap.Candidate>()
        try {
            for (nc in cands) {
                val ui = nc.ui
                if (!ui.visible || ui.password || !ui.enabled) continue
                if (ui.width <= 0 || ui.height <= 0) continue
                out.add(
                    TapTargetSnap.Candidate(
                        label = UiReadPolicy.displayLabel(ui).take(60),
                        resId = ui.viewId.take(60),
                        iconHint = UiReadPolicy.iconHint(ui),
                        className = ui.className,
                        left = ui.left,
                        top = ui.top,
                        right = ui.right,
                        bottom = ui.bottom,
                        clickable = ui.clickableSelf || ui.clickableAncestor || ui.checkable || ui.longClickable,
                        editable = ui.editable,
                        enabled = ui.enabled
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /** v1.2.7-test (code 50): 현재 화면 후보를 TapTargetSnap.Candidate(px)로 변환한다(Z-order·가림 필터 적용). */
    private fun tapSnapCandidates(scan: WindowScan, w: Int, h: Int): List<TapTargetSnap.Candidate> {
        return try {
            tapCandidatesFrom(collectCandidates(scan, w, h))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * v1.2.6 (code 47): tap/tap_id/tap_text 로 전송 버튼을 누른 뒤의 전송 검증.
     * v1.2.9-test (code 68): 한 번만 샘플링하던 것을 [SEND_VERIFY_MAX_WAIT_MS] 동안 다중 성공 신호 폴링으로 바꿨다.
     *  - 입력창이 비워진 직후 말풍선이 트리에 올라오기 전에 샘플링해 "전송 안 됨"으로 오판(False Negative) →
     *    재입력·재전송 루프·중복 발송·`+` 오클릭까지 가던 문제의 직접 원인.
     *  - 검증되면 즉시 종료하므로 평소 지연은 늘지 않는다.
     */
    private suspend fun verifyAndApplySendTap(r: JSONObject, pre: SendPreState) {
        try {
            val verdict = pollSendVerdict(pre.draft.text, pre.beforeTexts, pre.beforeButtons) {
                draftClearedOrNull(pre.draft)
            }.verdict
            applySendVerdict(r, pre.draft.text, verdict)
            if (verdict.sentVerified) clearDraftIfCurrent(pre.draft)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.2.9-test (code 68): 전송 직후 다중 성공 신호를 [SEND_VERIFY_MAX_WAIT_MS] 까지 폴링한다.
     * v1.2.9-test (code 68.4): Round 2 리뷰 반영 — 매 70ms 마다 전체 트리 스캔(6000노드×2)을 돌리면
     *  Binder IPC 과부하·예산 충돌 위험 → 입력창 상태(clearReader, 저렴)만 70ms 간격으로 읽고,
     *  전체 증거 스캔은 첫 회 → 300ms 간격으로 최대 4회(+마지막 상태 보정 1회)로 제한한다.
     */
    private data class SendPollOutcome(
        val verdict: SendVerificationPolicy.Verdict,
        val evidence: SendVerificationPolicy.Evidence
    )

    private suspend fun pollSendVerdict(
        sentText: String,
        beforeTexts: List<String>,
        beforeButtons: List<Boolean>,
        clearReader: () -> Boolean?
    ): SendPollOutcome {
        val deadline = SystemClock.uptimeMillis() + SEND_VERIFY_MAX_WAIT_MS
        var lastCleared: Boolean? = null
        var lastScanCleared: Boolean? = null
        var outcome: SendPollOutcome? = null
        var scans = 0
        var nextScanAt = SystemClock.uptimeMillis() + SEND_EVIDENCE_FIRST_DELAY_MS
        while (true) {
            lastCleared = clearReader()
            val now = SystemClock.uptimeMillis()
            // v1.2.9-test (code 68.5): 0ms 첫 스캔(UI 갱신 전) 낭비 제거 — 150ms 후 첫 스캔,
            //  입력창이 false→true 로 바뀌는 순간은 대기 없이 즉시 스캔(R3-04).
            val clearedJustNow = lastCleared == true && lastScanCleared != true
            val wantScan = (outcome == null && now >= nextScanAt) || clearedJustNow ||
                (outcome != null && now >= nextScanAt && scans < SEND_EVIDENCE_MAX_SCANS)
            if (wantScan) {
                val evidence = buildSendEvidence(sentText, lastCleared, beforeTexts, beforeButtons)
                val v = SendVerificationPolicy.verify(evidence)
                outcome = SendPollOutcome(v, evidence)
                lastScanCleared = lastCleared
                scans++
                nextScanAt = SystemClock.uptimeMillis() + SEND_EVIDENCE_INTERVAL_MS
                if (v.sentVerified || evidence.errorShown) break
                if (scans >= SEND_EVIDENCE_MAX_SCANS) nextScanAt = Long.MAX_VALUE
            }
            if (now >= deadline) {
                // 입력창 상태가 마지막 스캔 이후 바뀌었으면 한 번 더 반영한다(추가 스캔 1회 한도).
                val last = outcome
                if (last != null && last.verdict.fieldCleared != lastCleared && scans <= SEND_EVIDENCE_MAX_SCANS) {
                    val evidence = buildSendEvidence(sentText, lastCleared, beforeTexts, beforeButtons)
                    outcome = SendPollOutcome(SendVerificationPolicy.verify(evidence), evidence)
                }
                break
            }
            try {
                delay(SEND_VERIFY_POLL_MS)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                break
            }
        }
        return outcome ?: run {
            val evidence = SendVerificationPolicy.Evidence(fieldCleared = lastCleared, draftWasNonEmpty = sentText.isNotBlank())
            SendPollOutcome(SendVerificationPolicy.verify(evidence), evidence)
        }
    }

    /** v1.2.4: 스와이프·스크롤이 머물러야 하는 시스템 제스처 안전 영역. (탭·그리기에는 적용하지 않는다) */
    private fun gestureSafeArea(w: Int, h: Int): GestureSafeArea.Area {
        val insets = GestureSafeArea.readSystemInsets(this)
        val density = try {
            resources.displayMetrics.density
        } catch (_: Throwable) {
            1f
        }
        return GestureSafeArea.compute(w, h, density, insets, imeTopPx(h))
    }

    /**
     * v1.2.4: 소프트 키보드(IME) 창의 화면상 위쪽 y(px). 키보드가 없으면 -1.
     * 키보드가 떠 있으면 화면 아래 35~45%를 키보드가 덮으므로, 그 위에서만 스와이프·스크롤해
     * 키 입력·글라이드 타이핑이 일어나지 않게 한다. (flagRetrieveInteractiveWindows 로 IME 창이 보인다)
     */
    private fun imeTopPx(screenH: Int): Int {
        val wins = try {
            windows
        } catch (_: Throwable) {
            null
        } ?: return -1
        var top = -1
        for (win in wins) {
            try {
                if (win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                // v1.2.9-test (code 68.3): 접힌 유령 IME(터치 영역 비어 있음)를 bounds 로 읽으면 키보드가 없는데도
                //  imeTop 이 잡혀 하단 버튼이 가려짐으로 오판된다 → region 을 우선한다(빈 region = 미표시).
                val regionOrNull = readWindowRegion(win)
                if (regionOrNull != null) {
                    if (regionOrNull.isEmpty()) continue
                    val minTop = regionOrNull.minOf { it.top }
                    val maxBottom = regionOrNull.maxOf { it.bottom }
                    val minLeft = regionOrNull.minOf { it.left }
                    val maxRight = regionOrNull.maxOf { it.right }
                    if (maxRight - minLeft <= 0) continue
                    if (maxBottom - minTop < (screenH * 0.15f).toInt()) continue
                    if (minTop in 1 until screenH && (top < 0 || minTop < top)) top = minTop
                    continue
                }
                val rect = Rect()
                win.getBoundsInScreen(rect)
                if (rect.width() <= 0) continue
                // 제안·도움말 같은 작은 창이 아니라 실제 키보드(화면 높이의 15% 이상)
                if (rect.height() < (screenH * 0.15f).toInt()) continue
                if (rect.top in 1 until screenH && (top < 0 || rect.top < top)) top = rect.top
            } catch (_: Throwable) {
            }
        }
        return top
    }

    private data class SwipeRun(
        val sx: Int,
        val sy: Int,
        val ex: Int,
        val ey: Int,
        val duration: Long,
        val outcome: GestureOutcome
    )

    /** 안전 영역이 적용된 정규화 좌표로 실제 스와이프 제스처를 실행한다. (swipe·scroll 공용) */
    private suspend fun runSwipeGesture(
        nx1: Float,
        ny1: Float,
        nx2: Float,
        ny2: Float,
        durationMs: Long,
        w: Int,
        h: Int,
        m: CoordinateSpace.Mapping
    ): SwipeRun {
        val sxf = normToPxX(nx1, m)
        val syf = normToPxY(ny1, m)
        val exf = normToPxX(nx2, m)
        val eyf = normToPxY(ny2, m)
        val sx = sxf.roundToInt().coerceIn(0, (w - 1).coerceAtLeast(0))
        val sy = syf.roundToInt().coerceIn(0, (h - 1).coerceAtLeast(0))
        val ex = exf.roundToInt().coerceIn(0, (w - 1).coerceAtLeast(0))
        val ey = eyf.roundToInt().coerceIn(0, (h - 1).coerceAtLeast(0))
        val duration = durationMs.coerceIn(MIN_STROKE_MS, MAX_SWIPE_MS)
        val path = Path().apply {
            moveTo(sxf, syf)
            lineTo(exf, eyf)
        }
        // 1) 커서를 스와이프 시작점까지 이동(≈150ms)
        awaitCursorAt(sx.toFloat(), sy.toFloat(), CURSOR_SWIPE_PREP_MS)
        // 2) 시작점 터치 다운 → 끝점까지 실제 스와이프 시간에 맞춰 커서가 드래그(궤적 표시)
        SkyForegroundService.instance?.showSwipeEffect(
            sxf, syf, exf, eyf, duration
        )
        val outcome = dispatchPath(path, duration)
        return SwipeRun(sx, sy, ex, ey, duration, outcome)
    }

    /**
     * v1.2.4: 0~1000 정규화 좌표로 스와이프한다. (임의 각도·대각선 포함 — 그림은 draw_path 권장)
     *  - 시작·끝 좌표를 시스템 제스처 안전 영역(하단 홈/최근앱 제스처 바, 좌우 뒤로가기 가장자리,
     *    상단 상태바·컷아웃) 안으로 자동 clamp한다. → 화면 맨 아래(y=950 등)에서 위로 미는 스와이프가
     *    OS 홈 제스처로 가로채여 앱이 닫히던 문제를 막는다.
     *  - allowEdge=true면 이 보정을 건너뛴다(알림창 끌어내리기·엣지 드로어처럼 의도적으로 화면 가장자리에서
     *    시작하는 스와이프 전용).
     */
    suspend fun swipeNormalized(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 300L,
        allowEdge: Boolean = false
    ): JSONObject {
        val (w, h) = screenSize()
        val m = mapping()
        val area = gestureSafeArea(w, h)
        val wasClamped = x1 < 0f || x1 > 1000f || y1 < 0f || y1 > 1000f ||
            x2 < 0f || x2 > 1000f || y2 < 0f || y2 > 1000f
        val rx1 = x1.coerceIn(0f, 1000f)
        val ry1 = y1.coerceIn(0f, 1000f)
        val rx2 = x2.coerceIn(0f, 1000f)
        val ry2 = y2.coerceIn(0f, 1000f)
        val pts = if (allowEdge) {
            GestureSafeArea.SwipePoints(rx1, ry1, rx2, ry2, adjusted = false)
        } else {
            GestureSafeArea.clampSwipe(rx1, ry1, rx2, ry2, area)
        }
        val nx1 = pts.x1
        val ny1 = pts.y1
        val nx2 = pts.x2
        val ny2 = pts.y2
        val run = runSwipeGesture(nx1, ny1, nx2, ny2, durationMs, w, h, m)
        val safeNote = if (pts.adjusted) {
            " 시스템 제스처(홈·뒤로가기)를 피하도록 요청 좌표 (${rx1.roundToInt()}, ${ry1.roundToInt()})→(${rx2.roundToInt()}, ${ry2.roundToInt()})를 " +
                "안전 영역 (x ${area.leftNorm.roundToInt()}~${area.rightNorm.roundToInt()}, y ${area.topNorm.roundToInt()}~${area.bottomNorm.roundToInt()}) 안으로 보정했어요."
        } else ""
        if (!run.outcome.ok) {
            val e = errorJson(
                "스와이프 실패: ${run.outcome.reason}. 요청 정규화 좌표 (${nx1.roundToInt()}, ${ny1.roundToInt()})→(${nx2.roundToInt()}, ${ny2.roundToInt()}) " +
                    "→ 화면 픽셀 (${run.sx}, ${run.sy})→(${run.ex}, ${run.ey}, ${w}×${h}). 화면 상태를 확인한 뒤 다시 시도해 주세요.",
                retryable = true
            )
                .put("reason", run.outcome.reason)
                .put("startX", run.sx).put("startY", run.sy)
                .put("endX", run.ex).put("endY", run.ey)
                .put("screenWidth", w).put("screenHeight", h)
                .put("captureRegion", mappingJson(m))
            putSwipeSafety(e, pts, area, wasClamped, allowEdge)
            return e
        }
        val clampedNote = if (wasClamped) " (입력 좌표가 0~1000 범위를 벗어나 0~1000으로 보정했어요)" else ""
        // v1.2.8-test (code 55): 내부용 좌표는 사용자에게 말하지 않도록 message 에 명시한다.
        val r = okJson(
            "스와이프했어요 (${run.duration}ms). 내부용 좌표: 화면 픽셀 (${run.sx}, ${run.sy})→(${run.ex}, ${run.ey})$clampedNote.$safeNote " +
                "이 좌표는 사용자에게 말하지 말고 결과만 짧게 말하세요."
        )
        r.put("startX", run.sx).put("startY", run.sy)
        r.put("endX", run.ex).put("endY", run.ey)
        r.put("normalizedStartX", nx1.roundToInt()).put("normalizedStartY", ny1.roundToInt())
        r.put("normalizedEndX", nx2.roundToInt()).put("normalizedEndY", ny2.roundToInt())
        r.put("screenWidth", w).put("screenHeight", h)
        r.put("captureRegion", mappingJson(m))
        r.put("durationMs", run.duration)
        r.put("clamped", wasClamped)
        putSwipeSafety(r, pts, area, wasClamped, allowEdge)
        return r
    }

    private fun putSwipeSafety(
        out: JSONObject,
        pts: GestureSafeArea.SwipePoints,
        area: GestureSafeArea.Area,
        wasClamped: Boolean,
        allowEdge: Boolean
    ) {
        out.put("safeAdjusted", pts.adjusted)
        out.put("allowEdge", allowEdge)
        out.put("safeArea", GestureSafeArea.areaJson(area))
        out.put("wasRangeClamped", wasClamped)
    }

    /**
     * v1.2.4: scroll — 시스템 제스처를 건드리지 않는 표준 밴드에서 화면을 한 번 스크롤한다.
     *  - down: 아래쪽 내용을 보기 위해 손가락을 아래→위로 (y 760 → 240)
     *  - up  : 위쪽 내용을 보기 위해 손가락을 위→아래로 (y 240 → 760)
     *  - left: 손가락을 오른쪽→왼쪽으로 (x 860 → 140) / right: 왼쪽→오른쪽으로 (x 140 → 860)
     *  - 모든 좌표는 안전 영역(하단 15%·120dp, 상단 10%·48dp, 좌우 8%·40dp, 인셋+8dp) 안의 밴드로 계산되고
     *    소프트 키보드가 열려 있으면 키보드 상단 16dp 위까지로 자동으로 줄어든다.
     *    모델이 좌표를 고르지 않아도 홈/뒤로가기 시스템 제스처를 절대 건드리지 않는다.
     */
    suspend fun scrollNormalized(direction: String, durationMs: Long = 300L): JSONObject {
        val dir = GestureSafeArea.canonicalDirection(direction)
            ?: return errorJson(
                "scroll에는 direction(\"down\"|\"up\"|\"left\"|\"right\")이 필요해요. 예: 아래로 스크롤은 direction=\"down\"",
                retryable = true
            ).put("direction", direction)
        val (w, h) = screenSize()
        val m = mapping()
        val area = gestureSafeArea(w, h)
        val pts = GestureSafeArea.scrollPoints(dir, area)
            ?: return errorJson("scroll direction을 해석하지 못했어요: $direction", retryable = true)
        val run = runSwipeGesture(pts.x1, pts.y1, pts.x2, pts.y2, durationMs, w, h, m)
        if (!run.outcome.ok) {
            val e = errorJson(
                "스크롤 실패: ${run.outcome.reason}. 정규화 (${pts.x1.roundToInt()}, ${pts.y1.roundToInt()})→(${pts.x2.roundToInt()}, ${pts.y2.roundToInt()}) " +
                    "→ 화면 픽셀 (${run.sx}, ${run.sy})→(${run.ex}, ${run.ey}, ${w}×${h}). 화면 상태를 확인한 뒤 다시 시도해 주세요.",
                retryable = true
            )
                .put("reason", run.outcome.reason)
                .put("direction", dir)
                .put("startX", run.sx).put("startY", run.sy)
                .put("endX", run.ex).put("endY", run.ey)
                .put("screenWidth", w).put("screenHeight", h)
                .put("captureRegion", mappingJson(m))
                .put("safeArea", GestureSafeArea.areaJson(area))
            return e
        }
        val label = when (dir) {
            "down" -> "아래로"
            "up" -> "위로"
            "left" -> "왼쪽으로"
            else -> "오른쪽으로"
        }
        val band = GestureSafeArea.scrollBand(area)
        val r = okJson(
            "화면 픽셀 (${run.sx}, ${run.sy})→(${run.ex}, ${run.ey})를 ${run.duration}ms 스와이프해 $label 스크롤했어요. " +
                "정규화 좌표 (${pts.x1.roundToInt()}, ${pts.y1.roundToInt()})→(${pts.x2.roundToInt()}, ${pts.y2.roundToInt()}) " +
                "(안전 밴드 x ${band[0].roundToInt()}~${band[2].roundToInt()}, y ${band[1].roundToInt()}~${band[3].roundToInt()})."
        )
        r.put("direction", dir)
        r.put("startX", run.sx).put("startY", run.sy)
        r.put("endX", run.ex).put("endY", run.ey)
        r.put("normalizedStartX", pts.x1.roundToInt()).put("normalizedStartY", pts.y1.roundToInt())
        r.put("normalizedEndX", pts.x2.roundToInt()).put("normalizedEndY", pts.y2.roundToInt())
        r.put("screenWidth", w).put("screenHeight", h)
        r.put("captureRegion", mappingJson(m))
        r.put("durationMs", run.duration)
        r.put("safeArea", GestureSafeArea.areaJson(area))
        r.put(
            "scrollBand",
            JSONObject()
                .put("left", band[0].roundToInt())
                .put("top", band[1].roundToInt())
                .put("right", band[2].roundToInt())
                .put("bottom", band[3].roundToInt())
        )
        return r
    }

    // ---------------------------------------------------------------- v1.2.2 자유 그리기 (draw_path · draw_shape)

    private data class PreparedStroke(
        val path: Path,
        val durationMs: Long,
        val pointCount: Int,
        val lengthPx: Float,
        val mode: String,
        val closed: Boolean,
        val boundsPx: FloatArray,
        /** v1.2.8-test (code 62): 오버레이 잉크용 정규화 점 배열 [x0,y0,x1,y1,...] 0~1000. */
        val normFlat: FloatArray
    )

    private data class SequenceOutcome(
        val ok: Boolean,
        val completed: Int,
        val failedIndex: Int,
        val reason: String
    )

    private fun isApi30OrNewer(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    // ---------------------------------------------------------------- v1.2.8-test (code 62): 그리기 공통 헬퍼

    /** 현재 포그라운드 패키지명(드로잉 캔버스 앱 자동 감지용). 실패하면 빈 문자열 → 안전하게 OVERLAY. */
    private fun foregroundPackageName(): String = try {
        foregroundAppInfo()?.first.orEmpty()
    } catch (_: Throwable) {
        ""
    }

    /** width_dp(2~10, 기본 4). draw_path 는 width 별칭도 허용하고 draw_shape 는 box width 와 충돌하므로 허용하지 않는다. */
    private fun inkWidthDp(args: JSONObject, allowWidthAlias: Boolean): Float {
        val w = args.optDouble("width_dp", Double.NaN)
        val chosen = when {
            !w.isNaN() -> w
            allowWidthAlias -> args.optDouble("width", Double.NaN)
            else -> Double.NaN
        }
        return InkStyle.clampWidthDp(if (chosen.isNaN()) InkStyle.DEFAULT_WIDTH_DP else chosen.toFloat())
    }

    /** ttl_ms(2~30초, 기본 10초) — hold_ms 별칭 허용. */
    private fun inkHoldMs(args: JSONObject): Long =
        InkStyle.clampHoldMs(args.optLong("ttl_ms", args.optLong("hold_ms", 0L)))

    private fun normFlatOf(points: List<DrawingEngine.Pt>): FloatArray {
        val out = FloatArray(points.size * 2)
        for ((i, pt) in points.withIndex()) {
            out[i * 2] = pt.x
            out[i * 2 + 1] = pt.y
        }
        return out
    }

    /** prepared(화면 픽셀 경로) → 오버레이 잉크 스펙 목록. 획마다 draw-in 시간을 주고 STROKE_GAP_MS 간격으로 시작한다. */
    private fun buildOverlaySpecs(
        prepared: List<PreparedStroke>,
        closed: Boolean,
        smooth: Boolean,
        colorKey: String,
        widthDp: Float,
        holdMs: Long,
        requestedDrawMs: Long?
    ): List<InkStrokeSpec> {
        val specs = ArrayList<InkStrokeSpec>(prepared.size)
        var delay = 0L
        for (s in prepared) {
            val drawMs = requestedDrawMs ?: InkStyle.clampDrawMs(s.durationMs)
            if (specs.isNotEmpty() && delay + drawMs > InkStyle.MAX_TOTAL_DRAW_MS) break
            specs.add(
                InkStrokeSpec(
                    pointsNorm = s.normFlat,
                    closed = closed,
                    smooth = smooth,
                    colorKey = colorKey,
                    widthDp = widthDp,
                    drawMs = drawMs,
                    holdMs = holdMs,
                    startDelayMs = delay
                )
            )
            delay += drawMs + InkStyle.STROKE_GAP_MS
        }
        return specs
    }

    /**
     * Round 6 리뷰(Q5): 화면 가장자리 인셋 — 0/1000 경계 좌표가 엣지/노치에 반쯤 잘리지 않게 12~988 로 클램프.
     * 테스트를 위해 internal.
     */
    internal fun clampDrawNorm(v: Float): Float = if (v.isNaN()) 500f else v.coerceIn(12f, 988f)

    /** 모델이 1점·초단거리(4dp 미만) draw_path 를 보내도 안 보이지 않게 작은 점 원(6dp)으로 바꾼다. */
    private fun degenerateDotPoints(center: DrawingEngine.Pt, radiusPx: Float, maxX: Float, maxY: Float): List<DrawingEngine.Pt> {
        val pts = ArrayList<DrawingEngine.Pt>(8)
        for (i in 0 until 8) {
            val a = Math.toRadians(i * 45.0)
            pts.add(
                DrawingEngine.Pt(
                    (center.x + radiusPx * kotlin.math.cos(a)).toFloat().coerceIn(0f, maxX),
                    (center.y + radiusPx * kotlin.math.sin(a)).toFloat().coerceIn(0f, maxY)
                )
            )
        }
        return pts
    }

    /** 삼성 노트 편집 화면 판별용 편집 툴바 cue(펜·지우개·실행 취소 등). 검색창 EditText 로는 판별하지 않는다. */
    private val noteEditorToolbarCues = listOf(
        "펜", "지우개", "실행 취소", "다시 실행", "형광펜", "필기", "undo", "redo", "eraser", "highlighter", "pen"
    )

    /**
     * Round 8 P1-1: 삼성 노트가 실제 편집 화면인지 편집 툴바 노드(펜·지우개·실행 취소 등)로 판별한다.
     *  - 순수 펜 모드/캔버스에는 EditText 가 없어 거짓 음성이, 목록 검색창에는 EditText 가 있어 거짓 양성이 났다.
     */
    private fun hasNoteEditorToolbarInActiveWindow(): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            while (q.isNotEmpty() && visited < 200) {
                val n = q.removeFirst()
                visited++
                val label = ((n.contentDescription?.toString().orEmpty()) + " " + (n.text?.toString().orEmpty())).lowercase()
                if (label.isNotBlank()) {
                    for (cue in noteEditorToolbarCues) {
                        if (label.contains(cue)) return true
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { q.add(it) }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** 현재 포그라운드가 편집 캔버스 상태인지 — 삼성 노트 목록/검색창에서 TOUCH_CANVAS 로 오발하지 않게. */
    private fun canvasEditorHintFor(pkg: String): Boolean =
        if (DrawingModePolicy.needsEditorHint(pkg)) hasNoteEditorToolbarInActiveWindow() else true

    /**
     * v1.2.2: draw_path — 0~1000 정규화 좌표의 여러 점을 잇는 자유 곡선·대각선·닫힌 윤곽선을 그린다.
     *  - points: [x1,y1,x2,y2,...] (평평 배열 · [[x,y],...] 중첩 배열 · "x,y x,y" 문자열 모두 허용)
     *  - strokes: ["x1,y1 x2,y2 ...", ...] 또는 [[[x,y],...],...] — 여러 획을 순서대로 하나씩 그린다.
     *  - closed=true: 마지막 점을 첫 점과 이어 닫힌 윤곽선 (시작점 방향 4px 겹침으로 틈새 제거)
     *  - smooth=true: 모든 점을 정확히 지나는 Centripetal Catmull-Rom cubicTo 곡선 / false: 직선 연결
     *  - duration_ms: 생략 시 경로 길이(px)·기기 밀도·API 샘플링 주기에 비례해 자동 계산
     *  - v1.2.8-test (code 62): 기본은 화면 위 TYPE_ACCESSIBILITY_OVERLAY 잉크 레이어(어느 앱에서든 보임, 터치 통과).
     *    현재 앱이 실제 드로잉 캔버스(삼성 노트·펜업·갤러리 편집 등)이거나 mode="touch" 면 기존처럼 dispatchGesture 로 캔버스에 직접 그린다.
     *  - color(blue|cyan|amber|red|green|white), width_dp(2~10), ttl_ms(2~30초, 기본 10초), mode("overlay"|"touch", 기본 자동).
     */
    suspend fun drawPathNormalized(args: JSONObject): JSONObject {
        val m = mapping()
        val (dw, dh) = screenSize()
        val closed = args.optBoolean("closed", false)
        val smooth = args.optBoolean("smooth", false)
        val requested = args.optLong("duration_ms", 0L).takeIf { it > 0L }

        val normStrokes = ArrayList<List<DrawingEngine.Pt>>()
        parsePointsArg(firstNonNullArg(args, "points", "path", "line"))?.let {
            if (it.isNotEmpty()) normStrokes.add(it)
        }
        parseStrokesArg(args.opt("strokes"))?.forEach {
            if (it.isNotEmpty()) normStrokes.add(it)
        }
        // swipe 형식(x1,y1,x2,y2)으로 보낸 경우도 2점 직선으로 허용
        if (normStrokes.isEmpty()) {
            val x1 = args.optDouble("x1", Double.NaN)
            val y1 = args.optDouble("y1", Double.NaN)
            val x2 = args.optDouble("x2", Double.NaN)
            val y2 = args.optDouble("y2", Double.NaN)
            if (!x1.isNaN() && !y1.isNaN() && !x2.isNaN() && !y2.isNaN()) {
                normStrokes.add(
                    listOf(
                        DrawingEngine.Pt(x1.toFloat(), y1.toFloat()),
                        DrawingEngine.Pt(x2.toFloat(), y2.toFloat())
                    )
                )
            }
        }
        if (normStrokes.isEmpty()) {
            return errorJson(
                "draw_path에는 points([x1,y1,x2,y2,...] 0~1000 정규화 좌표) 또는 strokes(획 문자열 배열)가 필요해요. 예: points=[100,200,300,400,500,300]",
                retryable = true
            )
        }
        if (normStrokes.size > DrawingEngine.MAX_STROKES) {
            return errorJson(
                "한 번에 그릴 수 있는 획은 ${DrawingEngine.MAX_STROKES}개까지예요. 획을 줄여 다시 호출하세요",
                retryable = false
            )
        }
        if (normStrokes.all { it.isEmpty() }) {
            return errorJson(
                "draw_path의 한 획에는 점이 2개 이상 필요해요. 점 하나만 찍으려면 tap을 쓰세요",
                retryable = true
            )
        }

        val prepared = ArrayList<PreparedStroke>()
        val api30 = isApi30OrNewer()
        val density = resources.displayMetrics.density
        val maxX = (m.displayW - 1).toFloat().coerceAtLeast(0f)
        val maxY = (m.displayH - 1).toFloat().coerceAtLeast(0f)

        for (normPts in normStrokes) {
            if (normPts.size < 1) continue
            val safeNorm = if (normPts.size == 1) listOf(normPts[0], normPts[0]) else normPts
            val pxPts = safeNorm.map {
                DrawingEngine.Pt(
                    normToPxX(clampDrawNorm(it.x), m),
                    normToPxY(clampDrawNorm(it.y), m)
                )
            }
            val clean = DrawingEngine.cleanPoints(pxPts)
            var pts = if (clean.size >= 2) clean else listOf(pxPts[0], pxPts[pxPts.lastIndex])
            var strokePath = buildDrawPath(pts, closed, smooth, maxX, maxY)
            var len = PathMeasure(strokePath, false).length
            if (len < 4f * density) {
                // 퇴화 입력(1점·초단거리) → 6dp 점으로 폴백(Round 6 Q5)
                pts = degenerateDotPoints(pts[0], 3f * density, maxX, maxY)
                strokePath = buildDrawPath(pts, true, false, maxX, maxY)
                len = PathMeasure(strokePath, false).length
            }
            if (len < 0.5f) continue
            val path = strokePath
            val modeName = DrawingEngine.modeForStroke(pts.size, smooth)
            val dur = requested?.let { DrawingEngine.clampDurationMs(it, api30) }
                ?: DrawingEngine.autoDurationMs(len, density, modeName, api30)
            var minX = Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxXv = -Float.MAX_VALUE
            var maxYv = -Float.MAX_VALUE
            for (p in pts) {
                if (p.x < minX) minX = p.x
                if (p.x > maxXv) maxXv = p.x
                if (p.y < minY) minY = p.y
                if (p.y > maxYv) maxYv = p.y
            }
            val cleanNorm = DrawingEngine.cleanPoints(safeNorm).let { if (it.size >= 2) it else safeNorm }
                .map { DrawingEngine.Pt(clampDrawNorm(it.x), clampDrawNorm(it.y)) }
            prepared.add(
                PreparedStroke(
                    path = path,
                    durationMs = dur,
                    pointCount = pts.size,
                    lengthPx = len,
                    mode = modeName.name.lowercase(),
                    closed = closed,
                    boundsPx = floatArrayOf(minX, minY, maxXv, maxYv),
                    normFlat = normFlatOf(cleanNorm)
                )
            )
        }

        if (prepared.isEmpty()) {
            return errorJson(
                "그릴 수 있는 경로가 없어요. points의 점들이 모두 같은 위치이거나 범위를 벗어났어요. 0~1000 정규화 좌표로 다시 보내 주세요",
                retryable = true
            )
        }

        val fgPkg = foregroundPackageName()
        val drawMode = DrawingModePolicy.resolve(
            args.optString("mode", ""), fgPkg, canvasEditorHintFor(fgPkg)
        )
        val colorKey = InkStyle.canonicalColor(args.optString("color", InkStyle.DEFAULT_COLOR))
        val widthDp = inkWidthDp(args, allowWidthAlias = true)
        val holdMs = inkHoldMs(args)
        val requestedDraw = requested?.let { InkStyle.clampDrawMs(it) }
        val overlayMode = drawMode == DrawingModePolicy.Mode.OVERLAY

        if (overlayMode) {
            val specs = buildOverlaySpecs(prepared, closed, smooth, colorKey, widthDp, holdMs, requestedDraw)
            val shown = try {
                SkyForegroundService.instance?.showInk(specs) ?: false
            } catch (_: Throwable) {
                false
            }
            if (!shown) {
                return errorJson(
                    "화면에 그림을 표시하지 못했어요. 세션이 실행 중인지 확인해 주세요",
                    retryable = true
                )
            }
        } else {
            val outcome = dispatchStrokeSequence(prepared)
            if (!outcome.ok) {
                return errorJson(
                    "그리기 실패: ${outcome.reason}. ${outcome.completed}/${prepared.size}획 완료 후 ${outcome.failedIndex + 1}번째 획에서 멈췄어요. 화면 상태를 확인하고 필요하면 나머지 획을 다시 draw_path로 그려 주세요.",
                    retryable = true
                )
                    .put("failedStroke", outcome.failedIndex)
                    .put("completedStrokes", outcome.completed)
                    .put("totalStrokes", prepared.size)
                    .put("reason", outcome.reason)
                    .put("screenWidth", dw)
                    .put("screenHeight", dh)
                    .put("captureRegion", mappingJson(m))
            }
        }

        val details = JSONArray()
        var totalPoints = 0
        var totalDuration = 0L
        var totalLength = 0f
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxXv = -Float.MAX_VALUE
        var maxYv = -Float.MAX_VALUE
        for ((i, s) in prepared.withIndex()) {
            val strokeDur = if (overlayMode) (requestedDraw ?: InkStyle.clampDrawMs(s.durationMs)) else s.durationMs
            val o = JSONObject()
                .put("index", i)
                .put("points", s.pointCount)
                .put("lengthPx", s.lengthPx.roundToInt())
                .put("durationMs", strokeDur)
                .put("mode", s.mode)
                .put("closed", s.closed)
                .put(
                    "boundsPx",
                    JSONArray().put(s.boundsPx[0].roundToInt()).put(s.boundsPx[1].roundToInt())
                        .put(s.boundsPx[2].roundToInt()).put(s.boundsPx[3].roundToInt())
                )
            details.put(o)
            totalPoints += s.pointCount
            totalDuration += strokeDur
            totalLength += s.lengthPx
            if (s.boundsPx[0] < minX) minX = s.boundsPx[0]
            if (s.boundsPx[1] < minY) minY = s.boundsPx[1]
            if (s.boundsPx[2] > maxXv) maxXv = s.boundsPx[2]
            if (s.boundsPx[3] > maxYv) maxYv = s.boundsPx[3]
        }
        val (capW, capH) = try {
            SkyForegroundService.instance?.currentCaptureSize() ?: (dw to dh)
        } catch (_: Throwable) {
            dw to dh
        }
        val r = okJson(
            "화면에 ${prepared.size}획(점 ${totalPoints}개, 전체 ${totalDuration}ms)을 그렸어요. " +
                "그린 영역은 화면 픽셀 (${minX.roundToInt()},${minY.roundToInt()})~(${maxXv.roundToInt()},${maxYv.roundToInt()}), " +
                "정규화 (${pxToNormX(minX, m)},${pxToNormY(minY, m)})~(${pxToNormX(maxXv, m)},${pxToNormY(maxYv, m)})입니다. " +
                "최신 화면 캡처를 보고 요청한 위치·크기와 맞는지 확인하세요."
        )
        r.put("strokes", prepared.size)
        r.put("totalPoints", totalPoints)
        r.put("totalLengthPx", totalLength.roundToInt())
        r.put("totalDurationMs", totalDuration)
        r.put("strokeDetails", details)
        r.put("mode", if (overlayMode) "overlay" else "touch")
        r.put("rendered", if (overlayMode) "ink_overlay" else "gesture")
        r.put("color", colorKey)
        r.put("widthDp", widthDp)
        r.put("ttlMs", holdMs)
        r.put(
            "drawnBoundsPx",
            JSONArray().put(minX.roundToInt()).put(minY.roundToInt())
                .put(maxXv.roundToInt()).put(maxYv.roundToInt())
        )
        r.put(
            "drawnBoundsNormalized",
            JSONArray().put(pxToNormX(minX, m)).put(pxToNormY(minY, m))
                .put(pxToNormX(maxXv, m)).put(pxToNormY(maxYv, m))
        )
        r.put("screenWidth", dw).put("screenHeight", dh)
        r.put("captureWidth", capW).put("captureHeight", capH)
        r.put("captureRegion", mappingJson(m))
        return r
    }

    /**
     * v1.2.2: draw_shape — 지정한 0~1000 정규화 박스(x,y=중심, width·height=박스 크기)에 도형 윤곽선을
     * 화면 픽셀 기준으로 정확히 맞춰 그린다. (circle는 항상 픽셀 기준 진원 → 정규화 종횡비 왜곡 없음)
     * v1.2.8-test (code 62): arrow 추가(to_x,to_y 있으면 x,y=꼬리→to_x,to_y=촉, 없으면 박스 ↘ 꼬리→↗ 촉 + rotation),
     * 기본은 오버레이 잉크 · 드로잉 캔버스 앱/mode="touch" 만 실제 dispatchGesture.
     */
    suspend fun drawShapeNormalized(args: JSONObject): JSONObject {
        val m = mapping()
        val (dw, dh) = screenSize()
        val shapeRaw = args.optString("shape", args.optString("name", "circle"))
        val nxD = args.optDouble("x", Double.NaN)
        val nyD = args.optDouble("y", Double.NaN)
        if (nxD.isNaN() || nyD.isNaN()) {
            return errorJson(
                "draw_shape에는 도형 중심 x, y(0~1000 정규화 좌표)가 필요해요. 예: 동그라미 중심이면 x=500, y=500",
                retryable = true
            )
        }
        val nx = nxD.toFloat().coerceIn(0f, 1000f)
        val ny = nyD.toFloat().coerceIn(0f, 1000f)
        val requestedW = args.optDouble("width", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }?.toFloat()?.coerceIn(1f, 1000f)
        val requestedH = args.optDouble("height", Double.NaN)
            .takeIf { !it.isNaN() && it > 0.0 }?.toFloat()?.coerceIn(1f, 1000f)
        val widthNorm = requestedW ?: 400f
        val cx = normToPxX(nx, m)
        val cy = normToPxY(ny, m)
        val leftEdge = normToPxX((nx - widthNorm / 2f).coerceIn(0f, 1000f), m)
        val rightEdge = normToPxX((nx + widthNorm / 2f).coerceIn(0f, 1000f), m)
        val boxW = kotlin.math.abs(rightEdge - leftEdge).coerceAtLeast(2f)
        val boxH = if (requestedH != null) {
            val topEdge = normToPxY((ny - requestedH / 2f).coerceIn(0f, 1000f), m)
            val bottomEdge = normToPxY((ny + requestedH / 2f).coerceIn(0f, 1000f), m)
            kotlin.math.abs(bottomEdge - topEdge).coerceAtLeast(2f)
        } else {
            // height 생략: width와 '같은 픽셀 크기' → 정규화 종횡비와 무관하게 진원·정사각형
            boxW
        }
        val left = cx - boxW / 2f
        val right = cx + boxW / 2f
        val top = cy - boxH / 2f
        val bottom = cy + boxH / 2f
        val rotation = args.optDouble("rotation", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f
        val sides = args.optInt("sides", 6)
        val spikes = args.optInt("spikes", args.optInt("points", 5))
        val innerRatio = args.optDouble("inner_ratio", 0.4).toFloat().takeIf { it.isFinite() } ?: 0.4f
        val maxX = (m.displayW - 1).toFloat().coerceAtLeast(0f)
        val maxY = (m.displayH - 1).toFloat().coerceAtLeast(0f)
        val api30 = isApi30OrNewer()
        val density = resources.displayMetrics.density
        val requested = args.optLong("duration_ms", 0L).takeIf { it > 0L }
        val requestedDraw = requested?.let { InkStyle.clampDrawMs(it) }

        val canonical = DrawingEngine.canonicalShape(shapeRaw)
        val prepared = ArrayList<PreparedStroke>()

        fun preparePx(pts: List<DrawingEngine.Pt>, closed: Boolean, smooth: Boolean, durOverride: Long? = null): PreparedStroke? {
            val clean = DrawingEngine.cleanPoints(pts)
            if (clean.size < 2) return null
            val path = buildDrawPath(clean, closed, smooth, maxX, maxY)
            val len = PathMeasure(path, false).length
            if (len < 0.5f) return null
            val modeName = DrawingEngine.modeForStroke(clean.size, smooth)
            val dur = durOverride ?: (requested?.let { DrawingEngine.clampDurationMs(it, api30) }
                ?: DrawingEngine.autoDurationMs(len, density, modeName, api30))
            var mnX = Float.MAX_VALUE
            var mnY = Float.MAX_VALUE
            var mxX = -Float.MAX_VALUE
            var mxY = -Float.MAX_VALUE
            for (p in clean) {
                if (p.x < mnX) mnX = p.x
                if (p.x > mxX) mxX = p.x
                if (p.y < mnY) mnY = p.y
                if (p.y > mxY) mxY = p.y
            }
            val normPts = clean.map { DrawingEngine.Pt(pxToNormX(it.x, m).toFloat(), pxToNormY(it.y, m).toFloat()) }
            return PreparedStroke(
                path = path,
                durationMs = dur,
                pointCount = clean.size,
                lengthPx = len,
                mode = modeName.name.lowercase(),
                closed = closed,
                boundsPx = floatArrayOf(mnX, mnY, mxX, mxY),
                normFlat = normFlatOf(normPts)
            )
        }

        if (canonical == "arrow") {
            val toX = args.optDouble("to_x", Double.NaN)
            val toY = args.optDouble("to_y", Double.NaN)
            val capMin = InkStyle.ARROW_HEAD_MIN_DP * density
            val capMax = InkStyle.ARROW_HEAD_MAX_DP * density
            val geo = if (!toX.isNaN() && !toY.isNaN()) {
                val tailPx = DrawingEngine.Pt(normToPxX(nx, m), normToPxY(ny, m))
                val tipPx = DrawingEngine.Pt(
                    normToPxX(clampDrawNorm(toX.toFloat()), m),
                    normToPxY(clampDrawNorm(toY.toFloat()), m)
                )
                InkStyle.arrowFromPoints(tailPx, tipPx, maxX, maxY, capMin, capMax)
            } else {
                InkStyle.arrowGeometry(left, top, right, bottom, rotation, maxX, maxY, capMin, capMax)
            }
            preparePx(listOf(geo.tail, geo.tip), closed = false, smooth = false)?.let { prepared.add(it) }
            preparePx(listOf(geo.wing1, geo.tip, geo.wing2), closed = false, smooth = false)?.let { prepared.add(it) }
        } else {
            val shape = DrawingEngine.shapeOutline(
                shapeRaw, left, top, right, bottom, rotation, sides, spikes, innerRatio, maxX, maxY
            )
            preparePx(shape.points, shape.closed, shape.smooth)?.let { prepared.add(it) }
        }

        if (prepared.isEmpty()) {
            return errorJson(
                "도형을 만들지 못했어요. shape 이름($shapeRaw)과 x, y, width, height를 확인하세요",
                retryable = true
            )
        }

        val fgPkg = foregroundPackageName()
        val drawMode = DrawingModePolicy.resolve(
            args.optString("mode", ""), fgPkg, canvasEditorHintFor(fgPkg)
        )
        val colorKey = InkStyle.canonicalColor(args.optString("color", InkStyle.DEFAULT_COLOR))
        val widthDp = inkWidthDp(args, allowWidthAlias = false)
        val holdMs = inkHoldMs(args)
        val overlayMode = drawMode == DrawingModePolicy.Mode.OVERLAY

        if (overlayMode) {
            val specs: List<InkStrokeSpec> = if (canonical == "arrow" && prepared.size == 2) {
                val shaft = prepared[0]
                val head = prepared[1]
                val baseDraw = requestedDraw ?: InkStyle.clampDrawMs(shaft.durationMs)
                val headDelay = (baseDraw * InkStyle.ARROW_HEAD_START_FRAC).toLong()
                // 머리는 샤프트 68% 지점에서 시작해 32% 동안 → 전체 draw-in(100%) 안에 정확히 끝난다.
                val headDraw = (baseDraw * InkStyle.ARROW_HEAD_DRAW_FRAC).toLong().coerceAtLeast(60L)
                listOf(
                    InkStrokeSpec(shaft.normFlat, false, false, colorKey, widthDp, baseDraw, holdMs, 0L),
                    InkStrokeSpec(head.normFlat, false, false, colorKey, widthDp, headDraw, holdMs, headDelay)
                )
            } else {
                buildOverlaySpecs(prepared, prepared[0].closed, smoothArg(args), colorKey, widthDp, holdMs, requestedDraw)
            }
            val shown = try {
                SkyForegroundService.instance?.showInk(specs) ?: false
            } catch (_: Throwable) {
                false
            }
            if (!shown) {
                return errorJson("화면에 도형을 표시하지 못했어요. 세션이 실행 중인지 확인해 주세요", retryable = true)
            }
        } else {
            val outcome = dispatchStrokeSequence(prepared)
            if (!outcome.ok) {
                return errorJson(
                    "도형 그리기 실패: ${outcome.reason}. 화면 상태를 확인한 뒤 다시 시도해 주세요.",
                    retryable = true
                )
                    .put("reason", outcome.reason)
                    .put("screenWidth", dw)
                    .put("screenHeight", dh)
                    .put("captureRegion", mappingJson(m))
            }
        }

        val dur = if (overlayMode) (requestedDraw ?: InkStyle.clampDrawMs(prepared[0].durationMs)) else prepared[0].durationMs
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxXv = -Float.MAX_VALUE
        var maxYv = -Float.MAX_VALUE
        var totalPoints = 0
        var totalLength = 0f
        for (s in prepared) {
            totalPoints += s.pointCount
            totalLength += s.lengthPx
            if (s.boundsPx[0] < minX) minX = s.boundsPx[0]
            if (s.boundsPx[1] < minY) minY = s.boundsPx[1]
            if (s.boundsPx[2] > maxXv) maxXv = s.boundsPx[2]
            if (s.boundsPx[3] > maxYv) maxYv = s.boundsPx[3]
        }
        val (capW, capH) = try {
            SkyForegroundService.instance?.currentCaptureSize() ?: (dw to dh)
        } catch (_: Throwable) {
            dw to dh
        }
        val r = okJson(
            "화면에 ${canonical} 도형 윤곽선을 ${dur}ms 동안 그렸어요. " +
                "박스: 중심 픽셀 (${cx.roundToInt()}, ${cy.roundToInt()}), 크기 ${boxW.roundToInt()}×${boxH.roundToInt()}px " +
                "(화면 픽셀 ${minX.roundToInt()},${minY.roundToInt()}~${maxXv.roundToInt()},${maxYv.roundToInt()}). " +
                "최신 화면 캡처를 보고 요청한 위치·크기와 맞는지 확인하세요."
        )
        r.put("shape", canonical)
        r.put("points", totalPoints)
        r.put("lengthPx", totalLength.roundToInt())
        r.put("durationMs", dur)
        r.put("mode", prepared[0].mode)
        r.put("drawMode", if (overlayMode) "overlay" else "touch")
        r.put("rendered", if (overlayMode) "ink_overlay" else "gesture")
        r.put("color", colorKey)
        r.put("widthDp", widthDp)
        r.put("ttlMs", holdMs)
        r.put("closed", prepared[0].closed)
        r.put(
            "boxPx",
            JSONArray().put(left.roundToInt()).put(top.roundToInt())
                .put(right.roundToInt()).put(bottom.roundToInt())
        )
        r.put(
            "drawnBoundsPx",
            JSONArray().put(minX.roundToInt()).put(minY.roundToInt())
                .put(maxXv.roundToInt()).put(maxYv.roundToInt())
        )
        r.put(
            "drawnBoundsNormalized",
            JSONArray().put(pxToNormX(minX, m)).put(pxToNormY(minY, m))
                .put(pxToNormX(maxXv, m)).put(pxToNormY(maxYv, m))
        )
        r.put("screenWidth", dw).put("screenHeight", dh)
        r.put("captureWidth", capW).put("captureHeight", capH)
        r.put("captureRegion", mappingJson(m))
        return r
    }

    /** draw_shape 에 smooth 인자가 없으면 false(도형은 기본 직선/곡선 샘플). 추후 확장 여지용. */
    private fun smoothArg(args: JSONObject): Boolean = args.optBoolean("smooth", false)

    private fun firstNonNullArg(args: JSONObject, vararg keys: String): Any? {
        for (k in keys) {
            val v = args.opt(k) ?: continue
            if (v == JSONObject.NULL) continue
            if (v is String && v.isBlank()) continue
            if (v is JSONArray && v.length() == 0) continue
            return v
        }
        return null
    }

    private fun parsePointsArg(v: Any?): List<DrawingEngine.Pt>? = when (v) {
        null, JSONObject.NULL -> null
        is JSONArray -> parsePointArray(v)
        is String -> DrawingEngine.parsePointString(v)
        else -> null
    }

    /** [x,y,x,y,...] · [[x,y],...] · [{"x":..,"y":..},...] · ["x,y", ...] 모두 점 목록으로 변환 */
    private fun parsePointArray(arr: JSONArray): List<DrawingEngine.Pt> {
        if (arr.length() == 0) return emptyList()
        val first = arr.opt(0)
        val out = ArrayList<DrawingEngine.Pt>()
        if (first is JSONArray) {
            for (i in 0 until arr.length()) {
                val pair = arr.optJSONArray(i) ?: continue
                val x = pair.optDouble(0, Double.NaN)
                val y = pair.optDouble(1, Double.NaN)
                if (!x.isNaN() && !y.isNaN()) out.add(DrawingEngine.Pt(x.toFloat(), y.toFloat()))
            }
            return out
        }
        if (first is JSONObject) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val x = o.optDouble("x", Double.NaN)
                val y = o.optDouble("y", Double.NaN)
                if (!x.isNaN() && !y.isNaN()) out.add(DrawingEngine.Pt(x.toFloat(), y.toFloat()))
            }
            return out
        }
        if (first is String) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "")
                out.addAll(DrawingEngine.parsePointString(s.replace(';', ' ')))
            }
            return out
        }
        val nums = ArrayList<Float>()
        for (i in 0 until arr.length()) {
            val d = arr.optDouble(i, Double.NaN)
            if (!d.isNaN() && d.isFinite()) nums.add(d.toFloat())
        }
        var i = 0
        while (i + 1 < nums.size) {
            out.add(DrawingEngine.Pt(nums[i], nums[i + 1]))
            i += 2
        }
        return out
    }

    /** strokes: ["x1,y1 x2,y2 ...", ...] · [[[x,y],...], ...] · [[x,y,x,y], ...] */
    private fun parseStrokesArg(v: Any?): List<List<DrawingEngine.Pt>>? {
        when (v) {
            null, JSONObject.NULL -> return null
            is String -> {
                val parts = v.split(';', '|', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                val list = parts.map { DrawingEngine.parsePointString(it) }.filter { it.isNotEmpty() }
                return if (list.isEmpty()) null else list
            }
            is JSONArray -> {
                if (v.length() == 0) return null
                val first = v.opt(0)
                if (first is String) {
                    val list = ArrayList<List<DrawingEngine.Pt>>()
                    for (i in 0 until v.length()) {
                        val s = v.optString(i, "")
                        val pts = DrawingEngine.parsePointString(s.replace(';', ' '))
                        if (pts.isNotEmpty()) list.add(pts)
                    }
                    return if (list.isEmpty()) null else list
                }
                if (first is JSONArray || first is JSONObject) {
                    val list = ArrayList<List<DrawingEngine.Pt>>()
                    for (i in 0 until v.length()) {
                        val item = v.opt(i)
                        val pts = parsePointsArg(item) ?: continue
                        if (pts.isNotEmpty()) list.add(pts)
                    }
                    return if (list.isEmpty()) null else list
                }
                val pts = parsePointArray(v)
                return if (pts.isEmpty()) null else listOf(pts)
            }
            is JSONObject -> {
                val pts = parsePointsArg(v.opt("points")) ?: return null
                return if (pts.isEmpty()) null else listOf(pts)
            }
            else -> return null
        }
    }

    /**
     * 화면 픽셀 점 목록 → 단일 contour Path.
     *  - smooth=true & 3점 이상: Centripetal Catmull-Rom → cubicTo (모든 점을 정확히 지남)
     *  - 그 외: lineTo 직선 연결
     *  - closed: 마지막 점 → 첫 점으로 닫고, 시작점 방향으로 4px 겹쳐 이어 그려 틈새/꼬리 튐 방지
     *  - 모든 좌표·제어점은 [0, maxX]×[0, maxY] 클램프 (AOSP: Path bounds 음수 금지)
     */
    private fun buildDrawPath(
        points: List<DrawingEngine.Pt>,
        closed: Boolean,
        smooth: Boolean,
        maxX: Float,
        maxY: Float
    ): Path {
        val path = Path()
        val pts = points.map {
            DrawingEngine.Pt(it.x.coerceIn(0f, maxX), it.y.coerceIn(0f, maxY))
        }
        if (pts.isEmpty()) return path
        path.moveTo(pts[0].x, pts[0].y)
        if (pts.size == 1) {
            path.lineTo((pts[0].x + 1f).coerceAtMost(maxX), pts[0].y)
            return path
        }
        if (smooth && pts.size >= 3) {
            val segs = DrawingEngine.catmullRomSegments(pts, closed, maxX, maxY)
            if (segs.isNotEmpty()) {
                for (seg in segs) {
                    path.cubicTo(seg.c1.x, seg.c1.y, seg.c2.x, seg.c2.y, seg.end.x, seg.end.y)
                }
                if (closed) addClosedOverlap(path, pts, maxX, maxY)
                return path
            }
        }
        for (i in 1 until pts.size) path.lineTo(pts[i].x, pts[i].y)
        if (closed) {
            path.lineTo(pts[0].x, pts[0].y)
            addClosedOverlap(path, pts, maxX, maxY)
        }
        return path
    }

    private fun addClosedOverlap(path: Path, pts: List<DrawingEngine.Pt>, maxX: Float, maxY: Float) {
        if (pts.size < 2) return
        val dx = pts[1].x - pts[0].x
        val dy = pts[1].y - pts[0].y
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 0.5f) return
        val ratio = (DrawingEngine.CLOSED_OVERLAP_PX / len).coerceAtMost(0.5f)
        path.lineTo(
            (pts[0].x + dx * ratio).coerceIn(0f, maxX),
            (pts[0].y + dy * ratio).coerceIn(0f, maxY)
        )
    }

    /**
     * v1.2.2: 여러 획을 순서대로 하나씩 dispatchGesture 한다.
     *  - 오버레이 터치 통과(FLAG_NOT_TOUCHABLE)는 전체 드로잉 전후 1회만 토글한다.
     *  - 획 완료(onCompleted) 후 60ms 간격 — 너무 짧으면(20ms 미만) 일부 Android 14/15 기기에서 터치가 씹히고
     *    그림 앱 Undo/레이어 커밋과 충돌할 수 있다. (제미나이 협업 + AOSP MotionEventInjector 대조)
     *  - 획마다 별도 dispatchGesture(ACTION_DOWN→MOVE→ACTION_UP)를 쓴다. continueStroke 체이닝은 일부 기기에서
     *    onCancelled/잉크 뭉침이 보고되어 쓰지 않는다.
     */
    private suspend fun dispatchStrokeSequence(strokes: List<PreparedStroke>): SequenceOutcome {
        return gestureMutex.withLock {
            val svc = SkyForegroundService.instance
            val gen = passThroughGen.incrementAndGet()
            svc?.setAiGesturePassThrough(true)
            var completed = 0
            var failedIndex = -1
            var reason = "onCompleted"
            var ok = true
            try {
                for ((index, stroke) in strokes.withIndex()) {
                    try {
                        svc?.showPathTrace(stroke.path, stroke.durationMs)
                    } catch (_: Throwable) {
                    }
                    val result = withContext(Dispatchers.Main.immediate) {
                        dispatchGestureAndAwait(stroke.path, stroke.durationMs)
                    }
                    if (!result.ok) {
                        ok = false
                        failedIndex = index
                        reason = result.reason
                        break
                    }
                    completed++
                    if (index < strokes.lastIndex) {
                        delay(STROKE_GAP_MS)
                    }
                }
                if (ok) delay(ACTION_SETTLE_MS)
                SequenceOutcome(ok, completed, failedIndex, reason)
            } finally {
                // v1.2.8-test (code 59) #5: 80ms 유지 후 복원을 gestureMutex 밖 비동기 타이머로 돌린다(블로킹 제거).
                schedulePassThroughRelease(gen, svc)
            }
        }
    }

    /** v1.2.8-test (code 59) #5: 제스처 후 80ms 뒤 패스스루를 비동기로 복원한다(새 제스처가 시작됐으면 넘긴다). */
    private fun schedulePassThroughRelease(gen: Long, svc: SkyForegroundService? = SkyForegroundService.instance) {
        if (svc == null) return
        gestureMainHandler.postDelayed({
            try {
                if (passThroughGen.get() == gen) svc.setAiGesturePassThrough(false)
            } catch (_: Throwable) {
            }
        }, GESTURE_PASS_THROUGH_HOLD_MS)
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
        return gestureMutex.withLock {
            val svc = SkyForegroundService.instance
            // v1.2.8-test (code 60): code 59 의 '배지 영역과 겹칠 때만 패스스루'를 되돌하고 항상 패스스루를 켠다.
            //  배지·채팅창 사각형이 레이아웃·IME 이동으로 한 박자 늦으면 배지가 터치를 가로채 엉뚱한 채팅이 열릴 수 있다.
            //  비용은 토글+24ms 정도로 작고, 항상 차단하는 편이 안전하다. 해제는 80ms 후 비동기(세대 카운터).
            val gen = passThroughGen.incrementAndGet()
            svc?.setAiGesturePassThrough(true)
            // v1.2.7-test (code 49): 배지 창 FLAG_NOT_TOUCHABLE 변경이 WindowManager→InputDispatcher 에
            // 반영되기까지 1~2 VSync 가 걸린다. 그 틈에 제스처를 쏘면 배지 창 주변 탭이 배지에 가로채일 수 있어
            // 한 프레임 남짓(24ms) 기다린 뒤 쏜다.
            // v1.2.8-test (code 61): 대기(delay) 중에 바지인으로 코루틴이 취소돼도 반드시 패스스루를 풀도록
            //  delay + 제스처 전체를 try/finally 로 감쌌다(예전에는 이 구간 취소 시 배지가 영구 터치 불가가 됐다).
            try {
                try {
                    delay(PASS_THROUGH_SETTLE_MS)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                }
                withContext(Dispatchers.Main.immediate) {
                    dispatchGestureAndAwait(path, strokeMs)
                }
            } finally {
                // v1.2.8-test (code 59) #5: 80ms 유지 후 복원을 비동기 타이머로 돌린다(제스처 응답을 막지 않음).
                schedulePassThroughRelease(gen, svc)
            }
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
        val label: String,
        val windowIndex: Int = -1
    )

    /** v1.2.7-test (code 52): tap_text 일치 하나의 res_id(클릭 가능한 노드 우선). */
    private fun matchResId(m: NodeMatch): String = try {
        (findClickableSelfOrAncestor(m.node) ?: m.node).viewIdResourceName?.substringAfterLast('/') ?: ""
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.7-test (code 52): tap_text 일치 하나의 영역(zone). */
    private fun matchZone(m: NodeMatch, scan: WindowScan, w: Int, h: Int, mp: CoordinateSpace.Mapping): String = try {
        UiDuplicateDisambiguator.zoneOf(
            pxToNormX(m.rect.left.toFloat(), mp), pxToNormY(m.rect.top.toFloat(), mp),
            pxToNormX(m.rect.right.toFloat(), mp), pxToNormY(m.rect.bottom.toFloat(), mp),
            isModalWindow(scan, m.windowIndex, w, h)
        )
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.7-test (code 52): tap_text 일치 하나의 행 맥락(row_context). */
    private fun matchRowContext(m: NodeMatch, w: Int, h: Int): String = try {
        val t = if (m.node.isPassword) "" else m.node.text?.toString()?.trim().orEmpty()
        val d = if (m.node.isPassword) "" else m.node.contentDescription?.toString()?.trim().orEmpty()
        rowContextFor(m.node, t, d, w, h)
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.7-test (code 52): tap_text 후보 하나 -> 모델 안내용 JSON(tap_id·zone·row_context·center·ordinal). */
    private fun textMatchCandidateJson(
        d: UiDuplicateDisambiguator.TextMatch,
        meta: UiDuplicateDisambiguator.Meta?,
        mp: CoordinateSpace.Mapping,
        score: Int? = null
    ): JSONObject {
        val o = JSONObject()
        o.put("matched_index", d.index)
        if (d.label.isNotBlank()) o.put("label", d.label.take(80))
        if (d.resId.isNotBlank()) o.put("res_id", d.resId.take(60))
        o.put("score", score ?: d.score)
        o.put("clickable", d.clickable)
        o.put("center", JSONArray().put(d.centerX).put(d.centerY))
        o.put("bounds", JSONArray().put(d.left).put(d.top).put(d.right).put(d.bottom))
        val zone = meta?.zone.orEmpty()
        if (zone.isNotBlank()) o.put("zone", zone)
        val ctx = meta?.rowContext.orEmpty()
        if (ctx.isNotBlank()) o.put("row_context", ctx.take(60))
        if (meta != null && meta.duplicate) {
            o.put("same_key_index", meta.sameKeyIndex)
            o.put("same_key_count", meta.sameKeyCount)
            if (meta.duplicateGroup.isNotBlank()) o.put("duplicate_group", meta.duplicateGroup)
            if (meta.ordinal.isNotBlank()) o.put("ordinal", meta.ordinal)
        }
        val tapId = findTapIdForNorm(d.centerX, d.centerY, d.resId, d.label, ctx)
        if (tapId > 0) o.put("tap_id", tapId)
        return o
    }

    /** v1.2.7-test (code 52): 0~1000 정규화 중심·res_id·라벨·행 맥락으로 현재 somMap 의 tap_id 를 찾는다. */
    private fun findTapIdForNorm(cx: Int, cy: Int, resId: String, label: String, rowContext: String = ""): Int {
        return try {
            val rid = resId.trim()
            val lbl = label.trim().take(40)
            val ctx = rowContext.trim()
            val items = somMap.activeItems(SystemClock.uptimeMillis())
            var best = 0
            var bestScore = Long.MAX_VALUE
            for (s in items) {
                val dist = kotlin.math.abs(s.centerX - cx) + kotlin.math.abs(s.centerY - cy)
                if (dist > TAP_ID_MATCH_NORM) continue
                val ridMatch = rid.isNotEmpty() && s.resId.trim().equals(rid, ignoreCase = true)
                val lblMatch = lbl.isNotEmpty() && s.label.trim().take(40).equals(lbl, ignoreCase = true)
                if (rid.isNotEmpty() && lbl.isNotEmpty()) {
                    if (!(ridMatch && lblMatch)) continue
                } else if (rid.isNotEmpty()) {
                    if (!ridMatch) continue
                } else if (lbl.isNotEmpty()) {
                    if (!lblMatch) continue
                }
                // 같은 모양이 여러 개면 행 맥락이 맞는 쪽을 고른다.
                val ctxMismatch = ctx.isNotEmpty() && s.rowContext.isNotBlank() &&
                    !UiDuplicateDisambiguator.rowContextCompatible(ctx, s.rowContext)
                var score = dist.toLong()
                if (ctxMismatch) score += 1000L
                if (score < bestScore) {
                    bestScore = score
                    best = s.id
                }
            }
            best
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * text 뿐 아니라 contentDescription까지 검색해 일치/포함 노드를 찾고,
     * 1) visibleToUser인 노드 또는 클릭 가능한 부모까지 타고 올라가 ACTION_CLICK 시도
     * 2) 실패하거나 클릭 가능한 부모가 없으면 boundsInScreen 중심 좌표에 dispatchGesture(60ms) 폴백
     */
    suspend fun tapText(query: String, index: Int = -1, scopeProfile: ActionScopeGuard.Profile? = null): JSONObject {
        val q = query.trim()
        if (q.isEmpty()) return errorJson("tap_text에는 text가 필요해요", retryable = false)

        // v1.2.7-test (code 50): Z-order·가림 필터를 거친 창만 검색하고 "visible 무시 2차 패스"는 삭제했다.
        //  (code 49까지는 가려진 뒤 창·숨김 노드를 찾아내 ACTION_CLICK 을 꽂아 화면에 없는 동작이 일어났다)
        val scan = scanWindows()
        if (scan.roots.isEmpty()) {
            return errorJson("활성 화면을 읽을 수 없어요. 접근성 서비스가 켜져 있는지 확인해 주세요.", retryable = true)
        }

        val (w, h) = screenSize()
        val mp = mapping()
        val screenRect = Rect(0, 0, w, h)
        val matches = mutableListOf<NodeMatch>()
        val counter = intArrayOf(0)

        // visibleToUser 이고 상위 창에 가리지 않았으며 키보드 위에 있는 노드만.
        for ((winIndex, root) in scan.roots) {
            collectMatches(
                root, q, matches, 0, counter, screenRect,
                requireVisible = true, windowIndex = winIndex,
                occluders = scan.occludersFor(winIndex), imeTop = scan.imeTop
            )
            if (matches.size >= MAX_MATCHES) break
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
        // v1.2.7-test (code 52): 같은 라벨·모양의 서로 다른 버튼이 여러 개면 첫 번째를 찍지 않는다.
        val textMatches = sorted.mapIndexed { i, m ->
            UiDuplicateDisambiguator.TextMatch(
                index = i,
                label = m.label.take(80),
                resId = matchResId(m),
                score = m.score,
                clickable = m.clickableAncestor,
                left = pxToNormX(m.rect.left.toFloat(), mp),
                top = pxToNormY(m.rect.top.toFloat(), mp),
                right = pxToNormX(m.rect.right.toFloat(), mp),
                bottom = pxToNormY(m.rect.bottom.toFloat(), mp),
                centerX = pxToNormX(m.rect.exactCenterX(), mp),
                centerY = pxToNormY(m.rect.exactCenterY(), mp),
                windowIndex = m.windowIndex
            )
        }
        val ambiguity = UiDuplicateDisambiguator.ambiguity(textMatches)
        val distinct = ambiguity.distinct
        val distinctItems = distinct.map { d ->
            val m = sorted.getOrNull(d.index)
            UiDuplicateDisambiguator.Item(
                resId = d.resId,
                label = d.label,
                iconHint = UiReadPolicy.iconHint(d.resId),
                centerX = d.centerX,
                centerY = d.centerY,
                zone = if (m != null) matchZone(m, scan, w, h, mp)
                else UiDuplicateDisambiguator.zoneOf(d.left, d.top, d.right, d.bottom),
                rowContext = if (m != null) matchRowContext(m, w, h) else ""
            )
        }
        val distinctMetas = UiDuplicateDisambiguator.annotate(distinctItems)
        if (index < 0 && ambiguity.ambiguous) {
            val candsOut = JSONArray()
            for (i in 0 until minOf(distinct.size, 5)) {
                candsOut.put(
                    textMatchCandidateJson(
                        distinct[i], distinctMetas[i], mp,
                        sorted.getOrNull(distinct[i].index)?.score
                    )
                )
            }
            Log.i(
                TAP_TAG,
                "tap_text ambiguous: q=$q distinct=${ambiguity.distinctCount} top=${ambiguity.topScore} second=${ambiguity.secondScore}"
            )
            return errorJson(
                "'$q'와(과) 일치하는 서로 다른 버튼이 ${ambiguity.distinctCount}개라 어느 것인지 확정하지 않았어요(ambiguous_target) — 누르지 않았어요. " +
                    "candidates의 row_context·zone·ordinal·tap_id를 보고 맞는 것을 tap_id 또는 center로 누르세요.",
                retryable = true
            )
                .put("reason", "ambiguous_target")
                .put("ambiguous", true)
                .put("query", q)
                .put("matched", sorted.size)
                .put("distinct_matches", ambiguity.distinctCount)
                .put("executed_now", false)
                .put("candidates", candsOut)
                .put(
                    "next_step_hint",
                    "Multiple different buttons match '$q' (ambiguous_target); nothing was tapped. " +
                        "Pick the right candidate by row_context, zone and ordinal, or the exact row, and call tap_id or tap(center). Never tap the first match."
                )
        }
        val idx = index.coerceAtLeast(0)
        val target = sorted.getOrNull(idx) ?: sorted.first()
        val effectiveIdx = if (sorted.getOrNull(idx) != null) idx else 0
        // 이 대상의 구분 메타(zone·row_context·같은 키 순번).
        val targetMeta: UiDuplicateDisambiguator.Meta? = run {
            val di = distinct.indexOfFirst { it.index == effectiveIdx }
            if (di >= 0) {
                distinctMetas.getOrNull(di)
            } else {
                val tm = textMatches.getOrNull(effectiveIdx)
                if (tm != null) {
                    UiDuplicateDisambiguator.annotate(
                        listOf(
                            UiDuplicateDisambiguator.Item(
                                resId = tm.resId, label = tm.label, iconHint = UiReadPolicy.iconHint(tm.resId),
                                centerX = tm.centerX, centerY = tm.centerY,
                                zone = matchZone(target, scan, w, h, mp), rowContext = matchRowContext(target, w, h)
                            )
                        )
                    ).firstOrNull()
                } else {
                    null
                }
            }
        }
        // v1.2.7-test (code 51): 의도-범위 가드 — 검색된 요소가 요청하지 않은 부작용 버튼이면 누르지 않는다.
        val scopeClickable = findClickableSelfOrAncestor(target.node)
        val scopeResId = matchResId(target)
        val scopeDesc = try {
            target.node.contentDescription?.toString()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        scopeBlockJson(
            scopeProfile, target.label, scopeDesc, scopeResId, UiReadPolicy.iconHint(scopeResId),
            zone = targetMeta?.zone.orEmpty(), rowContext = targetMeta?.rowContext.orEmpty()
        )?.let { return it }
        val rect = target.rect
        val centerX = rect.exactCenterX().coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat())
        val centerY = rect.exactCenterY().coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat())

        // v1.2.6 (code 47): 대기 중인 초안이 있고 이 항목이 전송 버튼으로 보이면 전송 전 스냅샷을 찍어 둔다.
        val sendPre = try { captureSendPreState(suspectByLabel = UiReadPolicy.isSendSuspectLabel(q), node = target.node) } catch (_: Throwable) { null }
        // v1.2.8 (code 46): 커서 이동을 기다리지 않고 비동기로 띄우며 클릭을 즉시 실행한다(-220ms/탭).
        //   커서가 도착하면 그 자리에서 톡 눌리는 바운스 + 원형 리플이 따라온다.
        startCursorMove(centerX, centerY, CURSOR_TAP_MOVE_MS)

        // 1) ACTION_CLICK: target 또는 클릭 가능한 부모를 타고 올라가 시도
        //    v1.2.7-test (code 50): ACTION_CLICK 은 창 가림(z-order)을 무시하고 노드에 직접 실행되므로,
        //    실행 직전 그 노드의 현재 위치가 상위 창·키보드에 가려지지 않았는지 다시 확인한다.
        var method = ""
        var actionReason = ""
        var actionCovered = false
        var occludedByIme = false
        var occludedByWindow = false
        var ancestorBoxCovered = false
        val clickable = scopeClickable
        if (clickable != null) {
            val cr = Rect()
            try {
                clickable.getBoundsInScreen(cr)
            } catch (_: Throwable) {
                cr.set(rect)
            }
            // v1.2.10 (code 73): 직전에 이 호출이 방금 읽은 창 스캔(scan)을 그대로 재사용한다 — 같은 호출 안에서
            //  수천 ms도 안 지났는데 scanWindows() 를 한 번 더 돌리는 것은 중복 순회였다(오괄릭 판정 로직은 그대로 유지).
            val freshScan: WindowScan? = scan
            val winIdx = if (target.windowIndex >= 0) target.windowIndex else freshScan?.indexOfRoot(clickable) ?: -1
            val occ = if (freshScan != null && winIdx >= 0) freshScan.occludersFor(winIdx) else emptyList()
            // v1.2.9-test (code 68): False Occlusion 수정 —
            //  · 가림 판정은 **클릭 가능한 조상의 큰 박스**가 아니라 실제로 찾은 노드(target.rect) 자신의 박스로 한다.
            //    (우측 액션 바처럼 큰 클릭 컨테이너의 중심/면적이 다른 창과 겹친다는 이유로 훤히 보이는 버튼을 막지 않는다)
            //  · 키보드 판정도 노드 자신의 중심 y 로만 한다.
            val nodeCy = (rect.top + rect.bottom) / 2
            occludedByIme = freshScan != null && freshScan.imeTop > 0 && nodeCy >= freshScan.imeTop
            occludedByWindow = occ.isNotEmpty() && !WindowOcclusion.isBoxVisible(
                WindowOcclusion.Box(rect.left, rect.top, rect.right, rect.bottom), occ
            )
            ancestorBoxCovered = (cr != rect) && occ.isNotEmpty() && !WindowOcclusion.isBoxVisible(
                WindowOcclusion.Box(cr.left, cr.top, cr.right, cr.bottom), occ
            )
            if (occludedByIme || occludedByWindow) {
                actionCovered = true
                actionReason = "클릭 가능한 노드가 다른 창·키보드에 가려져 ACTION_CLICK을 건너뜀"
            } else {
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
            }
        } else {
            actionReason = "클릭 가능한 노드/부모를 찾지 못함"
        }

        // 2) 실패 시 boundsInScreen 중심 좌표에 60ms 탭 제스처 폴백(가려진 노드였으면 제스처도 하지 않는다)
        var gestureReason = ""
        if (actionCovered) {
            val coveredHint = "'$q' 항목이 다른 창이나 키보드에 가려져 있어 누르지 않았어요. 첨부된 최신 ui_elements 와 스크린샷에서 보이는 버튼을 다시 골라 주세요. " +
                "다만 최신 스크린샷·ui_elements 에 그 버튼이 뚜렷이 보이면 가림 오판일 수 있으니, 그 버튼의 center 좌표로 tap(x,y)를 한 번 시도하세요. " +
                "사용자에게 '가려져 있다'고 단정하지 말고 화면에 보이는 그대로를 설명하세요."
            return errorJson(coveredHint, retryable = true)
                .put("query", q)
                .put("reason", "target_covered")
                .put("executed_now", false)
                .put("matched", sorted.size)
                .put("index", effectiveIdx)
                .put("occluded_by_ime", occludedByIme)
                .put("occluded_by_window", occludedByWindow)
                .put("target_box_visible", !(occludedByIme || occludedByWindow))
                .put("clickable_ancestor_box_covered", ancestorBoxCovered)
                .put(
                    "next_step_hint",
                    "tap_text did NOT run: the target box looked covered (occluded_by_ime=$occludedByIme, occluded_by_window=$occludedByWindow). " +
                        "Your own subtitle/glow/badge/cursor overlays are NOT occluders. If the latest screenshot or ui_elements clearly shows " +
                        "'$q', this is likely a false occlusion — call tap(x,y) with that button's center once, or tap_id from the fresh ui_elements. " +
                        "Do not tell the user it is hidden unless the screen actually shows something on top of it."
                )
        }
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
                    .put("centerNorm", JSONArray().put(pxToNormX(centerX, mp)).put(pxToNormY(centerY, mp)))
                    .put("actionClickResult", actionReason)
                    .put("reason", gestureReason)
            }
        }

        val response = okJson("'$q' 항목을 눌렀어요 (방식: $method, ${sorted.size}개 중 ${effectiveIdx}번)")
        response.put("method", method)
        response.put("matched", sorted.size)
        response.put("index", effectiveIdx)
        response.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
        response.put("x", centerX.roundToInt())
        response.put("y", centerY.roundToInt())
        response.put("centerNorm", JSONArray().put(pxToNormX(centerX, mp)).put(pxToNormY(centerY, mp)))
        response.put("screenWidth", w)
        response.put("screenHeight", h)
        response.put("captureRegion", mappingJson(mp))
        target.node.text?.toString()?.let { if (it.isNotBlank() && !isPasswordNode(target.node)) response.put("nodeText", it.take(120)) }
        target.node.contentDescription?.toString()?.let { if (it.isNotBlank() && !isPasswordNode(target.node)) response.put("nodeDesc", it.take(120)) }
        if (actionReason.isNotEmpty()) response.put("actionClickNote", actionReason)
        if (gestureReason.isNotEmpty()) response.put("gestureNote", gestureReason)
        // v1.2.7-test (code 52): 같은 모양 버튼 구분 정보(영역·행 맥락·같은 키 순번)를 응답에 남긴다.
        if (targetMeta != null) {
            if (targetMeta.zone.isNotBlank()) response.put("zone", targetMeta.zone)
            if (targetMeta.rowContext.isNotBlank()) response.put("row_context", targetMeta.rowContext.take(60))
            if (targetMeta.duplicate) {
                response.put("same_key_index", targetMeta.sameKeyIndex)
                response.put("same_key_count", targetMeta.sameKeyCount)
                if (targetMeta.ordinal.isNotBlank()) response.put("ordinal", targetMeta.ordinal)
            }
        }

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
            val cnx = pxToNormX(m.rect.exactCenterX(), mp)
            val cny = pxToNormY(m.rect.exactCenterY(), mp)
            o.put("centerNorm", JSONArray().put(cnx).put(cny))
            val di = distinct.indexOfFirst { it.index == i }
            if (di >= 0) {
                val dm = distinctMetas[di]
                if (dm.zone.isNotBlank()) o.put("zone", dm.zone)
                if (dm.rowContext.isNotBlank()) o.put("row_context", dm.rowContext.take(60))
                if (dm.duplicate) {
                    o.put("same_key_index", dm.sameKeyIndex)
                    o.put("same_key_count", dm.sameKeyCount)
                    if (dm.ordinal.isNotBlank()) o.put("ordinal", dm.ordinal)
                }
                val tid = findTapIdForNorm(cnx, cny, matchResId(m), m.label, dm.rowContext)
                if (tid > 0) o.put("tap_id", tid)
            }
            candidates.put(o)
        }
        response.put("candidates", candidates)
        // v1.2.7-test (code 49): 탭 응답 통일 — tap_text 도 실제 누른 요소를 tapped_target 으로 알려 준다.
        val tappedTarget = JSONObject()
            .put("found", true)
            .put("snapped", false)
            .put("reason", "tap_text")
            .put("label", q.take(60))
            .put("center", JSONArray().put(pxToNormX(centerX, mp)).put(pxToNormY(centerY, mp)))
            .put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
        val tappedResId = matchResId(target)
        if (tappedResId.isNotBlank()) tappedTarget.put("res_id", tappedResId.take(60))
        if (targetMeta != null) {
            if (targetMeta.zone.isNotBlank()) tappedTarget.put("zone", targetMeta.zone)
            if (targetMeta.rowContext.isNotBlank()) tappedTarget.put("row_context", targetMeta.rowContext.take(60))
            if (targetMeta.ordinal.isNotBlank()) tappedTarget.put("ordinal", targetMeta.ordinal)
        }
        val tappedTapId = findTapIdForNorm(
            pxToNormX(centerX, mp), pxToNormY(centerY, mp), tappedResId, target.label, targetMeta?.rowContext.orEmpty()
        )
        if (tappedTapId > 0) tappedTarget.put("tap_id", tappedTapId)
        response.put("tapped_target", tappedTarget)
        response.put("snapped", false)
        Log.i(
            TAP_TAG,
            "tap_text q=$q method=$method pixel=(${centerX.roundToInt()},${centerY.roundToInt()}) " +
                "center=(${pxToNormX(centerX, mp)},${pxToNormY(centerY, mp)})"
        )
        if (sendPre != null) verifyAndApplySendTap(response, sendPre)
        return response
    }

    // ---------------------------------------------------------------- v1.2.7-test (code 50): 창 Z-order · 가림 스캔

    /**
     * v1.2.7-test (code 50): 한 번의 창 스캔 결과.
     *  - ordered: Z-order 위→아래 모든 창(가림 판정용)
     *  - occluders: 창 index → 그 창보다 위에 있는 창들의 터치 영역 사각형
     *  - roots: 후보를 낼 수 있는 창만 위→아래 순서로 (index, root) — IME·비활성 SYSTEM·모달 아래 창·자기 오버레이 제외
     */
    private class WindowScan(
        val ordered: List<WindowOcclusion.Win>,
        val occluders: Map<Int, List<WindowOcclusion.Box>>,
        val roots: List<Pair<Int, AccessibilityNodeInfo>>,
        val rootPackage: String,
        val imeTop: Int
    ) {
        val rootList: List<AccessibilityNodeInfo> get() = roots.map { it.second }
        fun occludersFor(index: Int): List<WindowOcclusion.Box> = occluders[index] ?: emptyList()
        fun indexOfRoot(root: AccessibilityNodeInfo?): Int {
            if (root == null) return -1
            for (p in roots) if (p.second == root) return p.first
            return -1
        }
    }

    /**
     * API 30+: AccessibilityWindowInfo.getRegionInScreen(Region) → 터치 가능 영역 사각형 목록.
     * v1.2.8-test (code 58): null = 읽기 실패(호출부가 bounds 로 임시 대체). 빈 목록 = 터치 영역이
     * 정말로 없음(FLAG_NOT_TOUCHABLE·제스처 모드 내비바 등) — 이 경우 차폐하지 않는다.
     */
    private fun readWindowRegion(win: AccessibilityWindowInfo): List<WindowOcclusion.Box>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val region = Region()
            win.getRegionInScreen(region)
            val out = ArrayList<WindowOcclusion.Box>(4)
            val it = android.graphics.RegionIterator(region)
            val r = Rect()
            while (out.size < 24 && it.next(r)) {
                out.add(WindowOcclusion.Box(r.left, r.top, r.right, r.bottom))
            }
            out
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v1.2.8-test (code 53): 창 단위 캡처(takeScreenshotOfWindow, API 34+)용 창 목록.
     * WindowOcclusion 판정과 같은 getWindows() 메타데이터(bounds·layer·active·focused·type·패키지)를
     * 순수 정책 [WindowCapturePolicy] 가 쓰는 형태로 돌려준다.
     *
     * v1.2.8-test (code 58): AccessibilityWindowInfo.bounds 는 터치영역 외접(상태바·내비바·IME 차감)이라
     * 전체 화면 판정에 쓸 수 없다. 창 루트 노드의 화면 bounds(getBoundsInScreen)와 API 34+ getBoundsInWindow
     * 차이로 창 Surface 원점을 함께 읽어 넘긴다.
     */
    fun windowCaptureWindows(): List<WindowCapturePolicy.WindowInfo> {
        val out = ArrayList<WindowCapturePolicy.WindowInfo>()
        try {
            val wins = windows
            if (wins != null) {
                for (win in wins) {
                    var rootTmp: AccessibilityNodeInfo? = null
                    try {
                        val type = win.type
                        val rect = Rect()
                        try {
                            win.getBoundsInScreen(rect)
                        } catch (_: Throwable) {
                            rect.setEmpty()
                        }
                        val root = try {
                            win.root
                        } catch (_: Throwable) {
                            null
                        }.also { rootTmp = it }
                        val pkg = try {
                            root?.packageName?.toString().orEmpty()
                        } catch (_: Throwable) {
                            ""
                        }
                        var rootLeft = Int.MIN_VALUE
                        var rootTop = Int.MIN_VALUE
                        var rootRight = Int.MIN_VALUE
                        var rootBottom = Int.MIN_VALUE
                        var originX = Int.MIN_VALUE
                        var originY = Int.MIN_VALUE
                        if (root != null) {
                            try {
                                val rootScreen = Rect()
                                root.getBoundsInScreen(rootScreen)
                                if (rootScreen.width() > 0 && rootScreen.height() > 0) {
                                    rootLeft = rootScreen.left
                                    rootTop = rootScreen.top
                                    rootRight = rootScreen.right
                                    rootBottom = rootScreen.bottom
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                        val rootWindow = Rect()
                                        root.getBoundsInWindow(rootWindow)
                                        if (rootWindow.width() > 0 && rootWindow.height() > 0) {
                                            originX = rootScreen.left - rootWindow.left
                                            originY = rootScreen.top - rootWindow.top
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                            }
                        }
                        val isApplication = type == AccessibilityWindowInfo.TYPE_APPLICATION
                        val own = pkg == packageName || (root != null && isOwnOverlayWindowRoot(root))
                        out.add(
                            WindowCapturePolicy.WindowInfo(
                                windowId = try {
                                    win.id
                                } catch (_: Throwable) {
                                    -1
                                },
                                packageName = pkg,
                                isApplication = isApplication,
                                ownPackage = own,
                                left = rect.left,
                                top = rect.top,
                                right = rect.right,
                                bottom = rect.bottom,
                                active = try {
                                    win.isActive
                                } catch (_: Throwable) {
                                    false
                                },
                                focused = try {
                                    win.isFocused
                                } catch (_: Throwable) {
                                    false
                                },
                                layer = try {
                                    win.layer
                                } catch (_: Throwable) {
                                    0
                                },
                                overlay = !isApplication,
                                rootLeft = rootLeft,
                                rootTop = rootTop,
                                rootRight = rootRight,
                                rootBottom = rootBottom,
                                originX = originX,
                                originY = originY
                            )
                        )
                    } catch (_: Throwable) {
                    } finally {
                        // v1.2.8-test (code 59) #11: 캡처용으로만 읽은 임시 노드·윈도우는 즉시 해제.
                        recycleNodeCompat(rootTmp)
                        recycleWindowCompat(win)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    /** v1.2.8-test (code 58): 키보드(IME)가 실제로 떠 있는가 — 떠 있으면 창 캡처는 키보드를 빼놓으므로 폴백. */
    fun isImeVisibleForCapture(): Boolean = try {
        val (_, h) = screenSize()
        if (h <= 0) false else imeTopPx(h) > 0
    } catch (_: Throwable) {
        false
    }

    /**
     * v1.2.8-test (code 53): Android 14+(API 34) `takeScreenshotOfWindow` 래퍼.
     * 대상 창의 내용만 캡처하므로 우리 HUD(하단 배지·자막·커서·글로우)가 찍히지 않는다.
     * 접근성 서비스 메타데이터에 `android:canTakeScreenshot="true"` 가 필요하다.
     */
    fun requestWindowScreenshot(
        windowId: Int,
        executor: Executor,
        callback: AccessibilityService.TakeScreenshotCallback
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        if (windowId < 0) return false
        return try {
            takeScreenshotOfWindow(windowId, executor, callback)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshotOfWindow failed: ${t.message}")
            false
        }
    }

    /**
     * v1.2.7-test (code 50): getWindows() 를 Z-order(layer 내림차순) · 가림 · 종류 기준으로 정리한다.
     *  - Type_APPLICATION 만 후보를 낸다(단 위에 모달 APP 창이 덮으면 제외).
     *  - Type_SYSTEM 은 active 일 때만 후보를 낸다(알림창·권한 창이 떠 있을 때). 평소 상태바·내비바 노이즈 제거.
     *  - Type_INPUT_METHOD·OTHER·자기 앱 오버레이는 후보에서 뺀다(가림 판정에는 IME 를 포함).
     *  - getWindows() 가 비거나 rootInActiveWindow 가 목록에 없으면 활성 루트로 폴백한다.
     */
    private fun scanWindows(): WindowScan {
        val (dw, dh) = screenSize()
        val metas = ArrayList<WindowOcclusion.Win>()
        val rootByIdx = HashMap<Int, AccessibilityNodeInfo>()
        val active = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        val activeId = try {
            active?.windowId ?: -1
        } catch (_: Throwable) {
            -1
        }
        try {
            val wins = windows
            if (wins != null) {
                for (win in wins) {
                    try {
                        val type = win.type
                        val root = try {
                            win.root
                        } catch (_: Throwable) {
                            null
                        }
                        val id = try {
                            win.id
                        } catch (_: Throwable) {
                            -1
                        }
                        val idx = if (id >= 0) id else 1000 + metas.size
                        if (metas.any { it.index == idx }) continue
                        val kind = when (type) {
                            AccessibilityWindowInfo.TYPE_APPLICATION -> WindowOcclusion.Kind.APP
                            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowOcclusion.Kind.IME
                            AccessibilityWindowInfo.TYPE_SYSTEM -> WindowOcclusion.Kind.SYSTEM
                            // v1.2.8-test (code 58): 접근성/배율/분할구분선 오버레이는 소유자와 무관하게 제외.
                            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                            AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY,
                            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> WindowOcclusion.Kind.OVERLAY
                            // v1.2.9-test (code 68): TYPE_APPLICATION_OVERLAY(2038) 도 오버레이(가림 제외)로 분류한다.
                            2038 -> WindowOcclusion.Kind.OVERLAY
                            else -> WindowOcclusion.Kind.OTHER
                        }
                        val rect = Rect()
                        try {
                            win.getBoundsInScreen(rect)
                        } catch (_: Throwable) {
                            rect.setEmpty()
                        }
                        val bounds = WindowOcclusion.Box(rect.left, rect.top, rect.right, rect.bottom)
                        val regionOrNull = readWindowRegion(win)
                        // v1.2.8-test (code 58): 빈 region 은 '터치 영역 없음'으로 그대로 존중하고,
                        // 읽기 실패(null)일 때만 bounds 로 대체한다.
                        val region = if (regionOrNull != null) {
                            regionOrNull
                        } else {
                            if (bounds.isEmpty) emptyList() else listOf(bounds)
                        }
                        val layer = try {
                            win.layer
                        } catch (_: Throwable) {
                            0
                        }
                        val isActive = try {
                            win.isActive
                        } catch (_: Throwable) {
                            false
                        }
                        val isFocused = try {
                            win.isFocused
                        } catch (_: Throwable) {
                            false
                        }
                        val pkg = try {
                            root?.packageName?.toString()
                        } catch (_: Throwable) {
                            null
                        }
                        // 우리 앱의 플로팅 오버레이(비-애플리케이션 창)는 후보에서 뺀다(가림 판정에도 넣지 않는다).
                        // v1.2.9-test (code 68.4): Round 2 리뷰 반영 — pkg 검사는 원래대로 type != TYPE_APPLICATION
                        //  일 때만(자사 설정 화면 Activity 는 탐색 대상 유지), root==null 자사 오버레이는 창 title
                        //  ("SkyAgent…" — OverlayController.baseLp)로 판별한다.
                        val winTitle = try {
                            win.title?.toString().orEmpty()
                        } catch (_: Throwable) {
                            ""
                        }
                        val ownOverlay = (type != AccessibilityWindowInfo.TYPE_APPLICATION && pkg == packageName) ||
                            winTitle.startsWith("SkyAgent") ||
                            (root != null && isOwnOverlayWindowRoot(root))
                        metas.add(
                            WindowOcclusion.Win(
                                index = idx, layer = layer, kind = kind,
                                active = isActive, focused = isFocused,
                                bounds = bounds, region = region, ownPackage = ownOverlay
                            )
                        )
                        if (!ownOverlay && root != null) rootByIdx[idx] = root
                    } catch (_: Throwable) {
                    } finally {
                        // v1.2.8-test (code 59) #11: getWindows() 가 준 WindowInfo 는 여기서만 쓰는 임시 객체다.
                        recycleWindowCompat(win)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        // getWindows() 에 없거나 목록을 못 읽은 경우: 활성 루트를 최상단 APP 창으로 보완한다.
        // v1.2.9-test (code 68.3): 같은 패키지의 APP 창(root)이 이미 창 목록에 있으면 합성 창(layer=max+1, 전체 화면)을
        //  추가하지 않는다 — 합성 창이 면적 100% 모달로 계산돼 실제 앱 창을 통째로 가려 후보가 사라지는 위험(Deep Research "active root 합성 창")을 막는다.
        try {
            val activePkg = try {
                active?.packageName?.toString().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val samePkgRootExists = activePkg.isNotEmpty() && try {
                rootByIdx.values.any { r ->
                    try {
                        r.packageName?.toString().orEmpty() == activePkg
                    } catch (_: Throwable) {
                        false
                    }
                }
            } catch (_: Throwable) {
                false
            }
            if (active != null && !isOwnOverlayWindowRoot(active) && rootByIdx.values.none { it == active } && !samePkgRootExists) {
                val idx = if (activeId >= 0) activeId else 9000
                if (metas.none { it.index == idx }) {
                    val maxLayer = metas.maxOfOrNull { it.layer } ?: 0
                    metas.add(
                        WindowOcclusion.Win(
                            index = idx, layer = maxLayer + 1, kind = WindowOcclusion.Kind.APP,
                            active = true, focused = true,
                            bounds = WindowOcclusion.Box(0, 0, dw, dh), region = emptyList(), ownPackage = false
                        )
                    )
                    rootByIdx[idx] = active
                }
            }
        } catch (_: Throwable) {
        }

        val ordered = WindowOcclusion.order(metas)
        val eligible = WindowOcclusion.eligibleWindowIndexes(metas, dw, dh).toSet()
        val roots = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        for (w in ordered) {
            if (!eligible.contains(w.index)) continue
            val r = rootByIdx[w.index] ?: continue
            roots.add(w.index to r)
        }
        val occluders = WindowOcclusion.occludersAbove(ordered, dw, dh)
        val pkg = try {
            active?.packageName?.toString().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val imeTop = try {
            imeTopPx(dh)
        } catch (_: Throwable) {
            -1
        }
        return WindowScan(ordered, occluders, roots, pkg, imeTop)
    }

    /**
     * v1.2.7-test (code 50): 후보를 낼 수 있는 창의 루트만(Z-order·가림 필터 적용 후) 돌려준다.
     * (code 49까지는 rootInActiveWindow + getWindows() 전부를 그대로 합쳐 덮인 창의 노드까지 섞였다)
     */
    private fun collectWindowRoots(): List<AccessibilityNodeInfo> = scanWindows().rootList

    /** v1.2.8-test (code 59): isPassword 안전 헬퍼 — 비밀번호 필드 원문을 LLM 으로 보내지 않는 모든 경로가 쓴다. */
    private fun isPasswordNode(node: AccessibilityNodeInfo?): Boolean = try {
        node?.isPassword == true
    } catch (_: Throwable) {
        false
    }

    /**
     * v1.2.8-test (code 59) #11: API 26~32 에서는 AccessibilityNodeInfo 를 recycle 해야 한다(API 33+ 에서는 no-op).
     * 스캔 중 임시로 꺼낸 자식·부모·윈도우 객체에만 쓴다 — 호출자에게 돌려주거나 저장하는 노드는 절대 recycle 하지 않는다.
     */
    @Suppress("DEPRECATION")
    private fun recycleNodeCompat(node: AccessibilityNodeInfo?) {
        if (node == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        try {
            node.recycle()
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun recycleWindowCompat(win: AccessibilityWindowInfo?) {
        if (win == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        try {
            win.recycle()
        } catch (_: Throwable) {
        }
    }

    /** v1.2.6(code 44): 노드의 hintText (API 26+) — 빈 입력창의 placeholder 로 입력창을 찾을 때도 쓴다. */
    private fun hintTextOf(node: AccessibilityNodeInfo): String = try {
        node.hintText?.toString()?.trim().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.6(code 44): 노드의 stateDescription (API 30+) — 켜짐/꺼짐·선택됨 같은 상태 읽기. */
    private fun stateDescriptionOf(node: AccessibilityNodeInfo): String = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.stateDescription?.toString()?.trim().orEmpty()
        } else {
            ""
        }
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.6(code 44): 노드의 paneTitle (API 28+) — 창·패널 제목. */
    private fun paneTitleOf(node: AccessibilityNodeInfo): String = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            node.paneTitle?.toString()?.trim().orEmpty()
        } else {
            ""
        }
    } catch (_: Throwable) {
        ""
    }

    /** v1.1.7: 이 노드가 우리 앱(com.skyagent.app)의 플로팅 오버레이 창(배지·채팅 입력창 등)의 루트인지. */
    private fun isOwnOverlayWindowRoot(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        return try {
            if (root.packageName?.toString() != packageName) return false
            val wins = windows ?: return false
            for (w in wins) {
                var wr: AccessibilityNodeInfo? = null
                var own = false
                try {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        wr = w.root
                        own = wr == root
                    }
                } catch (_: Throwable) {
                } finally {
                    recycleNodeCompat(wr)
                    recycleWindowCompat(w)
                }
                if (own) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun matchScore(node: AccessibilityNodeInfo, query: String): Int {
        if (isPasswordNode(node)) return 0
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = hintTextOf(node)
        // v1.2.7-test (code 51): 일반 한/영 별칭으로 검색어를 확장한다(예: "디엠" → DM·Direct·메시지·inbox).
        val variants = UiReadPolicy.queryVariants(query).ifEmpty { listOf(query.trim().lowercase()) }
        fun scoreOf(s: String, q: String): Int = when {
            s.isEmpty() || q.isEmpty() -> 0
            s.equals(q, ignoreCase = true) -> 100
            s.startsWith(q, ignoreCase = true) -> 80
            s.contains(q, ignoreCase = true) -> 60
            else -> 0
        }
        var best = 0
        for (v in variants) {
            // hint(빈 입력창의 placeholder)는 약간 낮은 점수로 매칭한다.
            val hintScore = scoreOf(hint, v).let { if (it > 0) it - 5 else 0 }
            best = maxOf(best, scoreOf(text, v), scoreOf(desc, v), hintScore)
        }
        // res_id 토큰이 검색어 별칭과 같으면 아이콘 버튼으로 인정한다(예: "디엠" → direct_tab / action_bar_inbox_button).
        val viewId = try {
            node.viewIdResourceName?.substringAfterLast('/') ?: ""
        } catch (_: Throwable) {
            ""
        }
        if (viewId.isNotEmpty()) {
            val tokens = UiReadPolicy.idTokens(viewId)
            for (t in tokens) {
                if (variants.any { v -> v.length >= 2 && (t == v || t == v.replace(" ", "")) }) {
                    best = maxOf(best, 55)
                    break
                }
            }
        }
        return best
    }

    private fun collectMatches(
        node: AccessibilityNodeInfo?,
        query: String,
        out: MutableList<NodeMatch>,
        depth: Int,
        counter: IntArray,
        screenRect: Rect,
        requireVisible: Boolean,
        windowIndex: Int = -1,
        occluders: List<WindowOcclusion.Box> = emptyList(),
        imeTop: Int = -1
    ) {
        if (node == null || depth > 40 || out.size >= MAX_MATCHES || counter[0] >= MAX_SCAN_NODES) return
        counter[0]++

        val visible = try {
            node.isVisibleToUser
        } catch (_: Throwable) {
            true
        }
        // v1.2.8-test (code 59): 비밀번호 필드(isPassword)는 매칭·반환하지 않는다 — 원문이 LLM 으로 넘어가는 경로 차단.
        val passwordNode = isPasswordNode(node)
        if (!passwordNode && (!requireVisible || visible)) {
            val score = matchScore(node, query)
            if (score > 0) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val onScreen = rect.width() > 0 && rect.height() > 0 && Rect.intersects(rect, screenRect)
                // v1.2.7-test (code 50): 상위 창에 가려졌거나 키보드 밑에 있는 노드는 찾지 않는다.
                val centerY = (rect.top + rect.bottom) / 2
                val underIme = imeTop > 0 && centerY >= imeTop
                val covered = occluders.isNotEmpty() && !WindowOcclusion.isBoxVisible(
                    WindowOcclusion.Box(rect.left, rect.top, rect.right, rect.bottom), occluders
                )
                if (onScreen && !underIme && !covered) {
                    val label = node.text?.toString()?.trim().orEmpty().ifEmpty {
                        node.contentDescription?.toString()?.trim().orEmpty()
                    }.ifEmpty {
                        hintTextOf(node)
                    }
                    out.add(
                        NodeMatch(
                            node = node,
                            rect = rect,
                            score = score,
                            clickableAncestor = findClickableSelfOrAncestor(node) != null,
                            label = label,
                            windowIndex = windowIndex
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
            try {
                collectMatches(child, query, out, depth + 1, counter, screenRect, requireVisible, windowIndex, occluders, imeTop)
            } finally {
                // 매칭돼 결과에 남으면 tapText 가 쓰므로 해제하지 않는다.
                if (out.none { it.node === child }) recycleNodeCompat(child)
            }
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
     * v1.2.6(code 44):
     *  - 입력 직후 입력창을 다시 읽어 실제로 그 글자가 들어갔는지 검증한다(text_verified, verification, field_text).
     *  - submit=false(기본)면 결과에 sent=false·completed_action=false·not_done_yet=true 와
     *    "아직 보내지 않았어요(입력만 됨)" 메시지, action_buttons(보내기/전송/Search 버튼 후보)를 담아
     *    모델이 '입력만 하고 보냈다고 말하는' 일을 막는다.
     *  - submit=true 면 ① 화면의 보내기/전송 버튼 클릭 → ② IME 엔터 → ③ 검색/제출 버튼 순으로 누르고,
     *    누른 뒤 입력창이 실제로 비었는지 확인한다(field_cleared). 비지 않았으면 아직 전송되지 않은 것이다.
     */
    suspend fun inputText(text: String, submit: Boolean = false): JSONObject {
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
        // v1.2.8-test (code 59): 비밀번호 필드 원문이 LLM 으로 전송되지 않게 입력 자체를 거부한다.
        // (비밀번호 입력 화면 진입/탐색을 막는 것이 아니라, 대신 입력·읽기만 하지 않는다)
        if (isPasswordNode(target)) {
            return errorJson(
                "비밀번호 입력창은 대신 입력할 수 없어요. 비밀번호는 직접 입력해 주세요.",
                retryable = false
            )
                .put("password_field", true)
                .put("executed_now", false)
                .put("completed_action", false)
        }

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
        // v1.2.8 (code 46): 고정 140ms 대기 대신 입력창 글자가 반영되는 즉시(최대 INPUT_COMMIT_WAIT_MS) 다음 단계로 간다.
        //  입력 글자 검증(text_verified/verification)은 UiReadPolicy.planInputText 가 그대로 판정한다.
        val fieldText = awaitFieldText(target, INPUT_COMMIT_WAIT_MS) { t ->
            val v = UiReadPolicy.verifyFieldText(t, text)
            v == UiReadPolicy.FieldVerify.MATCH || v == UiReadPolicy.FieldVerify.CONTAINS
        }

        if (!submit) {
            val actions = actionButtonsArray(UiReadPolicy.MAX_ACTION_BUTTONS)
            val plan = UiReadPolicy.planInputText(
                submit = false,
                requested = text,
                fieldText = fieldText,
                hasActionButton = actions.length() > 0
            )
            // v1.2.6 (code 47): 다음 tap 이 전송 버튼이면 자동 검증하도록 초안을 기억한다.
            rememberDraft(text, target)
            val response = buildInputTextResponse(plan, text, fieldText, null, "", null)
            if (actions.length() > 0) response.put("action_buttons", actions)
            return response
        }

        // submit=true: 다중 성공 신호 폴링(입력창 소거·보낸 글자 출현·화면 변화·오류 없음)으로 전송 여부를 판정한다.
        // v1.2.9-test (code 68): 한 번만 샘플링하면 말풍선이 트리에 올라오기 전에 탈락한다 → deadline 까지 폴링.
        val beforeSurface = collectSendSurfaceSnapshot()
        val beforeTexts = beforeSurface.first
        val beforeButtons = beforeSurface.second
        val method = submitInput(target)
        var after: String? = null
        var cleared: Boolean? = null
        var evidence: SendVerificationPolicy.Evidence? = null
        if (method.isNotBlank()) {
            // v1.2.9-test (code 68.4): 동일 폴링 정책(입력창 상태 70ms · 전체 스캔 300ms·최대 4회).
            val poll = pollSendVerdict(text, beforeTexts, beforeButtons) {
                val t = readFieldText(target)
                after = t
                UiReadPolicy.isFieldCleared(t)
            }
            cleared = poll.evidence.fieldCleared
            evidence = poll.evidence
        }
        val plan = UiReadPolicy.planInputText(
            submit = true,
            requested = text,
            fieldText = fieldText,
            submitMethod = method,
            fieldCleared = cleared,
            evidence = evidence
        )
        val response = buildInputTextResponse(plan, text, fieldText, after, method, cleared)
        if (plan.sentVerified) {
            lastDraft.set(null)
        } else {
            // 미확인·미전송이면 초안을 유지해 다음 tap 전송 검증으로 이어간다.
            rememberDraft(text, target)
        }
        if (!plan.completedAction) {
            val actions = actionButtonsArray(UiReadPolicy.MAX_ACTION_BUTTONS)
            if (actions.length() > 0) response.put("action_buttons", actions)
        }
        return response
    }

    /** v1.2.6(code 44): input_text 결과 JSON. 판정 자체는 UiReadPolicy.planInputText 가 만든다. */
    private fun buildInputTextResponse(
        plan: UiReadPolicy.InputTextPlan,
        requested: String,
        fieldText: String?,
        fieldTextAfter: String?,
        submitMethod: String,
        fieldCleared: Boolean?
    ): JSONObject {
        val r = JSONObject()
            .put("status", plan.status)
            .put("ok", plan.ok)
            .put("retryable", false)
            .put("executed_now", true)
            .put("completed_action", plan.completedAction)
            .put("not_done_yet", plan.notDoneYet)
            .put("message", plan.message)
            .put("next_step_hint", plan.nextStepHint)
            .put("text", requested)
            .put("text_entered", plan.textEntered)
            .put("text_verified", plan.textVerified)
            .put("verification", plan.verification)
            .put("sent", plan.sent)
            .put("sent_verified", plan.sentVerified)
            .put("send_checked", true)
            .put("submitted", plan.submitted)
            .put("next_action_hint", plan.nextActionHint)
        if (plan.failedChecks.isNotEmpty()) {
            val failed = JSONArray()
            for (f in plan.failedChecks) failed.put(f)
            r.put("failed_checks", failed)
        }
        if (plan.remainingStep.isNotEmpty()) r.put("remaining_step", plan.remainingStep)
        if (fieldText != null) r.put("field_text", fieldText.take(UiReadPolicy.MAX_TEXT_CHARS))
        if (fieldCleared != null) r.put("field_cleared", fieldCleared)
        if (submitMethod.isNotBlank()) r.put("submit_method", submitMethod)
        if (fieldTextAfter != null && submitMethod.isNotBlank()) {
            r.put("field_text_after", fieldTextAfter.take(UiReadPolicy.MAX_TEXT_CHARS))
        }
        if (fieldCleared == false || plan.verification == "mismatch" || plan.verification == "empty") {
            r.put("hint", plan.nextStepHint)
        }
        return r
    }

    /**
     * v1.2.6(code 44) + v1.2.6(code 47): ACTION_SET_TEXT 후 입력창의 실제 글자를 다시 읽는다.
     * null 이면 읽지 못함(검증 불가), "" 이면 비어 있음.
     *
     * v1.2.6 (code 47): `findFocus(FOCUS_INPUT)` 폴백을 삭제했다. 화면 전환·뷰 재활용으로 포커스가 다른
     * 빈 입력창으로 넘어가면 ""를 읽어 `fieldCleared=true` 로 오판할 수 있었기 때문이다.
     * 이제는 대상 노드 자체를 refresh 해서 같은 노드의 글자만 읽는다. 읽을 수 없으면 null → send_uncertain.
     */
    private fun readFieldText(target: AccessibilityNodeInfo): String? {
        // v1.2.8-test (code 59): 비밀번호 필드는 글자를 읽지 않는다(field_text·field_text_after 차단).
        if (isPasswordNode(target)) return null
        val alive = try {
            target.refresh()
        } catch (_: Throwable) {
            false
        }
        if (!alive) return null
        return try {
            // v1.2.9-test (code 68.3): 비워진 EditText 가 node.text 로 플레이스홀더 힌트("메시지 보내기…")를
            //  돌려주는 경우(isShowingHintText)를 "초안 남음(field_not_cleared)"으로 오독하면 전송 성공을
            //  실패로 오판하게 된다(Deep Research 1순위 원인). 힌트 표시 중이면 빈 문자열로 본다.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val showingHint = try {
                    target.isShowingHintText
                } catch (_: Throwable) {
                    false
                }
                if (showingHint) return ""
            }
            val raw = target.text?.toString()
            if (raw != null && raw.isNotEmpty()) {
                val hint = hintTextOf(target)
                if (hint.isNotEmpty() && raw.trim() == hint) return ""
            }
            raw
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v1.2.8 (code 46): 입력창 글자가 조건을 만족할 때까지 [FIELD_POLL_MS] 간격으로 다시 읽는다.
     * 최대 [maxWaitMs] 까지만 기다리고 마지막으로 읽은 값을 돌려준다(판정 자체는 UiReadPolicy 가 한다).
     */
    private suspend fun awaitFieldText(
        target: AccessibilityNodeInfo,
        maxWaitMs: Long,
        stopWhen: (String?) -> Boolean
    ): String? {
        val deadline = SystemClock.uptimeMillis() + maxWaitMs
        var last = readFieldText(target)
        while (SystemClock.uptimeMillis() < deadline) {
            if (stopWhen(last)) return last
            delay(FIELD_POLL_MS)
            last = readFieldText(target)
        }
        return last
    }

    /** v1.2.6(code 44): 입력창이 비어 있는지(글자를 읽지 못하면 false = 비었다고 보지 않는다). */
    private fun isFocusedFieldEmpty(target: AccessibilityNodeInfo): Boolean {
        val t = readFieldText(target) ?: return false
        return t.trim().isEmpty()
    }

    // ---------------------------------------------------------------- v1.2.6 (code 47) 전송 3중 검증

    private fun rememberDraft(text: String, target: AccessibilityNodeInfo) {
        if (text.isBlank()) return
        val rect = Rect()
        try {
            target.getBoundsInScreen(rect)
        } catch (_: Throwable) {
            rect.setEmpty()
        }
        lastDraft.set(
            DraftState(text, target, rect.left, rect.top, rect.right, rect.bottom, SystemClock.uptimeMillis())
        )
    }

    private fun pendingDraft(nowMs: Long): DraftState? {
        val d = lastDraft.get() ?: return null
        if (d.text.isBlank()) return null
        if (nowMs - d.atUptimeMs > DRAFT_TTL_MS) {
            lastDraft.compareAndSet(d, null)
            return null
        }
        return d
    }

    private fun clearDraftIfCurrent(d: DraftState?) {
        if (d != null && lastDraft.get() === d) lastDraft.set(null)
    }

    /**
     * v1.2.6 (code 47): tap 직전에 호출 — 대기 중인 초안이 있고 이 지점/라벨/노드가 전송 버튼으로 보이면
     * 전송 전 화면 글자·전송 버튼 상태를 스냅샷해 둔다. 아니면 null.
     */
    private fun captureSendPreState(
        nx: Int? = null,
        ny: Int? = null,
        suspectByLabel: Boolean = false,
        node: AccessibilityNodeInfo? = null
    ): SendPreState? {
        val now = SystemClock.uptimeMillis()
        val draft = pendingDraft(now) ?: return null
        var suspect = suspectByLabel
        if (!suspect && node != null) {
            val desc = try {
                node.contentDescription?.toString().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val rawId = try {
                node.viewIdResourceName.orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val shortId = rawId.substringAfterLast('/')
            suspect = UiReadPolicy.isSendSuspectLabel(desc) ||
                UiReadPolicy.isSendSuspectId(shortId) || UiReadPolicy.isSendSuspectId(rawId)
        }
        if (!suspect && (nx == null || ny == null)) return null
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return null
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return null
        val cands = collectCandidates(scan, w, h).map { it.ui }
        if (!suspect && nx != null && ny != null) {
            val hit = UiReadPolicy.candidateAtNormalizedPoint(cands, nx, ny, w, h) ?: return null
            suspect = UiReadPolicy.isSendSuspect(hit)
        }
        if (!suspect) return null
        return SendPreState(draft, extractScreenTexts(cands), extractSendButtonStates(cands, w, h))
    }

    private fun extractScreenTexts(cands: List<UiReadPolicy.UiCandidate>): List<String> {
        val out = ArrayList<String>()
        for (ui in cands) {
            if (ui.password || ui.editable) continue
            val t = ui.text.trim()
            if (t.isNotEmpty()) out.add(t.take(UiReadPolicy.MAX_TEXT_CHARS))
            val d = ui.desc.trim()
            if (d.isNotEmpty() && d != t) out.add(d.take(UiReadPolicy.MAX_TEXT_CHARS))
        }
        return out
    }

    private fun extractSendButtonStates(cands: List<UiReadPolicy.UiCandidate>, w: Int, h: Int): List<Boolean> {
        val out = ArrayList<Boolean>()
        for (ui in cands) {
            if (ui.password || ui.editable) continue
            if (!(ui.clickableSelf || ui.clickableAncestor)) continue
            if (!UiReadPolicy.isOnScreen(ui, w, h)) continue
            if (UiReadPolicy.actionKind(ui) != "send") continue
            out.add(ui.enabled)
        }
        return out
    }

    /** 화면의 비입력창 글자·설명 목록(전송 전후 비교용). */
    private fun collectScreenTextsSnapshot(): List<String> {
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return emptyList()
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return emptyList()
        return extractScreenTexts(collectCandidates(scan, w, h).map { it.ui })
    }

    /**
     * v1.2.10 (code 73): 전송 검증용 화면 스냅샷(글자·전송 버튼 상태)을 **한 번의 창 스캔**으로 함께 만든다.
     * 예전에는 글자 목록과 버튼 상태를 각각 스캔해 증거 1회당 전체 트리 순회가 2회였다.
     */
    private fun collectSendSurfaceSnapshot(): Pair<List<String>, List<Boolean>> {
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return emptyList<String>() to emptyList()
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return emptyList<String>() to emptyList()
        val cands = collectCandidates(scan, w, h).map { it.ui }
        return extractScreenTexts(cands) to extractSendButtonStates(cands, w, h)
    }

    /** 화면의 send 버튼 활성 상태 목록(전후 비교용). */
    private fun sendButtonStateSnapshot(): List<Boolean> {
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return emptyList()
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return emptyList()
        return extractSendButtonStates(collectCandidates(scan, w, h).map { it.ui }, w, h)
    }

    /**
     * 저장한 초안 입력창의 글자를 다시 읽는다(없으면 null).
     * 같은 노드를 먼저 읽고, 노드가 재활용됐으면 같은 위치(겹치는 영역이 가장 큰) 편집 가능 후보에서 찾는다.
     */
    private fun readDraftFieldText(d: DraftState): String? {
        val live = readFieldText(d.node)
        if (live != null) return live
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return null
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return null
        val target = Rect(d.left, d.top, d.right, d.bottom)
        var best: String? = null
        var bestOverlap = 0
        for (c in collectCandidates(scan, w, h)) {
            val ui = c.ui
            if (!ui.editable || ui.password) continue
            val overlap = overlapArea(target, ui.left, ui.top, ui.right, ui.bottom)
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                best = ui.text.trim()
            }
        }
        return best
    }

    private fun overlapArea(a: Rect, l: Int, t: Int, r: Int, b: Int): Int {
        val x1 = maxOf(a.left, l)
        val y1 = maxOf(a.top, t)
        val x2 = minOf(a.right, r)
        val y2 = minOf(a.bottom, b)
        return maxOf(0, x2 - x1) * maxOf(0, y2 - y1)
    }

    /** 초안 입력창 글자가 비었는지(true/false/미읽음=null). */
    private fun draftClearedOrNull(d: DraftState): Boolean? = UiReadPolicy.isFieldCleared(readDraftFieldText(d))

    private fun buildSendEvidence(
        sentText: String,
        fieldCleared: Boolean?,
        beforeTexts: List<String>,
        beforeButtons: List<Boolean>
    ): SendVerificationPolicy.Evidence {
        val afterSurface = collectSendSurfaceSnapshot()
        val afterTexts = afterSurface.first
        val afterButtons = afterSurface.second
        val newTexts = SendVerificationPolicy.newScreenTexts(beforeTexts, afterTexts)
        // v1.2.9-test (code 68.4): 단순 '포함'이 아니라 **멀티셋 빈도 증가**를 새 말풍선 신호로 쓴다.
        //  (대화방에 이미 "사랑해"가 있고 이번 전송이 실패해 입력창이 빈 경우와 구분 — R2-01)
        val appeared = SendVerificationPolicy.sentTextNewlyAppeared(sentText, beforeTexts, afterTexts)
        val contentChanged = appeared || newTexts.isNotEmpty()
        val screenChanged = afterTexts != beforeTexts || afterButtons != beforeButtons
        val buttonChanged = beforeButtons.isNotEmpty() && beforeButtons != afterButtons
        // v1.2.9-test (code 68): 보낸 문구 자신(예: "시험 실패했어")을 오류 토스트로 오인하지 않는다.
        val errorShown = SendVerificationPolicy.containsErrorSignExcept(newTexts, sentText)
        return SendVerificationPolicy.Evidence(
            fieldCleared = fieldCleared,
            screenChanged = screenChanged,
            contentChanged = contentChanged,
            sendButtonStateChanged = buttonChanged,
            errorShown = errorShown,
            sentTextAppeared = appeared,
            draftWasNonEmpty = sentText.isNotBlank()
        )
    }

    /** tap 응답에 전송 검증 결과를 반영한다. */
    private fun applySendVerdict(target: JSONObject, sentText: String, verdict: SendVerificationPolicy.Verdict) {
        target.put("send_checked", true)
        target.put("sent_verified", verdict.sentVerified)
        target.put("sent", verdict.sentVerified)
        target.put("send_text", sentText.take(120))
        if (verdict.fieldCleared != null) target.put("field_cleared", verdict.fieldCleared)
        target.put("content_changed", verdict.contentChanged)
        target.put("send_button_changed", verdict.sendButtonStateChanged)
        target.put("sent_text_visible", verdict.sentTextAppeared)
        target.put("resend_allowed", verdict.resendAllowed)
        target.put("send_error_shown", verdict.errorShown)
        val failed = JSONArray()
        for (f in verdict.failedChecks) failed.put(f)
        target.put("failed_checks", failed)
        target.put("next_action_hint", verdict.nextActionHint)
        if (verdict.sentVerified) {
            target.put("status", ToolStatus.OK)
            target.put("ok", true)
            target.put("executed_now", true)
            target.put("completed_action", true)
            target.put("not_done_yet", false)
            target.put("retryable", false)
            target.put(
                "message",
                "전송 버튼을 눌렀고 전송이 확인됐어요(sent_verified=true, text=\"${sentText.take(30)}\"). 최신 화면에서 한 번 더 확인한 뒤 짧게 보고하세요."
            )
            target.put("next_step_hint", "Send verified (sent_verified=true). Tell the user briefly that it was sent; do not repeat the send.")
        } else {
            target.put("status", ToolStatus.SEND_UNCERTAIN)
            target.put("ok", false)
            target.put("executed_now", true)
            target.put("completed_action", false)
            target.put("not_done_yet", true)
            target.put("retryable", verdict.resendAllowed)
            val msg = if (verdict.resendAllowed) {
                "전송 버튼으로 보이는 것을 눌렀지만 아직 전송이 확인되지 않았어요(send_uncertain: ${verdict.failedChecks.joinToString(",")}). " +
                    "입력창에 글이 남아 있으니 전송 버튼을 한 번 더 눌러 보세요(다시 입력하지 마세요)."
            } else {
                "전송을 눌렀지만 전송 여부를 확인하지 못했어요(send_uncertain: ${verdict.failedChecks.joinToString(",")}). " +
                    "이미 전송됐을 수 있으니 같은 문구를 다시 입력하거나 재전송하지 마세요. 최신 화면에서 보낸 글이 보이면 그대로 보고하세요."
            }
            target.put("message", msg)
            target.put("next_step_hint", verdict.nextActionHint)
        }
    }

    /** v1.2.6(code 44): 입력 후 전송/제출을 실행한다.
     *  1) 화면의 전송 버튼(보내기/전송/Send — contentDescription 포함) 클릭. DM·문자는 IME 엔터가 줄바꿈일 수 있어 먼저 본다.
     *  2) API 30+: ACTION_IME_ENTER. 눌렀는데 입력창이 그대로면 다음 단계로 넘어간다.
     *  3) 화면의 검색/제출/확인/게시 버튼 클릭.
     */
    private suspend fun submitInput(target: AccessibilityNodeInfo): String {
        val send = findActionButtonNode("send")
        if (send != null) {
            if (clickNodeOrTap(send.first)) {
                return "전송 버튼 클릭: ${send.second.take(40).ifBlank { "Send" }}"
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // AccessibilityAction.ACTION_IME_ENTER (API 30+) — imeOptions=actionSearch/Go/Done/Send 입력창에 엔터를 보낸다.
            val imeEnterActionId = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            var pressed = try {
                target.performAction(imeEnterActionId)
            } catch (_: Throwable) {
                false
            }
            if (!pressed) {
                val focused = try {
                    rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                } catch (_: Throwable) {
                    null
                }
                if (focused != null) {
                    pressed = try {
                        focused.performAction(imeEnterActionId)
                    } catch (_: Throwable) {
                        false
                    }
                }
            }
            if (pressed) {
                // v1.2.8 (code 46): 고정 140ms 대신 입력창이 비는 즉시 다음 단계로 간다.
                val deadline = SystemClock.uptimeMillis() + IME_ENTER_VERIFY_MS
                var cleared = isFocusedFieldEmpty(target)
                while (!cleared && SystemClock.uptimeMillis() < deadline) {
                    delay(FIELD_POLL_MS)
                    cleared = isFocusedFieldEmpty(target)
                }
                if (cleared) return "ACTION_IME_ENTER"
            }
        }
        val submit = findActionButtonNode("submit")
        if (submit != null) {
            if (clickNodeOrTap(submit.first)) {
                return "제출 버튼 클릭: ${submit.second.take(40).ifBlank { "Submit" }}"
            }
        }
        return ""
    }

    /** 클릭 가능한 노드(자신/부모)에 ACTION_CLICK, 실패하면 중심 좌표 탭으로 폴백. */
    private suspend fun clickNodeOrTap(node: AccessibilityNodeInfo): Boolean {
        val clickable = findClickableSelfOrAncestor(node) ?: node
        val clicked = try {
            clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Throwable) {
            false
        }
        // v1.2.8 (code 46): 클릭 뒤 고정 100ms 대기 제거 — 호출자(awaitFieldText/awaitScreenSettle)가 결과를 확인한다.
        if (clicked) return true
        val rect = Rect()
        try {
            clickable.getBoundsInScreen(rect)
        } catch (_: Throwable) {
            return false
        }
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val outcome = tapPx(rect.exactCenterX(), rect.exactCenterY(), DEFAULT_TAP_MS)
        return outcome.ok
    }

    /** 화면에서 kind("send"|"submit") 액션 버튼 노드와 라벨을 찾는다. */
    private fun findActionButtonNode(kind: String): Pair<AccessibilityNodeInfo, String>? {
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return null
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return null
        val candidates = collectCandidates(scan, w, h)
        val picked = UiReadPolicy.actionButtons(candidates.map { it.ui }, w, h, kind, 1).firstOrNull() ?: return null
        val nc = candidates.getOrNull(picked.index) ?: return null
        return nc.node to UiReadPolicy.displayLabel(picked)
    }

    /**
     * 현재 포그라운드 앱의 (패키지명, 앱 이름)을 돌려준다. (toolResponse의 foreground_app/foreground_package 용)
     * 알 수 없거나 우리 앱이면 null.
     */
    fun foregroundAppInfo(): Pair<String, String>? {
        return try {
            val activeRoot = try {
                rootInActiveWindow
            } catch (_: Throwable) {
                null
            }
            // v1.2.10 (code 74, Gemini Round 2 P1): 자기 패키지·기본 IME·시스템 UI 는 "포그라운드 앱"이 아니다.
            //  - SendAttemptGuard 가 이 값으로 다른 앱 면제를 판단하므로, IME/시스템 UI 패키지가 새면 같은 앱
            //    컴포저 오클릭 가드가 Fail-Open 으로 뚫린다. 비앱 패키지는 빈 값으로 두고(최종 null → 호출부 ""),
            //    호출부(SendAttemptGuard)는 빈 값을 Fail-Closed 로 처리한다.
            val imePkg = try {
                android.provider.Settings.Secure.getString(
                    contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
                )?.substringBefore('/').orEmpty()
            } catch (_: Throwable) {
                ""
            }
            fun isNonAppPkg(p: String): Boolean =
                p.isEmpty() || p == packageName || p == imePkg || p == "com.android.systemui" || p == "android"
            var pkg = ""
            // v1.2.10-test (code 75, code74 Round3 P2): 기본 IME 패키지명과 무관하게 IME 창 자체를 원천 제외한다.
            //  (서드파티 키보드·음성 IME 가 SYSTEM_APPLICATION 패키지를 쓰면서 "포그라운드 앱"으로 새는 경우
            //   SendAttemptGuard 의 다른 앱 면제가 Fail-Open 으로 눌리는 것을 막는다.)
            var activeWin: AccessibilityWindowInfo? = null
            val activeIsIme = try {
                activeWin = activeRoot?.window
                activeWin?.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            } catch (_: Throwable) {
                false
            }
            recycleWindowCompat(activeWin)
            if (!activeIsIme) {
                pkg = try {
                    activeRoot?.packageName?.toString().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
            }
            recycleNodeCompat(activeRoot)
            if (isNonAppPkg(pkg)) {
                val wins = windows
                if (wins != null) {
                    for (w in wins) {
                        var wr: AccessibilityNodeInfo? = null
                        try {
                            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive) {
                                wr = w.root
                                val p = wr?.packageName?.toString().orEmpty()
                                if (!isNonAppPkg(p)) {
                                    pkg = p
                                    break
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            recycleNodeCompat(wr)
                            recycleWindowCompat(w)
                        }
                    }
                }
            }
            if (isNonAppPkg(pkg)) return null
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
            // 찾지 못한 자식만 해제한다(찾은 노드는 호출자가 사용).
            recycleNodeCompat(child)
        }
        return null
    }

    // ---------------------------------------------------------------- get_screen_elements (v1.0.6 · v1.2.6 code 44 개선)

    /** v1.2.6(code 44): 화면에 보이는 후보(입력창·버튼·글자)와 원본 노드 쌍. */
    private data class NodeCandidate(val node: AccessibilityNodeInfo, val ui: UiReadPolicy.UiCandidate)

    private fun collectCandidates(
        scan: WindowScan,
        screenW: Int,
        screenH: Int
    ): List<NodeCandidate> {
        val out = ArrayList<NodeCandidate>()
        val counter = intArrayOf(0)
        val rect = Rect()
        for ((winIndex, root) in scan.roots) {
            collectCandidateRec(root, winIndex, scan.occludersFor(winIndex), out, counter, 0, screenW, screenH, rect)
            if (out.size >= MAX_ELEMENT_CANDIDATES) break
        }
        // v1.2.7-test (code 48): 초안이 든 입력창 같은 행 오른쪽 끝의 작은 버튼 → 전송 버튼(컴포저 앵커).
        if (out.isEmpty()) return out
        val marked = UiReadPolicy.markComposerSend(out.map { it.ui })
        return out.mapIndexed { i, nc -> NodeCandidate(nc.node, marked[i]) }
    }

    private fun collectCandidateRec(
        node: AccessibilityNodeInfo?,
        windowIndex: Int,
        occluders: List<WindowOcclusion.Box>,
        out: MutableList<NodeCandidate>,
        counter: IntArray,
        depth: Int,
        screenW: Int,
        screenH: Int,
        rect: Rect
    ) {
        if (node == null || depth > 40 || out.size >= MAX_ELEMENT_CANDIDATES || counter[0] >= MAX_ELEMENT_SCAN_NODES) return
        counter[0]++
        val visible = try {
            node.isVisibleToUser
        } catch (_: Throwable) {
            true
        }
        if (visible) {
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
            val clickableAncestor = if (clickableSelf) true else try {
                findClickableSelfOrAncestor(node, 4) != null
            } catch (_: Throwable) {
                false
            }
            // v1.2.6 (code 47): 라벨 없는 스위치·체크박스·롱클릭 버튼도 후보가 된다.
            val checkable = try {
                node.isCheckable
            } catch (_: Throwable) {
                false
            }
            val longClickable = try {
                node.isLongClickable
            } catch (_: Throwable) {
                false
            }
            val password = try {
                node.isPassword
            } catch (_: Throwable) {
                false
            }
            // v1.2.9-test (code 68.3): isShowingHintText 가 true 면 node.text 는 플레이스홀더 힌트다 — 초안이 아니다.
            val showingHint = if (password) false else try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.isShowingHintText else false
            } catch (_: Throwable) {
                false
            }
            val text = if (password || showingHint) "" else try {
                node.text?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val desc = if (password) "" else try {
                node.contentDescription?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val hint = if (password) "" else hintTextOf(node)
            val pane = if (password) "" else paneTitleOf(node)
            val hasLabel = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || pane.isNotEmpty()
            // v1.2.6 (code 47): 라벨 없는 아이콘 전용 클릭·체크·롱클릭 버튼도 포함한다(화면 전체 컨테이너 제외).
            val iconLike = clickableSelf || checkable || longClickable
            if (hasLabel || editable || iconLike) {
                try {
                    node.getBoundsInScreen(rect)
                } catch (_: Throwable) {
                    rect.setEmpty()
                }
                // v1.2.7-test (code 48): 라벨 없는 클릭 노드가 차지할 수 있는 면적 상한을 15%로 낮췄다.
                val tooBigUnlabeled = !hasLabel && !editable &&
                    rect.width().toLong() * rect.height().toLong() >
                    (screenW.toLong() * screenH.toLong() * UiReadPolicy.MAX_UNLABELED_AREA_FRACTION).toLong()
                // v1.2.7-test (code 50): 상위 창(대화상자·팝업·알림창·IME 등)에 가려진 노드는 후보에서 뺀다.
                val candidateBox = WindowOcclusion.Box(rect.left, rect.top, rect.right, rect.bottom)
                val safeTap = if (occluders.isEmpty()) null else WindowOcclusion.safeTapPoint(candidateBox, occluders)
                val coveredByHigherWindow = occluders.isNotEmpty() && safeTap == null
                if (rect.width() > 0 && rect.height() > 0 &&
                    rect.right > 0 && rect.bottom > 0 && rect.left < screenW && rect.top < screenH &&
                    !tooBigUnlabeled && !coveredByHigherWindow
                ) {
                    val focused = try {
                        node.isFocused
                    } catch (_: Throwable) {
                        false
                    }
                    val selected = try {
                        node.isSelected
                    } catch (_: Throwable) {
                        false
                    }
                    val checked = try {
                        node.isChecked
                    } catch (_: Throwable) {
                        false
                    }
                    val enabled = try {
                        node.isEnabled
                    } catch (_: Throwable) {
                        true
                    }
                    val scrollable = try {
                        node.isScrollable
                    } catch (_: Throwable) {
                        false
                    }
                    val viewId = try {
                        node.viewIdResourceName?.substringAfterLast('/') ?: ""
                    } catch (_: Throwable) {
                        ""
                    }
                    val className = try {
                        node.className?.toString()?.substringAfterLast('.') ?: ""
                    } catch (_: Throwable) {
                        ""
                    }
                    // v1.2.7-test (code 48): 라벨 없는 노드의 컨테이너 판정용 자식 정보(필요할 때만).
                    var childCount = 0
                    var childClickable = false
                    if (!hasLabel && iconLike) {
                        try {
                            childCount = node.childCount
                        } catch (_: Throwable) {
                            childCount = 0
                        }
                        val probe = childCount.coerceAtMost(6)
                        for (ci in 0 until probe) {
                            val ch = try {
                                node.getChild(ci)
                            } catch (_: Throwable) {
                                null
                            } ?: continue
                            val c = try {
                                ch.isClickable || ch.isEditable || ch.isCheckable
                            } catch (_: Throwable) {
                                false
                            }
                            // v1.2.8-test (code 59) #11: 자식 정보 확인용으로만 꺼낸 노드는 즉시 해제.
                            recycleNodeCompat(ch)
                            if (c) {
                                childClickable = true
                                break
                            }
                        }
                    }
                    // v1.2.7-test (code 48): inferNeighborLabel 은 보수적으로만 —
                    //  · checkable(스위치·체크박스·라디오) 이거나
                    //  · iconHint(res_id)가 없고 자식 1~2개인 아주 작은 위젯(면적 ≤ 3%)에만.
                    //  일반 버튼·컨테이너에는 붙이지 않는다(‘오전 12:41’·‘읽음’ 오매칭 방지).
                    val iconByResId = UiReadPolicy.iconHint(viewId)
                    val smallWidget = iconByResId.isEmpty() && childCount in 1..2 &&
                        rect.width().toLong() * rect.height().toLong() <=
                        (screenW.toLong() * screenH.toLong() * 3L / 100L)
                    val allowNeighborLabel = !hasLabel && !editable && iconLike && (checkable || smallWidget)
                    val neighborLabel = if (allowNeighborLabel) {
                        try {
                            inferNeighborLabel(node, text, desc)
                        } catch (_: Throwable) {
                            ""
                        }
                    } else {
                        ""
                    }
                    out.add(
                        NodeCandidate(
                            node,
                            UiReadPolicy.UiCandidate(
                                index = out.size,
                                text = text,
                                desc = desc,
                                hint = hint,
                                stateDesc = if (password) "" else stateDescriptionOf(node),
                                viewId = viewId,
                                className = className,
                                editable = editable,
                                clickableSelf = clickableSelf,
                                clickableAncestor = clickableAncestor,
                                enabled = enabled,
                                focused = focused,
                                selected = selected,
                                checked = checked,
                                scrollable = scrollable,
                                visible = visible,
                                password = password,
                                left = rect.left,
                                top = rect.top,
                                right = rect.right,
                                bottom = rect.bottom,
                                checkable = checkable,
                                longClickable = longClickable,
                                neighborLabel = neighborLabel,
                                childCount = childCount,
                                childClickable = childClickable,
                                windowIndex = windowIndex,
                                tapCenterX = if (safeTap != null && !safeTap.fromCenter) safeTap.x else -1,
                                tapCenterY = if (safeTap != null && !safeTap.fromCenter) safeTap.y else -1
                            )
                        )
                    )
                }
            }
        }
        val count = try {
            node.childCount
        } catch (_: Throwable) {
            0
        }
        for (i in 0 until count) {
            if (out.size >= MAX_ELEMENT_CANDIDATES || counter[0] >= MAX_ELEMENT_SCAN_NODES) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            collectCandidateRec(child, windowIndex, occluders, out, counter, depth + 1, screenW, screenH, rect)
        }
    }

    /**
     * v1.2.6 (code 47): 직접 라벨이 없는 요소(스위치·체크박스·무라벨 아이콘 버튼)의 대표 라벨을
     * 같은 행의 형제 텍스트나 자식 텍스트 중 가장 짧은 것으로 추론한다.
     */
    private fun inferNeighborLabel(
        node: AccessibilityNodeInfo,
        selfText: String,
        selfDesc: String
    ): String {
        val found = ArrayList<String>()
        // 1) 자식 텍스트(깊이 3까지)
        collectShortTexts(node, found, 0, 3, selfText, selfDesc)
        // 2) 같은 부모의 형제 텍스트 — 세로 범위가 겹치는 같은 행만 본다
        try {
            val parent = node.parent ?: return ""
            try {
                val count = parent.childCount.coerceAtMost(24)
                val rect = Rect()
                try {
                    node.getBoundsInScreen(rect)
                } catch (_: Throwable) {
                    rect.setEmpty()
                }
                for (i in 0 until count) {
                    val sib = try {
                        parent.getChild(i)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    try {
                        if (sib == node) continue
                        val sr = Rect()
                        try {
                            sib.getBoundsInScreen(sr)
                        } catch (_: Throwable) {
                            continue
                        }
                        if (rect.height() > 0 && sr.height() > 0) {
                            val overlap = minOf(rect.bottom, sr.bottom) - maxOf(rect.top, sr.top)
                            if (overlap <= 0) continue
                        }
                        collectShortTexts(sib, found, 1, 1, selfText, selfDesc)
                    } finally {
                        // v1.2.8-test (code 59) #11: 형제 노드는 글자만 복사하므로 즉시 해제.
                        recycleNodeCompat(sib)
                    }
                }
            } finally {
                recycleNodeCompat(parent)
            }
        } catch (_: Throwable) {
        }
        return found
            .filter { it.isNotBlank() && it.length <= UiReadPolicy.MAX_LABEL_CHARS && UiReadPolicy.isUsefulNeighborLabel(it) }
            .minByOrNull { it.length }
            ?: ""
    }

    private fun collectShortTexts(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int,
        maxDepth: Int,
        selfText: String,
        selfDesc: String
    ) {
        if (node == null || depth > maxDepth || out.size >= 8) return
        try {
            if (node.isPassword) return
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && t != selfText && t.length <= UiReadPolicy.MAX_LABEL_CHARS) out.add(t)
            if (d.isNotEmpty() && d != t && d != selfDesc && d.length <= UiReadPolicy.MAX_LABEL_CHARS) out.add(d)
            val count = node.childCount.coerceAtMost(12)
            for (i in 0 until count) {
                if (out.size >= 8) break
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                try {
                    collectShortTexts(child, out, depth + 1, maxDepth, selfText, selfDesc)
                } finally {
                    recycleNodeCompat(child)
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** v1.2.6(code 44): 후보 하나를 ui_elements 요소 JSON 으로 바꾼다. */
    private fun elementJson(
        idx: Int,
        c: UiReadPolicy.UiCandidate,
        mp: CoordinateSpace.Mapping,
        screenW: Int,
        screenH: Int,
        tapId: Int = 0
    ): JSONObject {
        val o = JSONObject()
        o.put("i", idx)
        val text = c.text.take(UiReadPolicy.MAX_TEXT_CHARS)
        val desc = c.desc.take(UiReadPolicy.MAX_TEXT_CHARS)
        val hint = c.hint.take(UiReadPolicy.MAX_TEXT_CHARS)
        if (text.isNotEmpty()) o.put("text", text)
        if (desc.isNotEmpty() && desc != text) o.put("desc", desc)
        if (hint.isNotEmpty() && hint != text && hint != desc) o.put("hint", hint)
        if (c.stateDesc.isNotEmpty()) o.put("state", c.stateDesc.take(60))
        // v1.2.6 (code 47): viewId(res_id)·icon_hint·neighbor_label 로 아이콘 전용 버튼을 이해한다.
        if (c.viewId.isNotEmpty()) o.put("res_id", c.viewId.take(60))
        val icon = UiReadPolicy.iconHint(c)
        if (icon.isNotEmpty()) o.put("icon_hint", icon)
        if (c.neighborLabel.isNotEmpty()) o.put("neighbor_label", c.neighborLabel.take(60))
        val kind = UiReadPolicy.actionKind(c)
        o.put(
            "type",
            when {
                c.editable -> "input"
                c.clickableSelf || c.clickableAncestor || c.checkable || c.longClickable -> "button"
                else -> "text"
            }
        )
        o.put("clickable", c.clickableSelf || c.clickableAncestor || c.checkable || c.longClickable)
        // v1.2.8 (code 46): Set-of-Mark 번호표 — AI 전송 스크린샷의 번호 배지와 같은 값. tap_id(id)로 누른다.
        if (tapId > 0) o.put("tap_id", tapId)
        if (c.editable) o.put("editable", true)
        if (c.checkable) o.put("checkable", true)
        if (c.longClickable) o.put("long_clickable", true)
        if (c.focused) o.put("focused", true)
        if (c.selected) o.put("selected", true)
        if (c.checked) o.put("checked", true)
        if (!c.enabled) o.put("enabled", false)
        if (c.scrollable) o.put("scrollable", true)
        if (kind.isNotEmpty()) o.put("action", kind)
        // v1.2.7-test (code 52): 동일 모양 버튼 구분 — 영역·행 맥락·같은 모양 키 그룹 내 순번.
        if (c.zone.isNotEmpty()) o.put("zone", c.zone)
        if (c.rowContext.isNotEmpty()) o.put("row_context", c.rowContext.take(UiDuplicateDisambiguator.ROW_CONTEXT_MAX_CHARS))
        if (c.sameKeyCount >= 2) {
            o.put("same_key_index", c.sameKeyIndex)
            o.put("same_key_count", c.sameKeyCount)
            if (c.duplicateGroup.isNotEmpty()) o.put("duplicate_group", c.duplicateGroup.take(24))
            if (c.ordinal.isNotEmpty()) o.put("ordinal", c.ordinal)
        }
        val cx = c.centerX.toFloat().coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        val cy = c.centerY.toFloat().coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
        val nx = pxToNormX(cx, mp)
        val ny = pxToNormY(cy, mp)
        o.put("center", JSONArray().put(nx).put(ny))
        o.put("centerNorm", JSONArray().put(nx).put(ny))
        o.put("w", CoordinateSpace.normLenX(c.width.toFloat(), mp))
        o.put("h", CoordinateSpace.normLenY(c.height.toFloat(), mp))
        o.put(
            "rect",
            JSONArray()
                .put(pxToNormX(c.left.toFloat(), mp))
                .put(pxToNormY(c.top.toFloat(), mp))
                .put(pxToNormX(c.right.toFloat(), mp))
                .put(pxToNormY(c.bottom.toFloat(), mp))
        )
        o.put("bounds", JSONArray().put(c.left).put(c.top).put(c.right).put(c.bottom))
        return o
    }

    /**
     * v1.2.6(code 44): 현재 화면의 주요 요소(입력창·전송 버튼·버튼·글자)를 [maxElements] 개까지 돌려준다.
     *  - 우선순위: 입력창(editable) → 전송 버튼(보내기/전송/Send) → 버튼 → 화면 글자(이미 보낸 메시지 등)
     *    순으로 정렬하고, 같은 순위 안에서는 위→아래·왼→오른쪽 읽기 순서로 정렬한다.
     *    상한에 걸려도 '보내기' 버튼과 입력창은 항상 앞에 남는다.
     *  - 상태 플래그(focused/selected/checked/enabled/hint/state/action)를 포함해
     *    '입력창에 남은 초안(editable=true)'과 '이미 보낸 메시지(일반 text)'를 구분할 수 있다.
     */
    fun uiElementsArray(maxElements: Int = UiReadPolicy.DEFAULT_ELEMENT_LIMIT): JSONArray {
        val elements = JSONArray()
        // v1.2.7-test (code 50): Z-order·가림 필터를 거친 창 루트만 쓴다(대화상자·알림창에 가려진 뒤 창 제외).
        val scan = scanWindows()
        if (scan.roots.isEmpty()) {
            somMap.clear()
            lastTapSnapshot = null
            return elements
        }
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return elements
        val limit = maxElements.coerceIn(5, UiReadPolicy.MAX_ELEMENT_LIMIT)
        val candidates = collectCandidates(scan, w, h)
        return buildUiElementsFrom(candidates, scan, w, h, limit, elements)
    }

    /** v1.2.8-test (code 59) #4: 한 번의 스캔으로 ui_elements·action_buttons·foregroundApp·상태 키를 함께 만든다. */
    data class UiSnapshot(
        val elements: JSONArray,
        val actionButtons: JSONArray,
        val foregroundPackage: String = "",
        val foregroundApp: String = "",
        val stateKey: String = "",
        val somRevision: Long = 0L,
        /** v1.2.10 (code 73): 이 스냅샷을 만든 scanWindows() 시작 직전의 UI 이벤트 세대(0=미상). */
        val scanPreGen: Long = 0L
    )

    fun captureUiSnapshot(maxElements: Int = UiReadPolicy.DEFAULT_ELEMENT_LIMIT): UiSnapshot {
        val elements = JSONArray()
        val actions = JSONArray()
        // v1.2.10 (code 73): 스캔 시작 전 세대를 기록해 두고(끝까지 같은 세대면) 스냅샷을 캐시로 신뢰한다.
        val preGen = uiEventGen.get()
        val scan = try {
            scanWindows()
        } catch (_: Throwable) {
            return UiSnapshot(elements, actions)
        }
        val pkg = try {
            scan.rootPackage
        } catch (_: Throwable) {
            ""
        }
        if (scan.roots.isEmpty()) {
            somMap.clear()
            lastTapSnapshot = null
            return UiSnapshot(elements, actions, pkg, pkg)
        }
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return UiSnapshot(elements, actions, pkg, pkg)
        val limit = maxElements.coerceIn(5, UiReadPolicy.MAX_ELEMENT_LIMIT)
        val candidates = collectCandidates(scan, w, h)
        buildUiElementsFrom(candidates, scan, w, h, limit, elements)
        try {
            val mp = mapping()
            val picked = UiReadPolicy.actionButtons(
                candidates.map { it.ui }, w, h, null, UiReadPolicy.MAX_ACTION_BUTTONS.coerceIn(1, 10)
            )
            appendActionButtonsJson(actions, picked, w, h, mp)
        } catch (_: Throwable) {
        }
        val label = if (pkg.isNotBlank() && pkg != packageName) appLabelFor(pkg) else pkg
        return UiSnapshot(
            elements = elements,
            actionButtons = actions,
            foregroundPackage = pkg,
            foregroundApp = label,
            stateKey = try {
                somMap.stateKey()
            } catch (_: Throwable) {
                ""
            },
            somRevision = try {
                somMap.revision()
            } catch (_: Throwable) {
                0L
            },
            scanPreGen = if (uiEventGen.get() == preGen) preGen else 0L
        )
    }

    private fun appLabelFor(pkg: String): String = try {
        val pm = packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Throwable) {
        pkg
    }

    /**
     * v1.2.9-test (code 66): 사후 검증 전/후 비교용 읽기 전용 요소 스냅샷.
     * captureUiSnapshot 과 같은 정렬·주석(zone·row_context)을 붙이지만 somMap·lastTapSnapshot 을
     * 건드리지 않는다 — tap_id 번호표·탐 스냅샷 가드(code 50)에 영향을 주지 않기 위해서다.
     */
    fun captureVerificationElements(maxElements: Int = UiReadPolicy.DEFAULT_ELEMENT_LIMIT): JSONArray {
        val elements = JSONArray()
        val scan = try {
            scanWindows()
        } catch (_: Throwable) {
            return elements
        }
        if (scan.roots.isEmpty()) return elements
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return elements
        val limit = maxElements.coerceIn(5, UiReadPolicy.MAX_ELEMENT_LIMIT)
        val candidates = collectCandidates(scan, w, h)
        val imeTopForScan = scan.imeTop
        val visibleUi = if (imeTopForScan > 0) {
            candidates.map { it.ui }.filter { c -> (c.top + c.bottom) / 2 < imeTopForScan }
        } else {
            candidates.map { it.ui }
        }
        val sorted = UiReadPolicy.sortAndLimit(visibleUi, limit, w, h)
        val nodeByIndex = HashMap<Int, AccessibilityNodeInfo>(candidates.size)
        for (nc in candidates) nodeByIndex[nc.ui.index] = nc.node
        val annotated = annotateCandidates(sorted, nodeByIndex, scan, w, h)
        val mp = mapping()
        for (i in annotated.indices) {
            elements.put(elementJson(i, annotated[i], mp, w, h, 0))
        }
        return elements
    }

    private fun buildUiElementsFrom(
        candidates: List<NodeCandidate>,
        scan: WindowScan,
        w: Int,
        h: Int,
        limit: Int,
        elements: JSONArray
    ): JSONArray {
        // v1.2.7-test (code 49): 키보드가 올라와 있으면 입력창(화면 아래 35~45%)을 덮는다. 그 아래에 깔린
        //  요소는 화면에 보이지 않는데 bounds 중심으로 tap/tap_id 를 주면 키보드 키가 눌린다 → 중심이 IME 위인 것만 남긴다.
        val imeTopForScan = scan.imeTop
        val visibleUi = if (imeTopForScan > 0) {
            candidates.map { it.ui }.filter { c -> (c.top + c.bottom) / 2 < imeTopForScan }
        } else {
            candidates.map { it.ui }
        }
        val sorted = UiReadPolicy.sortAndLimit(visibleUi, limit, w, h)
        // v1.2.7-test (code 52): 동일 모양 버튼 구분 메타(zone · row_context · 같은 키 순번)를 채운다.
        val nodeByIndex = HashMap<Int, AccessibilityNodeInfo>(candidates.size)
        for (nc in candidates) nodeByIndex[nc.ui.index] = nc.node
        val annotated = annotateCandidates(sorted, nodeByIndex, scan, w, h)
        val mp = mapping()
        // v1.2.8 (code 46): Set-of-Mark 번호표 — 클릭·입력 가능 핵심 요소에 1..N 번호를 새로 매긴다(tap_id).
        val now = SystemClock.uptimeMillis()
        val inputs = ArrayList<SomElementMap.Input>(annotated.size)
        for (i in annotated.indices) {
            val c = annotated[i]
            val cx = c.centerX.toFloat().coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat())
            val cy = c.centerY.toFloat().coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat())
            val kind = when {
                c.editable -> "input"
                c.clickableSelf || c.clickableAncestor || c.checkable || c.longClickable -> "button"
                else -> "text"
            }
            inputs.add(
                SomElementMap.Input(
                    elementIndex = i,
                    centerX = pxToNormX(cx, mp),
                    centerY = pxToNormY(cy, mp),
                    rectLeft = pxToNormX(c.left.toFloat(), mp),
                    rectTop = pxToNormY(c.top.toFloat(), mp),
                    rectRight = pxToNormX(c.right.toFloat(), mp),
                    rectBottom = pxToNormY(c.bottom.toFloat(), mp),
                    label = UiReadPolicy.displayLabel(c).take(40),
                    type = kind,
                    action = UiReadPolicy.actionKind(c),
                    clickable = c.clickableSelf || c.clickableAncestor || c.editable || c.checkable || c.longClickable,
                    editable = c.editable,
                    enabled = c.enabled,
                    resId = c.viewId.take(60),
                    className = c.className,
                    zone = c.zone,
                    rowContext = c.rowContext.take(UiDuplicateDisambiguator.ROW_CONTEXT_MAX_CHARS),
                    sameKeyIndex = c.sameKeyIndex,
                    sameKeyCount = c.sameKeyCount,
                    ordinal = c.ordinal
                )
            )
        }
        val assigned = if (mp.reliable) {
            // v1.2.10-test (code 77, Gemini Round 1 F2): 번호표 스냅샷에 하드(구조) 키와 내용 지문을 따로 저장한다.
            //  - 하드 키(패키지·IME·포커스·창 구조·상단 구조 앵커)가 다르면 화면이 바뀐 것 → stale_som_id.
            //  - 하드 키가 같고 내용 지문만 다르면(영상 시간·좋아요 숫자·커서·타이핑) 거부하지 않고 라이브 대조를 strict 로.
            val hardKey = try {
                somHardStateKey(scan)
            } catch (_: Throwable) {
                ""
            }
            val contentKey = try {
                somContentKey(scan)
            } catch (_: Throwable) {
                ""
            }
            somMap.update(inputs, now, hardKey, contentKey)
        } else {
            // v1.2.7-test (code 48): 캡처 영역 원점을 믿을 수 없으면(단일 앱 공유 등) 배지·tap_id 를 주지 않는다.
            somMap.clear()
            emptyMap()
        }
        // v1.2.7-test (code 50): tap(x,y) 스냅샷 대조 가드용 — 방금 모델에게 준 요소 목록(tap_id 포함)을 보관한다.
        try {
            val snapEls = snapshotElsFromSorted(annotated, mp).mapIndexed { i, el -> el.copy(tapId = assigned[i] ?: 0) }
            lastTapSnapshot = TapSnapshot(snapEls, scan.rootPackage, imeTopForScan, limit)
        } catch (_: Throwable) {
            lastTapSnapshot = null
        }
        for (i in annotated.indices) {
            elements.put(elementJson(i, annotated[i], mp, w, h, assigned[i] ?: 0))
        }
        return elements
    }

    // ---------------------------------------------------------------- v1.2.6 (code 47) 화면 지문 · 스플래시 판정

    /**
     * v1.2.6 (code 47): execute_actions 배치 중 화면이 바뀌었는지 비교하는 가벼운 화면 지문.
     * 활성 패키지 + 일부 노드의 text/desc/class/bounds 를 해시한다(최대 [FINGERPRINT_MAX_NODES]개).
     * 알 수 없으면 -1.
     */
    fun screenFingerprint(): Long {
        return try {
            val roots = collectWindowRoots()
            if (roots.isEmpty()) return -1L
            val sb = StringBuilder()
            val counter = intArrayOf(0)
            val rect = Rect()
            for (root in roots) {
                sb.append(root.packageName?.toString().orEmpty()).append('|')
                collectFingerprint(root, sb, counter, 0, rect)
                if (counter[0] >= FINGERPRINT_MAX_NODES) break
            }
            if (counter[0] == 0) -1L else (sb.toString().hashCode().toLong() and 0xFFFFFFFFL)
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun collectFingerprint(
        node: AccessibilityNodeInfo?,
        sb: StringBuilder,
        counter: IntArray,
        depth: Int,
        rect: Rect
    ) {
        if (node == null || depth > 24 || counter[0] >= FINGERPRINT_MAX_NODES) return
        counter[0]++
        try {
            // v1.2.8-test (code 59): 비밀번호 노드의 원문은 지문 계산에 포함하지 않는다.
            val passwordNode = isPasswordNode(node)
            val t = if (passwordNode) "" else node.text?.toString()?.trim().orEmpty()
            val d = if (passwordNode) "" else node.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() || d.isNotEmpty()) {
                try {
                    node.getBoundsInScreen(rect)
                } catch (_: Throwable) {
                    rect.setEmpty()
                }
                sb.append(t.take(40)).append('~').append(d.take(40)).append('~')
                    .append(rect.left).append(',').append(rect.top).append(',')
                    .append(rect.right).append(',').append(rect.bottom).append(';')
            }
        } catch (_: Throwable) {
        }
        val count = try {
            node.childCount
        } catch (_: Throwable) {
            0
        }
        for (i in 0 until count) {
            if (counter[0] >= FINGERPRINT_MAX_NODES) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            try {
                collectFingerprint(child, sb, counter, depth + 1, rect)
            } finally {
                recycleNodeCompat(child)
            }
        }
    }

    /**
     * v1.2.6 (code 47): open_app 직후 스플래시·로딩 판정용 — 화면에 보이는 상호작용 요소 수.
     * 알 수 없으면 -1.
     */
    fun interactiveElementCount(): Int {
        return try {
            val scan = scanWindows()
            if (scan.roots.isEmpty()) return -1
            val (w, h) = screenSize()
            if (w <= 0 || h <= 0) return -1
            // v1.2.8-test (code 59) #6: open_app 조기 탐지 — 상호작용 요소가 2개 보이는 순간 즉시 돌려준다(전체 트리 끝까지 세지 않음).
            var count = 0
            for (c in collectCandidates(scan, w, h)) {
                val ui = c.ui
                if (!ui.password && ui.enabled && UiReadPolicy.isOnScreen(ui, w, h) &&
                    (ui.editable || ui.clickableSelf || ui.checkable)
                ) {
                    count++
                    if (count >= ScreenSettlePolicy.OPEN_APP_MIN_INTERACTIVE_ELEMENTS) break
                }
            }
            count
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * v1.2.8 (code 46): Set-of-Mark 번호표(tap_id)로 최신 ui_elements 의 요소를 즉시 누른다.
     * 유효하지 않거나 만료된 id 는 errorJson(ok=false, executed_now=false)으로 명확히 돌려준다.
     *
     * v1.2.7-test (code 48): 누르기 직전에 화면 상태 키(패키지 + IME + 포커스 + 화면 지문)를 다시 계산해
     * 번호표 스냅샷 때와 달라졌으면(= 키보드가 올라오거나 화면이 바뀜) 누르지 않고 stale 오류를 돌려준다.
     * postProcess 가 최신 ui_elements 와 새 배지 스크린샷을 첨부해 모델이 바로 다시 고를 수 있다.
     *
     * v1.2.7-test (code 49): 상태 키와 별개로 **대상 요소의 현재 위치**를 라이브로 다시 스캔한다 —
     * 같은 요소(res_id → 라벨 → 근접)가 스냅샷 중심에서 18 norm 넘게 움직였거나 사라졌으면
     * 누르지 않고 stale_som_moved 오류를 돌려준다(스크롤·애니메이션 직후 간헐적 오클릭 차단).
     * 같은 요소가 그 자리에 있으면 더 신선한 라이브 중심을 누른다.
     */
    suspend fun tapById(id: Int, scopeProfile: ActionScopeGuard.Profile? = null): JSONObject {
        val item = somMap.resolve(id, SystemClock.uptimeMillis())
            ?: return errorJson(
                "번호표 $id 는 지금 화면에 없어요(없는 번호이거나 화면이 바뀌어 만료됐어요). 최신 ui_elements 의 tap_id 또는 center [x, y]로 다시 시도해 주세요.",
                retryable = true
            ).put("tap_id", id)
        // v1.2.7-test (code 51): 의도-범위 가드 — 번호표 대상이 요청하지 않은 부작용 버튼이면 누르지 않는다.
        scopeBlockJson(scopeProfile, item.label, "", item.resId, zone = item.zone, rowContext = item.rowContext)
            ?.let { return it }
        // v1.2.10 (code 73): 상태 키(somStateKey)와 라이브 이동 검사(liveMoveVerdict)가 같은 순간의 창 스캔을 공유한다.
        val preScanForId = try {
            scanWindows()
        } catch (_: Throwable) {
            null
        }
        val currentHard = try {
            somHardStateKey(preScanForId)
        } catch (_: Throwable) {
            ""
        }
        val contentChanged = if (somMap.stateMatches(currentHard)) {
            try {
                !somMap.contentMatches(somContentKey(preScanForId))
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        if (!somMap.stateMatches(currentHard)) {
            return errorJson(
                "tap_id $id 는 화면이 바뀌기 전 번호표예요 — 누르지 않았어요(키보드·화면 전환 감지). 첨부된 최신 ui_elements 의 tap_id 로 다시 골라 주세요.",
                retryable = true
            )
                .put("tap_id", id)
                .put("stale_tap_id", true)
                .put("reason", "stale_som_id")
                .put("executed_now", false)
        }
        // v1.2.7-test (code 49): 라이브 이동 검사 — 누르기 직전 실제 화면에서 같은 요소의 현재 중심을 찾는다.
        // v1.2.10-test (code 77): 내용 지문이 바뀐 화면이면 strict 모드(익명 노드 거부·모호 후보 거부)로 대조한다.
        val mp = mapping()
        val verdict = try {
            liveMoveVerdict(item, mp, preScanForId, strict = contentChanged)
        } catch (_: Throwable) {
            null
        }
        val freshness = SomStatePolicy.evaluateTapFreshness(
            hardMatches = somMap.stateMatches(currentHard),
            contentChanged = contentChanged,
            verdictFound = verdict?.found == true,
            verdictMoved = verdict?.moved == true
        )
        if (freshness == SomStatePolicy.TapFreshness.STALE_CONTENT_UNVERIFIED) {
            Log.i(TAP_TAG, "tap_id $id rejected: content changed and live scan unavailable")
            return errorJson(
                "tap_id $id 는 번호표를 만든 뒤 화면 내용이 바뀌었는데 대상을 다시 확인하지 못했어요 — 누르지 않았어요. 첨부된 최신 ui_elements 의 tap_id 로 다시 골라 주세요.",
                retryable = true
            )
                .put("tap_id", id)
                .put("stale_tap_id", true)
                .put("reason", "stale_som_content")
                .put("executed_now", false)
        }
        if (verdict != null && verdict.moved) {
            Log.i(
                TAP_TAG,
                "tap_id $id rejected: moved found=${verdict.found} match=${verdict.matchBy} strict=$contentChanged " +
                    "dx=${verdict.dxNorm} dy=${verdict.dyNorm} prev=(${item.centerX},${item.centerY}) live=(${verdict.liveX},${verdict.liveY})"
            )
            val e = errorJson(
                "tap_id $id 요소가 번호표를 만든 뒤 화면에서 움직였거나 사라졌어요 — 누르지 않았어요. 첨부된 최신 ui_elements 의 tap_id 로 다시 골라 주세요.",
                retryable = true
            )
                .put("tap_id", id)
                .put("stale_tap_id", true)
                .put("reason", "stale_som_moved")
                .put("executed_now", false)
                .put("snapshot_center", JSONArray().put(item.centerX).put(item.centerY))
                .put("moved_norm", JSONArray().put(verdict.dxNorm).put(verdict.dyNorm))
                .put("live_match", verdict.matchBy)
            if (verdict.found) e.put("live_center", JSONArray().put(verdict.liveX).put(verdict.liveY))
            return e
        }
        val tapX = if (verdict != null && verdict.found) verdict.liveX else item.centerX
        val tapY = if (verdict != null && verdict.found) verdict.liveY else item.centerY
        // v1.2.8-test (code 60): code 59 의 tap_id ACTION_CLICK 우선 실행을 되돌렸다.
        //  AOSP View.performAccessibilityActionInternal(ACTION_CLICK)은 isClickable() 만 참이면 실제 OnClickListener
        //  실행·UI 변화와 무관하게 true 를 반환한다. 조상 래퍼에 먹히면 아무 일도 없는데 "탭했어요"만 돌려주고
        //  제스처 폴백을 건너뛰어 오탭·무반응으로 보였다. 실제 터치 경로(dispatchGesture)로 누른다.
        val r = tapNormalized(tapX.toFloat(), tapY.toFloat(), allowSnap = false)
        r.put("tap_id", id)
        r.put("mark_method", "tap_id")
        if (item.label.isNotBlank()) r.put("label", item.label)
        if (item.resId.isNotBlank()) r.put("res_id", item.resId)
        // v1.2.7-test (code 52): 같은 모양 버튼 구분 정보를 응답과 tapped_target 에도 남긴다.
        if (item.zone.isNotBlank()) r.put("zone", item.zone)
        if (item.rowContext.isNotBlank()) r.put("row_context", item.rowContext.take(60))
        if (item.sameKeyCount >= 2) {
            r.put("same_key_index", item.sameKeyIndex)
            r.put("same_key_count", item.sameKeyCount)
            if (item.ordinal.isNotBlank()) r.put("ordinal", item.ordinal)
        }
        // tapped_target 은 tap_id 스냅샷 기준으로 덮어쓴다(라이브 중심 포함).
        val tt = JSONObject()
            .put("found", true)
            .put("snapped", false)
            .put("reason", "tap_id")
            .put("tap_id", id)
            .put("center", JSONArray().put(tapX).put(tapY))
        if (item.label.isNotBlank()) tt.put("label", item.label.take(60))
        if (item.resId.isNotBlank()) tt.put("res_id", item.resId.take(60))
        if (item.zone.isNotBlank()) tt.put("zone", item.zone)
        if (item.rowContext.isNotBlank()) tt.put("row_context", item.rowContext.take(60))
        if (item.ordinal.isNotBlank()) tt.put("ordinal", item.ordinal)
        r.put("tapped_target", tt)
        Log.i(
            TAP_TAG,
            "tap_id $id pixel=(${r.optInt("x", 0)},${r.optInt("y", 0)}) center=($tapX,$tapY) " +
                "label=${item.label} res=${item.resId} match=${verdict?.matchBy ?: "none"}"
        )
        return r
    }

    /**
     * v1.2.8-test (code 59) #12: wait_for_text — 현재 화면에 [text]가 나타날 때까지 로컬에서 기다린다.
     * (execute_actions 안에서 "앱 열기 → 검색 → 입력 → 결과 확인 → 제출" 같은 연속 작업을 왕복 1회로 처리)
     */
    suspend fun waitForText(text: String, timeoutMs: Long = 1500L): JSONObject {
        val q = text.trim()
        if (q.isEmpty()) return errorJson("wait_for_text에는 text가 필요해요", retryable = true).put("found", false)
        val waitMs = timeoutMs.coerceIn(100L, 5000L)
        val deadline = SystemClock.uptimeMillis() + waitMs
        var polls = 0
        while (true) {
            polls++
            val found = try {
                screenHasText(q)
            } catch (_: Throwable) {
                false
            }
            if (found) {
                return okJson("화면에 '$q'가 나타났어요").put("text", q).put("found", true).put("polls", polls)
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                return errorJson("'$q'가 ${waitMs}ms 안에 화면에 나타나지 않았어요", retryable = true)
                    .put("text", q)
                    .put("found", false)
                    .put("polls", polls)
                    .put("completed_action", false)
                    .put("not_done_yet", true)
            }
            delay(WAIT_FOR_TEXT_POLL_MS)
        }
    }

    /** 현재 보이는 창들에서 [query]와 매칭되는 노드가 있는지(가림·IME 필터 적용). */
    private fun screenHasText(query: String): Boolean {
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return false
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return false
        val screenRect = Rect(0, 0, w, h)
        for ((winIndex, root) in scan.roots) {
            val out = ArrayList<NodeMatch>()
            collectMatches(
                root, query, out, 0, intArrayOf(0), screenRect, requireVisible = true,
                windowIndex = winIndex, occluders = scan.occludersFor(winIndex), imeTop = scan.imeTop
            )
            if (out.isNotEmpty()) return true
        }
        return false
    }

    /** v1.2.7-test (code 49): tap_id 대상의 라이브 위치를 현재 화면 후보에서 다시 찾아 이동 여부를 판정한다. */
    private fun liveMoveVerdict(
        item: SomElementMap.SomItem,
        mp: CoordinateSpace.Mapping,
        preScan: WindowScan? = null,
        strict: Boolean = false
    ): TapTargetSnap.MoveVerdict? {
        val scan = preScan ?: scanWindows()
        if (scan.roots.isEmpty()) return null
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return null
        val cands = collectCandidates(scan, w, h)
        val rid = item.resId.trim()
        val lbl = item.label.trim().take(TapTargetSnap.LABEL_MATCH_CHARS)
        val live = ArrayList<TapTargetSnap.Live>(cands.size)
        for (nc in cands) {
            val ui = nc.ui
            if (!ui.visible || ui.password || !ui.enabled) continue
            if (ui.width <= 0 || ui.height <= 0) continue
            val label = UiReadPolicy.displayLabel(ui).take(TapTargetSnap.LABEL_MATCH_CHARS)
            val resId = ui.viewId.take(60)
            // v1.2.7-test (code 52): 같은 모양(res_id·라벨) 후보에만 행 맥락을 계산해 비용을 줄인다.
            val sameKey = (rid.isNotEmpty() && resId.equals(rid, ignoreCase = true)) ||
                (lbl.isNotEmpty() && label.equals(lbl, ignoreCase = true))
            val zone = try {
                UiDuplicateDisambiguator.zoneOf(
                    pxToNormX(ui.left.toFloat(), mp), pxToNormY(ui.top.toFloat(), mp),
                    pxToNormX(ui.right.toFloat(), mp), pxToNormY(ui.bottom.toFloat(), mp),
                    isModalWindow(scan, ui.windowIndex, w, h)
                )
            } catch (_: Throwable) {
                ""
            }
            val ctx = if (sameKey) {
                try {
                    rowContextFor(nc.node, ui.text, ui.desc, w, h)
                } catch (_: Throwable) {
                    ""
                }
            } else {
                ""
            }
            live.add(
                TapTargetSnap.Live(
                    label = label,
                    resId = resId,
                    className = ui.className,
                    centerX = pxToNormX(ui.centerX.toFloat(), mp),
                    centerY = pxToNormY(ui.centerY.toFloat(), mp),
                    left = pxToNormX(ui.left.toFloat(), mp),
                    top = pxToNormY(ui.top.toFloat(), mp),
                    right = pxToNormX(ui.right.toFloat(), mp),
                    bottom = pxToNormY(ui.bottom.toFloat(), mp),
                    clickable = ui.clickableSelf || ui.clickableAncestor || ui.checkable || ui.longClickable || ui.editable,
                    enabled = ui.enabled,
                    zone = zone,
                    rowContext = ctx
                )
            )
        }
        return TapTargetSnap.checkLiveMove(
            item.label, item.resId, item.centerX, item.centerY, live,
            prevClassName = item.className,
            prevRowContext = item.rowContext,
            prevZone = item.zone,
            strict = strict
        )
    }

    /**
     * v1.2.7-test (code 49): 캡처↔스캔 일관성 확인용 공개 래퍼(현재 화면 상태 키).
     * v1.2.10-test (code 77, Gemini Round 1 B2): 내용 지문이 아니라 **하드(구조) 키**를 돌려준다.
     *  - dynamic 화면(영상 시간·좋아요 숫자·타이핑)에서 캡처와 스캔이 조금 다른 순간이어도 같은 화면으로 보고
     *    재캡처 2회·배지 없는 스크린샷을 만들지 않는다.
     *  - 화면 전환·키보드·대화상자·인앱 탭 이동은 그대로 감지한다.
     */
    /**
     * v1.2.10-test (code 77, Gemini Round 2 P1): 캡처↔스캔 일치 판정용 frameSyncKey = 하드 키 + 클릭 가능 요소 레이아웃 앵커.
     *  스크롤·리스트 밀림은 클릭 요소 중심 양자화 좌표가 바뀌어 해시가 달라지고, 숫자·시계·커서·타이핑 변화는 그대로다.
     */
    fun screenStateKey(): String = try {
        val (sw, sh) = screenSize()
        val active = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        val layout = try {
            clickableLayoutHash(active, sw, sh)
        } catch (_: Throwable) {
            "none"
        }
        SomStatePolicy.frameSyncKey(somHardStateKey(), layout)
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.7-test (code 49): 마지막 uiElementsArray 스냅샷을 만든 화면 상태 키(없으면 ""). */
    fun somSnapshotStateKey(): String = try {
        somMap.stateKey()
    } catch (_: Throwable) {
        ""
    }

    /** v1.2.8 (code 46): AI 전송용 스크린샷에 그릴 현재 번호표 목록(만료됐으면 빈 목록). */
    fun currentSomBadges(nowMs: Long = SystemClock.uptimeMillis()): List<SomElementMap.SomItem> =
        somMap.activeItems(nowMs)

    /**
     * v1.2.8-test (code 58): screen_synced=false(캡처 프레임과 ui_elements 스캔 시점 차이)일 때
     * 번호 배지를 통째로 지우는 대신, **지금 화면에 그대로 남아 있는** 번호표만 골라 돌려준다.
     * (중심±24 norm + 라벨/res_id 일치 — [SomElementMap.matchesLive])
     */
    fun filterStableBadges(
        items: List<SomElementMap.SomItem>
    ): List<SomElementMap.SomItem> {
        if (items.isEmpty()) return emptyList()
        return try {
            val scan = scanWindows()
            if (scan.roots.isEmpty()) return emptyList()
            val (w, h) = screenSize()
            if (w <= 0 || h <= 0) return emptyList()
            val mp = mapping()
            val cands = collectCandidates(scan, w, h)
            val live = ArrayList<Triple<Int, Int, Pair<String, String>>>(cands.size)
            for (nc in cands) {
                val ui = nc.ui
                val cx = pxToNormX((ui.left + ui.width / 2f).coerceIn(0f, (w - 1).toFloat()), mp)
                val cy = pxToNormY((ui.top + ui.height / 2f).coerceIn(0f, (h - 1).toFloat()), mp)
                live.add(Triple(cx, cy, UiReadPolicy.displayLabel(ui).take(40) to ui.viewId.take(60)))
            }
            val out = ArrayList<SomElementMap.SomItem>(items.size)
            for (it in items) {
                if (it.id <= 0) continue
                var ok = false
                for ((cx, cy, lbl) in live) {
                    if (SomElementMap.matchesLive(it, cx, cy, lbl.first, lbl.second)) {
                        ok = true
                        break
                    }
                }
                if (ok) out.add(it)
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** v1.2.8 (code 46): 현재 유효한 번호표 개수(진단용). */
    fun somBadgeCount(): Int = somMap.activeItems(SystemClock.uptimeMillis()).size

    /** v1.2.7-test (code 48): 번호표 스냅샷 리비전(som_rev) — 매 uiElementsArray 마다 올라간다. */
    fun somRevision(): Long = somMap.revision()

    /**
     * v1.2.7-test (code 52): CommandDeduplicator 인스턴스 키 — 마지막 ui_elements 스냅샷에서
     * query 라벨에 맞는 요소가 **정확히 1개**면 그 위치·행 맥락 키를 돌려준다.
     * 같은 라벨이 여러 개면 어느 인스턴스인지 미리 알 수 없으므로 “”(중복 차단 유지 + tapText 모호 오류가 먼저 안내).
     */
    fun snapshotInstanceKeyForText(query: String): String {
        return try {
            val snap = lastTapSnapshot ?: return ""
            val q = query.trim().lowercase()
            if (q.isEmpty()) return ""
            val qv = UiReadPolicy.queryVariants(query).ifEmpty { listOf(q) }
            val hits = snap.elements.filter { el ->
                val l = UiDuplicateDisambiguator.norm(el.label)
                l.isNotEmpty() && qv.any { v -> l == v || (v.length >= 2 && (l.startsWith(v) || l.contains(v))) }
            }
            if (hits.size != 1) return ""
            val e = hits[0]
            listOf(e.zone, e.rowContext.trim().take(24), "${e.left},${e.top}").joinToString("|")
        } catch (_: Throwable) {
            ""
        }
    }

    /** v1.2.7-test (code 52): tap_id 번호표의 인스턴스 키 — 같은 id 라도 다른 행·다른 요소면 키가 달라진다. */
    fun somInstanceKey(id: Int): String {
        return try {
            val it = somMap.resolve(id, SystemClock.uptimeMillis()) ?: return ""
            listOf(
                it.label.trim().take(24),
                it.resId.trim().take(40),
                it.rowContext.trim().take(24),
                it.zone,
                "${it.centerX},${it.centerY}"
            ).joinToString("|")
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * v1.2.9-test (code 68): 전송 직후 오클릭 가드용 — 이 정규화 좌표에 있는 UI 후보의 라벨·res_id·icon_hint·action.
     * ToolExecutor 가 "방금 전송으로 입력창이 접힌 뒤 컴포저 보조 버튼(+, 카메라, 마이크…)을 누르려는지" 판단할 때 쓴다.
     */
    fun targetInfoAtNormalized(nx: Float, ny: Float): JSONObject? {
        return try {
            val scan = scanWindows()
            if (scan.roots.isEmpty()) return null
            val (w, h) = screenSize()
            if (w <= 0 || h <= 0) return null
            val cands = collectCandidates(scan, w, h).map { it.ui }
            val hit = UiReadPolicy.candidateAtNormalizedPoint(cands, nx.roundToInt(), ny.roundToInt(), w, h) ?: return null
            JSONObject()
                .put("label", UiReadPolicy.displayLabel(hit).take(60))
                .put("desc", hit.desc.take(60))
                .put("res_id", hit.viewId.take(60))
                .put("icon_hint", UiReadPolicy.iconHint(hit))
                .put("action_kind", UiReadPolicy.actionKind(hit))
        } catch (_: Throwable) {
            null
        }
    }

    /** v1.2.9-test (code 68): tap_id 번호표 요소의 라벨·res_id·icon_hint·action 정보(오클릭 가드용). */
    fun somTargetInfo(id: Int): JSONObject? {
        return try {
            val it = somMap.resolve(id, SystemClock.uptimeMillis()) ?: return null
            JSONObject()
                .put("label", it.label.take(60))
                .put("desc", "")
                .put("res_id", it.resId.take(60))
                .put("icon_hint", UiReadPolicy.iconHint(it.resId))
                .put("action_kind", it.action)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * v1.2.7-test (code 48): 화면 상태 키 — 패키지 + IME 상단 + 포커스된 노드 바운드 + 활성 앱 화면 지문.
     * tap_id 스냅샷 시점과 누르기 직전을 비교해, 키보드가 올라오거나 화면이 바뀐 뒤의 엉뚱한 탭을 막는다.
     * v1.2.10 (code 73): 이미 캐처한 창 스캔(preScan)을 넘기면 내부 scanWindows() 를 생략한다(도구 1회당 중복 스캔 제거).
     */
    /**
     * v1.2.10-test (code 77, Gemini Round 1 F2): **하드(구조) 상태 키** — 화면 전환 판정용.
     *  = 패키지 + IME 상단 + 포커스 입력창 bounds + 창 구조 요약 + 상단 17% 구조 앵커(SomStatePolicy).
     *  영상 타임라인·좋아요 숫자·입력 커서·채팅 타이핑 표시 같은 내용 변화에는 흔들리지 않고,
     *  앱 전환·키보드·대화상자·인앱 탭 이동/채팅방 진입(상단 타이틀 변경)은 즉시 달라진다.
     *  v1.2.10 (code 73): 이미 캐처한 창 스캔(preScan)을 넘기면 내부 scanWindows() 를 생략한다.
     */
    private fun somHardStateKey(preScan: WindowScan? = null, activeRoot: AccessibilityNodeInfo? = null): String {
        val active = try {
            activeRoot ?: rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        val pkg = try {
            active?.packageName?.toString().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val scan = try {
            preScan ?: scanWindows()
        } catch (_: Throwable) {
            null
        }
        val imeTop = scan?.imeTop ?: -1
        val focus = try {
            val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null) {
                val r = Rect()
                f.getBoundsInScreen(r)
                "${r.left},${r.top},${r.right},${r.bottom}"
            } else {
                ""
            }
        } catch (_: Throwable) {
            ""
        }
        // v1.2.7-test (code 50): 창 구조 요약(Z-order·종류·활성·경계)을 키에 포함 — 팝업·대화상자가 새로 뜨거나
        //  알림창이 내려오면 노드 해시가 같아도 상태 키가 달라진다.
        val winSummary = try {
            if (scan == null) 0L else {
                val sb = StringBuilder()
                for (w in scan.ordered) {
                    if (w.ownPackage) continue
                    val kind = when (w.kind) {
                        WindowOcclusion.Kind.APP -> "A"
                        WindowOcclusion.Kind.SYSTEM -> if (w.active) "S" else continue
                        WindowOcclusion.Kind.IME -> continue
                        else -> continue
                    }
                    sb.append(w.index).append(':').append(w.layer).append(':').append(kind).append(':')
                        .append(w.bounds.left).append(',').append(w.bounds.top).append(',')
                        .append(w.bounds.right).append(',').append(w.bounds.bottom).append(';')
                }
                sb.toString().hashCode().toLong() and 0xFFFFFFFFL
            }
        } catch (_: Throwable) {
            0L
        }
        val anchor = try {
            val (sw, sh) = screenSize()
            val labels = topAnchorLabels(active, sw, sh)
            SomStatePolicy.topAnchorHash(labels)
        } catch (_: Throwable) {
            "none"
        }
        return "$pkg|$imeTop|$focus|$winSummary|$anchor"
    }

    /** v1.2.10-test (code 77): 화면 **내용 지문**(휘발성 텍스트·숫자 포함). 하드 키가 같을 때 라이브 대조를 strict 로 할지 정하는 데만 쓴다. */
    private fun somContentKey(preScan: WindowScan? = null, activeRoot: AccessibilityNodeInfo? = null): String {
        val active = try {
            activeRoot ?: rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        val scan = try {
            preScan ?: scanWindows()
        } catch (_: Throwable) {
            null
        }
        return try {
            activeAppFingerprint(active, scan).toString()
        } catch (_: Throwable) {
            "-1"
        }
    }

    /** 상단 17% 라벨 + 하단 12% 탭 선택 상태("~s:" 선택 / "~:" 비선택) + 시트/다이얼로그 표식("#sheet") — 구조 앵커용(깊이·개수 제한). */
    private fun topAnchorLabels(active: AccessibilityNodeInfo?, w: Int, h: Int): List<String> {
        if (active == null || w <= 0 || h <= 0) return emptyList()
        val maxY = h * SomStatePolicy.TOP_ANCHOR_MAX_NORM_Y / 1000
        val minBottomY = h * 880 / 1000
        val out = ArrayList<String>(SomStatePolicy.TOP_ANCHOR_MAX_LABELS * 2)
        val counter = intArrayOf(0)
        val rect = Rect()
        try {
            collectTopAnchorLabels(active, out, counter, 0, rect, maxY, minBottomY)
        } catch (_: Throwable) {
        }
        return out
    }

    private fun collectTopAnchorLabels(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        counter: IntArray,
        depth: Int,
        rect: Rect,
        maxY: Int,
        minBottomY: Int
    ) {
        if (depth > 16 || counter[0] >= 60 || out.size >= SomStatePolicy.TOP_ANCHOR_MAX_LABELS * 2) return
        counter[0]++
        try {
            val cls = node.className?.toString().orEmpty()
            val rid = node.viewIdResourceName.orEmpty()
            if (cls.contains("BottomSheet") || cls.contains("Dialog") || rid.contains("bottom_sheet") || rid.contains("dialog")) {
                out.add("#sheet")
            } else if (!isPasswordNode(node)) {
                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                val raw = if (t.isNotEmpty()) t else d
                node.getBoundsInScreen(rect)
                val cy = (rect.top + rect.bottom) / 2
                val h0 = rect.height()
                val tail = if (rid.isNotEmpty()) rid.substringAfterLast('/') else ""
                if (cy > maxY && cy >= minBottomY && h0 > 0 && (raw.isNotEmpty() || tail.isNotEmpty())) {
                    val base = SomStatePolicy.normalizeAnchorLabel(if (raw.isNotEmpty()) raw else tail)
                    if (base.isNotEmpty()) out.add((if (node.isSelected) "~s:" else "~:") + base)
                } else if (raw.isNotEmpty() && h0 > 0 && cy <= maxY) {
                    val n = SomStatePolicy.normalizeAnchorLabel(raw)
                    if (n.isNotEmpty()) out.add(n)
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
            if (counter[0] >= 60 || out.size >= SomStatePolicy.TOP_ANCHOR_MAX_LABELS * 2) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            try {
                collectTopAnchorLabels(child, out, counter, depth + 1, rect, maxY, minBottomY)
            } finally {
                recycleNodeCompat(child)
            }
        }
    }

    /** 화면 내 보이는 클릭 가능 요소 중심을 24px 격자로 양자화해 목록 해시로 만든다(최대 24개, 깊이 14·80노드 제한). */
    private fun clickableLayoutHash(active: AccessibilityNodeInfo?, w: Int, h: Int): String {
        if (active == null || w <= 0 || h <= 0) return "none"
        val pts = ArrayList<String>(24)
        val counter = intArrayOf(0)
        val rect = Rect()
        try {
            collectClickablePoints(active, pts, counter, 0, rect, w, h)
        } catch (_: Throwable) {
        }
        return SomStatePolicy.layoutHash(pts)
    }

    private fun collectClickablePoints(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        counter: IntArray,
        depth: Int,
        rect: Rect,
        w: Int,
        h: Int
    ) {
        if (depth > 14 || counter[0] >= 80 || out.size >= 24) return
        counter[0]++
        try {
            if (node.isClickable && (node.isVisibleToUser || depth == 0)) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.right > 0 && rect.bottom > 0 && rect.left < w && rect.top < h) {
                    val cx = (rect.left + rect.right) / 2
                    val cy = (rect.top + rect.bottom) / 2
                    out.add(SomStatePolicy.quantizePoint(cx, cy))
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
            if (counter[0] >= 80 || out.size >= 24) break
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            try {
                collectClickablePoints(child, out, counter, depth + 1, rect, w, h)
            } finally {
                recycleNodeCompat(child)
            }
        }
    }

    /** 활성 앱(rootInActiveWindow 와 같은 패키지) 노드만 해시한다 — 상태바 시계 등 시스템 UI 변화에 흔들리지 않게. */
    private fun activeAppFingerprint(active: AccessibilityNodeInfo?, scan: WindowScan? = null): Long {
        val roots = scan?.rootList ?: collectWindowRoots()
        if (roots.isEmpty()) return -1L
        val activePkg = try {
            active?.packageName?.toString()
        } catch (_: Throwable) {
            null
        }
        val chosen = if (activePkg != null) roots.filter { r ->
            try {
                r.packageName?.toString() == activePkg
            } catch (_: Throwable) {
                false
            }
        }.ifEmpty { roots } else roots
        val sb = StringBuilder()
        val counter = intArrayOf(0)
        val rect = Rect()
        for (root in chosen) {
            collectFingerprint(root, sb, counter, 0, rect)
            if (counter[0] >= FINGERPRINT_MAX_NODES) break
        }
        return if (counter[0] == 0) -1L else (sb.toString().hashCode().toLong() and 0xFFFFFFFFL)
    }

    /**
     * v1.2.6(code 44): 화면에서 누를 수 있는 전송/제출 버튼 후보(보내기·전송·Send·검색 버튼 등).
     * input_text 결과의 action_buttons, 도구 결과의 action_buttons 에 쓰인다.
     */
    fun actionButtonsArray(maxButtons: Int = UiReadPolicy.MAX_ACTION_BUTTONS, kind: String? = null): JSONArray {
        val arr = JSONArray()
        val scan = scanWindows()
        if (scan.roots.isEmpty()) return arr
        val (w, h) = screenSize()
        if (w <= 0 || h <= 0) return arr
        val candidates = collectCandidates(scan, w, h)
        val picked = UiReadPolicy.actionButtons(
            candidates.map { it.ui }, w, h, kind, maxButtons.coerceIn(1, 10)
        )
        appendActionButtonsJson(arr, picked, w, h, mapping())
        return arr
    }

    /** v1.2.8-test (code 59) #4: 후보 목록에서 고른 action_buttons 를 JSON 배열로 채운다(스캔 재사용). */
    private fun appendActionButtonsJson(
        arr: JSONArray,
        picked: List<UiReadPolicy.UiCandidate>,
        w: Int,
        h: Int,
        mp: CoordinateSpace.Mapping
    ) {
        for (c in picked) {
            val o = JSONObject()
            val label = UiReadPolicy.displayLabel(c).take(UiReadPolicy.MAX_TEXT_CHARS)
            if (c.text.isNotBlank()) o.put("text", c.text.take(UiReadPolicy.MAX_TEXT_CHARS))
            if (c.desc.isNotBlank() && c.desc != c.text) o.put("desc", c.desc.take(UiReadPolicy.MAX_TEXT_CHARS))
            if (label.isNotBlank()) o.put("label", label.take(80))
            if (c.viewId.isNotBlank()) o.put("res_id", c.viewId.take(60))
            val icon = UiReadPolicy.iconHint(c)
            if (icon.isNotBlank()) o.put("icon_hint", icon)
            if (c.neighborLabel.isNotBlank()) o.put("neighbor_label", c.neighborLabel.take(60))
            o.put("kind", UiReadPolicy.actionKind(c))
            o.put("clickable", true)
            if (!c.enabled) o.put("enabled", false)
            val cx = c.centerX.toFloat().coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat())
            val cy = c.centerY.toFloat().coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat())
            val nx = pxToNormX(cx, mp)
            val ny = pxToNormY(cy, mp)
            o.put("center", JSONArray().put(nx).put(ny))
            o.put("centerNorm", JSONArray().put(nx).put(ny))
            o.put("w", CoordinateSpace.normLenX(c.width.toFloat(), mp))
            o.put("h", CoordinateSpace.normLenY(c.height.toFloat(), mp))
            o.put(
                "rect",
                JSONArray()
                    .put(pxToNormX(c.left.toFloat(), mp))
                    .put(pxToNormY(c.top.toFloat(), mp))
                    .put(pxToNormX(c.right.toFloat(), mp))
                    .put(pxToNormY(c.bottom.toFloat(), mp))
            )
            o.put("bounds", JSONArray().put(c.left).put(c.top).put(c.right).put(c.bottom))
            arr.put(o)
        }
    }

    /** get_screen_elements 도구 응답. */
    fun dumpUiElements(maxElements: Int = UiReadPolicy.DEFAULT_ELEMENT_LIMIT): JSONObject {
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
            "화면의 주요 UI 요소 ${elements.length()}개를 찾았어요(입력창 → 전송 버튼 → 버튼 → 화면 글자 순). 각 요소의 center [x, y]는 0~1000 정규화 좌표라 tap(x, y)에 그대로 넣으면 정확히 그 요소를 누릅니다. w·h는 그 요소 바운딩 박스의 0~1000 정규화 너비·높이이고, rect [left, top, right, bottom]도 0~1000 정규화 좌표입니다. type=\"input\"·editable=true 인 요소의 text는 아직 보내지 않은 입력창 초안이고, 일반 type=\"text\" 요소는 화면에 표시된 글자(이미 보낸 메시지·검색 결과 등)입니다. action=\"send\" 또는 \"submit\" 표시가 붙은 요소는 전송·검색 버튼입니다. focused=true 는 지금 포커스된 입력창, selected·checked 는 선택/체크 상태입니다. highlight_screen으로 표시할 때는 center [x, y]와 w·h를 그대로 width·height에 넣으면 요소에 딱 맞게 그려집니다. 글자가 있는 요소는 tap_text(text)도 사용할 수 있어요. 각 요소에 붙은 tap_id(N)은 AI에게 보내는 스크린샷의 번호 배지와 같은 번호이며 tap_id(id=N)으로 즉시 누를 수 있습니다."
        )
        response.put("package", activePkg)
        response.put("screenWidth", w)
        response.put("screenHeight", h)
        response.put("captureWidth", capW)
        response.put("captureHeight", capH)
        response.put("captureRegion", mappingJson(mapping()))
        response.put("coordinateSystem", "normalized_0_1000")
        response.put("count", elements.length())
        response.put("ui_elements", elements)
        response.put("som_rev", somMap.revision())
        val actions = actionButtonsArray()
        if (actions.length() > 0) response.put("action_buttons", actions)
        return response
    }

    // ---------------------------------------------------------------- get_ui_tree

    fun getUiTree(maxNodes: Int): JSONObject {
        val roots = collectWindowRoots()
        if (roots.isEmpty()) return errorJson("활성 화면을 읽을 수 없어요", retryable = true)
        val (w, h) = screenSize()
        val limit = maxNodes.coerceIn(5, 240)
        val nodes = JSONArray()
        val counter = intArrayOf(0)
        val mp = mapping()

        for (root in roots) {
            collectTree(root, nodes, counter, limit, 0, w, h, mp, onlyVisible = true)
            if (counter[0] >= limit) break
        }
        if (nodes.length() == 0) {
            counter[0] = 0
            for (root in roots) {
                collectTree(root, nodes, counter, limit, 0, w, h, mp, onlyVisible = false)
                if (counter[0] >= limit) break
            }
        }
        if (nodes.length() == 0) return errorJson("화면에서 읽을 수 있는 UI 노드를 찾지 못했어요", retryable = true)

        val activePkg = try {
            rootInActiveWindow?.packageName?.toString() ?: ""
        } catch (_: Throwable) {
            ""
        }
        val response = okJson("UI 트리를 읽었어요. centerNorm [x, y]은 현재 화면 전체 기준 0~1000 정규화 좌표로 tap(x, y)에 그대로 넣을 수 있어요. editable=true 인 노드의 text는 입력창에 남은 초안이고, 일반 text 노드는 화면에 표시된 글자입니다.")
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
        response.put("captureRegion", mappingJson(mp))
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
        mp: CoordinateSpace.Mapping,
        onlyVisible: Boolean
    ) {
        if (node == null || counter[0] >= maxNodes || depth > 30) return
        val visible = try {
            node.isVisibleToUser
        } catch (_: Throwable) {
            true
        }
        if (!onlyVisible || visible) {
            val password = isPasswordNode(node)
            // v1.2.8-test (code 59): collectTree(get_ui_tree) 는 비밀번호 노드 자체를 내지 않는다
            // (stateDescription·위치·편집 상태 노출 방지). 자식 노드는 아래에서 계속 순회한다.
            if (!password) {
                val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = hintTextOf(node)
            val viewId = try {
                node.viewIdResourceName?.substringAfterLast('/') ?: ""
            } catch (_: Throwable) {
                ""
            }
            val className = try {
                node.className?.toString()?.substringAfterLast('.') ?: ""
            } catch (_: Throwable) {
                ""
            }

            val isClickable = try {
                node.isClickable
            } catch (_: Throwable) {
                false
            }
            val isEditable = try {
                node.isEditable
            } catch (_: Throwable) {
                false
            }
            val isScrollable = try {
                node.isScrollable
            } catch (_: Throwable) {
                false
            }
            val isFocused = try {
                node.isFocused
            } catch (_: Throwable) {
                false
            }
            val interesting = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() ||
                isClickable || isEditable || isScrollable || isFocused
            if (interesting) {
                val rect = Rect()
                try {
                    node.getBoundsInScreen(rect)
                } catch (_: Throwable) {
                }
                if (rect.width() > 0 && rect.height() > 0) {
                    val o = JSONObject()
                    o.put("index", counter[0])
                    if (text.isNotEmpty()) o.put("text", text.take(UiReadPolicy.MAX_TEXT_CHARS))
                    if (desc.isNotEmpty() && desc != text) o.put("desc", desc.take(UiReadPolicy.MAX_TEXT_CHARS))
                    if (hint.isNotEmpty() && hint != text && hint != desc) o.put("hint", hint.take(UiReadPolicy.MAX_TEXT_CHARS))
                    if (viewId.isNotEmpty()) o.put("id", viewId)
                    if (className.isNotEmpty()) o.put("class", className)
                    o.put("clickable", isClickable)
                    if (isEditable) o.put("editable", true)
                    if (isFocused) o.put("focused", true)
                    val selected = try {
                        node.isSelected
                    } catch (_: Throwable) {
                        false
                    }
                    val checked = try {
                        node.isChecked
                    } catch (_: Throwable) {
                        false
                    }
                    val enabled = try {
                        node.isEnabled
                    } catch (_: Throwable) {
                        true
                    }
                    if (selected) o.put("selected", true)
                    if (checked) o.put("checked", true)
                    if (!enabled) o.put("enabled", false)
                    if (isScrollable) o.put("scrollable", true)
                    val state = stateDescriptionOf(node)
                    if (state.isNotEmpty()) o.put("state", state.take(60))
                    o.put("visible", visible)
                    o.put("bounds", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
                    o.put("center", JSONArray().put(rect.centerX()).put(rect.centerY()))
                    o.put(
                        "centerNorm",
                        JSONArray()
                            .put(pxToNormX(rect.exactCenterX(), mp))
                            .put(pxToNormY(rect.exactCenterY(), mp))
                    )
                    out.put(o)
                    counter[0]++
                }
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
            try {
                collectTree(child, out, counter, maxNodes, depth + 1, screenW, screenH, mp, onlyVisible)
            } finally {
                recycleNodeCompat(child)
            }
        }
    }

    // ---------------------------------------------------------------- open_app

    fun openApp(appName: String, packageName: String): JSONObject {
        val pm = packageManager
        val entries = try {
            AppLaunchMatcher.collectLaunchable(this)
        } catch (_: Throwable) {
            emptyList()
        }

        val appArg = appName.trim()
        val pkgArg = packageName.trim()

        // 1) 패키지명이 정확히 일치할 때만 패키지명으로 바로 연다.
        //    v1.2.3: 부분 일치(contains)로 비슷한 패키지를 임의로 열던 동작을 제거했다.
        if (pkgArg.isNotEmpty()) {
            val exact = AppLaunchMatcher.findExactByPackage(pkgArg, entries)
            if (exact != null) return launchApp(pm, exact, AppLaunchMatcher.MatchKind.EXACT_PACKAGE)
        }

        // 2) 앱 이름으로 찾는다. v1.2.9-test (code 67): 정확 일치(라벨·패키지·대표 별칭) 또는
        //    길이 3자 이상 편집거리 1 이하가 전체에서 유일한 오타만 즉시 실행한다.
        val query = appArg.ifBlank { pkgArg }
        if (query.isEmpty()) {
            return errorJson("열 앱 이름(app_name)이나 패키지명(package_name)이 필요해요", retryable = false)
        }
        val result = AppLaunchMatcher.findBest(query, entries)
        val best = result.best
        if (best != null) return launchApp(pm, best, result.kind)

        // 3) 바로 열지 않고 후보 목록을 돌려준다 — AI가 화면 맥락/사용자 확인으로 정확히 고르게 한다.
        val merged = LinkedHashMap<String, AppLaunchMatcher.AppEntry>()
        for (c in result.candidates) merged.putIfAbsent(c.packageName, c)
        if (pkgArg.isNotEmpty()) {
            for (c in AppLaunchMatcher.findByPackageFragment(pkgArg, entries)) merged.putIfAbsent(c.packageName, c)
        }
        val candidateList = merged.values.take(6)
        val candidatesJson = JSONArray()
        for (c in candidateList) {
            candidatesJson.put(
                JSONObject()
                    .put("app", c.label)
                    .put("package", c.packageName)
            )
        }
        if (candidateList.isEmpty()) {
            return errorJson("'$query' 앱을 찾지 못했어요. 설치된 앱이 없거나 접근할 수 없어요.", retryable = false)
                .put("ambiguous", false)
                .put("candidates", candidatesJson)
        }
        val multiple = candidateList.size > 1
        val message = if (multiple) {
            "'$query' 이름만으로는 앱을 확실히 고르기 어려워요. 비슷한 이름의 앱이 ${candidateList.size}개 있어 하나를 임의로 열지 않았어요. 후보 중에서 고르세요."
        } else {
            "'$query'와 정확히 일치하는 앱이 없어요. 비슷한 앱 후보 1개를 확인하세요."
        }
        return errorJson(message, retryable = false)
            .put("ambiguous", true)
            .put("candidates", candidatesJson)
            .put(
                "hint",
                "candidates의 package 값을 open_app(package_name=...)에 넣으면 바로 열 수 있어요. 사용자의 말과 지금 화면 맥락에서 가장 유력한 후보를 바로 고르세요. 완전히 동률이거나 맥락이 없을 때만 후보를 짧게 한 번 묻고, 이름만 비슷한 다른 앱을 임의로 열지 마세요."
            )
    }

    /** 매칭된 앱을 실제로 실행한다. */
    private fun launchApp(
        pm: PackageManager,
        app: AppLaunchMatcher.AppEntry,
        kind: AppLaunchMatcher.MatchKind? = null
    ): JSONObject {
        // v1.2.9-test (code 69): 앱이 이미 화면에 떠 있으면 다시 띄우지 않고 그 화면을 유지한다.
        //  - "여기에 보내줘"처럼 열려 있는 화면을 그대로 쓰는 요청을 보호하고, 불필요한 재실행을 막는다.
        val fgPkg = try {
            foregroundAppInfo()?.first.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (fgPkg == app.packageName) {
            val out = okJson("'${app.label}' 앱은 이미 화면에 열려 있어요")
                .put("package", app.packageName)
                .put("app", app.label)
                .put("already_foreground", true)
            if (kind != null) out.put("match", kind.name.lowercase())
            return out
        }
        val launch = AppLaunchMatcher.buildLaunchIntent(pm, app)
            ?: return errorJson("'${app.label}' 앱의 실행 화면을 찾지 못했어요", retryable = false)
        // v1.2.9-test (code 69): 기존 태스크 스택을 지우는 CLEAR_TASK 는 쓰지 않는다(사용자 작성 중 화면 보호).
        launch.addFlags(AppLaunchMatcher.launchFlags())
        return try {
            startActivity(launch)
            val out = okJson("'${app.label}' 앱을 열었어요")
                .put("package", app.packageName)
                .put("app", app.label)
            if (kind != null) out.put("match", kind.name.lowercase())
            out
        } catch (t: Throwable) {
            errorJson("앱 실행 실패: ${t.message ?: "알 수 없는 오류"}", retryable = true)
        }
    }

    companion object {
        private const val TAG = "SkyAccessibility"
        // v1.2.6(code 44): 인스타 DM·카톡처럼 노드가 많은 화면에서도 전송 버튼·최근 글이 잘리지 않게 스캔 한도를 늘렸다.
        /** v1.2.7-test (code 49): 탭 진단 로그 태그 — 진단 카드의 최근 탭 1줄과 같은 내용을 Logcat 에 남긴다. */
        private const val TAP_TAG = "SkyTap"

        private const val MAX_SCAN_NODES = 1200
        /** v1.2.9-test (code 66): 사후 검증용 이벤트 링버퍼 상한. */
        private const val MAX_UI_EVENT_RING = 32
        private const val MAX_MATCHES = 60
        // v1.2.9-test (code 68): False Occlusion/Missing Element 근본 수정 — 무거운 화면(릴스·쇼츠 등)에서
        //  스캔 한도(2400노드/240후보)에 먼저 걸려 우측 액션 바(좋아요 등)가 후보에서 통째로 빠지던 문제 → 한도 상향.
        private const val MAX_ELEMENT_SCAN_NODES = 3600
        private const val MAX_ELEMENT_CANDIDATES = 360

        /** v1.2.6(code 44): ACTION_SET_TEXT 직후 입력창 글자가 반영될 때까지 기다리는 최대 시간(ms). */
        private const val INPUT_COMMIT_WAIT_MS = 140L

        /** v1.2.6(code 44): 전송/제출 버튼을 누른 뒤 입력창이 비었는지 다시 읽기 전 대기하는 최대 시간(ms). */
        private const val SUBMIT_VERIFY_WAIT_MS = 260L

        /** v1.2.8 (code 46): 입력창 글자 반영·비움 확인 폴링 간격(ms). */
        private const val FIELD_POLL_MS = 20L

        /** v1.2.8 (code 46): IME 엔터 후 입력창이 비는지 확인하는 최대 대기(ms). */
        private const val IME_ENTER_VERIFY_MS = 140L

        /** v1.2.6 (code 47): input_text(submit=false) 초안을 기억하는 유효 시간(ms). */
        private const val DRAFT_TTL_MS = 60_000L

        /** v1.2.7-test (code 50): 후보 ↔ tap_id/스냅샷 요소 매칭 허용 중심 거리(0~1000 정규화 합). */
        private const val TAP_ID_MATCH_NORM = 8

        /** v1.2.8-test (code 59) #12: wait_for_text 화면 재확인 간격(ms). */
        private const val WAIT_FOR_TEXT_POLL_MS = 120L

        /** v1.2.7-test (code 52): row_context 수집 한도 — 조상 깊이·형제 수·방문 노드·글자 깊이. */
        private const val ROW_CONTEXT_MAX_DEPTH = 6
        private const val ROW_CONTEXT_MAX_SIBLINGS = 10
        private const val ROW_CONTEXT_MAX_NODES = 48
        private const val ROW_CONTEXT_MAX_TEXT_DEPTH = 2

        /** v1.2.9-test (code 68): 전송 직후 다중 성공 신호(말풍선·화면 반응)를 폴링하는 전체 최대 시간(ms). */
        private const val SEND_VERIFY_MAX_WAIT_MS = 1200L

        /** v1.2.9-test (code 68): 전송 증거 폴링 간격(ms) — 입력창 상태만 읽는다. */
        private const val SEND_VERIFY_POLL_MS = 70L

        /** v1.2.9-test (code 68.4): 전체 트리 증거 스캔 간격(ms)과 최대 횟수(R2-05 IPC 제한). */
        private const val SEND_EVIDENCE_INTERVAL_MS = 300L
        private const val SEND_EVIDENCE_MAX_SCANS = 4

        /** v1.2.9-test (code 68.5): 첫 전체 스캔 지연(ms) — UI 갱신 전 0ms 스캔 낭비 제거(R3-04). */
        private const val SEND_EVIDENCE_FIRST_DELAY_MS = 150L

        /** v1.2.6 (code 47): 화면 지문 계산 시 방문할 최대 노드 수. */
        private const val FINGERPRINT_MAX_NODES = 180

        // 탭 스트로크는 짧게 유지해 합성 제스처가 화면 입력을 점유하는 시간을 최소화한다.
        // v1.2.7-test (code 49): 50 → 60ms — 웹뷰·커스텀 터치 리스너에서 단일 점 50ms 탭 누락을 줄인다(롱프레스 400ms 와 여유 충분).
        const val DEFAULT_TAP_MS = 60L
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
        /** v1.2.7-test (code 49): 터치 통과 플래그를 건 뒤 InputDispatcher 반영까지 기다리는 시간(약 1.5 VSync). */
        private const val PASS_THROUGH_SETTLE_MS = 24L
        /** v1.2.2: 드로잉 여러 획 사이 간격(ms) — Android 14/15 터치 씹힘·그림 앱 Undo 충돌 방지 (50~80 권장) */
        private const val STROKE_GAP_MS = 60L

        @Volatile
        var instance: SkyAccessibilityService? = null
            private set

        /**
         * v1.2.6(code 44): 성공 응답에도 ok/executed_now/completed_action/not_done_yet 를 명시한다.
         * (도구 자체가 실행됐다는 표시이고, 목표 달성은 최신 화면에서 확인해야 한다)
         */
        fun okJson(message: String): JSONObject = JSONObject()
            .put("status", "ok")
            .put("ok", true)
            .put("executed_now", true)
            .put("completed_action", true)
            .put("not_done_yet", false)
            .put("retryable", false)
            .put("message", message)

        /**
         * v1.2.6(code 44): 실패·미발견·모호함 결과. "아직 실행/완료되지 않음 — 완료라고 말하지 말 것"을
         * 명시적 필드와 next_step_hint 로 모델에 전달한다.
         */
        fun errorJson(message: String, retryable: Boolean = false): JSONObject {
            val f = com.skyagent.app.tools.ToolResultPolicy.failure(retryable)
            return JSONObject()
                .put("status", "error")
                .put("ok", f.ok)
                .put("executed_now", f.executedNow)
                .put("completed_action", f.completedAction)
                .put("not_done_yet", f.notDoneYet)
                .put("retryable", retryable)
                .put("message", message)
                .put("hint", f.hint)
                .put("next_step_hint", f.nextStepHint)
        }
    }
}
