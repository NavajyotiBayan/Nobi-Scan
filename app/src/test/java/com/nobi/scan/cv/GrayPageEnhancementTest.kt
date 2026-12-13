package com.nobi.scan.cv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrayPageEnhancementTest {
    @Test fun grayscaleKeepsNearlyUniformPaper() {
        val paper = ByteArray(200) { (235 + it % 4).toByte() }
        assertNull(GrayPageEnhancement.grayscaleCurve(paper))
    }

    @Test fun grayscaleAddsContrastWithoutClippingLightMarks() {
        val luminance = ByteArray(200) { index ->
            (if (index < 100) 64 else 224).toByte()
        }
        val curve = checkNotNull(GrayPageEnhancement.grayscaleCurve(luminance))
        assertTrue(curve[64] in 1..63)
        assertTrue(curve[224] in 225..254)
        assertTrue(curve[212] < curve[224])
    }

    @Test fun documentGainBrightensShadowedPaperWithoutDarkeningWhitePaper() {
        assertEquals(3.5f, GrayPageEnhancement.documentGain(0), .001f)
        assertEquals(255f, 160 * GrayPageEnhancement.documentGain(160), .001f)
        assertEquals(255f, 95 * GrayPageEnhancement.documentGain(95), .001f)
        assertEquals(1f, GrayPageEnhancement.documentGain(255), .001f)
    }
}
