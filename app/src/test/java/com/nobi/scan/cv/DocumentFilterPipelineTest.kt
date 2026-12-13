package com.nobi.scan.cv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DocumentFilterPipelineTest {

    @Test fun harshDiagonalShadowEvensPaperAndPreservesShadowInk() {
        val w = 320
        val h = 400
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            // Steep diagonal shadow separating bright 232 paper from dark 92 shadow paper.
            val inShadow = x + y * 0.45f > 220f
            val paperR = if (inShadow) 92 else 232
            val paperG = if (inShadow) 95 else 228
            val paperB = if (inShadow) 106 else 220

            val isLitText = (x in 50..110) && (y in 80..280) && ((y % 18) in 0..3)
            val isShadowText = (x in 210..275) && (y in 120..320) && ((y % 18) in 0..3)
            when {
                isLitText -> rgb(28, 26, 25)
                isShadowText -> rgb(44, 45, 50) // ambient-lifted ink inside shadow
                else -> rgb(paperR, paperG, paperB)
            }
        }

        val doc = runPipeline(base, w, h, DocumentFilter.DOCUMENT)
        val litPaper = doc[40 * w + 40]
        val shadowPaper = doc[350 * w + 280]
        val litInk = doc[91 * w + 80]
        val shadowInk = doc[127 * w + 240]

        assertTrue("Lit paper should be clean white (${luma(litPaper)})", luma(litPaper) >= 248)
        assertTrue("Shadow paper should be clean white (${luma(shadowPaper)})", luma(shadowPaper) >= 248)
        assertTrue("Paper brightness gap must be tiny", abs(luma(litPaper) - luma(shadowPaper)) <= 2)
        assertTrue("Lit ink must stay dark (${luma(litInk)})", luma(litInk) <= 35)
        assertTrue("Shadow ink must stay dark (${luma(shadowInk)})", luma(shadowInk) <= 55)

        val gray = runPipeline(base, w, h, DocumentFilter.GRAYSCALE)
        val grayLit = luma(gray[40 * w + 40])
        val grayShadow = luma(gray[350 * w + 280])
        val grayShadowInk = luma(gray[127 * w + 240])
        assertTrue("Grayscale paper should brighten shadow (${grayShadow})", grayShadow >= 235)
        assertTrue("Grayscale shadow diff <= 8 (diff=${abs(grayLit - grayShadow)})", abs(grayLit - grayShadow) <= 8)
        assertTrue("Grayscale shadow ink stays readable", grayShadow - grayShadowInk >= 150)

        val bw = runPipeline(base, w, h, DocumentFilter.BLACK_AND_WHITE)
        assertEquals(255, luma(bw[40 * w + 40]))
        assertEquals(255, luma(bw[350 * w + 280]))
        assertTrue("B&W shadow ink must be crisp black (${luma(bw[127 * w + 240])})", luma(bw[127 * w + 240]) <= 15)
    }

    @Test fun warmCastWhiteBalancePreservesBluePenRedStampAndYellowHighlighter() {
        val w = 320
        val h = 400
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                x in 40..120 && y in 60..75 -> rgb(38, 34, 28) // black printed text
                x in 40..140 && y in 130..140 -> rgb(38, 72, 155) // blue ballpoint pen
                x in 180..250 && y in 180..220 -> rgb(190, 48, 42) // red rubber stamp
                x in 50..180 && y in 270..286 -> rgb(235, 225, 85) // yellow highlighter
                else -> rgb(225, 192, 138) // warm yellow indoor lighting on white paper
            }
        }

        for (filter in listOf(DocumentFilter.DOCUMENT, DocumentFilter.VIVID)) {
            val out = runPipeline(base, w, h, filter)
            val paper = out[20 * w + 20]
            assertTrue("${filter.name} paper must be neutral white (r=${red(paper)} g=${green(paper)} b=${blue(paper)})",
                red(paper) >= 248 && green(paper) >= 248 && blue(paper) >= 248 && abs(red(paper) - blue(paper)) <= 3)

            val blackText = out[67 * w + 80]
            assertTrue("${filter.name} black text must stay dark & neutral (luma=${luma(blackText)})",
                luma(blackText) <= 45 && abs(red(blackText) - blue(blackText)) <= 10)

            val bluePen = out[135 * w + 90]
            assertTrue("${filter.name} blue pen must preserve blue chroma (r=${red(bluePen)} b=${blue(bluePen)})",
                blue(bluePen) - red(bluePen) >= 65)

            val redStamp = out[200 * w + 215]
            assertTrue("${filter.name} red stamp must preserve red chroma (r=${red(redStamp)} g=${green(redStamp)})",
                red(redStamp) - green(redStamp) >= 70)

            val highlighter = out[278 * w + 115]
            assertTrue("${filter.name} yellow highlighter must not be erased to white (r=${red(highlighter)} g=${green(highlighter)} b=${blue(highlighter)})",
                red(highlighter) + green(highlighter) - 2 * blue(highlighter) >= 90)
        }
    }

    @Test fun largeDarkPhotoAvoidsOuterHaloAndInteriorBlowout() {
        val w = 360
        val h = 440
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                x in 130..230 && y in 160..260 -> {
                    if (x < 180) rgb(40, 45, 55) else rgb(105, 110, 120)
                }
                else -> rgb(235, 235, 235)
            }
        }

        val doc = runPipeline(base, w, h, DocumentFilter.DOCUMENT)
        val outerBorder = doc[158 * w + 180]
        val darkHalf = doc[210 * w + 150]
        val midHalf = doc[210 * w + 205]

        assertTrue("Paper right outside photo should stay bright white (${luma(outerBorder)})", luma(outerBorder) >= 245)
        assertTrue("Dark photo interior must not blow out to white (${luma(darkHalf)})", luma(darkHalf) <= 115)
        assertTrue("Photo tonal contrast must remain intact (${luma(midHalf) - luma(darkHalf)})", luma(midHalf) - luma(darkHalf) >= 40)
    }

    @Test fun faintGraySwatchesAndThinOnePixelStrokeArePreserved() {
        val w = 320
        val h = 320
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                x in 40..120 && y in 50..54 -> rgb(28, 28, 28) // dark text
                x in 60..110 && y in 140..180 -> rgb(178, 178, 178) // faint gray swatch
                y == 240 && x in 40..220 -> rgb(45, 45, 45) // 1px thin horizontal line / matra
                else -> rgb(235, 235, 235)
            }
        }

        for (filter in listOf(DocumentFilter.DOCUMENT, DocumentFilter.GRAYSCALE)) {
            val out = runPipeline(base, w, h, filter)
            val swatch = luma(out[160 * w + 85])
            val thinLine = luma(out[240 * w + 120])
            assertTrue("${filter.name} faint gray swatch must remain visible ($swatch)", swatch <= 215)
            assertTrue("${filter.name} 1px thin stroke must remain dark ($thinLine)", thinLine <= 75)
        }
    }

    @Test fun bleedThroughAndPaperNoiseAreSuppressedWithoutHurtingText() {
        val w = 320
        val h = 320
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val noise = ((x * 37 + y * 17) % 13) - 6
            when {
                x in 50..180 && y in 80..92 -> rgb(32, 32, 32)
                x in 50..180 && y in 160..175 -> rgb(208, 208, 208) // reverse-side bleed-through
                else -> {
                    val v = (234 + noise).coerceIn(0, 255)
                    rgb(v, v, v)
                }
            }
        }

        val doc = runPipeline(base, w, h, DocumentFilter.DOCUMENT)
        assertTrue("Noisy paper cleans to >=250", luma(doc[240 * w + 240]) >= 250)
        assertTrue("Bleed-through suppresses to >=236 (${luma(doc[167 * w + 110])})", luma(doc[167 * w + 110]) >= 236)
        assertTrue("Front-side text stays crisp dark (${luma(doc[86 * w + 110])})", luma(doc[86 * w + 110]) <= 35)

        val bw = runPipeline(base, w, h, DocumentFilter.BLACK_AND_WHITE)
        assertEquals(255, luma(bw[240 * w + 240]))
        assertEquals(255, luma(bw[167 * w + 110]))
        assertTrue("Front-side text in B&W stays black", luma(bw[86 * w + 110]) <= 15)
    }

    @Test fun blackAndWhiteKeepsBoldBannersSolidAndFaintReceiptsCrisp() {
        val w = 320
        val h = 320
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                x in 80..150 && y in 60..130 -> rgb(25, 25, 25) // large solid dark banner
                x in 60..220 && y in 200..204 -> rgb(115, 115, 115) // faded thermal receipt ink
                else -> rgb(212, 212, 212) // off-white receipt paper
            }
        }

        val bw = runPipeline(base, w, h, DocumentFilter.BLACK_AND_WHITE)
        assertEquals(255, luma(bw[20 * w + 20]))
        assertTrue("Center of solid banner must not turn hollow (${luma(bw[95 * w + 115])})", luma(bw[95 * w + 115]) <= 10)
        assertTrue("Faded receipt ink must turn crisp dark (${luma(bw[202 * w + 140])})", luma(bw[202 * w + 140]) <= 35)
    }

    @Test fun originalFilterLeavesPixelsUntouched() {
        val w = 64
        val h = 64
        val base = IntArray(w * h) { idx -> rgb((idx * 3) and 0xFF, (idx * 7) and 0xFF, (idx * 11) and 0xFF) }
        val out = runPipeline(base, w, h, DocumentFilter.ORIGINAL)
        assertArrayEquals(base, out)
    }

    @Test fun bookCurlGradientFlattensWithoutBandingWhileKeepingColoredInk() {
        val w = 320
        val h = 320
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            // Smooth continuous shading across x from 110 (left spine) to 238 (right edge)
            val t = x.toFloat() / (w - 1)
            val paper = (110 + 128 * t).toInt()
            when {
                y in 100..108 && x in 30..140 -> rgb(28, 30, 32)
                y in 160..168 && x in 30..140 -> rgb(32, 62, 138)
                else -> rgb(paper, (paper * 0.98f).toInt(), (paper * 0.95f).toInt())
            }
        }

        val doc = runPipeline(base, w, h, DocumentFilter.DOCUMENT)
        assertTrue("Left spine paper turns clean white (${luma(doc[40 * w + 20])})", luma(doc[40 * w + 20]) >= 248)
        assertTrue("Right margin paper turns clean white (${luma(doc[40 * w + 290])})", luma(doc[40 * w + 290]) >= 248)
        val blueOnSpine = doc[164 * w + 50]
        assertTrue("Blue text near spine keeps blue hue", blue(blueOnSpine) - red(blueOnSpine) >= 55)
    }

    @Test fun allDarkSceneDoesNotBlowOutNoiseToWhite() {
        val w = 160
        val h = 160
        val base = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val v = 38 + ((x * 5 + y * 3) % 7)
            rgb(v, v + 2, v + 8)
        }

        val doc = runPipeline(base, w, h, DocumentFilter.DOCUMENT)
        val sample = luma(doc[80 * w + 80])
        assertTrue("Solid dark image should not blow out to white ($sample)", sample <= 120)
    }

    private fun runPipeline(source: IntArray, width: Int, height: Int, filter: DocumentFilter): IntArray {
        val buffer = source.copyOf()
        GrayPageEnhancement.enhancePixels(buffer, width, height, filter)
        val strength = when (filter) {
            DocumentFilter.DOCUMENT -> 55
            DocumentFilter.VIVID -> 70
            DocumentFilter.GRAYSCALE -> 40
            DocumentFilter.BLACK_AND_WHITE -> 30
            DocumentFilter.ORIGINAL -> 0
        }
        if (strength > 0) {
            TextSharpness.applyPixels(buffer, width, height, strength)
        }
        return buffer
    }

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun red(px: Int): Int = (px ushr 16) and 0xFF
    private fun green(px: Int): Int = (px ushr 8) and 0xFF
    private fun blue(px: Int): Int = px and 0xFF
    private fun luma(px: Int): Int = (77 * red(px) + 150 * green(px) + 29 * blue(px) + 128) shr 8
}
