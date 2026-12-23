package com.skyagent.app.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.webrtc.CapturerObserver
import org.webrtc.JavaI420Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame

/**
 * v1.2.8-test (code 53): 기존 MediaProjection 화면 캡처가 만든 JPEG 프레임을 WebRTC 비디오 트랙으로
 * 흘려보내는 커스텀 [VideoCapturer].
 *
 * - 카메라가 아니라 화면 캡처(MediaProjection)에서 이미 만들어진 JPEG 를 받아 I420 VideoFrame 으로 변환한다.
 * - WebRTC 하드웨어 인코더(VP8/H.264 자동 협상)가 인코딩해 RTP 비디오 트랙으로 전송한다.
 * - 프레임 속도는 서비스의 VideoFramePacer(최대 1 FPS)가 조절한다.
 */
class ScreenJpegVideoCapturer : VideoCapturer {

    @Volatile
    private var observer: CapturerObserver? = null

    @Volatile
    private var capturing: Boolean = false

    @Volatile
    private var started: Boolean = false

    @Volatile
    var framesPushed: Long = 0L
        private set

    @Volatile
    var lastPushError: String = ""
        private set

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        applicationContext: Context?,
        capturerObserver: CapturerObserver?
    ) {
        observer = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        capturing = true
        val obs = observer
        if (!started && obs != null) {
            started = true
            try {
                obs.onCapturerStarted(true)
            } catch (t: Throwable) {
                Log.w(TAG, "onCapturerStarted failed", t)
            }
        }
    }

    override fun stopCapture() {
        capturing = false
        if (started) {
            started = false
            try {
                observer?.onCapturerStopped()
            } catch (_: Throwable) {
            }
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        // 매 프레임 JPEG 크기에 맞춰 그대로 전달하므로 별도 할 일이 없다.
    }

    override fun dispose() {
        capturing = false
        started = false
        observer = null
    }

    override fun isScreencast(): Boolean = true

    /** 화면 JPEG 한 장을 I420 VideoFrame 으로 변환해 VideoSource 로 전달한다. */
    fun pushJpeg(jpeg: ByteArray): Boolean {
        val obs = observer ?: return false
        if (!capturing || jpeg.isEmpty()) return false
        val decoded = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        } catch (t: Throwable) {
            lastPushError = "decode: ${t.message}"
            null
        } ?: run {
            if (lastPushError.isEmpty()) lastPushError = "decode_null"
            return false
        }
        var scaled: Bitmap? = null
        try {
            val w = (decoded.width / 2) * 2
            val h = (decoded.height / 2) * 2
            if (w < 2 || h < 2) return false
            val bmp: Bitmap = if (decoded.width != w || decoded.height != h) {
                Bitmap.createScaledBitmap(decoded, w, h, false).also { scaled = it }
            } else {
                decoded
            }
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)

            val i420 = JavaI420Buffer.allocate(w, h)
            val yBuf = i420.dataY
            val uBuf = i420.dataU
            val vBuf = i420.dataV
            val strideY = i420.strideY
            val strideU = i420.strideU
            val strideV = i420.strideV

            // Y 평면
            for (row in 0 until h) {
                val rowOff = row * w
                val yRow = row * strideY
                for (col in 0 until w) {
                    val c = pixels[rowOff + col]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val y = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
                    yBuf.put(yRow + col, y.toByte())
                }
            }
            // U/V 평면 (2x2 블록 평균, BT.601)
            val halfW = w / 2
            val halfH = h / 2
            for (by in 0 until halfH) {
                val uvRowU = by * strideU
                val uvRowV = by * strideV
                val r0 = (by * 2) * w
                val r1 = r0 + w
                for (bx in 0 until halfW) {
                    val x0 = bx * 2
                    val c0 = pixels[r0 + x0]
                    val c1 = pixels[r0 + x0 + 1]
                    val c2 = pixels[r1 + x0]
                    val c3 = pixels[r1 + x0 + 1]
                    val r = (((c0 shr 16) and 0xFF) + ((c1 shr 16) and 0xFF) + ((c2 shr 16) and 0xFF) + ((c3 shr 16) and 0xFF)) / 4
                    val g = (((c0 shr 8) and 0xFF) + ((c1 shr 8) and 0xFF) + ((c2 shr 8) and 0xFF) + ((c3 shr 8) and 0xFF)) / 4
                    val b = ((c0 and 0xFF) + (c1 and 0xFF) + (c2 and 0xFF) + (c3 and 0xFF)) / 4
                    val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    uBuf.put(uvRowU + bx, u.toByte())
                    vBuf.put(uvRowV + bx, v.toByte())
                }
            }

            val frame = VideoFrame(i420, 0, System.nanoTime())
            try {
                obs.onFrameCaptured(frame)
            } finally {
                frame.release()
            }
            framesPushed += 1L
            lastPushError = ""
            return true
        } catch (t: Throwable) {
            lastPushError = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "pushJpeg failed: $lastPushError")
            return false
        } finally {
            try {
                scaled?.recycle()
            } catch (_: Throwable) {
            }
            try {
                decoded.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "SkyWebRtcCapturer"
    }
}
