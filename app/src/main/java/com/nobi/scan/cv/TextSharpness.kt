package com.nobi.scan.cv

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.roundToInt

internal object TextSharpness {
    private const val CORING_GRAY_LEVELS = 3
    private const val MAX_CHANGE_AT_100 = 46

    fun apply(page: Bitmap, strengthPercent: Int) {
        val width = page.width
        val height = page.height
        if (width < 3 || height < 3 || strengthPercent <= 0) return

        val radius = kernelRadius(maxOf(width, height))
        val window = 2 * radius + 1
        val srcRows = Array(window) { IntArray(width) }
        val lumRows = Array(window) { IntArray(width) }
        val hBlurRows = Array(window) { IntArray(width) }
        val hMinRows = Array(window) { IntArray(width) }
        val hMaxRows = Array(window) { IntArray(width) }
        val outRow = IntArray(width)

        fun loadRowIntoSlot(srcY: Int, slot: Int) {
            val clampedY = srcY.coerceIn(0, height - 1)
            page.getPixels(srcRows[slot], 0, width, 0, clampedY, width, 1)
            extractLumaAndHorizontalStats(
                srcRows[slot], width, radius,
                lumRows[slot], hBlurRows[slot], hMinRows[slot], hMaxRows[slot]
            )
        }

        for (dy in -radius..radius) {
            loadRowIntoSlot(dy, dy + radius)
        }

        for (y in 0 until height) {
            val centerSlot = (y + radius) % window
            val aboveSlot = (y + radius - 1 + window) % window
            val belowSlot = (y + radius + 1) % window

            sharpenRowFromSlots(
                width = width,
                radius = radius,
                window = window,
                centerOffset = y % window,
                centerSlot = centerSlot,
                aboveSlot = aboveSlot,
                belowSlot = belowSlot,
                srcRow = srcRows[centerSlot],
                lumRow = lumRows[centerSlot],
                hBlurRows = hBlurRows,
                hMinRows = hMinRows,
                hMaxRows = hMaxRows,
                strengthPercent = strengthPercent,
                outRow = outRow
            )
            page.setPixels(outRow, 0, width, 0, y, width, 1)

            val nextY = y + radius + 1
            if (nextY < height + radius) {
                val replaceSlot = y % window
                loadRowIntoSlot(nextY, replaceSlot)
            }
        }
    }

    internal fun applyPixels(pixels: IntArray, width: Int, height: Int, strengthPercent: Int) {
        if (width < 3 || height < 3 || strengthPercent <= 0) return

        val radius = kernelRadius(maxOf(width, height))
        val window = 2 * radius + 1
        val srcRows = Array(window) { IntArray(width) }
        val lumRows = Array(window) { IntArray(width) }
        val hBlurRows = Array(window) { IntArray(width) }
        val hMinRows = Array(window) { IntArray(width) }
        val hMaxRows = Array(window) { IntArray(width) }
        val outRow = IntArray(width)

        fun loadRowIntoSlot(srcY: Int, slot: Int) {
            val clampedY = srcY.coerceIn(0, height - 1)
            System.arraycopy(pixels, clampedY * width, srcRows[slot], 0, width)
            extractLumaAndHorizontalStats(
                srcRows[slot], width, radius,
                lumRows[slot], hBlurRows[slot], hMinRows[slot], hMaxRows[slot]
            )
        }

        for (dy in -radius..radius) {
            loadRowIntoSlot(dy, dy + radius)
        }

        // Keep trailing output rows buffered until they are no longer needed in the input window,
        // or write back after each row since srcRows already holds untouched originals for active rows.
        val pendingOut = Array(radius + 1) { IntArray(width) }
        for (y in 0 until height) {
            val centerSlot = (y + radius) % window
            val aboveSlot = (y + radius - 1 + window) % window
            val belowSlot = (y + radius + 1) % window

            sharpenRowFromSlots(
                width = width,
                radius = radius,
                window = window,
                centerOffset = y % window,
                centerSlot = centerSlot,
                aboveSlot = aboveSlot,
                belowSlot = belowSlot,
                srcRow = srcRows[centerSlot],
                lumRow = lumRows[centerSlot],
                hBlurRows = hBlurRows,
                hMinRows = hMinRows,
                hMaxRows = hMaxRows,
                strengthPercent = strengthPercent,
                outRow = outRow
            )
            // Copy completed row out; flush once the row exits the trailing window.
            System.arraycopy(outRow, 0, pendingOut[y % pendingOut.size], 0, width)
            if (y >= radius) {
                val writeY = y - radius
                System.arraycopy(pendingOut[writeY % pendingOut.size], 0, pixels, writeY * width, width)
            }

            val nextY = y + radius + 1
            if (nextY < height + radius) {
                val replaceSlot = y % window
                loadRowIntoSlot(nextY, replaceSlot)
            }
        }
        val flushStart = (height - radius).coerceAtLeast(0)
        for (writeY in flushStart until height) {
            System.arraycopy(pendingOut[writeY % pendingOut.size], 0, pixels, writeY * width, width)
        }
    }

    private fun kernelRadius(maxDim: Int): Int = when {
        maxDim < 100 -> 1
        maxDim < 2200 -> 2
        else -> 3
    }

    private fun extractLumaAndHorizontalStats(
        src: IntArray,
        width: Int,
        radius: Int,
        lumOut: IntArray,
        hBlurOut: IntArray,
        hMinOut: IntArray,
        hMaxOut: IntArray
    ) {
        for (x in 0 until width) {
            val px = src[x]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            lumOut[x] = (77 * r + 150 * g + 29 * b + 128) ushr 8
        }

        val last = width - 1
        for (x in 0 until width) {
            val left = lumOut[(x - 1).coerceAtLeast(0)]
            val mid = lumOut[x]
            val right = lumOut[(x + 1).coerceAtMost(last)]
            hMinOut[x] = minOf(left, mid, right)
            hMaxOut[x] = maxOf(left, mid, right)

            hBlurOut[x] = when (radius) {
                1 -> left + 2 * mid + right
                2 -> {
                    val l2 = lumOut[(x - 2).coerceAtLeast(0)]
                    val r2 = lumOut[(x + 2).coerceAtMost(last)]
                    l2 + 4 * left + 6 * mid + 4 * right + r2
                }
                else -> {
                    val l2 = lumOut[(x - 2).coerceAtLeast(0)]
                    val l3 = lumOut[(x - 3).coerceAtLeast(0)]
                    val r2 = lumOut[(x + 2).coerceAtMost(last)]
                    val r3 = lumOut[(x + 3).coerceAtMost(last)]
                    l3 + 6 * l2 + 15 * left + 20 * mid + 15 * right + 6 * r2 + r3
                }
            }
        }
    }

    private fun sharpenRowFromSlots(
        width: Int,
        radius: Int,
        window: Int,
        centerOffset: Int,
        centerSlot: Int,
        aboveSlot: Int,
        belowSlot: Int,
        srcRow: IntArray,
        lumRow: IntArray,
        hBlurRows: Array<IntArray>,
        hMinRows: Array<IntArray>,
        hMaxRows: Array<IntArray>,
        strengthPercent: Int,
        outRow: IntArray
    ) {
        val maxChange = ((MAX_CHANGE_AT_100 * strengthPercent + 50) / 100).coerceIn(1, 56)
        val cMinRow = hMinRows[centerSlot]
        val aMinRow = hMinRows[aboveSlot]
        val bMinRow = hMinRows[belowSlot]
        val cMaxRow = hMaxRows[centerSlot]
        val aMaxRow = hMaxRows[aboveSlot]
        val bMaxRow = hMaxRows[belowSlot]

        val blurCenter = hBlurRows[centerSlot]
        val blurAbove = hBlurRows[aboveSlot]
        val blurBelow = hBlurRows[belowSlot]

        // Precompute vertical weights aligned to the ring buffer indices.
        val sM2: IntArray?
        val sP2: IntArray?
        val sM3: IntArray?
        val sP3: IntArray?
        if (radius >= 2) {
            sM2 = hBlurRows[(centerOffset + radius - 2) % window]
            sP2 = hBlurRows[(centerOffset + radius + 2) % window]
        } else {
            sM2 = null
            sP2 = null
        }
        if (radius >= 3) {
            sM3 = hBlurRows[(centerOffset + radius - 3) % window]
            sP3 = hBlurRows[(centerOffset + radius + 3) % window]
        } else {
            sM3 = null
            sP3 = null
        }

        for (x in 0 until width) {
            val px = srcRow[x]
            val y = lumRow[x]

            val smooth = when (radius) {
                1 -> (blurAbove[x] + 2 * blurCenter[x] + blurBelow[x] + 8) ushr 4
                2 -> (sM2!![x] + 4 * blurAbove[x] + 6 * blurCenter[x] + 4 * blurBelow[x] + sP2!![x] + 128) ushr 8
                else -> (
                    sM3!![x] + 6 * sM2!![x] + 15 * blurAbove[x] + 20 * blurCenter[x] +
                        15 * blurBelow[x] + 6 * sP2!![x] + sP3!![x] + 2048
                    ) ushr 12
            }

            val detail = y - smooth
            val mag = abs(detail) - CORING_GRAY_LEVELS
            if (mag <= 0) {
                outRow[x] = px
                continue
            }

            val localMin = minOf(aMinRow[x], cMinRow[x], bMinRow[x])
            val localMax = maxOf(aMaxRow[x], cMaxRow[x], bMaxRow[x])

            val rawDelta = ((mag * strengthPercent * 22 + 500) / 1000).coerceAtMost(maxChange)
            val targetY = if (detail > 0) {
                val damped = if (y > 190) (rawDelta * 85 + 50) / 100 else rawDelta
                minOf(y + damped, localMax)
            } else {
                maxOf(y - rawDelta, localMin)
            }

            if (targetY == y) {
                outRow[x] = px
                continue
            }

            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            if (r == g && g == b) {
                outRow[x] = (0xFF shl 24) or (targetY shl 16) or (targetY shl 8) or targetY
            } else if (targetY < y && y > 0) {
                val outR = (r * targetY + (y ushr 1)) / y
                val outG = (g * targetY + (y ushr 1)) / y
                val outB = (b * targetY + (y ushr 1)) / y
                outRow[x] = (0xFF shl 24) or
                    (outR.coerceIn(0, 255) shl 16) or
                    (outG.coerceIn(0, 255) shl 8) or
                    outB.coerceIn(0, 255)
            } else if (targetY > y && y < 255) {
                val invY = 255 - y
                val step = targetY - y
                val outR = r + ((255 - r) * step + (invY ushr 1)) / invY
                val outG = g + ((255 - g) * step + (invY ushr 1)) / invY
                val outB = b + ((255 - b) * step + (invY ushr 1)) / invY
                outRow[x] = (0xFF shl 24) or
                    (outR.coerceIn(0, 255) shl 16) or
                    (outG.coerceIn(0, 255) shl 8) or
                    outB.coerceIn(0, 255)
            } else {
                outRow[x] = px
            }
        }
    }

    internal fun sharpenPixel(
        gray: Int, left: Int, right: Int, above: Int, below: Int, strengthPercent: Int
    ): Int {
        // Compare with the four-neighbor mean while retaining quarter-level precision.
        val detail = gray * 4 - (left + right + above + below)
        val magnitude = abs(detail) - 8
        if (magnitude <= 0) return gray
        val change = ((magnitude * strengthPercent + 200) / 400).coerceAtMost(10)

        // Bound the result to the original neighborhood to avoid halos around letters.
        return if (detail > 0) {
            minOf(gray + change, maxOf(gray, maxOf(left, right), maxOf(above, below)))
        } else {
            maxOf(gray - change, minOf(gray, minOf(left, right), minOf(above, below)))
        }
    }
}
