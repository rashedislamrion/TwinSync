package com.example.twinsync.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CoordinateMapperTest {

    @Test
    fun testOutsideRectRejection() {
        val rect = RectBounds(left = 100f, top = 200f, right = 900f, bottom = 1800f)

        // Points in letterbox/pillarbox bars
        assertNull(CoordinateMapper.mapToNormalized(50f, 500f, rect))
        assertNull(CoordinateMapper.mapToNormalized(950f, 500f, rect))
        assertNull(CoordinateMapper.mapToNormalized(500f, 150f, rect))
        assertNull(CoordinateMapper.mapToNormalized(500f, 1850f, rect))
        assertFalse(CoordinateMapper.isInside(50f, 500f, rect))

        // Inside points
        assertNotNull(CoordinateMapper.mapToNormalized(100f, 200f, rect))
        assertNotNull(CoordinateMapper.mapToNormalized(500f, 1000f, rect))
        assertNotNull(CoordinateMapper.mapToNormalized(900f, 1800f, rect))
        assertTrue(CoordinateMapper.isInside(500f, 1000f, rect))
    }

    @Test
    fun testDragEdgeClamping() {
        val rect = RectBounds(left = 100f, top = 200f, right = 900f, bottom = 1800f)

        val (nx1, ny1) = CoordinateMapper.clampToNormalized(50f, 100f, rect)
        assertEquals(0f, nx1, 0.0001f)
        assertEquals(0f, ny1, 0.0001f)

        val (nx2, ny2) = CoordinateMapper.clampToNormalized(1000f, 2000f, rect)
        assertEquals(1f, nx2, 0.0001f)
        assertEquals(1f, ny2, 0.0001f)

        val (nx3, ny3) = CoordinateMapper.clampToNormalized(500f, 1000f, rect)
        assertEquals(0.5f, nx3, 0.0001f)
        assertEquals(0.5f, ny3, 0.0001f)
    }

    @Test
    fun testRoundTripAccuracyAcrossResolutions() {
        val resolutions = listOf(
            1080 to 2340,
            720 to 1600,
            2340 to 1080,
            1600 to 720,
            1440 to 3120
        )

        for ((w, h) in resolutions) {
            // Test 100 sample pixels across the screen
            for (px in 0..w step maxOf(1, w / 50)) {
                val u = CoordinateMapper.hostPixelToUint16(px.toFloat(), w)
                val roundTrip = CoordinateMapper.uint16ToHostPixel(u, w)
                val error = abs(px.toFloat() - roundTrip)
                assertTrue(
                    "Resolution ${w}x${h} X error $error > 1.0 px for px=$px",
                    error <= 1.0f
                )
            }
            for (py in 0..h step maxOf(1, h / 50)) {
                val u = CoordinateMapper.hostPixelToUint16(py.toFloat(), h)
                val roundTrip = CoordinateMapper.uint16ToHostPixel(u, h)
                val error = abs(py.toFloat() - roundTrip)
                assertTrue(
                    "Resolution ${w}x${h} Y error $error > 1.0 px for py=$py",
                    error <= 1.0f
                )
            }

            // Test extreme boundary values
            assertEquals(0, CoordinateMapper.hostPixelToUint16(0f, w))
            assertEquals(65535, CoordinateMapper.hostPixelToUint16(w.toFloat(), w))
            assertEquals(0f, CoordinateMapper.uint16ToHostPixel(0, w), 0.001f)
            assertEquals(w.toFloat(), CoordinateMapper.uint16ToHostPixel(65535, w), 0.1f)
        }
    }
}
