package com.skyagent.app.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.hardware.HardwareBuffer
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * v1.2.8-test (code 53): Android 14+(API 34) `AccessibilityService.takeScreenshotOfWindow` 로
 * **대상 앱 창만** 캡처하는 화면 프레임 소스 — Sky Agent 의 HUD(하단 배지·자막·커서·글로우)가
 * 캡처에 전혀 찍히지 않고, 화면 캡처 깜빡임/전환도 없다.
 *
 * v1.2.8-test (code 58) — 좌표 정합 합성:
 *  - takeScreenshotOfWindow 의 HardwareBuffer 는 창 Surface(DecorView) 자체의 크기·원점이다
 *    (AccessibilityWindowInfo.bounds = 터치영역 외접과 다름). 그래서 **매 프레임 버퍼 크기를 보고**
 *    [WindowCapturePolicy.compositePlacement] 로 배치를 정한다.
 *    · 버퍼가 디스플레이 크기와 ±2px 이내(edge-to-edge 전체 화면 Surface) → 원점 (0,0) 그대로.
 *    · 버퍼가 더 작으면(상태바/내비바 인셋만큼 작은 창) 창 루트에서 구한 Surface 원점에 검은 전체
 *      디스플레이 캔버스로 합성 → 0~1000 정규화 좌표가 전체 디스플레이와 1:1 유지.
 *    · 원점을 믿을 수 없으면(placement null) 실패 처리 후 MediaProjection 안전 폴백.
 *  - 합성 결과(전체 디스플레이 크기)를 긴 변 1280px 리사이즈 + JPEG 80 인코딩 → `onFrame(jpeg, cw, ch)`.
 *  - 실패(스로틀링·FLAG_SECURE·무효 windowId·원점 불명) · API 34 미만 · 비전체화면 창 · IME/시스템 창 위 →
 *    정책이 MediaProjection(ScreenCapturer) 폴백을 고르고, 이 소스는 `onStateChanged(false, reason)` 만 알린다.
 */
class WindowScreenshotCapturer(
    private val apiLevel: Int,
    private val ownPackage: String,
    private val windowsProvider: () -> List<WindowCapturePolicy.WindowInfo>,
    private val accessibilityAvailable: () -> Boolean,
    private val imeVisibleProvider: () -> Boolean = { false },
    private val displaySizeProvider: () -> Pair<Int, Int>,
    private val stateKeyProvider: () -> String,
    private val encodingProvider: () -> Pair<Int, Int>,
    private val requestScreenshot: (
        windowId: Int,
        executor: Executor,
        callback: AccessibilityService.TakeScreenshotCallback
    ) -> Boolean,
    private val onFrame: (ByteArray, Int, Int) -> Unit,
    private val onStateChanged: (active: Boolean, reason: String) -> Unit = { _, _ -> },
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val intervalMs: Long = INTERVAL_MS
) : FrameSource {

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var handler: Handler? = null

    private var thread: HandlerThread? = null

    @Volatile
    private var active: Boolean = false

    @Volatile
    private var lastReason: String = "init"

    @Volatile
    private var cooldownUntilMs: Long = 0L

    @Volatile
    private var inFlight: Boolean = false

    /** v1.2.10-test (code 75): inFlight 요청 시작 시각(워치독용) · 마지막 요청 시각(시스템 333ms 최소 간격 가드). */
    @Volatile
    private var inFlightSinceMs: Long = 0L

    @Volatile
    private var lastRequestAtMs: Long = 0L

    /** v1.2.10-test (code 75): inFlight 중 fresh 요청이 와서 캐시를 먼저 돌려준 경우, 완료 직후 1장 더 캡처. */
    @Volatile
    private var rerunAfterInFlight: Boolean = false

    /** v1.2.10-test (code 75): inFlight 워치독으로 복구한 횟수(진단·계측). */
    @Volatile
    var inflightRecoveries: Long = 0L
        private set

    /** v1.2.10-test (code 75): 마지막으로 전달한 프레임의 내용 다이제스트(CRC32). 0 이면 미전달. */
    @Volatile
    private var lastDeliveredDigestValue: Long = 0L

    private var digestPixels: IntArray = IntArray(0)

    @Volatile
    private var lastFrameJpeg: ByteArray? = null

    @Volatile
    private var lastFrameCw: Int = 0

    @Volatile
    private var lastFrameCh: Int = 0

    @Volatile
    private var lastFrameStateKey: String = ""

    @Volatile
    private var lastDeliveredFromCache: Boolean = false

    @Volatile
    var framesCaptured: Long = 0L
        private set

    @Volatile
    var lastErrorCode: Int = 0
        private set

    @Volatile
    var encodeErrors: Long = 0L
        private set

    /** v1.2.8-test (code 58): 마지막 프레임의 합성 방식 진단 문자열(전체화면 Surface / 합성 위치 / 실패 사유). */
    @Volatile
    var lastCompositeNote: String = ""
        private set

    private val freshCallbacks = CopyOnWriteArrayList<(ByteArray, Int, Int) -> Unit>()

    /** v1.2.8-test (code 59): SoM 배지를 그린 뒤 JPEG 1회만 인코딩하도록 Bitmap 으로 전달하는 콜백들. */
    private val freshShotCallbacks = ConcurrentLinkedQueue<(Bitmap?, ByteArray?, Int, Int) -> Unit>()

    fun start(): Boolean {
        if (running) return true
        running = true
        val ht = HandlerThread("SkyWindowCapture")
        ht.start()
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        h.post(loop)
        return true
    }

    fun stop() {
        running = false
        try {
            handler?.removeCallbacksAndMessages(null)
        } catch (_: Throwable) {
        }
        try {
            thread?.quitSafely()
        } catch (_: Throwable) {
        }
        handler = null
        thread = null
        freshCallbacks.clear()
        freshShotCallbacks.clear()
        setActive(false, "stopped")
    }

    fun isActive(): Boolean = active

    fun currentReason(): String = lastReason

    fun cooldownUntil(): Long = cooldownUntilMs

    fun lastFrameSize(): Int = lastFrameJpeg?.size ?: 0

    override fun frameStateKey(): String = lastFrameStateKey

    override fun lastDeliveredWasCache(): Boolean = lastDeliveredFromCache

    /** v1.2.10-test (code 75): 창 캡처도 내용 다이제스트를 제공한다(예전엔 0 → noteFrameChangedFromSource 조기 반환). */
    override fun lastDeliveredDigest(): Long = lastDeliveredDigestValue

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                attempt(fromFreshRequest = false)
            } catch (t: Throwable) {
                Log.w(TAG, "window capture tick failed: ${t.message}")
            }
            try {
                handler?.postDelayed(this, intervalMs)
            } catch (_: Throwable) {
            }
        }
    }

    override fun requestFreshFrame(onCaptured: (ByteArray, Int, Int) -> Unit): Boolean {
        val h = handler ?: return false
        if (!running) return false
        freshCallbacks.add(onCaptured)
        h.post {
            if (!running) {
                freshCallbacks.remove(onCaptured)
                return@post
            }
            try {
                attempt(fromFreshRequest = true)
            } catch (_: Throwable) {
            }
        }
        return true
    }

    /** v1.2.8-test (code 59): 도구 결과 스크린샷용으로 Bitmap 을 요청한다(이중 JPEG 압축 제거). */
    fun requestFreshScreenshot(onCaptured: (Bitmap?, ByteArray?, Int, Int) -> Unit): Boolean {
        val h = handler ?: return false
        if (!running) return false
        freshShotCallbacks.add(onCaptured)
        h.post {
            if (!running) {
                freshShotCallbacks.remove(onCaptured)
                return@post
            }
            try {
                attempt(fromFreshRequest = true)
            } catch (_: Throwable) {
            }
        }
        return true
    }

    private fun setActive(newActive: Boolean, reason: String) {
        if (active == newActive && lastReason == reason) return
        active = newActive
        lastReason = reason
        try {
            onStateChanged(newActive, reason)
        } catch (_: Throwable) {
        }
    }

    private fun attempt(fromFreshRequest: Boolean) {
        if (!running) return
        val now = nowMs()
        val (dw, dh) = try {
            displaySizeProvider()
        } catch (_: Throwable) {
            0 to 0
        }
        val available = try {
            accessibilityAvailable()
        } catch (_: Throwable) {
            false
        }
        val windows = if (available) {
            try {
                windowsProvider()
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val imeVisible = try {
            imeVisibleProvider()
        } catch (_: Throwable) {
            false
        }
        val choice = WindowCapturePolicy.chooseSource(
            apiLevel = apiLevel,
            accessibilityAvailable = available,
            windows = windows,
            displayW = dw,
            displayH = dh,
            ownPackage = ownPackage,
            cooldownUntilMs = cooldownUntilMs,
            nowMs = now,
            imeVisible = imeVisible
        )
        val target = choice.target
        if (choice.source != WindowCapturePolicy.SOURCE_WINDOW || target == null) {
            setActive(false, choice.reason)
            if (fromFreshRequest) deliverFreshFromCacheOrDrop()
            return
        }
        // v1.2.10-test (code 75, Gemini Round 1 P0): 시스템 최소 간격(≈333ms) 가드.
        //  - fresh·정기 요청이 350ms 안에 겹치면 ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT → 쿨다운·폴백.
        //  - fresh 는 남은 간격 뒤 다시 시도(콜백 유지), 정기 틱은 이번 틱을 건너뛴다(다음 1000ms 틱이 처리).
        val gapWait = WindowCapturePolicy.minGapRemainingMs(now, lastRequestAtMs)
        if (gapWait > 0L) {
            if (fromFreshRequest) {
                try {
                    handler?.postDelayed({ if (running) attempt(fromFreshRequest = true) }, gapWait.coerceAtLeast(1L))
                } catch (_: Throwable) {
                }
            }
            return
        }
        if (inFlight) {
            // v1.2.10-test (code 75): inFlight 워치독 — 콜백 유실로 굳으면 자동 복구(영구 0 FPS 방지).
            if (WindowCapturePolicy.inFlightTimedOut(now, inFlightSinceMs, IN_FLIGHT_TIMEOUT_MS)) {
                inFlight = false
                inFlightSinceMs = 0L
                inflightRecoveries += 1L
                Log.w(TAG, "window capture inFlight timeout — recovering")
                handleFailure(WindowCapturePolicy.CODE_INTERNAL, "inflight_timeout")
                if (fromFreshRequest) deliverFreshFromCacheOrDrop()
                return
            }
            if (fromFreshRequest) {
                // 질문·발화 시점의 FRESH 는 캐시를 먼저 주고, inFlight 가 끝나면 1장 더 캡처하게 한다.
                rerunAfterInFlight = true
                deliverFreshFromCacheOrDrop()
            }
            return
        }
        inFlight = true
        inFlightSinceMs = now
        lastRequestAtMs = now
        val executor = Executor { r -> handler?.post(r) ?: r.run() }
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                try {
                    handleSuccess(screenshot, target)
                } catch (t: Throwable) {
                    handleFailure(WindowCapturePolicy.CODE_INTERNAL, null)
                    Log.w(TAG, "window screenshot handle failed: ${t.message}")
                } finally {
                    inFlight = false
                    inFlightSinceMs = 0L
                    scheduleRerunAfterInFlight()
                }
            }

            override fun onFailure(errorCode: Int) {
                inFlight = false
                inFlightSinceMs = 0L
                handleFailure(errorCode, null)
                if (fromFreshRequest) deliverFreshFromCacheOrDrop()
                scheduleRerunAfterInFlight()
            }
        }
        val started = try {
            requestScreenshot(target.windowId, executor, callback)
        } catch (t: Throwable) {
            Log.w(TAG, "requestScreenshot threw: ${t.message}")
            false
        }
        if (!started) {
            inFlight = false
            inFlightSinceMs = 0L
            handleFailure(WindowCapturePolicy.CODE_INTERNAL, null)
            if (fromFreshRequest) deliverFreshFromCacheOrDrop()
        }
    }

    /** v1.2.10-test (code 75): inFlight 중 들어온 fresh 요청이 있으면 간격 가드를 지켜 한 번 더 캡처한다. */
    private fun scheduleRerunAfterInFlight() {
        if (!rerunAfterInFlight) return
        rerunAfterInFlight = false
        if (!running) return
        val wait = WindowCapturePolicy.minGapRemainingMs(nowMs(), lastRequestAtMs).coerceAtLeast(1L)
        try {
            handler?.postDelayed({ if (running) attempt(fromFreshRequest = false) }, wait)
        } catch (_: Throwable) {
        }
    }

    private fun handleSuccess(screenshot: AccessibilityService.ScreenshotResult, target: WindowCapturePolicy.WindowInfo) {
        var hb: HardwareBuffer? = null
        var hardwareBitmap: Bitmap? = null
        var soft: Bitmap? = null
        var composite: Bitmap? = null
        try {
            val buffer = screenshot.hardwareBuffer
            hb = buffer
            val colorSpace = screenshot.colorSpace
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
            val wrapped = hardwareBitmap ?: run {
                handleFailure(WindowCapturePolicy.CODE_INTERNAL, null)
                return
            }
            // copy() 로 소프트웨어 비트맵에 복사한 뒤 HardwareBuffer 는 즉시 닫는다(메모리 누수 방지).
            soft = wrapped.copy(Bitmap.Config.ARGB_8888, false)
            try {
                wrapped.recycle()
            } catch (_: Throwable) {
            }
            hardwareBitmap = null
            try {
                buffer.close()
            } catch (_: Throwable) {
            }
            hb = null
            val src = soft
            if (src == null || src.width <= 0 || src.height <= 0) {
                handleFailure(WindowCapturePolicy.CODE_INTERNAL, null)
                return
            }
            val (dw, dh) = try {
                displaySizeProvider()
            } catch (_: Throwable) {
                0 to 0
            }
            // v1.2.8-test (code 58): 버퍼 크기/원점으로 전체 디스플레이 캔버스 배치를 결정한다.
            val place = WindowCapturePolicy.compositePlacement(target, dw, dh, src.width, src.height)
            if (place == null) {
                Log.w(
                    TAG,
                    "window screenshot placement unknown: buf=${src.width}x${src.height} disp=${dw}x${dh} " +
                        "origin=(${target.originX},${target.originY}) hasOrigin=${target.hasOrigin}"
                )
                handleFailure(WindowCapturePolicy.CODE_INTERNAL, WindowCapturePolicy.REASON_ORIGIN_UNKNOWN)
                return
            }
            val displayFrame: Bitmap = if (place.fullDisplay && src.width == place.destWidth && src.height == place.destHeight) {
                // 이미 전체 디스플레이 크기 Surface — 그대로 사용(원점 0,0).
                lastCompositeNote = "full ${src.width}x${src.height}"
                src
            } else {
                val canvasBmp = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
                composite = canvasBmp
                val canvas = Canvas(canvasBmp)
                canvas.drawColor(Color.BLACK)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                val srcRect = Rect(0, 0, src.width, src.height)
                val destRect = Rect(
                    place.destLeft, place.destTop,
                    place.destLeft + place.destWidth, place.destTop + place.destHeight
                )
                canvas.drawBitmap(src, srcRect, destRect, paint)
                lastCompositeNote = "composite ${src.width}x${src.height} -> $destRect in ${dw}x${dh}"
                canvasBmp
            }
            val (maxSide, quality) = try {
                encodingProvider()
            } catch (_: Throwable) {
                ScreenCapturer.DEFAULT_MAX_LONG_SIDE to ScreenCapturer.DEFAULT_JPEG_QUALITY
            }
            val (outW, outH) = ScreenCapturer.outputSizeFor(displayFrame.width, displayFrame.height, maxSide)
            val scaled = if (displayFrame.width != outW || displayFrame.height != outH) {
                Bitmap.createScaledBitmap(displayFrame, outW, outH, true)
            } else {
                displayFrame
            }
            // v1.2.10-test (code 75): 창 캡처 내용 다이제스트(CRC32) — lastDeliveredDigest() 로 노출한다.
            val shotDigest = computeContentDigest(scaled)
            // v1.2.8-test (code 59) #1: 도구 결과 스크린샷 요청이 있으면 JPEG 압축 없이 Bitmap 을 넘긴다.
            val shotCbs = drainShots()
            if (shotCbs.isNotEmpty()) {
                val stateKey = try {
                    stateKeyProvider()
                } catch (_: Throwable) {
                    ""
                }
                lastFrameCw = outW
                lastFrameCh = outH
                lastFrameStateKey = stateKey
                lastDeliveredFromCache = false
                if (shotDigest != 0L) lastDeliveredDigestValue = shotDigest
                framesCaptured += 1
                lastErrorCode = 0
                cooldownUntilMs = 0L
                setActive(true, "window")
                // 소유권을 콜백으로 이전 — finally 가 같은 비트맵을 recycle 하지 않게 참조를 뗀다.
                if (scaled === soft) {
                    soft = null
                } else if (scaled === composite) {
                    composite = null
                }
                var transferred = false
                for (cb in shotCbs) {
                    try {
                        cb(scaled, null, outW, outH)
                        transferred = true
                    } catch (_: Throwable) {
                    }
                }
                if (!transferred) {
                    try {
                        scaled.recycle()
                    } catch (_: Throwable) {
                    }
                }
                return
            }
            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), bos)
            if (scaled !== displayFrame && scaled !== src) {
                try {
                    scaled.recycle()
                } catch (_: Throwable) {
                }
            }
            val bytes = bos.toByteArray()
            if (bytes.isEmpty()) {
                encodeErrors += 1
                handleFailure(WindowCapturePolicy.CODE_INTERNAL, null)
                return
            }
            val stateKey = try {
                stateKeyProvider()
            } catch (_: Throwable) {
                ""
            }
            lastFrameJpeg = bytes
            lastFrameCw = outW
            lastFrameCh = outH
            lastFrameStateKey = stateKey
            if (shotDigest != 0L) lastDeliveredDigestValue = shotDigest
            framesCaptured += 1
            lastErrorCode = 0
            cooldownUntilMs = 0L
            setActive(true, "window")
            deliverFrame(bytes, outW, outH)
        } catch (t: Throwable) {
            encodeErrors += 1
            handleFailure(WindowCapturePolicy.CODE_INTERNAL, null)
            Log.w(TAG, "window screenshot encode failed: ${t.message}")
        } finally {
            try {
                if (composite != null && composite !== soft) composite.recycle()
            } catch (_: Throwable) {
            }
            try {
                soft?.recycle()
            } catch (_: Throwable) {
            }
            try {
                hardwareBitmap?.recycle()
            } catch (_: Throwable) {
            }
            try {
                hb?.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * v1.2.10-test (code 75): 스케일된 프레임의 내용 다이제스트(CRC32). 4픽셀 중 1개만 읽어
     * 1 FPS 캡처에서 비용을 낮추면서 화면 변화는 놓치지 않는다. 0 은 $"미전달"로 쓰므로 1로 대체.
     */
    private fun computeContentDigest(bitmap: Bitmap): Long {
        return try {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return 0L
            val n = w * h
            if (digestPixels.size < n) digestPixels = IntArray(n)
            val px = digestPixels
            bitmap.getPixels(px, 0, w, 0, 0, w, h)
            val crc = java.util.zip.CRC32()
            val buf = ByteArray(4)
            var i = 0
            while (i < n) {
                val p = px[i]
                buf[0] = (p and 0xFF).toByte()
                buf[1] = ((p ushr 8) and 0xFF).toByte()
                buf[2] = ((p ushr 16) and 0xFF).toByte()
                crc.update(buf)
                i += 4
            }
            val v = crc.value
            if (v == 0L) 1L else v
        } catch (_: Throwable) {
            0L
        }
    }

    private fun deliverFrame(jpeg: ByteArray, cw: Int, ch: Int) {
        val pending = ArrayList(freshCallbacks)
        freshCallbacks.clear()
        if (pending.isNotEmpty()) {
            lastDeliveredFromCache = false
            for (cb in pending) {
                try {
                    cb(jpeg, cw, ch)
                } catch (_: Throwable) {
                }
            }
            return
        }
        lastDeliveredFromCache = false
        try {
            onFrame(jpeg, cw, ch)
        } catch (_: Throwable) {
        }
    }

    private fun drainShots(): List<(Bitmap?, ByteArray?, Int, Int) -> Unit> {
        val out = ArrayList<(Bitmap?, ByteArray?, Int, Int) -> Unit>(2)
        while (true) {
            val cb = freshShotCallbacks.poll() ?: break
            out.add(cb)
        }
        return out
    }

    private fun deliverFreshFromCacheOrDrop() {
        val pendingShots = drainShots()
        if (pendingShots.isNotEmpty()) {
            val jpeg = lastFrameJpeg
            if (jpeg != null && lastFrameCw > 0 && lastFrameCh > 0) {
                lastDeliveredFromCache = true
                val bmp = try {
                    android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                } catch (_: Throwable) {
                    null
                }
                for ((idx, cb) in pendingShots.withIndex()) {
                    try {
                        if (bmp != null) {
                            val shot = if (idx == pendingShots.lastIndex) bmp else try {
                                bmp.copy(Bitmap.Config.ARGB_8888, true)
                            } catch (_: Throwable) {
                                null
                            }
                            cb(shot, null, lastFrameCw, lastFrameCh)
                        } else {
                            cb(null, jpeg, lastFrameCw, lastFrameCh)
                        }
                    } catch (_: Throwable) {
                    }
                }
            } else {
                for (cb in pendingShots) {
                    try {
                        cb(null, null, 0, 0)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        val pending = ArrayList(freshCallbacks)
        freshCallbacks.clear()
        if (pending.isEmpty()) return
        val jpeg = lastFrameJpeg
        if (jpeg == null || lastFrameCw <= 0 || lastFrameCh <= 0) return
        lastDeliveredFromCache = true
        for (cb in pending) {
            try {
                cb(jpeg, lastFrameCw, lastFrameCh)
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleFailure(errorCode: Int, reasonOverride: String?) {
        lastErrorCode = errorCode
        val cooldown = WindowCapturePolicy.cooldownAfterFailure(errorCode)
        cooldownUntilMs = nowMs() + cooldown
        Log.i(
            TAG,
            "window screenshot failed code=$errorCode (${WindowCapturePolicy.describeError(errorCode)}) — fallback ${cooldown}ms"
        )
        setActive(false, reasonOverride ?: "window_failed_${WindowCapturePolicy.describeError(errorCode)}")
    }

    companion object {
        private const val TAG = "SkyWindowCapture"

        /** takeScreenshotOfWindow 는 시스템 최소 간격이 있어 1 FPS 보다 살짝 길게 시도한다. */
        /** v1.2.10-test (code 75): 캡처 주기 — 페이서 쿨다운(1100ms)보다 약간 짧게 두어 격자 앨리어싱을 줄인다(Gemini Round 1). */
        const val INTERVAL_MS = 1_000L

        /** v1.2.10-test (code 75): inFlight 워치독 임계 — 3×INTERVAL_MS(3000ms) 초과 시 자동 복구. */
        const val IN_FLIGHT_TIMEOUT_MS = INTERVAL_MS * 3
    }
}
