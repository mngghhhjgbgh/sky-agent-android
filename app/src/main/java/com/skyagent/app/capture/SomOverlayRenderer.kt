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
 * v1.2.6 (code 47): Set-of-Mark(SoM) 번호 배지 렌더러 — **AI 에게 보내는 JPEG 사본에만** 그린다.
 *
 *  - 사용자 화면(오버레이 창 등)에는 절대 그리지 않는다. 이미 캡처된 JPEG 바이트를 디코딩해
 *    픽셀 사본 위에 그린 뒤 다시 JPEG 로 압축한 새 바이트 배열을 돌려준다.
 *  - 화질 유지: 원본 해상도(긴 변 1280px — ScreenCapturer 가 이미 축소)는 그대로 두고,
 *    재압축 품질도 [ScreenCapturer.DEFAULT_JPEG_QUALITY](80) 를 그대로 쓴다.
 *  - v1.2.6 (code 47) 비폐색 배지: 기존의 큰 배지가 아이콘 그림을 가리던 문제를 고쳐,
 *    더 작고 선명한 반투명 배지(지름 약 16~30px, [SomBadgeLayout] clamp)를 요소 **바깥쪽 모서리**에
 *    놓는다(화면 경계 안으로 clamp). 반투명·고대비 테두리·굵은 숫자.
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
                val radius = SomBadgeLayout.radiusPx(w, h)
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = Color.argb(FILL_ALPHA, 17, 17, 17)
                }
                val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = maxOf(1.4f, radius * 0.16f)
                    color = Color.argb(STROKE_ALPHA, 255, 255, 255)
                }
                val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textSize = radius * 1.15f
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
     * 번호 배지 중심(px) — v1.2.6(code 47): 요소 박스 **바깥쪽** 왼쪽 위 모서리에 놓고
     * 배지가 화면 밖으로 나가지 않게 clamp 한다(계산은 [SomBadgeLayout]).
     */
    fun anchorPx(item: SomElementMap.SomItem, w: Float, h: Float, radius: Float): Pair<Float, Float> {
        val hasRect = item.rectRight > item.rectLeft && item.rectBottom > item.rectTop
        return SomBadgeLayout.anchorPx(
            rectLeft = item.rectLeft,
            rectTop = item.rectTop,
            centerX = item.centerX,
            centerY = item.centerY,
            hasRect = hasRect,
            width = w,
            height = h,
            radius = radius
        )
    }

    private const val FILL_ALPHA = 205
    private const val STROKE_ALPHA = 235
}
