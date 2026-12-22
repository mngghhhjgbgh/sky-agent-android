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
 * v1.2.7-test (code 48): Set-of-Mark(SoM) 번호 배지 렌더러 — **AI 에게 보내는 JPEG 사본에만** 그린다.
 *
 *  - 사용자 화면(오버레이 창 등)에는 절대 그리지 않는다. 이미 캡처된 JPEG 바이트를 디코딩해
 *    픽셀 사본 위에 그린 뒤 다시 JPEG 로 압축한 새 바이트 배열을 돌려준다.
 *  - 화질 유지: 원본 해상도(긴 변 1280px — ScreenCapturer 가 이미 축소)는 그대로 두고,
 *    재압축 품질도 [ScreenCapturer.DEFAULT_JPEG_QUALITY](80) 를 그대로 쓴다.
 *  - v1.2.6(code 47)은 배지를 박스 바깥쪽 모서리로 밀어내고 박스 테두리를 그리지 않아 촘촘한 화면에서
 *    배지가 옆 버튼 위에 떠 보였다. v1.2.7-test 는:
 *     · 배지를 **요소 박스 안쪽 왼쪽 위 모서리**로 되돌린다(작은 요소만 박스 중심, 항상 박스 안).
 *     · 요소 경계에 얇은 고대비 **테두리 박스**(1.5~2px, 화면 25% 초과 대형 컨테이너는 생략)와
 *       같은 색 배지를 1:1 매칭(6색 순환 팔레트 + 1px 어두운 외곽선)해 "이 번호가 어느 박스인지"를 분명히 한다.
 *     · 원은 반투명 고대비 색 + 굵은 숫자(어두운 글자)로 읽기 쉽게 유지한다.
 *  - 디코딩/그리기/압축이 실패하면 원본 JPEG 를 그대로 돌려준다(도구 응답은 절대 막지 않는다).
 */
object SomOverlayRenderer {

    /**
     * v1.2.7-test (code 50): 배지·테두리 색 순환 팔레트(고대비 4색 — Gemini 협업 권고).
     * 밝은 배경·어두운 배경 모두에서 흰 굵은 숫자와 대비가 유지되는 짙은 색만 쓴다.
     * 같은 번호의 배지와 박스 테두리는 항상 같은 색.
     */
    private val PALETTE: IntArray = intArrayOf(
        Color.rgb(217, 4, 41),    // #D90429 red
        Color.rgb(0, 80, 157),    // #00509D blue
        Color.rgb(0, 127, 95),    // #007F5F green
        Color.rgb(106, 0, 244)    // #6A00F4 purple
    )

    fun colorFor(id: Int): Int = PALETTE[((id - 1) % PALETTE.size + PALETTE.size) % PALETTE.size]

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
                val boxStrokeW = SomBadgeLayout.boxStrokeWidthPx(w, h)
                val fills = PALETTE.map { c ->
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        color = Color.argb(FILL_ALPHA, Color.red(c), Color.green(c), Color.blue(c))
                    }
                }
                val boxOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = boxStrokeW + 1.4f
                    color = Color.argb(OUTLINE_ALPHA, 0, 0, 0)
                }
                val boxInner = PALETTE.map { c ->
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = boxStrokeW
                        color = Color.argb(BOX_ALPHA, Color.red(c), Color.green(c), Color.blue(c))
                    }
                }
                val badgeOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = maxOf(1.4f, radius * 0.16f)
                    color = Color.argb(OUTLINE_ALPHA, 0, 0, 0)
                }
                // v1.2.7-test (code 50): 흰 굵은 숫자 + 어두운 외곽선(halo) — 576px JPEG 80 에서도 두 자릿수가 뭉개지지 않게.
                val textHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(220, 0, 0, 0)
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textSize = radius * 1.18f
                    style = Paint.Style.STROKE
                    strokeWidth = maxOf(1.6f, radius * 0.24f)
                    strokeJoin = Paint.Join.ROUND
                }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textSize = radius * 1.18f
                }
                val placements = badges.map { it to placementPx(it, w, h, radius) }
                // 1) 박스 테두리 먼저 — 배지가 그 위에 올라가 숫자가 가려지지 않게.
                for ((b, p) in placements) {
                    if (!p.drawBorder) continue
                    val idx = ((b.id - 1) % PALETTE.size + PALETTE.size) % PALETTE.size
                    canvas.drawRect(p.boxLeft, p.boxTop, p.boxRight, p.boxBottom, boxOuter)
                    canvas.drawRect(p.boxLeft, p.boxTop, p.boxRight, p.boxBottom, boxInner[idx])
                }
                // 2) 번호 배지.
                for ((b, p) in placements) {
                    val idx = ((b.id - 1) % PALETTE.size + PALETTE.size) % PALETTE.size
                    canvas.drawCircle(p.x, p.y, radius, fills[idx])
                    canvas.drawCircle(p.x, p.y, radius, badgeOutline)
                    val baseline = p.y - (textPaint.descent() + textPaint.ascent()) / 2f
                    canvas.drawText(b.id.toString(), p.x, baseline, textHalo)
                    canvas.drawText(b.id.toString(), p.x, baseline, textPaint)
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

    /** 번호 배지 중심(px) — 요소 박스 **안쪽** 왼쪽 위 모서리(계산은 [SomBadgeLayout]). */
    fun anchorPx(item: SomElementMap.SomItem, w: Float, h: Float, radius: Float): Pair<Float, Float> {
        val p = placementPx(item, w, h, radius)
        return p.x to p.y
    }

    private fun placementPx(item: SomElementMap.SomItem, w: Float, h: Float, radius: Float): SomBadgeLayout.Placement {
        val hasRect = item.rectRight > item.rectLeft && item.rectBottom > item.rectTop
        return SomBadgeLayout.place(
            rectLeft = item.rectLeft,
            rectTop = item.rectTop,
            rectRight = item.rectRight,
            rectBottom = item.rectBottom,
            centerX = item.centerX,
            centerY = item.centerY,
            hasRect = hasRect,
            width = w,
            height = h,
            radius = radius
        )
    }

    private const val FILL_ALPHA = 255
    private const val BOX_ALPHA = 235
    private const val OUTLINE_ALPHA = 210
}
