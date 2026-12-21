// Copyright 2026 The ds-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.dstouchscreen.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import cx.linke.dstouchscreen.ControlProtocol

class PixelArtIconView
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    View(context, attrs, defStyleAttr) {

    private var iconBitmap: Bitmap? = null
    private var monogram: String = "?"

    private val bitmapPaint =
        Paint().apply {
            isFilterBitmap = false
            isAntiAlias = false
            isDither = false
        }

    private val placeholderFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF202531.toInt()
        }

    private val borderPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFF2E3545.toInt()
        }

    private val textPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFA0A8B8.toInt()
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    private val dstRect = Rect()
    private val boundsRectF = RectF()
    private val clipPath = Path()

    fun setIcon(bitmap: Bitmap?, title: String) {
        val nextMonogram = extractMonogram(title)
        if (iconBitmap === bitmap && monogram == nextMonogram) return
        iconBitmap = bitmap
        monogram = nextMonogram
        invalidate()
    }

    private fun computeIconSizePx(): Int {
        val targetPx = (TARGET_ICON_DP * resources.displayMetrics.density).toInt()
        return ControlProtocol.computePixelArtIconSizePx(targetPx, BASE_ICON_PX)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val sizePx = computeIconSizePx()
        setMeasuredDimension(
            resolveSize(sizePx, widthMeasureSpec),
            resolveSize(sizePx, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val density = resources.displayMetrics.density
        val strokePx = density.coerceAtLeast(1f)
        val radiusPx = CORNER_RADIUS_DP * density
        borderPaint.strokeWidth = strokePx

        val bmp = iconBitmap
        if (bmp != null && !bmp.isRecycled) {
            dstRect.set(0, 0, w, h)
            boundsRectF.set(0f, 0f, w.toFloat(), h.toFloat())
            clipPath.reset()
            clipPath.addRoundRect(boundsRectF, radiusPx, radiusPx, Path.Direction.CW)
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)
            // Pixel art stays unfiltered; larger artwork is scaled down and needs filtering.
            bitmapPaint.isFilterBitmap = bmp.width > BASE_ICON_PX
            canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
            canvas.restoreToCount(saveCount)

            val half = strokePx * 0.5f
            boundsRectF.set(half, half, w - half, h - half)
            canvas.drawRoundRect(boundsRectF, radiusPx, radiusPx, borderPaint)
        } else {
            val half = strokePx * 0.5f
            boundsRectF.set(half, half, w - half, h - half)
            canvas.drawRoundRect(boundsRectF, radiusPx, radiusPx, placeholderFillPaint)
            canvas.drawRoundRect(boundsRectF, radiusPx, radiusPx, borderPaint)

            textPaint.textSize = h * 0.42f
            val fm = textPaint.fontMetrics
            val centerY = h * 0.5f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(monogram, w * 0.5f, centerY, textPaint)
        }
    }

    private fun extractMonogram(title: String): String {
        val trimmed = title.trim()
        for (i in trimmed.indices) {
            val cp = trimmed.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) {
                return String(Character.toChars(Character.toUpperCase(cp)))
            }
        }
        return if (trimmed.isNotEmpty()) {
            String(Character.toChars(Character.toUpperCase(trimmed.codePointAt(0))))
        } else {
            "?"
        }
    }

    private companion object {
        const val BASE_ICON_PX = 48
        const val TARGET_ICON_DP = 64f
        const val CORNER_RADIUS_DP = 8f
    }
}
