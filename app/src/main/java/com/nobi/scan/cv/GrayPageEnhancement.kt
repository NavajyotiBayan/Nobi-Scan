package com.nobi.scan.cv

import android.graphics.Bitmap
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object GrayPageEnhancement {
    private const val MIN_TONE_RANGE = 32
    private const val CONTRAST_BLEND = .2f
    private const val PAPER_WHITE = 255f
    private const val MAX_DOCUMENT_GAIN = 3.5f
    private const val BW_STATS_LONG_EDGE = 800

    fun enhance(page: Bitmap, filter: DocumentFilter) {
        if (filter == DocumentFilter.ORIGINAL) return
        if (page.width < 3 || page.height < 3) {
            if (filter == DocumentFilter.GRAYSCALE) {
                val sample = extractSampleY(page)
                applyGrayscaleCurve(page, sample)
            }
            return
        }

        val surface = PaperIlluminationEstimator.estimate(page)
        when (filter) {
            DocumentFilter.ORIGINAL -> Unit
            DocumentFilter.DOCUMENT -> applyColorDocument(page, surface, vivid = false)
            DocumentFilter.VIVID -> applyColorDocument(page, surface, vivid = true)
            DocumentFilter.GRAYSCALE -> applyGrayscale(page, surface)
            DocumentFilter.BLACK_AND_WHITE -> applyBlackAndWhite(page, surface)
        }
    }

    fun enhanceGrayscale(page: Bitmap) = enhance(page, DocumentFilter.GRAYSCALE)

    fun enhanceDocument(page: Bitmap) = enhance(page, DocumentFilter.DOCUMENT)

    /**
     * Pure-Kotlin full-pipeline filter entry point operating on an ARGB pixel array,
     * allowing deterministic JVM verification identical to device execution.
     */
    internal fun enhancePixels(pixels: IntArray, width: Int, height: Int, filter: DocumentFilter) {
        if (filter == DocumentFilter.ORIGINAL || width < 1 || height < 1) return
        if (width < 3 || height < 3) {
            if (filter == DocumentFilter.GRAYSCALE) {
                val y = ByteArray(pixels.size) { i -> luminanceOf(pixels[i]).toByte() }
                val curve = grayscaleCurve(y) ?: return
                for (i in pixels.indices) {
                    val g = curve[y[i].toInt() and 255]
                    pixels[i] = packGray(g)
                }
            }
            return
        }

        val surface = PaperIlluminationEstimator.estimate(pixels, width, height)
        val rowBuffer = IntArray(width)
        val transformer = buildRowTransformer(width, height, surface, filter, bwSourcePixels = pixels, bwSourceBitmap = null)
        for (row in 0 until height) {
            val offset = row * width
            System.arraycopy(pixels, offset, rowBuffer, 0, width)
            transformer.processRow(row, rowBuffer)
            System.arraycopy(rowBuffer, 0, pixels, offset, width)
        }
    }

    private fun applyColorDocument(page: Bitmap, surface: PaperSurface, vivid: Boolean) {
        val transformer = buildRowTransformer(
            page.width, page.height, surface,
            if (vivid) DocumentFilter.VIVID else DocumentFilter.DOCUMENT,
            bwSourcePixels = null, bwSourceBitmap = null
        )
        mapRows(page) { row, pixels -> transformer.processRow(row, pixels) }
    }

    private fun applyGrayscale(page: Bitmap, surface: PaperSurface) {
        val transformer = buildRowTransformer(
            page.width, page.height, surface, DocumentFilter.GRAYSCALE,
            bwSourcePixels = null, bwSourceBitmap = null
        )
        mapRows(page) { row, pixels -> transformer.processRow(row, pixels) }
    }

    private fun applyBlackAndWhite(page: Bitmap, surface: PaperSurface) {
        val transformer = buildRowTransformer(
            page.width, page.height, surface, DocumentFilter.BLACK_AND_WHITE,
            bwSourcePixels = null, bwSourceBitmap = page
        )
        mapRows(page) { row, pixels -> transformer.processRow(row, pixels) }
    }

    private interface RowTransformer {
        fun processRow(row: Int, pixels: IntArray)
    }

    private fun buildRowTransformer(
        width: Int,
        height: Int,
        surface: PaperSurface,
        filter: DocumentFilter,
        bwSourcePixels: IntArray?,
        bwSourceBitmap: Bitmap?
    ): RowTransformer {
        val sw = surface.width
        val sh = surface.height
        val x0 = IntArray(width)
        val x1 = IntArray(width)
        val fx = IntArray(width)
        for (x in 0 until width) {
            val sx = ((x + 0.5f) * sw / width - 0.5f).coerceIn(0f, (sw - 1).toFloat())
            val i0 = sx.toInt()
            x0[x] = i0
            x1[x] = (i0 + 1).coerceAtMost(sw - 1)
            fx[x] = ((sx - i0) * 256f + 0.5f).toInt().coerceIn(0, 256)
        }

        val maxGain = if (surface.globalPaperY < 90f) {
            (surface.globalPaperY / 42f).coerceIn(1.1f, 2.2f)
        } else {
            MAX_DOCUMENT_GAIN
        }
        val bgFloor = (255f / maxGain).roundToInt().coerceAtLeast(28)

        return when (filter) {
            DocumentFilter.ORIGINAL -> object : RowTransformer {
                override fun processRow(row: Int, pixels: IntArray) = Unit
            }

            DocumentFilter.DOCUMENT, DocumentFilter.VIVID -> {
                val vivid = filter == DocumentFilter.VIVID
                val whiteKnee = if (vivid) surface.whiteKneeVivid else surface.whiteKneeDocument
                val inkContrast = if (vivid) 0.56f else 0.38f
                val midContrast = if (vivid) 0.42f else 0.22f
                val targetSat = if (vivid) 1.42f else 1.15f
                val blackMult = if (vivid) 1.15f else 0.95f
                val ambientCoeff = if (vivid) 0.22f else 0.19f

                val curveLut = IntArray(1025) { idx ->
                    val x = idx / 1024f
                    val s = x * x * (3f - 2f * x)
                    val amount = if (x < 0.5f) inkContrast else midContrast
                    val y = x + amount * (s - x)
                    (y * 1024f).roundToInt().coerceIn(0, 1024)
                }
                val whiteSnapLut = IntArray(1025) { idx ->
                    val a = idx / 1024f
                    val snap = smoothstep(whiteKnee, 0.992f, a)
                    (snap * 1024f).roundToInt().coerceIn(0, 1024)
                }
                val satLut = IntArray(1025) { idx ->
                    val c = idx / 1024f
                    val sat = when {
                        c <= 0.045f -> (c / 0.045f) * 0.30f
                        c < 0.12f -> {
                            val t = smoothstep(0.045f, 0.12f, c)
                            0.30f + t * (targetSat - 0.30f)
                        }
                        else -> targetSat
                    }
                    (sat * 256f).roundToInt().coerceAtLeast(0)
                }

                object : RowTransformer {
                    override fun processRow(row: Int, pixels: IntArray) {
                        val sy = ((row + 0.5f) * sh / height - 0.5f).coerceIn(0f, (sh - 1).toFloat())
                        val y0 = sy.toInt()
                        val y1 = (y0 + 1).coerceAtMost(sh - 1)
                        val fy = ((sy - y0) * 256f + 0.5f).toInt().coerceIn(0, 256)
                        val r0 = y0 * sw
                        val r1 = y1 * sw

                        for (x in pixels.indices) {
                            val px = pixels[x]
                            val r = (px ushr 16) and 0xFF
                            val g = (px ushr 8) and 0xFF
                            val b = px and 0xFF

                            val ix0 = x0[x]
                            val ix1 = x1[x]
                            val ifx = fx[x]

                            val bgR = bilerpInt(surface.bgR, r0 + ix0, r0 + ix1, r1 + ix0, r1 + ix1, ifx, fy)
                            val bgG = bilerpInt(surface.bgG, r0 + ix0, r0 + ix1, r1 + ix0, r1 + ix1, ifx, fy)
                            val bgB = bilerpInt(surface.bgB, r0 + ix0, r0 + ix1, r1 + ix0, r1 + ix1, ifx, fy)
                            val bgY = bilerpInt(surface.bgY, r0 + ix0, r0 + ix1, r1 + ix0, r1 + ix1, ifx, fy)

                            val bgScale = if (bgY < bgFloor) bgFloor.toFloat() / maxOf(bgY, 1) else 1f
                            val effBgR = if (bgScale > 1f) (bgR * bgScale).roundToInt().coerceAtMost(255) else bgR
                            val effBgG = if (bgScale > 1f) (bgG * bgScale).roundToInt().coerceAtMost(255) else bgG
                            val effBgB = if (bgScale > 1f) (bgB * bgScale).roundToInt().coerceAtMost(255) else bgB
                            val effBgY = maxOf(bgY, bgFloor)

                            val shadowDepth = (surface.globalPaperY - effBgY).coerceAtLeast(0f)
                            val k = ((surface.baseBlack * blackMult * effBgY + shadowDepth * ambientCoeff)
                                .coerceAtMost(effBgY * 0.42f)).roundToInt()

                            val spanR = maxOf(effBgR - k, 36)
                            val spanG = maxOf(effBgG - k, 36)
                            val spanB = maxOf(effBgB - k, 36)

                            val rN = (((r - k) shl 10) / spanR).coerceIn(0, 1024)
                            val gN = (((g - k) shl 10) / spanG).coerceIn(0, 1024)
                            val bN = (((b - k) shl 10) / spanB).coerceIn(0, 1024)

                            val l = ((77 * rN + 150 * gN + 29 * bN + 128) ushr 8).coerceIn(0, 1024)
                            val maxC = maxOf(rN, gN, bN)
                            val minC = minOf(rN, gN, bN)
                            val chroma = (maxC - minC).coerceIn(0, 1024)
                            val achrom = (l - ((chroma * 141) ushr 8)).coerceIn(0, 1024)

                            val lCurve = curveLut[l]
                            val snap = whiteSnapLut[achrom]
                            val lOut = lCurve + ((snap * (1024 - lCurve) + 512) ushr 10)

                            val satQ8 = (satLut[chroma] * (1024 - snap) + 512) ushr 10
                            val rF = (lOut + (((rN - l) * satQ8) shr 8)).coerceIn(0, 1024)
                            val gF = (lOut + (((gN - l) * satQ8) shr 8)).coerceIn(0, 1024)
                            val bF = (lOut + (((bN - l) * satQ8) shr 8)).coerceIn(0, 1024)

                            val outR = ((rF * 255 + 512) ushr 10).coerceIn(0, 255)
                            val outG = ((gF * 255 + 512) ushr 10).coerceIn(0, 255)
                            val outB = ((bF * 255 + 512) ushr 10).coerceIn(0, 255)
                            pixels[x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
                        }
                    }
                }
            }

            DocumentFilter.GRAYSCALE -> {
                val maxGrayGain = if (surface.globalPaperY < 90f) {
                    (surface.globalPaperY / 45f).coerceIn(1.1f, 2.0f)
                } else 2.8f
                val grayBgFloor = (250f / maxGrayGain).roundToInt().coerceAtLeast(32)
                val paperTarget = 249
                val grayCurveLut = IntArray(1025) { idx ->
                    val x = idx / 1024f
                    val s = x * x * (3f - 2f * x)
                    val y = x + 0.20f * (s - x)
                    val snap = smoothstep(surface.whiteKneeGrayscale, 0.996f, x)
                    val finalNorm = y + snap * (1f - y)
                    (finalNorm * paperTarget).roundToInt().coerceIn(0, 255)
                }

                object : RowTransformer {
                    override fun processRow(row: Int, pixels: IntArray) {
                        val sy = ((row + 0.5f) * sh / height - 0.5f).coerceIn(0f, (sh - 1).toFloat())
                        val y0 = sy.toInt()
                        val y1 = (y0 + 1).coerceAtMost(sh - 1)
                        val fy = ((sy - y0) * 256f + 0.5f).toInt().coerceIn(0, 256)
                        val r0 = y0 * sw
                        val r1 = y1 * sw

                        for (x in pixels.indices) {
                            val px = pixels[x]
                            val y = luminanceOf(px)
                            val ix0 = x0[x]
                            val ix1 = x1[x]
                            val ifx = fx[x]
                            val bgY = bilerpInt(surface.bgY, r0 + ix0, r0 + ix1, r1 + ix0, r1 + ix1, ifx, fy)
                            val effBgY = maxOf(bgY, grayBgFloor)
                            val shadowDepth = (surface.globalPaperY - effBgY).coerceAtLeast(0f)
                            val k = ((surface.baseBlack * 0.75f * effBgY + shadowDepth * 0.11f)
                                .coerceAtMost(effBgY * 0.36f)).roundToInt()
                            val span = maxOf(effBgY - k, 36)
                            val yNorm = (((y - k) shl 10) / span).coerceIn(0, 1024)
                            val out = grayCurveLut[yNorm]
                            pixels[x] = packGray(out)
                        }
                    }
                }
            }

            DocumentFilter.BLACK_AND_WHITE -> {
                val threshMap = buildSauvolaThresholdMap(
                    width, height, surface, bgFloor, bwSourcePixels, bwSourceBitmap
                )
                val tw = threshMap.width
                val th = threshMap.height
                val tx0 = IntArray(width)
                val tx1 = IntArray(width)
                val tfx = IntArray(width)
                for (x in 0 until width) {
                    val sx = ((x + 0.5f) * tw / width - 0.5f).coerceIn(0f, (tw - 1).toFloat())
                    val i0 = sx.toInt()
                    tx0[x] = i0
                    tx1[x] = (i0 + 1).coerceAtMost(tw - 1)
                    tfx[x] = ((sx - i0) * 256f + 0.5f).toInt().coerceIn(0, 256)
                }

                val smoothBand = IntArray(2049) { i ->
                    // Maps offset in [-1024..1024] centered at 1024 across +-70 (~+-0.068)
                    val delta = i - 1024
                    val t = ((delta + 70f) / 140f).coerceIn(0f, 1f)
                    val s = t * t * (3f - 2f * t)
                    (s * 255f).roundToInt().coerceIn(0, 255)
                }

                object : RowTransformer {
                    override fun processRow(row: Int, pixels: IntArray) {
                        val sy = ((row + 0.5f) * sh / height - 0.5f).coerceIn(0f, (sh - 1).toFloat())
                        val y0 = sy.toInt()
                        val y1 = (y0 + 1).coerceAtMost(sh - 1)
                        val fy = ((sy - y0) * 256f + 0.5f).toInt().coerceIn(0, 256)
                        val r0 = y0 * sw
                        val r1 = y1 * sw

                        val tsy = ((row + 0.5f) * th / height - 0.5f).coerceIn(0f, (th - 1).toFloat())
                        val ty0 = tsy.toInt()
                        val ty1 = (ty0 + 1).coerceAtMost(th - 1)
                        val tfy = ((tsy - ty0) * 256f + 0.5f).toInt().coerceIn(0, 256)
                        val tr0 = ty0 * tw
                        val tr1 = ty1 * tw

                        for (x in pixels.indices) {
                            val px = pixels[x]
                            val y = luminanceOf(px)
                            val ix0 = x0[x]
                            val ix1 = x1[x]
                            val ifx = fx[x]
                            val bgY = bilerpInt(surface.bgY, r0 + ix0, r0 + ix1, r1 + ix0, r1 + ix1, ifx, fy)
                            val effBgY = maxOf(bgY, bgFloor)
                            val shadowDepth = (surface.globalPaperY - effBgY).coerceAtLeast(0f)
                            val k = ((surface.baseBlack * 1.15f * effBgY + shadowDepth * 0.17f)
                                .coerceAtMost(effBgY * 0.42f)).roundToInt()
                            val span = maxOf(effBgY - k, 36)
                            val l = (((y - k) shl 10) / span).coerceIn(0, 1024)

                            val out = if (l <= 400) {
                                0
                            } else {
                                val tix0 = tx0[x]
                                val tix1 = tx1[x]
                                val tifx = tfx[x]
                                val thresh = bilerpInt(
                                    threshMap.thresholds, tr0 + tix0, tr0 + tix1, tr1 + tix0, tr1 + tix1, tifx, tfy
                                )
                                val idx = (l - thresh + 1024).coerceIn(0, 2048)
                                smoothBand[idx]
                            }
                            pixels[x] = packGray(out)
                        }
                    }
                }
            }
        }
    }

    private data class ThresholdMap(val width: Int, val height: Int, val thresholds: IntArray)

    private fun buildSauvolaThresholdMap(
        width: Int,
        height: Int,
        surface: PaperSurface,
        bgFloor: Int,
        sourcePixels: IntArray?,
        sourceBitmap: Bitmap?
    ): ThresholdMap {
        val longEdge = maxOf(width, height)
        val scale = minOf(1f, BW_STATS_LONG_EDGE.toFloat() / longEdge)
        val tw = (width * scale).roundToInt().coerceAtLeast(1)
        val th = (height * scale).roundToInt().coerceAtLeast(1)

        val normLum = FloatArray(tw * th)
        val normSq = FloatArray(tw * th)

        val sw = surface.width
        val sh = surface.height

        if (sourceBitmap != null) {
            val scaled = if (tw == width && th == height) {
                sourceBitmap
            } else {
                Bitmap.createScaledBitmap(sourceBitmap, tw, th, true)
            }
            val rowPixels = IntArray(tw)
            try {
                for (row in 0 until th) {
                    scaled.getPixels(rowPixels, 0, tw, 0, row, tw, 1)
                    fillNormalizedRow(row, tw, th, rowPixels, surface, bgFloor, sw, sh, normLum, normSq)
                }
            } finally {
                if (scaled !== sourceBitmap) scaled.recycle()
            }
        } else if (sourcePixels != null) {
            val rowPixels = IntArray(tw)
            for (row in 0 until th) {
                val yStart = row * height / th
                val yEnd = (((row + 1) * height + th - 1) / th).coerceIn(yStart + 1, height)
                for (col in 0 until tw) {
                    val xStart = col * width / tw
                    val xEnd = (((col + 1) * width + tw - 1) / tw).coerceIn(xStart + 1, width)
                    var sumR = 0
                    var sumG = 0
                    var sumB = 0
                    val count = (xEnd - xStart) * (yEnd - yStart)
                    for (sy in yStart until yEnd) {
                        val srcOff = sy * width
                        for (sx in xStart until xEnd) {
                            val px = sourcePixels[srcOff + sx]
                            sumR += (px ushr 16) and 0xFF
                            sumG += (px ushr 8) and 0xFF
                            sumB += px and 0xFF
                        }
                    }
                    val half = count / 2
                    rowPixels[col] = (0xFF shl 24) or
                        (((sumR + half) / count) shl 16) or
                        (((sumG + half) / count) shl 8) or
                        ((sumB + half) / count)
                }
                fillNormalizedRow(row, tw, th, rowPixels, surface, bgFloor, sw, sh, normLum, normSq)
            }
        }

        val radius = (minOf(tw, th) * 0.018f).roundToInt().coerceIn(4, 14)
        val mean = PaperIlluminationEstimator.boxBlur2Pass(normLum, tw, th, radius)
        val meanSq = PaperIlluminationEstimator.boxBlur2Pass(normSq, tw, th, radius)
        val thresholds = IntArray(tw * th)
        for (i in thresholds.indices) {
            val m = mean[i]
            val variance = (meanSq[i] - m * m).coerceAtLeast(0f)
            val std = sqrt(variance)
            val sauvola = (m * (1f - 0.16f * (1f - std / 0.32f))).coerceIn(0.46f, 0.82f)
            val finalT = if (std < 0.035f && m > 0.85f) minOf(sauvola, 0.76f) else sauvola
            thresholds[i] = (finalT * 1024f).roundToInt().coerceIn(0, 1024)
        }
        return ThresholdMap(tw, th, thresholds)
    }

    private fun fillNormalizedRow(
        row: Int,
        tw: Int,
        th: Int,
        rowPixels: IntArray,
        surface: PaperSurface,
        bgFloor: Int,
        sw: Int,
        sh: Int,
        normLum: FloatArray,
        normSq: FloatArray
    ) {
        val sy = ((row + 0.5f) * sh / th - 0.5f).coerceIn(0f, (sh - 1).toFloat())
        val y0 = sy.toInt()
        val y1 = (y0 + 1).coerceAtMost(sh - 1)
        val fy = ((sy - y0) * 256f + 0.5f).toInt().coerceIn(0, 256)
        val r0 = y0 * sw
        val r1 = y1 * sw
        val dstOff = row * tw

        for (col in 0 until tw) {
            val sx = ((col + 0.5f) * sw / tw - 0.5f).coerceIn(0f, (sw - 1).toFloat())
            val x0 = sx.toInt()
            val x1 = (x0 + 1).coerceAtMost(sw - 1)
            val fx = ((sx - x0) * 256f + 0.5f).toInt().coerceIn(0, 256)

            val y = luminanceOf(rowPixels[col])
            val bgY = bilerpInt(surface.bgY, r0 + x0, r0 + x1, r1 + x0, r1 + x1, fx, fy)
            val effBgY = maxOf(bgY, bgFloor)
            val shadowDepth = (surface.globalPaperY - effBgY).coerceAtLeast(0f)
            val k = ((surface.baseBlack * 1.15f * effBgY + shadowDepth * 0.17f)
                .coerceAtMost(effBgY * 0.42f)).roundToInt()
            val span = maxOf(effBgY - k, 36)
            val l = ((y - k).toFloat() / span).coerceIn(0f, 1f)
            normLum[dstOff + col] = l
            normSq[dstOff + col] = l * l
        }
    }

    private fun applyGrayscaleCurve(page: Bitmap, luminance: ByteArray) {
        val curve = grayscaleCurve(luminance) ?: return
        mapRows(page) { _, pixels ->
            for (column in pixels.indices) {
                val gray = curve[luminanceOf(pixels[column])]
                pixels[column] = packGray(gray)
            }
        }
    }

    internal fun grayscaleCurve(luminance: ByteArray): IntArray? {
        val histogram = IntArray(256)
        for (pixel in luminance) histogram[pixel.toInt() and 255]++
        val black = percentile(histogram, luminance.size, 2)
        val white = percentile(histogram, luminance.size, 98)
        val range = white - black
        if (range < MIN_TONE_RANGE) return null

        return IntArray(256) { gray ->
            val stretched = ((gray - black) * 255f / range).coerceIn(0f, 255f)
            (gray + CONTRAST_BLEND * (stretched - gray)).roundToInt()
        }
    }

    internal fun documentGain(paper: Int): Float =
        (PAPER_WHITE / paper.coerceAtLeast(1)).coerceIn(1f, MAX_DOCUMENT_GAIN)

    private fun percentile(histogram: IntArray, count: Int, percent: Int): Int {
        val rank = (count - 1) * percent / 100
        var cumulative = 0
        for (gray in histogram.indices) {
            cumulative += histogram[gray]
            if (cumulative > rank) return gray
        }
        return histogram.lastIndex
    }

    private fun extractSampleY(page: Bitmap): ByteArray {
        val width = page.width
        val height = page.height
        val y = ByteArray(width * height)
        val pixels = IntArray(width)
        for (row in 0 until height) {
            page.getPixels(pixels, 0, width, 0, row, width, 1)
            for (col in pixels.indices) {
                y[row * width + col] = luminanceOf(pixels[col]).toByte()
            }
        }
        return y
    }

    private fun bilerpInt(data: IntArray, i00: Int, i10: Int, i01: Int, i11: Int, fxQ8: Int, fyQ8: Int): Int {
        val invFx = 256 - fxQ8
        val top = data[i00] * invFx + data[i10] * fxQ8
        val bot = data[i01] * invFx + data[i11] * fxQ8
        return (top * (256 - fyQ8) + bot * fyQ8 + 32768) ushr 16
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun luminanceOf(px: Int): Int {
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        return (77 * r + 150 * g + 29 * b + 128) ushr 8
    }

    private fun packGray(gray: Int): Int =
        (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray

    private inline fun mapRows(page: Bitmap, transform: (Int, IntArray) -> Unit) {
        val width = page.width
        val pixels = IntArray(width)
        for (row in 0 until page.height) {
            page.getPixels(pixels, 0, width, 0, row, width, 1)
            transform(row, pixels)
            page.setPixels(pixels, 0, width, 0, row, width, 1)
        }
    }
}
