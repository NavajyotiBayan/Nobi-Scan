package com.nobi.scan.cv

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class PaperSurface(
    val width: Int,
    val height: Int,
    val bgR: IntArray,
    val bgG: IntArray,
    val bgB: IntArray,
    val bgY: IntArray,
    val globalPaperR: Float,
    val globalPaperG: Float,
    val globalPaperB: Float,
    val globalPaperY: Float,
    val whiteKneeDocument: Float,
    val whiteKneeVivid: Float,
    val whiteKneeGrayscale: Float,
    val baseBlack: Float
)

/**
 * Estimates a smooth, halo-free local paper illumination and white-balance surface
 * from a compact ~400px long-edge sample using multi-scale morphological closing
 * followed by two-scale normalized convolution over confident paper regions.
 */
internal object PaperIlluminationEstimator {
    private const val SAMPLE_LONG_EDGE = 400

    fun estimate(page: Bitmap): PaperSurface {
        val scale = minOf(1f, SAMPLE_LONG_EDGE.toFloat() / maxOf(page.width, page.height))
        val sw = (page.width * scale).roundToInt().coerceAtLeast(1)
        val sh = (page.height * scale).roundToInt().coerceAtLeast(1)
        val small = if (sw == page.width && sh == page.height) page else Bitmap.createScaledBitmap(page, sw, sh, true)
        val samplePixels = IntArray(sw * sh)
        try {
            small.getPixels(samplePixels, 0, sw, 0, 0, sw, sh)
        } finally {
            if (small !== page) small.recycle()
        }
        return estimateFromSample(samplePixels, sw, sh)
    }

    fun estimate(pixels: IntArray, width: Int, height: Int): PaperSurface {
        val longEdge = maxOf(width, height)
        if (longEdge <= SAMPLE_LONG_EDGE) {
            return estimateFromSample(pixels, width, height)
        }
        val scale = SAMPLE_LONG_EDGE.toFloat() / longEdge
        val sw = (width * scale).roundToInt().coerceAtLeast(1)
        val sh = (height * scale).roundToInt().coerceAtLeast(1)
        val sampled = downsampleArea(pixels, width, height, sw, sh)
        return estimateFromSample(sampled, sw, sh)
    }

    internal fun estimateFromSample(pixels: IntArray, width: Int, height: Int): PaperSurface {
        val n = width * height
        val rArr = IntArray(n)
        val gArr = IntArray(n)
        val bArr = IntArray(n)
        val yArr = IntArray(n)
        for (i in 0 until n) {
            val px = pixels[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            rArr[i] = r
            gArr[i] = g
            bArr[i] = b
            yArr[i] = (77 * r + 150 * g + 29 * b + 128) shr 8
        }

        if (width < 3 || height < 3) {
            val avgR = rArr.average().toFloat().coerceAtLeast(1f)
            val avgG = gArr.average().toFloat().coerceAtLeast(1f)
            val avgB = bArr.average().toFloat().coerceAtLeast(1f)
            val avgY = yArr.average().toFloat().coerceAtLeast(1f)
            return PaperSurface(
                width = width, height = height,
                bgR = rArr, bgG = gArr, bgB = bArr, bgY = yArr,
                globalPaperR = avgR, globalPaperG = avgG, globalPaperB = avgB, globalPaperY = avgY,
                whiteKneeDocument = 0.90f, whiteKneeVivid = 0.87f, whiteKneeGrayscale = 0.96f,
                baseBlack = 0.015f
            )
        }

        val shortEdge = minOf(width, height)
        val rSmall = (shortEdge * 0.016f).roundToInt().coerceIn(2, 6)
        val rMed = (shortEdge * 0.065f).roundToInt().coerceIn(3, 22)

        val closeSmallY = morphClose(yArr, width, height, rSmall)
        val closeMedR = morphClose(rArr, width, height, rMed)
        val closeMedG = morphClose(gArr, width, height, rMed)
        val closeMedB = morphClose(bArr, width, height, rMed)
        val closeMedY = IntArray(n) { i ->
            (77 * closeMedR[i] + 150 * closeMedG[i] + 29 * closeMedB[i] + 128) shr 8
        }

        val globalPaperY = percentileValue(closeMedY, 85).toFloat().coerceAtLeast(1f)
        var sumPR = 0L
        var sumPG = 0L
        var sumPB = 0L
        var countP = 0
        for (i in 0 until n) {
            if (closeMedY[i] >= globalPaperY - 12f && closeMedY[i] <= globalPaperY + 12f) {
                sumPR += closeMedR[i]
                sumPG += closeMedG[i]
                sumPB += closeMedB[i]
                countP++
            }
        }
        val globalPaperR: Float
        val globalPaperG: Float
        val globalPaperB: Float
        if (countP > 0) {
            globalPaperR = (sumPR.toFloat() / countP).coerceAtLeast(1f)
            globalPaperG = (sumPG.toFloat() / countP).coerceAtLeast(1f)
            globalPaperB = (sumPB.toFloat() / countP).coerceAtLeast(1f)
        } else {
            globalPaperR = globalPaperY
            globalPaperG = globalPaperY
            globalPaperB = globalPaperY
        }

        val localMin = morphErode(yArr, width, height, 1)
        val localMax = morphDilate(yArr, width, height, 1)
        val darkSafetyFloor = maxOf(34f, globalPaperY * 0.24f)
        val invPY = 1f / maxOf(globalPaperY, 16f)
        val pNormR = globalPaperR * invPY
        val pNormG = globalPaperG * invPY
        val pNormB = globalPaperB * invPY

        val weight = FloatArray(n)
        val wR = FloatArray(n)
        val wG = FloatArray(n)
        val wB = FloatArray(n)

        for (i in 0 until n) {
            val y = yArr[i]
            if (y < darkSafetyFloor) continue
            val yTol = closeSmallY[i] * 0.11f + 6f
            if (closeSmallY[i] - y > yTol) continue

            val cTol = closeMedY[i] * 0.14f + 8f
            if (closeMedR[i] - rArr[i] > cTol ||
                closeMedG[i] - gArr[i] > cTol ||
                closeMedB[i] - bArr[i] > cTol
            ) continue

            val range = localMax[i] - localMin[i]
            if (range > closeSmallY[i] * 0.16f + 10f) continue

            val invY = 1f / maxOf(y, 16)
            val devR = abs(rArr[i] * invY - pNormR)
            val devG = abs(gArr[i] * invY - pNormG)
            val devB = abs(bArr[i] * invY - pNormB)
            if (maxOf(devR, devG, devB) > 0.44f) continue

            weight[i] = 1f
            wR[i] = rArr[i].toFloat()
            wG[i] = gArr[i].toFloat()
            wB[i] = bArr[i].toFloat()
        }

        val rFine = (shortEdge * 0.012f).roundToInt().coerceIn(1, 5)
        val fineDen = boxBlur2Pass(weight, width, height, rFine)
        val fineNumR = boxBlur2Pass(wR, width, height, rFine)
        val fineNumG = boxBlur2Pass(wG, width, height, rFine)
        val fineNumB = boxBlur2Pass(wB, width, height, rFine)

        // Coarse normalized convolution at half resolution bridges large photos and bold headers cleanly.
        val cw = (width / 2).coerceAtLeast(1)
        val ch = (height / 2).coerceAtLeast(1)
        val rCoarse = (minOf(cw, ch) * 0.085f).roundToInt().coerceIn(3, 18)
        val coarseDenSmall = boxBlur2Pass(downsampleFloat2x(weight, width, height, cw, ch), cw, ch, rCoarse)
        val coarseNumRSmall = boxBlur2Pass(downsampleFloat2x(wR, width, height, cw, ch), cw, ch, rCoarse)
        val coarseNumGSmall = boxBlur2Pass(downsampleFloat2x(wG, width, height, cw, ch), cw, ch, rCoarse)
        val coarseNumBSmall = boxBlur2Pass(downsampleFloat2x(wB, width, height, cw, ch), cw, ch, rCoarse)

        val bgR = IntArray(n)
        val bgG = IntArray(n)
        val bgB = IntArray(n)
        val bgY = IntArray(n)

        for (y in 0 until height) {
            val cy = ((y + 0.5f) * ch / height - 0.5f).coerceIn(0f, (ch - 1).toFloat())
            val cy0 = cy.toInt()
            val cy1 = (cy0 + 1).coerceAtMost(ch - 1)
            val fy = cy - cy0
            for (x in 0 until width) {
                val i = y * width + x
                val cx = ((x + 0.5f) * cw / width - 0.5f).coerceIn(0f, (cw - 1).toFloat())
                val cx0 = cx.toInt()
                val cx1 = (cx0 + 1).coerceAtMost(cw - 1)
                val fx = cx - cx0

                val cw00 = cy0 * cw + cx0
                val cw10 = cy0 * cw + cx1
                val cw01 = cy1 * cw + cx0
                val cw11 = cy1 * cw + cx1

                val coarseW = bilerp(coarseDenSmall, cw00, cw10, cw01, cw11, fx, fy)
                val cR = if (coarseW > 0.008f) {
                    bilerp(coarseNumRSmall, cw00, cw10, cw01, cw11, fx, fy) / coarseW
                } else {
                    maxOf(closeMedR[i].toFloat(), globalPaperR * 0.30f)
                }
                val cG = if (coarseW > 0.008f) {
                    bilerp(coarseNumGSmall, cw00, cw10, cw01, cw11, fx, fy) / coarseW
                } else {
                    maxOf(closeMedG[i].toFloat(), globalPaperG * 0.30f)
                }
                val cB = if (coarseW > 0.008f) {
                    bilerp(coarseNumBSmall, cw00, cw10, cw01, cw11, fx, fy) / coarseW
                } else {
                    maxOf(closeMedB[i].toFloat(), globalPaperB * 0.30f)
                }

                val fineW = fineDen[i]
                val rawR: Float
                val rawG: Float
                val rawB: Float
                if (fineW >= 0.30f) {
                    rawR = fineNumR[i] / fineW
                    rawG = fineNumG[i] / fineW
                    rawB = fineNumB[i] / fineW
                } else if (fineW > 0.01f) {
                    val alpha = fineW / 0.30f
                    val invA = 1f - alpha
                    rawR = alpha * (fineNumR[i] / fineW) + invA * cR
                    rawG = alpha * (fineNumG[i] / fineW) + invA * cG
                    rawB = alpha * (fineNumB[i] / fineW) + invA * cB
                } else {
                    rawR = cR
                    rawG = cG
                    rawB = cB
                }

                val rawY = (0.299f * rawR + 0.587f * rawG + 0.114f * rawB).coerceAtLeast(1f)
                val minC = rawY / 1.75f
                val maxC = (rawY / 0.65f).coerceAtMost(255f)
                val rClamped = rawR.coerceIn(minC, maxC).roundToInt().coerceIn(1, 255)
                val gClamped = rawG.coerceIn(minC, maxC).roundToInt().coerceIn(1, 255)
                val bClamped = rawB.coerceIn(minC, maxC).roundToInt().coerceIn(1, 255)
                bgR[i] = rClamped
                bgG[i] = gClamped
                bgB[i] = bClamped
                bgY[i] = ((77 * rClamped + 150 * gClamped + 29 * bClamped + 128) shr 8).coerceIn(1, 255)
            }
        }

        // Analyze normalized luminance distribution to adapt paper knee & ink black anchor.
        val paperHist = IntArray(256)
        var paperCount = 0
        val darkHist = IntArray(256)
        var darkCount = 0
        for (i in 0 until n) {
            val norm = (yArr[i].toFloat() / maxOf(bgY[i], 24)).coerceIn(0f, 1.2f)
            if (norm in 0.78f..1.15f) {
                val bin = ((norm - 0.78f) / (1.15f - 0.78f) * 255f).roundToInt().coerceIn(0, 255)
                paperHist[bin]++
                paperCount++
            }
            if (norm < 0.62f) {
                val bin = (norm / 0.62f * 255f).roundToInt().coerceIn(0, 255)
                darkHist[bin]++
                darkCount++
            }
        }

        val whiteKneeDocument: Float
        val whiteKneeVivid: Float
        val whiteKneeGrayscale: Float
        if (paperCount >= n / 10) {
            val medBin = histogramPercentile(paperHist, paperCount, 50)
            val lowBin = histogramPercentile(paperHist, paperCount, 12)
            val medPaper = 0.78f + (medBin / 255f) * (1.15f - 0.78f)
            val lowPaper = 0.78f + (lowBin / 255f) * (1.15f - 0.78f)
            val spread = (medPaper - lowPaper).coerceIn(0.02f, 0.14f)
            whiteKneeDocument = (medPaper - maxOf(0.06f, spread * 1.15f)).coerceIn(0.84f, 0.925f)
            whiteKneeVivid = (medPaper - maxOf(0.08f, spread * 1.30f)).coerceIn(0.80f, 0.895f)
            whiteKneeGrayscale = (medPaper - maxOf(0.025f, spread * 0.55f)).coerceIn(0.93f, 0.98f)
        } else {
            whiteKneeDocument = 0.90f
            whiteKneeVivid = 0.87f
            whiteKneeGrayscale = 0.96f
        }

        val baseBlack = if (darkCount >= (n * 0.005f).roundToInt().coerceAtLeast(1)) {
            val inkBin = histogramPercentile(darkHist, darkCount, 8)
            val inkP08 = (inkBin / 255f) * 0.62f
            (inkP08 * 0.62f).coerceIn(0.02f, 0.18f)
        } else {
            0.015f
        }

        return PaperSurface(
            width = width,
            height = height,
            bgR = bgR,
            bgG = bgG,
            bgB = bgB,
            bgY = bgY,
            globalPaperR = globalPaperR,
            globalPaperG = globalPaperG,
            globalPaperB = globalPaperB,
            globalPaperY = globalPaperY,
            whiteKneeDocument = whiteKneeDocument,
            whiteKneeVivid = whiteKneeVivid,
            whiteKneeGrayscale = whiteKneeGrayscale,
            baseBlack = baseBlack
        )
    }

    private fun downsampleArea(pixels: IntArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): IntArray {
        val out = IntArray(dstW * dstH)
        for (dy in 0 until dstH) {
            val y0 = dy * srcH / dstH
            val y1 = (((dy + 1) * srcH + dstH - 1) / dstH).coerceIn(y0 + 1, srcH)
            for (dx in 0 until dstW) {
                val x0 = dx * srcW / dstW
                val x1 = (((dx + 1) * srcW + dstW - 1) / dstW).coerceIn(x0 + 1, srcW)
                var sumR = 0
                var sumG = 0
                var sumB = 0
                val count = (x1 - x0) * (y1 - y0)
                for (sy in y0 until y1) {
                    val row = sy * srcW
                    for (sx in x0 until x1) {
                        val px = pixels[row + sx]
                        sumR += (px ushr 16) and 0xFF
                        sumG += (px ushr 8) and 0xFF
                        sumB += px and 0xFF
                    }
                }
                val half = count / 2
                val r = (sumR + half) / count
                val g = (sumG + half) / count
                val b = (sumB + half) / count
                out[dy * dstW + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    private fun downsampleFloat2x(src: FloatArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): FloatArray {
        val out = FloatArray(dstW * dstH)
        for (dy in 0 until dstH) {
            val y0 = (dy * srcH / dstH).coerceIn(0, srcH - 1)
            val y1 = ((y0 + 1)).coerceAtMost(srcH - 1)
            for (dx in 0 until dstW) {
                val x0 = (dx * srcW / dstW).coerceIn(0, srcW - 1)
                val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                out[dy * dstW + dx] = 0.25f * (
                    src[y0 * srcW + x0] + src[y0 * srcW + x1] +
                        src[y1 * srcW + x0] + src[y1 * srcW + x1]
                    )
            }
        }
        return out
    }

    private fun bilerp(data: FloatArray, i00: Int, i10: Int, i01: Int, i11: Int, fx: Float, fy: Float): Float {
        val top = data[i00] + fx * (data[i10] - data[i00])
        val bot = data[i01] + fx * (data[i11] - data[i01])
        return top + fy * (bot - top)
    }

    private fun morphClose(src: IntArray, width: Int, height: Int, radius: Int): IntArray {
        val dilated = morphDilate(src, width, height, radius)
        return morphErode(dilated, width, height, radius)
    }

    private fun morphDilate(src: IntArray, width: Int, height: Int, radius: Int): IntArray =
        morphSeparable(src, width, height, radius, isMax = true)

    private fun morphErode(src: IntArray, width: Int, height: Int, radius: Int): IntArray =
        morphSeparable(src, width, height, radius, isMax = false)

    /**
     * Exact O(1) per-pixel separable van Herk / Gil-Werman sliding-window extrema
     * using border-clamped line padding so borders never mix across window blocks.
     */
    private fun morphSeparable(src: IntArray, width: Int, height: Int, radius: Int, isMax: Boolean): IntArray {
        if (radius <= 0) return src.copyOf()
        val w = 2 * radius + 1
        val temp = IntArray(src.size)
        val out = IntArray(src.size)

        val maxDim = maxOf(width, height)
        val padded = IntArray(maxDim + 2 * radius)
        val prefix = IntArray(maxDim + 2 * radius)
        val suffix = IntArray(maxDim + 2 * radius)

        // Horizontal pass
        for (y in 0 until height) {
            val rowOff = y * width
            val len = width + 2 * radius
            for (p in 0 until radius) padded[p] = src[rowOff]
            System.arraycopy(src, rowOff, padded, radius, width)
            for (p in 0 until radius) padded[radius + width + p] = src[rowOff + width - 1]
            vanHerk1D(padded, len, w, prefix, suffix, isMax)
            for (x in 0 until width) {
                val a = suffix[x]
                val b = prefix[x + 2 * radius]
                temp[rowOff + x] = if (isMax) maxOf(a, b) else minOf(a, b)
            }
        }

        // Vertical pass
        for (x in 0 until width) {
            val len = height + 2 * radius
            for (p in 0 until radius) padded[p] = temp[x]
            for (y in 0 until height) padded[radius + y] = temp[y * width + x]
            for (p in 0 until radius) padded[radius + height + p] = temp[(height - 1) * width + x]
            vanHerk1D(padded, len, w, prefix, suffix, isMax)
            for (y in 0 until height) {
                val a = suffix[y]
                val b = prefix[y + 2 * radius]
                out[y * width + x] = if (isMax) maxOf(a, b) else minOf(a, b)
            }
        }
        return out
    }

    private fun vanHerk1D(
        data: IntArray,
        len: Int,
        window: Int,
        prefix: IntArray,
        suffix: IntArray,
        isMax: Boolean
    ) {
        for (i in 0 until len) {
            prefix[i] = if (i % window == 0) data[i] else {
                if (isMax) maxOf(prefix[i - 1], data[i]) else minOf(prefix[i - 1], data[i])
            }
        }
        for (i in len - 1 downTo 0) {
            suffix[i] = if (i == len - 1 || (i + 1) % window == 0) data[i] else {
                if (isMax) maxOf(suffix[i + 1], data[i]) else minOf(suffix[i + 1], data[i])
            }
        }
    }

    internal fun boxBlur2Pass(src: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        val pass1 = boxBlur1Pass(src, width, height, radius)
        return boxBlur1Pass(pass1, width, height, radius)
    }

    private fun boxBlur1Pass(src: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        if (radius <= 0) return src.copyOf()
        val temp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val invWindow = 1f / (2 * radius + 1)
        val colLine = FloatArray(height)

        // Horizontal pass
        for (y in 0 until height) {
            val rowOff = y * width
            var sum = src[rowOff] * (radius + 1)
            for (k in 1..radius) {
                sum += src[rowOff + k.coerceAtMost(width - 1)]
            }
            for (x in 0 until width) {
                temp[rowOff + x] = sum * invWindow
                val addIdx = (x + radius + 1).coerceAtMost(width - 1)
                val subIdx = (x - radius).coerceAtLeast(0)
                sum += src[rowOff + addIdx] - src[rowOff + subIdx]
            }
        }

        // Vertical pass
        for (x in 0 until width) {
            for (y in 0 until height) colLine[y] = temp[y * width + x]
            var sum = colLine[0] * (radius + 1)
            for (k in 1..radius) {
                sum += colLine[k.coerceAtMost(height - 1)]
            }
            for (y in 0 until height) {
                out[y * width + x] = sum * invWindow
                val addIdx = (y + radius + 1).coerceAtMost(height - 1)
                val subIdx = (y - radius).coerceAtLeast(0)
                sum += colLine[addIdx] - colLine[subIdx]
            }
        }
        return out
    }

    private fun percentileValue(values: IntArray, percent: Int): Int {
        val hist = IntArray(256)
        for (v in values) hist[v.coerceIn(0, 255)]++
        return histogramPercentile(hist, values.size, percent)
    }

    private fun histogramPercentile(hist: IntArray, count: Int, percent: Int): Int {
        val rank = (count - 1).coerceAtLeast(0) * percent / 100
        var cumulative = 0
        for (i in hist.indices) {
            cumulative += hist[i]
            if (cumulative > rank) return i
        }
        return hist.lastIndex
    }
}
