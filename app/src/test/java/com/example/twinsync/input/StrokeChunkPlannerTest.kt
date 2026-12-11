package com.example.twinsync.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StrokeChunkPlannerTest {

    @Test
    fun testChunkContinuityAndDurationBounds() {
        val planner = StrokeChunkPlanner(chunkDurationMs = 40L)
        val hostW = 1080
        val hostH = 2340

        // Create a stroke from (10000, 10000) to (50000, 50000) over 200 ms (5 samples)
        val samples = (0..200 step 20).map { dt ->
            val ratio = dt.toFloat() / 200f
            val x = (10000 + ratio * 40000).toInt()
            val y = (10000 + ratio * 40000).toInt()
            StrokeSample(dt, listOf(StrokePointer(x, y)))
        }

        var t = 1000L
        planner.startStroke(t, 1, samples.take(3), hostW, hostH)
        planner.addSamples(t + 40, samples.drop(3), hostW, hostH)
        planner.endStroke(t + 200, emptyList(), hostW, hostH)

        var prevEnd: PlannedPoint? = null
        var chunkCount = 0

        while (true) {
            val chunk = planner.nextChunk(t) ?: break
            chunkCount++
            assertTrue("Duration ${chunk.durationMs} must be > 0", chunk.durationMs > 0)
            assertTrue("Duration ${chunk.durationMs} must be <= 250", chunk.durationMs <= 250)

            val startPoint = chunk.stroke0.points.first()
            if (prevEnd != null) {
                // Exact continuity check
                assertEquals("Chunk X continuity broken", prevEnd.x, startPoint.x, 0.001f)
                assertEquals("Chunk Y continuity broken", prevEnd.y, startPoint.y, 0.001f)
            }
            prevEnd = chunk.stroke0.points.last()

            if (!chunk.willContinue) {
                break
            }
            t += chunk.durationMs
        }

        assertTrue("Should have produced multiple chunks", chunkCount >= 3)
        assertFalse("Planner should be inactive after completion", planner.isActive())
    }

    @Test
    fun testStarvationHoldAndTimeout() {
        val planner = StrokeChunkPlanner(
            chunkDurationMs = 40L,
            starvationTimeoutMs = 1500L
        )
        val hostW = 1080
        val hostH = 2340

        var t = 1000L
        val initial = listOf(
            StrokeSample(0, listOf(StrokePointer(10000, 10000))),
            StrokeSample(40, listOf(StrokePointer(11000, 11000)))
        )
        planner.startStroke(t, 1, initial, hostW, hostH)

        // Drain first chunk
        val c1 = planner.nextChunk(t)
        assertNotNull(c1)
        assertTrue(c1!!.willContinue)

        // Now simulate starvation: no new samples arrive
        t += 100L
        val holdChunk = planner.nextChunk(t)
        assertNotNull(holdChunk)
        assertTrue("Hold chunk must continue", holdChunk!!.willContinue)
        // Check that points are held flat (stationary)
        assertEquals(holdChunk.stroke0.points.first().x, holdChunk.stroke0.points.last().x, 0.001f)

        // Advance beyond 1500 ms starvation timeout without samples
        t += 1600L
        val abortChunk = planner.nextChunk(t)
        assertNotNull(abortChunk)
        assertFalse("Must abort (willContinue = false) on starvation timeout", abortChunk!!.willContinue)
        assertFalse("Planner must be inactive", planner.isActive())
    }

    @Test
    fun testMaxStrokeDuration30Seconds() {
        val planner = StrokeChunkPlanner(
            chunkDurationMs = 40L,
            maxStrokeDurationMs = 30_000L
        )
        val hostW = 1080
        val hostH = 2340

        var t = 1000L
        planner.startStroke(t, 1, listOf(StrokeSample(0, listOf(StrokePointer(10000, 10000)))), hostW, hostH)

        // Continuously feed samples for 31 seconds
        var aborted = false
        for (i in 1..800) {
            t += 40L
            planner.addSamples(t, listOf(StrokeSample(i * 40, listOf(StrokePointer(10000 + i * 10, 10000)))), hostW, hostH)
            val chunk = planner.nextChunk(t)
            if (chunk != null && !chunk.willContinue) {
                aborted = true
                break
            }
        }

        assertTrue("Stroke must be forcefully aborted before 31 seconds", aborted)
        assertFalse("Planner must be inactive", planner.isActive())
    }

    @Test
    fun testFlingVelocityPreservationWithin10Percent() {
        val planner = StrokeChunkPlanner(chunkDurationMs = 40L)
        val hostW = 1080
        val hostH = 2340

        // Swipe 1000 px in 100 ms => nominal velocity = 10,000 px/s
        val samples = listOf(
            StrokeSample(0, listOf(StrokePointer(10000, CoordinateMapper.hostPixelToUint16(200f, hostH)))),
            StrokeSample(25, listOf(StrokePointer(10000, CoordinateMapper.hostPixelToUint16(450f, hostH)))),
            StrokeSample(50, listOf(StrokePointer(10000, CoordinateMapper.hostPixelToUint16(700f, hostH)))),
            StrokeSample(75, listOf(StrokePointer(10000, CoordinateMapper.hostPixelToUint16(950f, hostH)))),
            StrokeSample(100, listOf(StrokePointer(10000, CoordinateMapper.hostPixelToUint16(1200f, hostH))))
        )

        var t = 1000L
        planner.startStroke(t, 1, samples, hostW, hostH)
        planner.endStroke(t + 100, emptyList(), hostW, hostH)

        var totalDist = 0f
        var totalTimeMs = 0L

        while (true) {
            val chunk = planner.nextChunk(t) ?: break
            val pts = chunk.stroke0.points
            val dist = abs(pts.last().y - pts.first().y)
            totalDist += dist
            totalTimeMs += chunk.durationMs
            t += chunk.durationMs
            if (!chunk.willContinue) break
        }

        val nominalDist = 1000f // 1200 - 200
        val nominalVelocity = nominalDist / 0.100f // 10,000 px/s
        val measuredVelocity = (totalDist / (totalTimeMs.toFloat() / 1000f))

        val error = abs(measuredVelocity - nominalVelocity) / nominalVelocity
        assertTrue(
            "Fling velocity error $error > 10% (measured $measuredVelocity vs nominal $nominalVelocity)",
            error <= 0.10f
        )
    }

    @Test
    fun testTwoPointerChunking() {
        val planner = StrokeChunkPlanner(chunkDurationMs = 40L)
        val hostW = 1080
        val hostH = 2340

        val initial = listOf(
            StrokeSample(
                0,
                listOf(StrokePointer(10000, 10000), StrokePointer(50000, 50000))
            ),
            StrokeSample(
                40,
                listOf(StrokePointer(11000, 11000), StrokePointer(49000, 49000))
            )
        )

        planner.startStroke(1000L, 2, initial, hostW, hostH)
        planner.endStroke(1040L, emptyList(), hostW, hostH)

        val chunk = planner.nextChunk(1000L)
        assertNotNull(chunk)
        assertNotNull("Must include second pointer stroke", chunk!!.stroke1)
        assertTrue(chunk.stroke0.points.size >= 2)
        assertTrue(chunk.stroke1!!.points.size >= 2)
    }
}
