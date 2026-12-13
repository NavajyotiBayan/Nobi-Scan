package com.nobi.scan.cv

import org.junit.Assert.assertEquals
import org.junit.Test

class TextSharpnessTest {
    @Test fun flatPaperAndSmallVariationsArePreserved() {
        assertEquals(248, TextSharpness.sharpenPixel(248, 248, 248, 248, 248, 50))
        assertEquals(246, TextSharpness.sharpenPixel(246, 247, 248, 247, 247, 50))
    }

    @Test fun softTextEdgesGainContrast() {
        assertEquals(227, TextSharpness.sharpenPixel(224, 248, 168, 224, 224, 50))
        assertEquals(69, TextSharpness.sharpenPixel(72, 128, 48, 72, 72, 50))
    }

    @Test fun sharpeningDoesNotOvershootFineStrokesOrPaper() {
        assertEquals(200, TextSharpness.sharpenPixel(200, 248, 248, 248, 248, 50))
        assertEquals(248, TextSharpness.sharpenPixel(248, 40, 248, 248, 248, 50))
        assertEquals(238, TextSharpness.sharpenPixel(228, 40, 248, 228, 228, 50))
    }

    @Test fun applyPixelsSharpensSoftEdgeWithoutHaloOrNoiseAmplification() {
        val w = 120
        val h = 100
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val base = when {
                x < 48 -> 248 + ((x + y) % 3) - 1 // subtle +-1 paper variation
                x == 48 -> 210
                x == 49 -> 150
                x == 50 -> 85
                x < 56 -> 30
                else -> 248
            }
            (0xFF shl 24) or (base shl 16) or (base shl 8) or base
        }

        val beforePaper = pixels[20 * w + 20] and 0xFF
        val beforeLightEdge = pixels[50 * w + 48] and 0xFF
        val beforeDarkEdge = pixels[50 * w + 50] and 0xFF

        TextSharpness.applyPixels(pixels, w, h, strengthPercent = 55)

        val afterPaper = pixels[20 * w + 20] and 0xFF
        val afterBorder = pixels[50 * w + 47] and 0xFF
        val afterLightEdge = pixels[50 * w + 48] and 0xFF
        val afterDarkEdge = pixels[50 * w + 50] and 0xFF
        val afterCore = pixels[50 * w + 53] and 0xFF

        org.junit.Assert.assertEquals(beforePaper, afterPaper)
        org.junit.Assert.assertTrue("Paper next to edge should not overshoot", afterBorder <= 249)
        org.junit.Assert.assertTrue("Light edge should brighten ($afterLightEdge > $beforeLightEdge)", afterLightEdge > beforeLightEdge)
        org.junit.Assert.assertTrue("Dark edge should darken ($afterDarkEdge < $beforeDarkEdge)", afterDarkEdge < beforeDarkEdge)
        org.junit.Assert.assertTrue("Core ink should stay dark", afterCore <= 30)
    }

    @Test fun applyPixelsPreservesColoredInkHue() {
        val w = 80
        val h = 80
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            when {
                x < 35 -> rgb(250, 250, 250)
                x == 35 -> rgb(140, 160, 220)
                x < 42 -> rgb(35, 75, 195)
                else -> rgb(250, 250, 250)
            }
        }

        TextSharpness.applyPixels(pixels, w, h, strengthPercent = 60)

        val strokePx = pixels[40 * w + 38]
        val r = (strokePx ushr 16) and 0xFF
        val g = (strokePx ushr 8) and 0xFF
        val b = strokePx and 0xFF
        org.junit.Assert.assertTrue("Blue stroke must stay blue (r=$r g=$g b=$b)", b - r >= 120 && b > g)
    }

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}
