package com.nobi.scan.cv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import com.nobi.scan.ui.camera.components.DocumentQuadData
import com.nobi.scan.data.PageTrim
import com.nobi.scan.data.TrimRegion
import com.nobi.scan.data.straightenScale
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class DocumentFilter(val label: String) {
    ORIGINAL("Original"),
    DOCUMENT("Document"),
    VIVID("Vivid"),
    GRAYSCALE("Grayscale"),
    BLACK_AND_WHITE("B&W")
}

object DocumentProcessor {
    private const val MAX_PAGE_EDGE = 3508f
    private const val MAX_PAGE_PIXELS = 9_000_000f

    fun rectify(source: Bitmap, quad: DocumentQuadData, filter: DocumentFilter, turns: Int): Bitmap =
        rectifyScaled(source, quad, filter, turns, MAX_PAGE_EDGE, MAX_PAGE_PIXELS)

    internal fun rectifyPreviewBase(
        source: Bitmap,
        quad: DocumentQuadData,
        turns: Int,
        edit: PageTrim,
        maxEdge: Float = 180f
    ): Bitmap {
        val rectified = rectifyScaled(source, quad, DocumentFilter.ORIGINAL, turns, maxEdge, maxEdge * maxEdge)
        return try {
            val trimmed = trim(rectified, edit)
            if (trimmed !== rectified) rectified.recycle()
            trimmed
        } catch (exception: RuntimeException) {
            rectified.recycle()
            throw exception
        }
    }

    internal fun applyFilterAndSharpen(page: Bitmap, filter: DocumentFilter) {
        GrayPageEnhancement.enhance(page, filter)
        sharpenText(page, filter)
    }

    private fun rectifyScaled(
        source: Bitmap,
        quad: DocumentQuadData,
        filter: DocumentFilter,
        turns: Int,
        maxEdge: Float,
        maxPixels: Float
    ): Bitmap {
        val corners = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
        val points = FloatArray(8)
        corners.forEachIndexed { index, point ->
            points[index * 2] = point.x * source.width
            points[index * 2 + 1] = point.y * source.height
        }
        for (index in corners.indices) {
            val a = corners[index]
            val b = corners[(index + 1) % 4]
            val c = corners[(index + 2) % 4]
            require((b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) > .0001f)
        }

        fun length(from: Int, to: Int) =
            hypot(points[from * 2] - points[to * 2], points[from * 2 + 1] - points[to * 2 + 1])

        val width = maxOf(length(0, 1), length(3, 2))
        val height = maxOf(length(0, 3), length(1, 2))
        val scale = minOf(1f, maxEdge / maxOf(width, height), sqrt(maxPixels / (width * height)))
        val outputWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val outputHeight = (height * scale).roundToInt().coerceAtLeast(1)
        val w = outputWidth.toFloat()
        val h = outputHeight.toFloat()
        val transform = Matrix()
        require(transform.setPolyToPoly(
            points, 0,
            floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h), 0, 4
        ))

        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val swapped = turns % 2 != 0
        val output = Bitmap.createBitmap(
            if (swapped) outputHeight else outputWidth,
            if (swapped) outputWidth else outputHeight,
            Bitmap.Config.ARGB_8888
        )
        try {
            Canvas(output).apply {
                drawColor(Color.WHITE)
                when (turns % 4) {
                    1 -> translate(h, 0f)
                    2 -> translate(w, h)
                    3 -> translate(0f, w)
                }
                rotate(turns * 90f)
                drawBitmap(source, transform, paint)
            }
            GrayPageEnhancement.enhance(output, filter)
            return output
        } catch (exception: RuntimeException) {
            output.recycle()
            throw exception
        }
    }

    fun trim(source: Bitmap, edit: PageTrim): Bitmap {
        if (edit.region == TrimRegion() && edit.degrees == 0f) return source
        val region = edit.region
        val left = (region.left * source.width).roundToInt().coerceIn(0, source.width - 1)
        val top = (region.top * source.height).roundToInt().coerceIn(0, source.height - 1)
        val right = (region.right * source.width).roundToInt().coerceIn(left + 1, source.width)
        val bottom = (region.bottom * source.height).roundToInt().coerceIn(top + 1, source.height)
        val output = Bitmap.createBitmap(right - left, bottom - top, Bitmap.Config.ARGB_8888)
        val centerX = source.width / 2f
        val centerY = source.height / 2f
        val cover = straightenScale(source.width.toFloat(), source.height.toFloat(), edit.degrees)
        Canvas(output).apply {
            drawColor(Color.WHITE)
            translate(-left.toFloat(), -top.toFloat())
            scale(cover, cover, centerX, centerY)
            rotate(edit.degrees, centerX, centerY)
            drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return output
    }

    internal fun sharpenText(page: Bitmap, filter: DocumentFilter) {
        when (filter) {
            DocumentFilter.DOCUMENT -> TextSharpness.apply(page, strengthPercent = 55)
            DocumentFilter.VIVID -> TextSharpness.apply(page, strengthPercent = 70)
            DocumentFilter.GRAYSCALE -> TextSharpness.apply(page, strengthPercent = 40)
            DocumentFilter.BLACK_AND_WHITE -> TextSharpness.apply(page, strengthPercent = 30)
            DocumentFilter.ORIGINAL -> Unit
        }
    }
}
