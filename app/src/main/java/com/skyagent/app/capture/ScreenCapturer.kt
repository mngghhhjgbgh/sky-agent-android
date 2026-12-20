package com.skyagent.app.capture

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * MediaProjection으로 화면을 1 FPS로 캡처해 가로 최대 720px JPEG로 압축하고 콜백한다.
 */
class ScreenCapturer(
    private val mediaProjection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val maxWidth: Int = 720,
    private val jpegQuality: Int = 60,
    private val onFrame: (ByteArray, Int, Int) -> Unit
) {

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var running: Boolean = false

    fun start(): Boolean {
        return try {
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "SkyAgentScreen",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )
            val ht = HandlerThread("SkyScreenCapture")
            ht.start()
            thread = ht
            handler = Handler(ht.looper)
            running = true
            handler?.post(loop)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Screen capture start failed", t)
            stop()
            false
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

    private fun captureOnce() {
        val reader = imageReader ?: return
        var img: Image? = null
        try {
            img = reader.acquireLatestImage()
        } catch (_: Throwable) {
        }
        val image: Image = img ?: return
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + rowPadding / pixelStride

            val raw = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            raw.copyPixelsFromBuffer(buffer)
            val cropped = if (paddedWidth != width) {
                Bitmap.createBitmap(raw, 0, 0, width, height)
            } else {
                raw
            }

            val scale = if (width > maxWidth) maxWidth.toFloat() / width else 1f
            val outW = (width * scale).toInt().coerceAtLeast(1)
            val outH = (height * scale).toInt().coerceAtLeast(1)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(cropped, outW, outH, true)
            } else {
                cropped
            }

            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, bos)
            val bytes = bos.toByteArray()

            if (scaled !== cropped) scaled.recycle()
            if (cropped !== raw) cropped.recycle()
            raw.recycle()

            if (bytes.isNotEmpty()) onFrame(bytes, outW, outH)
        } catch (t: Throwable) {
            Log.w(TAG, "frame encode failed", t)
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }
    }

    fun stop() {
        running = false
        try {
            handler?.removeCallbacksAndMessages(null)
        } catch (_: Throwable) {
        }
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
        try {
            thread?.quitSafely()
        } catch (_: Throwable) {
        }
        thread = null
        handler = null
    }

    companion object {
        private const val TAG = "SkyScreenCapture"
        const val FRAME_INTERVAL_MS = 1000L
    }
}
