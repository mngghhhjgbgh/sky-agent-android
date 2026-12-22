package com.skyagent.app.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.skyagent.app.tools.SomElementMap
import java.io.ByteArrayOutputStream

/**
 * v1.2.8 (code 46): Set-of-Mark(SoM) 번호 배지 렌더러 — **AI 에게 보내는 JPEG 사본에만** 그린다.
 *
 *  - 사용자 화면(오버레이 창 등)에는 절대 그리지 않는다. 이미 캡처된 JPEG 바이트를 디코딩해
 *    픽셀 사본 위에 그린 뒤 다시 JPEG 로 압축한 새 바이트 배열을 돌려준다.
 *  - 화질 유지: 원본 해상도(긴 변 1280px — ScreenCapturer 가 이미 축소)는 그대로 두고,
 *    재압축 품질도 [ScreenCapturer.DEFAULT_JPEG_QUALITY](80) 를 그대로 쓴다.
 *  - 작고 깔끔한 반투명 원형 배지(어두운 원 + 가는 흰 테두리 + 흰 굵은 숫자)를 요소 박스의
 *    왼쪽 위 모서리 안쪽에 그린다. 글자·버튼 이름을 가리지 않는다.
 *  - 디코딩/그리기/압축이 실패하면 원본 JPEG 를 그대로 돌려준다(도구 응답은 절대 막지 않는다).
 */
object SomOverlayRenderer {

    fun render(
        jpeg: ByteArray,
        badges: List<SomElementMap.SomItem>,
        jpegQuality: Int = ScreenCapturer.DEFAULT_JPEG_QUALITY
    ): ByteArray {
        if (jpeg.isEmpty() || badges.isEmpty()) return jpeg
        val source = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        } catch (_: Throwable) {
            null
        } ?: return jpeg
        return try {
            val mutable = if (source.isMutable) source else (source.copy(Bitmap.Config.ARGB_8888, true) ?: source)
            if (mutable !== source) source.recycle()
            try {
                val canvas = Canvas(mutable)
                val w = mutable.width.toFloat()
                val h = mutable.height.toFloat()
                val radius = maxOf(MIN_RADIUS_PX, minOf(w, h) * RADIUS_FRACTION)
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = Color.argb(FILL_ALPHA, 17, 17, 17)
                }
                val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = maxOf(1.5f, radius * 0.12f)
                    color = Color.argb(STROKE_ALPHA, 255, 255, 255)
                }
                val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textSize = radius * 1.25f
                }
                for (b in badges) {
                    val anchored = anchorPx(b, w, h, radius)
                    val ax = anchored.first
                    val ay = anchored.second
                    canvas.drawCircle(ax, ay, radius, fill)
                    canvas.drawCircle(ax, ay, radius, stroke)
                    val baseline = ay - (text.descent() + text.ascent()) / 2f
                    canvas.drawText(b.id.toString(), ax, baseline, text)
                }
                val bos = ByteArrayOutputStream()
                val compressed = mutable.compress(
                    Bitmap.CompressFormat.JPEG,
                    jpegQuality.coerceIn(20, 95),
                    bos
                )
                if (compressed && bos.size() > 0) bos.toByteArray() else jpeg
            } finally {
                mutable.recycle()
            }
        } catch (_: Throwable) {
            jpeg
        }
    }

    /**
     * 번호 배지 중심(px) — 요소 박스 왼쪽 위 모서리 안쪽에 놓고, 배지가 화면 밖으로 나가지 않게 clamp.
     * 요소 rect 가 비정상(폭/높이 0 이하)이면 중심 좌표를 쓴다.
     */
    fun anchorPx(item: SomElementMap.SomItem, w: Float, h: Float, radius: Float): Pair<Float, Float> {
        val hasRect = item.rectRight > item.rectLeft && item.rectBottom > item.rectTop
        val nx = if (hasRect) item.rectLeft else item.centerX
        val ny = if (hasRect) item.rectTop else item.centerY
        val px = nx.coerceIn(0, 1000) / 1000f * w + radius * 0.35f
        val py = ny.coerceIn(0, 1000) / 1000f * h + radius * 0.35f
        val maxX = (w - radius).coerceAtLeast(radius)
        val maxY = (h - radius).coerceAtLeast(radius)
        return px.coerceIn(radius, maxX) to py.coerceIn(radius, maxY)
    }

    private const val MIN_RADIUS_PX = 10f
    private const val RADIUS_FRACTION = 0.022f
    private const val FILL_ALPHA = 200
    private const val STROKE_ALPHA = 230
}
