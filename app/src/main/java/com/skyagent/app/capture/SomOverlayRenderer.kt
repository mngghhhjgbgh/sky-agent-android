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
 *  - 사용자 화면(오버레이 창 등)에는 절대 그리지 않는다.
 *  - v1.2.8-test (code 59) #1: 캡처가 넘겨준 **Bitmap 위에 바로** 배지를 그리고 JPEG 을 딱 1회만 인코딩한다
 *    ([renderBitmap]). 예전에는 ScreenCapturer 가 JPEG 80 으로 압축한 것을 다시 디코딩 → 비트맵 복사 →
 *    배지 그리기 → JPEG 재압축하는 이중 압축이었다(그 경로는 [render] 로 남아 폴백에서만 쓰인다).
 *  - 화질: 1280px · JPEG 80 (ScreenCapturer 기본값, code 60 복원) — 작은 숫자·글자가 읽히게 유지한다.
 *  - 배지는 요소 박스 안쪽 왼쪽 위 모서리(작은 요소만 박스 중심), 4색 고대비 팔레트 + 1px 어두운 외곽선,
 *    같은 번호의 배지와 요소 테두리 박스는 항상 같은 색.
 */
object SomOverlayRenderer {

    /** 배지·테두리 색 순환 팔레트(고대비 4색). 같은 번호의 배지와 박스 테두리는 항상 같은 색. */
    private val PALETTE: IntArray = intArrayOf(
        Color.rgb(217, 4, 41),    // #D90429 red
        Color.rgb(0, 80, 157),    // #00509D blue
        Color.rgb(0, 127, 95),    // #007F5F green
        Color.rgb(106, 0, 244)    // #6A00F4 purple
    )

    fun colorFor(id: Int): Int = PALETTE[((id - 1) % PALETTE.size + PALETTE.size) % PALETTE.size]

    /**
     * v1.2.8-test (code 59) #1: 이미 캡처된 Bitmap 에 배지를 직접 그리고 JPEG 1회만 인코딩한다.
     * [source] 의 소유권은 이 함수로 넘어온다(끝나면 항상 recycle).
     * 실패하면 null (호출자는 화면 첨부를 생략하거나 JPEG 폴백을 쓴다).
     */
    fun renderBitmap(
        source: Bitmap,
        badges: List<SomElementMap.SomItem>,
        jpegQuality: Int = ScreenCapturer.DEFAULT_JPEG_QUALITY
    ): ByteArray? {
        var mutable: Bitmap? = source
        try {
            if (source.width <= 0 || source.height <= 0) return null
            val target: Bitmap
            if (badges.isNotEmpty()) {
                target = if (source.isMutable) {
                    source
                } else {
                    val copy = source.copy(Bitmap.Config.ARGB_8888, true)
                    if (copy == null) {
                        source
                    } else {
                        try {
                            source.recycle()
                        } catch (_: Throwable) {
                        }
                        mutable = copy
                        copy
                    }
                }
                drawBadges(target, badges)
            } else {
                target = source
            }
            val bos = ByteArrayOutputStream()
            val compressed = target.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(20, 95), bos)
            return if (compressed && bos.size() > 0) bos.toByteArray() else null
        } catch (_: Throwable) {
            return null
        } finally {
            try {
                mutable?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 폴백 경로: 이미 JPEG 로 압축된 바이트를 디코딩해 배지를 그리고 다시 인코딩한다.
     * (Bitmap 경로 [renderBitmap] 을 쓸 수 없을 때만 사용)
     */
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
                drawBadges(mutable, badges)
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

    /** Bitmap 위에 요소 테두리와 번호 배지를 그린다(배지·테두리 색은 같은 번호끼리 일치). */
    private fun drawBadges(bitmap: Bitmap, badges: List<SomElementMap.SomItem>) {
        val canvas = Canvas(bitmap)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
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
        // 흰 굵은 숫자 + 어두운 외곽선(halo) — 두 자릿수가 뭉개지지 않게.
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
