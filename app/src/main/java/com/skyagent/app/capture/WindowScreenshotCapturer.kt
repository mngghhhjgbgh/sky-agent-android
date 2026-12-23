package com.skyagent.app.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.hardware.HardwareBuffer
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * v1.2.8-test (code 53): Android 14+(API 34) `AccessibilityService.takeScreenshotOfWindow` 로
 * **대상 앱 창만** 캡처하는 화면 프레임 소스 — Sky Agent 의 HUD(하단 배지·자막·커서·글로우)가
 * 캡처에 전혀 찍히지 않고, 화면 캡처 깜빡임/전환도 없다.
 *
 *  - [WindowCapturePolicy] 가 고른 최상단 전체 화면 앱 창의 `windowId` 만 캡처한다.
 *  - `ScreenshotResult.getHardwareBuffer()` → `Bitmap.wrapHardwareBuffer(...)` → `copy(ARGB_8888, false)`
 *    → **즉시 `HardwareBuffer.close()`** (메모리 누수 방지) → 기존 긴 변 1280px 리사이즈 + JPEG 80 인코딩
 *    → `onFrame(jpeg, cw, ch)` (서비스의 deliverFrame 파이프라인 그대로).
 *  - 실패(스로틀링·FLAG_SECURE·무효 windowId·권한 없음) · API 34 미만 · 비전체화면 창이면
 *    정책이 MediaProjection(ScreenCapturer) 폴백을 고르고, 이 소스는 `onStateChanged(false, reason)` 만 알린다.
 *  - 1 FPS 가까운 간격([WindowCapturePolicy] / 서비스 VideoFramePacer)으로 시도하고, 실패하면 오류 코드별
 *    쿨다운 뒤 다시 시도한다.
 */
class WindowScreenshotCapturer(
    private val apiLevel: Int,
    private val ownPackage: String,
    private val windowsProvider: () -> List<WindowCapturePolicy.WindowInfo>,
    private val accessibilityAvailable: () -> Boolean,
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

    private val freshCallbacks = CopyOnWriteArrayList<(ByteArray, Int, Int) -> Unit>()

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
        setActive(false, "stopped")
    }

    fun isActive(): Boolean = active

    fun currentReason(): String = lastReason

    fun cooldownUntil(): Long = cooldownUntilMs

    fun lastFrameSize(): Int = lastFrameJpeg?.size ?: 0

    override fun frameStateKey(): String = lastFrameStateKey

    override fun lastDeliveredWasCache(): Boolean = lastDeliveredFromCache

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
        val choice = WindowCapturePolicy.chooseSource(
            apiLevel = apiLevel,
            accessibilityAvailable = available,
            windows = windows,
            displayW = dw,
            displayH = dh,
            ownPackage = ownPackage,
            cooldownUntilMs = cooldownUntilMs,
            nowMs = now
        )
        val target = choice.target
        if (choice.source != WindowCapturePolicy.SOURCE_WINDOW || target == null) {
            setActive(false, choice.reason)
            if (fromFreshRequest) deliverFreshFromCacheOrDrop()
            return
        }
        if (inFlight) {
            if (fromFreshRequest) deliverFreshFromCacheOrDrop()
            return
        }
        inFlight = true
        val executor = Executor { r -> handler?.post(r) ?: r.run() }
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                try {
                    handleSuccess(screenshot)
                } catch (t: Throwable) {
                    handleFailure(WindowCapturePolicy.CODE_INTERNAL)
                    Log.w(TAG, "window screenshot handle failed: ${t.message}")
                } finally {
                    inFlight = false
                }
            }

            override fun onFailure(errorCode: Int) {
                inFlight = false
                handleFailure(errorCode)
                if (fromFreshRequest) deliverFreshFromCacheOrDrop()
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
            handleFailure(WindowCapturePolicy.CODE_INTERNAL)
            if (fromFreshRequest) deliverFreshFromCacheOrDrop()
        }
    }

    private fun handleSuccess(screenshot: AccessibilityService.ScreenshotResult) {
        var hb: HardwareBuffer? = null
        var hardwareBitmap: Bitmap? = null
        var soft: Bitmap? = null
        try {
            val buffer = screenshot.hardwareBuffer
            hb = buffer
            val colorSpace = screenshot.colorSpace
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
            val wrapped = hardwareBitmap ?: run {
                handleFailure(WindowCapturePolicy.CODE_INTERNAL)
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
                handleFailure(WindowCapturePolicy.CODE_INTERNAL)
                return
            }
            val (maxSide, quality) = try {
                encodingProvider()
            } catch (_: Throwable) {
                ScreenCapturer.DEFAULT_MAX_LONG_SIDE to ScreenCapturer.DEFAULT_JPEG_QUALITY
            }
            val (outW, outH) = ScreenCapturer.outputSizeFor(src.width, src.height, maxSide)
            val scaled = if (src.width != outW || src.height != outH) {
                Bitmap.createScaledBitmap(src, outW, outH, true)
            } else {
                src
            }
            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), bos)
            if (scaled !== src) {
                try {
                    scaled.recycle()
                } catch (_: Throwable) {
                }
            }
            val bytes = bos.toByteArray()
            if (bytes.isEmpty()) {
                encodeErrors += 1
                handleFailure(WindowCapturePolicy.CODE_INTERNAL)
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
            framesCaptured += 1
            lastErrorCode = 0
            cooldownUntilMs = 0L
            setActive(true, "window")
            deliverFrame(bytes, outW, outH)
        } catch (t: Throwable) {
            encodeErrors += 1
            handleFailure(WindowCapturePolicy.CODE_INTERNAL)
            Log.w(TAG, "window screenshot encode failed: ${t.message}")
        } finally {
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

    private fun deliverFreshFromCacheOrDrop() {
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

    private fun handleFailure(errorCode: Int) {
        lastErrorCode = errorCode
        val cooldown = WindowCapturePolicy.cooldownAfterFailure(errorCode)
        cooldownUntilMs = nowMs() + cooldown
        Log.i(TAG, "window screenshot failed code=$errorCode (${WindowCapturePolicy.describeError(errorCode)}) — fallback ${cooldown}ms")
        setActive(false, "window_failed_${WindowCapturePolicy.describeError(errorCode)}")
    }

    companion object {
        private const val TAG = "SkyWindowCapture"

        /** takeScreenshotOfWindow 는 시스템 최소 간격이 있어 1 FPS 보다 살짝 길게 시도한다. */
        const val INTERVAL_MS = 1_100L
    }
}
