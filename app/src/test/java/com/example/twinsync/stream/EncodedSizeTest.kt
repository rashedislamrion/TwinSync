package com.example.twinsync.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

class EncodedSizeTest {

    @Test
    fun allStandardPortraitAndLandscapeResolutionsPreserveAspectWithinPoint8Percent() {
        val resolutions = listOf(
            1080 to 2340,
            1440 to 3120,
            720 to 1600,
            720 to 1612,
            1080 to 1920,
            800 to 1280,
            // Landscape versions
            2340 to 1080,
            3120 to 1440,
            1600 to 720,
            1612 to 720,
            1920 to 1080,
            1280 to 800
        )
        val presets = listOf(StreamPreset.LITE, StreamPreset.ECO, StreamPreset.SHARP, StreamPreset.AUTO)

        for ((w, h) in resolutions) {
            val targetAr = w.toDouble() / h.toDouble()
            for (preset in presets) {
                val dim = EncodedSize.compute(w, h, preset.maxLongEdge)
                assertEquals("Width must be multiple of 16 for ${w}x${h}@${preset}", 0, dim.width % 16)
                assertEquals("Height must be multiple of 16 for ${w}x${h}@${preset}", 0, dim.height % 16)
                assertTrue(
                    "Long edge ${max(dim.width, dim.height)} exceeds ${preset.maxLongEdge} for ${w}x${h}",
                    max(dim.width, dim.height) <= preset.maxLongEdge
                )
                assertTrue("Must not upscale width for ${w}x${h}", dim.width <= w)
                assertTrue("Must not upscale height for ${w}x${h}", dim.height <= h)

                val actualAr = dim.width.toDouble() / dim.height.toDouble()
                val relErr = abs(actualAr - targetAr) / targetAr
                assertTrue(
                    "Aspect error ${"%.4f".format(relErr)} > 0.008 for ${w}x${h}@${preset} -> ${dim.width}x${dim.height}",
                    relErr <= EncodedSize.MAX_RELATIVE_ASPECT_ERROR
                )
                assertEquals(relErr, dim.relativeAspectError, 1e-9)
            }
        }
    }

    @Test
    fun respectsCodecBoundsAndSizeSupportCallback() {
        val dim = EncodedSize.compute(
            hostW = 1440,
            hostH = 3120,
            maxLongEdge = 1600,
            maxCodecWidth = 640,
            maxCodecHeight = 1280,
            isSizeSupported = { w, h -> w <= 560 && h <= 1200 }
        )
        assertTrue(dim.width <= 560)
        assertTrue(dim.height <= 1200)
        assertEquals(0, dim.width % 16)
        assertEquals(0, dim.height % 16)
        assertTrue(dim.relativeAspectError <= EncodedSize.MAX_RELATIVE_ASPECT_ERROR)
    }

    @Test
    fun fallsBackToAlign2OnlyWhenCodecExplicitlyReportsAlign2AndRejectsAlign16() {
        // Construct a synthetic codec that rejects all multiples of 16
        val dim = EncodedSize.compute(
            hostW = 1080,
            hostH = 2340,
            maxLongEdge = 1024,
            widthAlign = 2,
            heightAlign = 2,
            isSizeSupported = { w, h -> (w % 16 != 0) && (h % 16 != 0) }
        )
        assertEquals(0, dim.width % 2)
        assertEquals(0, dim.height % 2)
        assertTrue(dim.relativeAspectError <= EncodedSize.MAX_RELATIVE_ASPECT_ERROR)
    }
}
