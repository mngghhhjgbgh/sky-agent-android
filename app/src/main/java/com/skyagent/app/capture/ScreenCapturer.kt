package com.skyagent.app.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import kotlin.math.roundToInt

/**
 * MediaProjection으로 화면을 1 FPS로 캡처해 최대 변 720px(짧은 변 기준) JPEG로 압축하고 콜백한다.
 *
 * v1.0.1(재빌드) 수정점:
 *  1) 실제 캡처 이미지 크기(image.width/image.height)와 rowStride 패딩을 정확히 잘라낸다.
 *     (rowPadding = rowStride - pixelStride * width 를 반영해 패딩 폭 비트맵에 복사한 뒤 0,0,width,height로 crop)
 *  2) 회전·리사이즈: Android 14+ onCapturedContentResize / 1초 주기 화면 크기 확인으로
 *     VirtualDisplay와 ImageReader(Surface)를 새 가로×세로에 맞춰 다시 만든다.
 *     → 회전 후 MediaProjection이 흰/검은 레터박스로 축소·왜곡되는 문제를 막는다.
 *  3) 비율 유지: 가로·세로를 같은 배율로 축소(짧은 변 = maxShortSide)하고 반올림 오차를 보정한다.
 */
class ScreenCapturer(
    private val mediaProjection: MediaProjection,
    private val initialWidth: Int,
    private val initialHeight: Int,
    private var densityDpi: Int,
    maxLongSide: Int = DEFAULT_MAX_LONG_SIDE,
    jpegQuality: Int = DEFAULT_JPEG_QUALITY,
    private val screenSizeProvider: () -> Pair<Int, Int> = { initialWidth to initialHeight },
    /** v1.2.7-test (code 50): 이미지를 실제로 획득한 시점의 화면 상태 키(캐시 프레임 신선도 판정용). */
    private val stateKeyProvider: () -> String = { "" },
    private val onFrame: (ByteArray, Int, Int) -> Unit,
    private val onContentSizeChanged: (screenW: Int, screenH: Int, capW: Int, capH: Int) -> Unit = { _, _, _, _ -> }
) : FrameSource {

    // v1.2.7 (code 45): 화면 프레임은 긴 변 1280px · JPEG 80 으로 줄인다.
    //  - code 44 까지는 짧은 변 1080px(1080×2400)·JPEG 90 → 프레임당 600KB~1MB가 700ms마다 나가
    //    모바일 업링크와 같은 WebSocket 위의 오디오 PCM 전송을 막아 서버 VAD/음성 인식을 떤렸다.
    //  - 공식 Live API 화면 공유 권장(긴 변 1280px · JPEG 0.8)과 768px 표준(1 FPS)에 맞춘다.
    @Volatile
    private var captureMaxLongSide: Int = maxLongSide.coerceIn(240, 2160)

    @Volatile
    private var captureJpegQuality: Int = jpegQuality.coerceIn(20, 95)

    /**
     * v1.2.8-test (code 53): 적응형 네트워크 모드가 일시적으로 JPEG 품질/크기를 낮추거나
     * 망 회복 시 기준값(1280px / JPEG 80)으로 되돌릴 때 호출한다. 다음 캡처부터 적용된다.
     */
    fun setEncoding(maxLongSide: Int, jpegQuality: Int) {
        captureMaxLongSide = maxLongSide.coerceIn(240, 2160)
        captureJpegQuality = jpegQuality.coerceIn(20, 95)
    }

    /** 현재 캡처 인코딩 설정 (maxLongSide to jpegQuality). */
    fun currentEncoding(): Pair<Int, Int> = captureMaxLongSide to captureJpegQuality

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    /** v1.2.8-test (code 59): VirtualDisplay/ImageReader 가 실제로 생성된 캡처 크기(px). */
    private var readerWidth: Int = 0
    private var readerHeight: Int = 0

    /** v1.2.8-test (code 59): 테두리 글로우를 뺀 내용 다이제스트(재용 버퍼). */
    private var digestPixels: IntArray = IntArray(0)

    @Volatile
    private var lastContentDigest: Long = 0L

    @Volatile
    private var contentWidth: Int = initialWidth

    @Volatile
    private var contentHeight: Int = initialHeight

    @Volatile
    private var running: Boolean = false

    /**
     * v1.2.2: API 34+ MediaProjection.Callback.onCapturedContentResize 로 실제 캡처 영역 크기를 받았는지.
     * 받은 뒤에는 매 프레임 ScreenMetrics.displaySize 폴링으로 되돌리지 않는다.
     * (Android 14+ '앱 하나만 공유'에서 캡처 영역 크기와 전체 디스플레이 크기가 달라
     *  폴링 리사이즈가 캡처 크기를 전체 화면으로 되돌려 레터박스/좌표 틀어짐을 만드는 것을 막는다.)
     */
    @Volatile
    private var systemReportedContentSize: Boolean = false

    /** v1.0.5: 도구 실행 직후 즉시 1장 캡처를 기다리는 콜백들. 캡처 스레드에서 호출한다. */
    private val freshCallbacks = ConcurrentLinkedQueue<(ByteArray, Int, Int) -> Unit>()

    /**
     * v1.2.8-test (code 59): SoM 배지를 그린 뒤 JPEG 을 1회만 인코딩하기 위해 Bitmap 으로 전달하는 콜백들.
     * (bitmap, jpegFallback, cw, ch) — bitmap 이 null 이 아닌 경우 소유권은 콜백으로 넘어간다(콜백이 recycle).
     */
    private val freshShotCallbacks = ConcurrentLinkedQueue<(Bitmap?, ByteArray?, Int, Int) -> Unit>()

    /** v1.2.7 (code 45): 마지막으로 인코딩한 프레임 캐시 — 새 이미지가 없을 때(정지 화면) 그대로 돌려준다. */
    @Volatile
    private var lastFrameJpeg: ByteArray? = null

    @Volatile
    private var lastFrameCw: Int = 0

    @Volatile
    private var lastFrameCh: Int = 0

    /** v1.2.7-test (code 50): 마지막으로 실제 획득한(캐시가 아닌) 프레임 시각(capturedAtElapsedMs)과 그때의 화면 상태 키. */
    @Volatile
    private var lastFrameAcquiredElapsed: Long = 0L

    @Volatile
    private var lastFrameStateKey: String = ""

    @Volatile
    private var lastDeliveredFromCache: Boolean = false

    /** v1.2.7-test (code 50): 방금 전달된(또는 캐시된) 프레임이 획득된 시점의 화면 상태 키. */
    override fun frameStateKey(): String = lastFrameStateKey

    /** v1.2.7-test (code 50): 방금 전달된 fresh 프레임이 캐시 폴백이었는가. */
    override fun lastDeliveredWasCache(): Boolean = lastDeliveredFromCache

    /** v1.2.8-test (code 59): 마지막 전달 프레임의 내용 다이제스트(테두리 글로우 16dp 제외). */
    override fun lastDeliveredDigest(): Long = lastContentDigest

    /** v1.2.7-test (code 50): 마지막 실제 프레임 획득 후 경과(ms). */
    fun frameAgeMs(): Long {
        val t = lastFrameAcquiredElapsed
        return if (t <= 0L) Long.MAX_VALUE else (android.os.SystemClock.elapsedRealtime() - t).coerceAtLeast(0L)
    }

    /** v1.2.7 (code 45): 진단 지표 — 캡처 성공/빈 이미지/인코딩 실패 횟수. */
    @Volatile
    var framesCaptured: Long = 0L
        private set

    @Volatile
    var nullAcquires: Long = 0L
        private set

    @Volatile
    var encodeErrors: Long = 0L
        private set

    fun lastFrameSize(): Int = lastFrameJpeg?.size ?: 0

    fun start(): Boolean {
        if (running) return true
        return try {
            val ht = HandlerThread("SkyScreenCapture")
            ht.start()
            val h = Handler(ht.looper)
            thread = ht
            handler = h
            val ok = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            h.post {
                ok.set(setupInternal())
                latch.countDown()
            }
            latch.await(START_WAIT_MS, TimeUnit.MILLISECONDS)
            if (ok.get()) {
                true
            } else {
                stop()
                false
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Screen capture start failed", t)
            stop()
            false
        }
    }

    /** v1.2.8-test (code 59): 모든 네이티브 리소스 생성은 SkyScreenCapture 핸들러 스레드에서 한다. */
    private fun setupInternal(): Boolean {
        return try {
            val (capW, capH) = outputSizeFor(initialWidth, initialHeight, captureMaxLongSide)
            val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, MAX_IMAGES)
            val vd = mediaProjection.createVirtualDisplay(
                "SkyAgentScreen",
                capW,
                capH,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )
            if (vd == null) {
                Log.e(TAG, "createVirtualDisplay returned null")
                try {
                    reader.close()
                } catch (_: Throwable) {
                }
                return false
            }
            imageReader = reader
            virtualDisplay = vd
            readerWidth = capW
            readerHeight = capH
            contentWidth = initialWidth
            contentHeight = initialHeight
            running = true
            handler?.post(loop)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Screen capture setup failed", t)
            false
        }
    }

    /**
     * v1.0.5: 도구 실행 직후 최신 화면을 캡처 주기를 기다리지 않고 바로 1장 캡처해 콜백으로 넘긴다.
     * v1.2.7 (code 45): 새 이미지가 없으면(정지 화면) 120ms 뒤 한 번 더 시도하고, 그래도 없으면
     * 마지막으로 캡처해 둔 프레임을 돌려준다. 콜백을 조용히 버리지 않으므로 호출자가 900ms 타임아웃까지
     * 멈추거나 최신 스크린샷을 잃는 일이 없다.
     */
    override fun requestFreshFrame(onCaptured: (ByteArray, Int, Int) -> Unit): Boolean {
        val h = handler
        if (!running || h == null) return false
        freshCallbacks.add(onCaptured)
        h.postAtFrontOfQueue { freshCaptureAttempt(onCaptured, retriesLeft = 1) }
        return true
    }

    /**
     * v1.2.8-test (code 59): 도구 결과 스크린샷용 — SoM 배지를 Bitmap 위에 직접 그린 뒤 JPEG 을 1회만
     * 인코딩할 수 있게 JPEG 대신 Bitmap 을 돌려준다(이중 압축 제거).
     */
    fun requestFreshScreenshot(onCaptured: (Bitmap?, ByteArray?, Int, Int) -> Unit): Boolean {
        val h = handler
        if (!running || h == null) return false
        freshShotCallbacks.add(onCaptured)
        h.postAtFrontOfQueue { freshShotAttempt(onCaptured, retriesLeft = 1) }
        return true
    }

    private fun freshShotAttempt(onCaptured: (Bitmap?, ByteArray?, Int, Int) -> Unit, retriesLeft: Int) {
        if (!running) {
            freshShotCallbacks.remove(onCaptured)
            return
        }
        val delivered = try {
            captureOnce()
        } catch (t: Throwable) {
            Log.w(TAG, "fresh shot capture failed", t)
            false
        }
        if (delivered || !freshShotCallbacks.contains(onCaptured)) return
        if (retriesLeft > 0) {
            handler?.postDelayed({ freshShotAttempt(onCaptured, retriesLeft - 1) }, FRESH_RETRY_MS)
            return
        }
        freshShotCallbacks.remove(onCaptured)
        val cached = lastFrameJpeg
        if (cached != null && lastFrameCw > 0 && lastFrameCh > 0) {
            lastDeliveredFromCache = true
            val bmp = try {
                BitmapFactory.decodeByteArray(cached, 0, cached.size)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) {
                try {
                    onCaptured(bmp, null, lastFrameCw, lastFrameCh)
                } catch (_: Throwable) {
                    try {
                        bmp.recycle()
                    } catch (_: Throwable) {
                    }
                }
            } else {
                try {
                    onCaptured(null, cached, lastFrameCw, lastFrameCh)
                } catch (_: Throwable) {
                }
            }
        } else {
            handler?.postDelayed({
                val j = lastFrameJpeg
                if (running && j != null && lastFrameCw > 0 && lastFrameCh > 0) {
                    val bmp = try {
                        BitmapFactory.decodeByteArray(j, 0, j.size)
                    } catch (_: Throwable) {
                        null
                    }
                    try {
                        if (bmp != null) onCaptured(bmp, null, lastFrameCw, lastFrameCh)
                        else onCaptured(null, j, lastFrameCw, lastFrameCh)
                    } catch (_: Throwable) {
                        try {
                            bmp?.recycle()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }, FRESH_RETRY_MS)
        }
    }

    /** 캡처 스레드에서 실행: 새 프레임을 시도하고, 없으면 재시도 후 캐시 프레임으로 콜백을 반드시 끝낸다. */
    private fun freshCaptureAttempt(onCaptured: (ByteArray, Int, Int) -> Unit, retriesLeft: Int) {
        if (!running) {
            freshCallbacks.remove(onCaptured)
            return
        }
        val delivered = try {
            captureOnce()
        } catch (t: Throwable) {
            Log.w(TAG, "fresh capture failed", t)
            false
        }
        if (delivered || !freshCallbacks.contains(onCaptured)) return
        if (retriesLeft > 0) {
            handler?.postDelayed({ freshCaptureAttempt(onCaptured, retriesLeft - 1) }, FRESH_RETRY_MS)
            return
        }
        freshCallbacks.remove(onCaptured)
        val cached = lastFrameJpeg
        if (cached != null && lastFrameCw > 0 && lastFrameCh > 0) {
            try {
                lastDeliveredFromCache = true
                onCaptured(cached, lastFrameCw, lastFrameCh)
            } catch (_: Throwable) {
            }
        } else {
            // 아직 한 장도 캡처하지 못한 상태(세션 시작 직후 등): 한 번 더 기다렸다가 캐시가 있으면 돌려준다.
            handler?.postDelayed({
                val j = lastFrameJpeg
                if (running && j != null && lastFrameCw > 0 && lastFrameCh > 0) {
                    try {
                        onCaptured(j, lastFrameCw, lastFrameCh)
                    } catch (_: Throwable) {
                    }
                }
            }, FRESH_RETRY_MS)
        }
    }

    /** 현재 캡처(JPEG) 크기. ScreenMetrics 크기와 같은 비율 계산식(outputSizeFor)을 쓴다. */
    fun captureSize(): Pair<Int, Int> = outputSizeFor(contentWidth, contentHeight, captureMaxLongSide)

    /** 현재 캡처 기준 화면 크기(px). */
    fun contentSize(): Pair<Int, Int> = contentWidth to contentHeight

    /**
     * MediaProjection.Callback.onCapturedContentResize 등에서 호출.
     * 실제 캡처 스레드에서 VirtualDisplay/ImageReader를 새 크기로 바꾼다.
     */
    fun requestResize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val h = handler
        if (h == null) {
            Log.w(TAG, "requestResize ignored (not started): ${width}x${height}")
            return
        }
        h.post {
            // v1.2.2: 시스템이 알려 준 실제 캡처 영역 크기(전체 화면 또는 단일 앱 창)를 우선 신뢰한다.
            systemReportedContentSize = true
            resizeInternal(width, height, fromSystem = true)
        }
    }

    private fun resizeInternal(width: Int, height: Int, fromSystem: Boolean = false) {
        if (!running) return
        if (width <= 0 || height <= 0) return
        val (capW, capH) = outputSizeFor(width, height, captureMaxLongSide)
        if (width == contentWidth && height == contentHeight && imageReader != null &&
            readerWidth == capW && readerHeight == capH
        ) {
            if (fromSystem) systemReportedContentSize = true
            return
        }
        Log.i(TAG, "Resize capture ${contentWidth}x${contentHeight} -> ${width}x${height} (dpi=$densityDpi, buf=${capW}x${capH})")
        var newReader: ImageReader? = null
        try {
            // v1.2.8-test (code 59): ImageReader 도 캡처 출력 크기(긴 변 960px)로 직접 만들어
            // CPU createScaledBitmap 없이 GPU 하드웨어 다운스케일링을 그대로 활용한다.
            newReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, MAX_IMAGES)
            val vd = virtualDisplay
            if (vd != null) {
                // Android 14+ 회전 시 새 Surface를 붙이기 전에 기존 Surface를 떼어낸다.
                try {
                    vd.setSurface(null)
                } catch (_: Throwable) {
                }
                vd.resize(capW, capH, densityDpi)
                vd.setSurface(newReader.surface)
            }
            val old = imageReader
            imageReader = newReader
            newReader = null // 소유권이 imageReader 로 이전
            readerWidth = capW
            readerHeight = capH
            contentWidth = width
            contentHeight = height
            try {
                old?.close()
            } catch (_: Throwable) {
            }
            try {
                onContentSizeChanged(width, height, capW, capH)
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Resize capture failed", t)
            // v1.2.8-test (code 59): 리사이즈 중 예외가 나도 새 ImageReader 를 새지 않게 닫는다.
            try {
                newReader?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                captureOnce()
            } catch (t: Throwable) {
                Log.w(TAG, "captureOnce failed", t)
            }
            handler?.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    private fun captureOnce(): Boolean {
        // 회전 등으로 전체 화면 크기가 바뀌면(Android 13 이하처럼 onCapturedContentResize 콜백이 없는 기기 포함)
        // VirtualDisplay와 ImageReader를 새 크기로 다시 맞춘다.
        // v1.2.2: API 34+에서 onCapturedContentResize를 이미 받은 뒤에는(단일 앱 공유 포함) 폴링으로 덮어쓰지 않는다.
        try {
            if (!systemReportedContentSize) {
                val (curW, curH) = screenSizeProvider()
                if (curW > 0 && curH > 0 && (curW != contentWidth || curH != contentHeight)) {
                    resizeInternal(curW, curH)
                }
            }
        } catch (_: Throwable) {
        }
        // v1.2.8-test (code 59): 적응형 인코딩(긴 변)이 바뀌면 버퍼 크기도 따라 맞춘다.
        try {
            val (wantW, wantH) = outputSizeFor(contentWidth, contentHeight, captureMaxLongSide)
            if (imageReader != null && (wantW != readerWidth || wantH != readerHeight)) {
                resizeInternal(contentWidth, contentHeight)
            }
        } catch (_: Throwable) {
        }

        val reader = imageReader ?: return false
        var img: Image? = null
        try {
            img = reader.acquireLatestImage()
        } catch (_: Throwable) {
        }
        val image: Image = img ?: run {
            nullAcquires += 1L
            return false
        }
        var delivered = false
        try {
            // v1.2.7-test (code 50): 실제 이미지를 획득한 시점의 화면 상태 키를 기록한다.
            //  (캐시 폴백으로 전달될 때는 여기서 갱신되지 않으므로 "옛 프레임"임을 구분할 수 있다)
            try {
                lastFrameStateKey = stateKeyProvider()
            } catch (_: Throwable) {
                lastFrameStateKey = ""
            }
            lastFrameAcquiredElapsed = android.os.SystemClock.elapsedRealtime()
            val imgW = image.width
            val imgH = image.height
            if (imgW <= 0 || imgH <= 0) return false
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || rowStride <= 0) return false

            val rowPadding = rowStride - pixelStride * imgW
            var bitmap: Bitmap? = null

            if (pixelStride == 4 && rowPadding >= 0 && rowStride % pixelStride == 0) {
                // RGBA_8888 표준 경로: rowStride 패딩을 포함한 폭으로 복사한 뒤 정확히 imgW×imgH만 잘라낸다.
                try {
                    val paddedW = rowStride / pixelStride
                    if (paddedW == imgW) {
                        val raw = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888)
                        buffer.rewind()
                        raw.copyPixelsFromBuffer(buffer)
                        bitmap = raw
                    } else {
                        val raw = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888)
                        buffer.rewind()
                        raw.copyPixelsFromBuffer(buffer)
                        val cropped = Bitmap.createBitmap(raw, 0, 0, imgW, imgH)
                        raw.recycle()
                        bitmap = cropped
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Fast rowStride copy failed (paddedW=${rowStride / pixelStride}); falling back", t)
                    bitmap = null
                }
            }
            if (bitmap == null) {
                // 예외 레이아웃(픽셀 스트라이드가 4가 아니거나 버퍼 크기가 패딩 포함 비트맵보다 작은 경우):
                // 행 단위로 읽어 ARGB 픽셀로 변환한다.
                Log.w(TAG, "Non-standard image layout pixelStride=$pixelStride rowStride=$rowStride w=$imgW cap=${buffer.capacity()}")
                val total = buffer.capacity().coerceAtLeast(rowStride * imgH)
                val bytes = ByteArray(total)
                buffer.rewind()
                buffer.get(bytes, 0, minOf(bytes.size, buffer.remaining()))
                val pixels = IntArray(imgW * imgH)
                for (row in 0 until imgH) {
                    val rowBase = row * rowStride
                    for (col in 0 until imgW) {
                        val p = rowBase + col * pixelStride
                        if (p + 3 >= bytes.size) continue
                        val r = bytes[p].toInt() and 0xFF
                        val g = bytes[p + 1].toInt() and 0xFF
                        val b = bytes[p + 2].toInt() and 0xFF
                        val a = bytes[p + 3].toInt() and 0xFF
                        pixels[row * imgW + col] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                val raw = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888)
                raw.setPixels(pixels, 0, imgW, 0, 0, imgW, imgH)
                bitmap = raw
            }

            var frame: Bitmap = bitmap ?: return false

            // 일부 기기에서 cropRect가 잘려 있을 수 있으므로 반영한다.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val crop = image.cropRect
                    if (crop != null &&
                        crop.width() > 0 && crop.height() > 0 &&
                        (crop.left != 0 || crop.top != 0 || crop.width() != frame.width || crop.height() != frame.height) &&
                        crop.left >= 0 && crop.top >= 0 &&
                        crop.right <= frame.width && crop.bottom <= frame.height
                    ) {
                        val cut = Bitmap.createBitmap(frame, crop.left, crop.top, crop.width(), crop.height())
                        frame.recycle()
                        frame = cut
                    }
                } catch (_: Throwable) {
                }
            }

            val (outW, outH) = outputSizeFor(frame.width, frame.height, captureMaxLongSide)
            // v1.2.8-test (code 59): ImageReader 가 이미 출력 크기(긴 변 960px)로 생성되므로 보통
            // scaled === frame 이다(CPU 스케일링 0ms). 다른 경로(비표준 버퍼)일 때만 스케일한다.
            val scaled = if (frame.width != outW || frame.height != outH) {
                Bitmap.createScaledBitmap(frame, outW, outH, true)
            } else {
                frame
            }

            // v1.2.8-test (code 59) #1: 도구 결과 스크린샷 요청은 JPEG 로 압축하지 않고 Bitmap 을 넘긴다
            // (호출자가 SoM 배지를 그린 뒤 JPEG 1회만 인코딩).
            val shotCbs = drainQueue(freshShotCallbacks)
            if (shotCbs.isNotEmpty() && running) {
                if (scaled.width <= 0 || scaled.height <= 0) {
                    if (scaled !== frame) scaled.recycle()
                    frame.recycle()
                    return false
                }
                lastFrameCw = outW
                lastFrameCh = outH
                lastDeliveredFromCache = false
                framesCaptured += 1L
                lastContentDigest = computeContentDigest(scaled)
                if (scaled !== frame) frame.recycle()
                delivered = true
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
                return delivered
            }

            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, captureJpegQuality, bos)
            val bytes = bos.toByteArray()
            // v1.2.8-test (code 59) #7: 다이제스트는 테두리 16dp 글로우를 제외한 내용으로 계산한다.
            lastContentDigest = computeContentDigest(scaled)

            if (scaled !== frame) scaled.recycle()
            frame.recycle()

            if (running && bytes.isNotEmpty()) {
                // v1.2.7 (code 45): 마지막 프레임을 캐시해 둔다 — 정지 화면에서 최신 스크린샷 요청을 받으면 이걸 돌려준다.
                lastFrameJpeg = bytes
                lastFrameCw = outW
                lastFrameCh = outH
                lastDeliveredFromCache = false
                framesCaptured += 1L
                delivered = true
                // 이번 캡처를 기다리는 콜백(도구 직후 즉시 전송 등)이 있으면 그쪽으로만 전달하고,
                // 없으면 일반 onFrame 경로로 보낸다. (같은 프레임이 두 번 전송되지 않게)
                val pending = drainQueue(freshCallbacks)
                if (pending.isNotEmpty()) {
                    for (cb in pending) {
                        try {
                            cb(bytes, outW, outH)
                        } catch (_: Throwable) {
                        }
                    }
                } else {
                    onFrame(bytes, outW, outH)
                }
            }
        } catch (t: Throwable) {
            encodeErrors += 1L
            Log.w(TAG, "frame encode failed", t)
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }
        return delivered
    }

    fun stop() {
        running = false
        freshCallbacks.clear()
        freshShotCallbacks.clear()
        lastFrameJpeg = null
        lastFrameCw = 0
        lastFrameCh = 0
        lastContentDigest = 0L
        // v1.2.8-test (code 59): 생성·리사이즈·해제를 모두 SkyScreenCapture 핸들러 스레드에서 한다.
        // (메인 스레드가 캡처 스레드의 image.planes 버퍼 읽기 / resizeInternal 과 동시에 close·release 하던
        //  use-after-close(SIGSEGV·IllegalStateException) 를 막는다)
        val h = handler
        val ht = thread
        if (h != null) {
            try {
                h.removeCallbacksAndMessages(null)
            } catch (_: Throwable) {
            }
            val done = CountDownLatch(1)
            val posted = try {
                h.post {
                    releaseInternal()
                    done.countDown()
                }
            } catch (_: Throwable) {
                false
            }
            if (posted) {
                try {
                    done.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)
                } catch (_: Throwable) {
                }
            } else {
                releaseInternal()
            }
        } else {
            releaseInternal()
        }
        try {
            ht?.quitSafely()
        } catch (_: Throwable) {
        }
        thread = null
        handler = null
    }

    /** 핸들러 스레드에서만 호출: VirtualDisplay·ImageReader 해제. */
    private fun releaseInternal() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null
        readerWidth = 0
        readerHeight = 0
    }

    private fun <T> drainQueue(q: ConcurrentLinkedQueue<T>): List<T> {
        val out = ArrayList<T>(2)
        while (true) {
            val item = q.poll() ?: break
            out.add(item)
        }
        return out
    }

    /**
     * v1.2.8-test (code 59) #7: 테두리 글로우(16dp)를 제외한 화면 내용만으로 CRC32 다이제스트를 만든다.
     * 22fps 로 변하는 모서리 글로우 때문에 매 프레임 다이제스트가 달라져 중복 프레임 생략이 무력화되던 문제를 막는다.
     */
    private fun computeContentDigest(bitmap: Bitmap): Long {
        return try {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return 0L
            val scale = if (contentWidth > 0) w.toFloat() / contentWidth.toFloat() else 1f
            val border = ((16f * densityDpi / 160f) * scale).roundToInt().coerceAtLeast(4)
            val x0 = border.coerceAtMost(w / 4)
            val y0 = border.coerceAtMost(h / 4)
            val rw = (w - 2 * x0).coerceAtLeast(1)
            val rh = (h - 2 * y0).coerceAtLeast(1)
            val need = rw * rh
            if (digestPixels.size < need) digestPixels = IntArray(need)
            bitmap.getPixels(digestPixels, 0, rw, x0, y0, rw, rh)
            val crc = CRC32()
            var i = 0
            while (i < need) {
                val px = digestPixels[i]
                crc.update(px and 0xFF)
                crc.update((px ushr 8) and 0xFF)
                crc.update((px ushr 16) and 0xFF)
                i += 4
            }
            val v = crc.value
            if (v == 0L) 1L else v
        } catch (_: Throwable) {
            0L
        }
    }

    companion object {
        private const val TAG = "SkyScreenCapture"
        /** v1.1.2: 1000ms → 700ms — 화면 변화 감지(전송은 VideoFramePacer 가 1 FPS 로 제한). */
        const val FRAME_INTERVAL_MS = 700L

        /** v1.2.7 (code 45): 새 이미지가 없을 때 도구 직후 캡처를 한 번 더 기다리는 간격(ms). */
        const val FRESH_RETRY_MS = 120L

        /** v1.2.7-test (code 50): ImageReader maxImages 2 → 3 — acquireLatestImage 가 오래된 버퍼를 버리려면 최소 2장을 동시에 잡을 수 있어야 한다(공식 문서). */
        const val MAX_IMAGES = 3

        /**
         * v1.2.8-test (code 60): 캡처 출력 크기는 '긴 변' 기준 1280px 이하 (code 59 의 960px 되돌림).
         * 960px + MEDIA_RESOLUTION_MEDIUM 에서 작은 한글·SoM 번호 배지가 뭉개져 오인식·오탭이 늘었다.
         * VirtualDisplay/ImageReader 를 이 크기로 직접 생성해 GPU 하드웨어 다운스케일링을 그대로 활용한다
         * (CPU 스케일 0 — 무손실 속도 이점은 유지).
         */
        const val DEFAULT_MAX_LONG_SIDE = 1280

        /** v1.2.8-test (code 60): JPEG 70 → 80 복원 — 글자·배지 선명도를 위해 code 58 값을 복원한다. */
        const val DEFAULT_JPEG_QUALITY = 80

        /** v1.2.8-test (code 59): 핸들러 스레드 setup/cleanup 대기 상한(ms). */
        private const val START_WAIT_MS = 1200L
        private const val STOP_WAIT_MS = 800L

        /**
         * 캡처 JPEG 출력 크기(px). 화면 가로·세로 비율을 정확히 유지하면서
         * 긴 변을 maxLongSide 이하로 줄인다. (예: 1080×2400 → 576×1280, 1440×3200 → 576×1280)
         */
        fun outputSizeFor(width: Int, height: Int, maxLongSide: Int = DEFAULT_MAX_LONG_SIDE): Pair<Int, Int> {
            if (width <= 0 || height <= 0) return 1 to 1
            val longSide = maxOf(width, height)
            if (longSide <= maxLongSide) return width to height
            val scale = maxLongSide.toDouble() / longSide.toDouble()
            val outW = (width * scale).roundToInt().coerceAtLeast(1)
            val outH = (height * scale).roundToInt().coerceAtLeast(1)
            return outW to outH
        }
    }
}
