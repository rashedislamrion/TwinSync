package com.example.twinsync.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class GestureClassifierTest {

    private class TestGestureListener : GestureListener {
        data class TapEvent(val x: Int, val y: Int, val pressMs: Int, val count: Int)
        data class StrokeEvent(val gestureId: Int, val phase: StrokePhase, val pointerCount: Int, val samples: List<StrokeSample>)

        val taps = ArrayList<TapEvent>()
        val strokes = ArrayList<StrokeEvent>()

        override fun onTap(x: Int, y: Int, pressMs: Int, count: Int) {
            taps.add(TapEvent(x, y, pressMs, count))
        }

        override fun onStroke(gestureId: Int, phase: StrokePhase, pointerCount: Int, samples: List<StrokeSample>) {
            strokes.add(StrokeEvent(gestureId, phase, pointerCount, samples))
        }

        fun clear() {
            taps.clear()
            strokes.clear()
        }
    }

    @Test
    fun testSingleTap() {
        val listener = TestGestureListener()
        val classifier = GestureClassifier(listener)

        // Down at t=100ms, Up at t=160ms (duration 60ms < 180ms, dist 10 < slop 600)
        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 10000, 20000, 100L)
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 10005, 20005, 130L)
        classifier.onPointerEvent(PointerEvent.ACTION_UP, 0, 10005, 20005, 160L)

        assertEquals(1, listener.taps.size)
        assertEquals(0, listener.strokes.size)
        val tap = listener.taps[0]
        assertEquals(10005, tap.x)
        assertEquals(20005, tap.y)
        assertEquals(60, tap.pressMs)
        assertEquals(1, tap.count)
        assertEquals(GestureClassifier.State.IDLE, classifier.getState())
    }

    @Test
    fun testDoubleTap() {
        val listener = TestGestureListener()
        val classifier = GestureClassifier(listener)

        // Tap 1: t=100..150ms
        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 15000, 25000, 100L)
        classifier.onPointerEvent(PointerEvent.ACTION_UP, 0, 15000, 25000, 150L)

        assertEquals(1, listener.taps.size)
        assertEquals(1, listener.taps[0].count)

        // Tap 2 at nearly same location within 200ms (< 250ms limit): t=280..330ms
        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 15050, 25050, 280L)
        classifier.onPointerEvent(PointerEvent.ACTION_UP, 0, 15050, 25050, 330L)

        assertEquals(2, listener.taps.size)
        assertEquals(2, listener.taps[1].count)
        assertEquals(GestureClassifier.State.IDLE, classifier.getState())
    }

    @Test
    fun testLongPressTransitionsToStroke() {
        val listener = TestGestureListener()
        val classifier = GestureClassifier(listener)

        // Down at t=1000ms, stationary until t=1400ms (> 350ms)
        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 30000, 40000, 1000L)
        classifier.onTimeTick(1200L)
        assertEquals(0, listener.strokes.size)

        // At t=1360ms (> 350ms from 1000ms)
        classifier.onTimeTick(1360L)
        assertEquals(1, listener.strokes.size)
        val begin = listener.strokes[0]
        assertEquals(StrokePhase.BEGIN, begin.phase)
        assertEquals(1, begin.pointerCount)
        assertEquals(GestureClassifier.State.ACTIVE_STROKE_1P, classifier.getState())

        // Move after long press (e.g. icon drag)
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 32000, 42000, 1400L)
        classifier.onPointerEvent(PointerEvent.ACTION_UP, 0, 32000, 42000, 1450L)

        val end = listener.strokes.last()
        assertEquals(StrokePhase.END, end.phase)
        assertEquals(GestureClassifier.State.IDLE, classifier.getState())
    }

    @Test
    fun testDragMovementBeyondSlop() {
        val listener = TestGestureListener()
        val classifier = GestureClassifier(listener, touchSlopUint16 = 600)

        // Down at t=1000ms
        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 20000, 30000, 1000L)

        // Small move < slop
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 20100, 30100, 1020L)
        assertEquals(0, listener.strokes.size)

        // Large move > slop
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 21000, 31000, 1040L)
        assertEquals(1, listener.strokes.size)
        val begin = listener.strokes[0]
        assertEquals(StrokePhase.BEGIN, begin.phase)
        // Should contain original DOWN sample at dt=0
        assertTrue(begin.samples.any { it.dtMs == 0 && it.pointers[0].x == 20000 })

        // Move batches
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 22000, 32000, 1060L)
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 23000, 33000, 1080L)

        // UP
        classifier.onPointerEvent(PointerEvent.ACTION_UP, 0, 24000, 34000, 1100L)
        val end = listener.strokes.last()
        assertEquals(StrokePhase.END, end.phase)
        assertEquals(24000, end.samples.last().pointers[0].x)
        assertEquals(GestureClassifier.State.IDLE, classifier.getState())
    }

    @Test
    fun testTwoFingerPinch() {
        val listener = TestGestureListener()
        val classifier = GestureClassifier(listener)

        // First finger down at t=1000ms
        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 20000, 30000, 1000L)
        // Second finger down immediately at t=1020ms before classification
        classifier.onPointerEvent(
            PointerEvent.ACTION_POINTER_DOWN,
            1,
            20000,
            30000,
            1020L,
            secondPointer = StrokePointer(40000, 50000)
        )

        assertEquals(1, listener.strokes.size)
        val begin = listener.strokes[0]
        assertEquals(StrokePhase.BEGIN, begin.phase)
        assertEquals(2, begin.pointerCount)
        assertEquals(2, begin.samples[0].pointers.size)
        assertEquals(GestureClassifier.State.ACTIVE_STROKE_2P, classifier.getState())

        // Move 2 fingers
        classifier.onPointerEvent(
            PointerEvent.ACTION_MOVE,
            0,
            19000,
            29000,
            1050L,
            secondPointer = StrokePointer(41000, 51000)
        )

        // Pointer up
        classifier.onPointerEvent(PointerEvent.ACTION_POINTER_UP, 1, 19000, 29000, 1080L)
        val end = listener.strokes.last()
        assertEquals(StrokePhase.END, end.phase)
        assertEquals(2, end.pointerCount)
        assertEquals(GestureClassifier.State.IDLE, classifier.getState())
    }

    @Test
    fun testSecondFingerJoiningRunningStroke() {
        val listener = TestGestureListener()
        val classifier = GestureClassifier(listener, touchSlopUint16 = 500)

        // Start 1-finger drag
        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 10000, 10000, 1000L)
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 12000, 12000, 1040L)
        assertEquals(StrokePhase.BEGIN, listener.strokes[0].phase)
        assertEquals(1, listener.strokes[0].pointerCount)

        // Second finger joins at t=1060ms
        classifier.onPointerEvent(
            PointerEvent.ACTION_POINTER_DOWN,
            1,
            12000,
            12000,
            1060L,
            secondPointer = StrokePointer(30000, 30000)
        )

        // Rule (e): 1-finger stroke ENDs, 2-finger stroke BEGINs
        val end1p = listener.strokes[listener.strokes.size - 2]
        assertEquals(StrokePhase.END, end1p.phase)
        assertEquals(1, end1p.pointerCount)

        val begin2p = listener.strokes.last()
        assertEquals(StrokePhase.BEGIN, begin2p.phase)
        assertEquals(2, begin2p.pointerCount)
        assertEquals(GestureClassifier.State.ACTIVE_STROKE_2P, classifier.getState())
    }

    @Test
    fun testCancelEmitsCancel() {
        val listener = TestGestureListener()
        val classifier = GestureClassifier(listener, touchSlopUint16 = 500)

        classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, 10000, 10000, 1000L)
        classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, 15000, 15000, 1050L)
        classifier.onPointerEvent(PointerEvent.ACTION_CANCEL, 0, 15000, 15000, 1070L)

        val cancel = listener.strokes.last()
        assertEquals(StrokePhase.CANCEL, cancel.phase)
        assertEquals(GestureClassifier.State.IDLE, classifier.getState())
    }

    @Test
    fun test20RandomizedGestureScriptsNeverCrashAndReturnToIdle() {
        val rnd = Random(42)
        val listener = TestGestureListener()

        for (trial in 1..20) {
            listener.clear()
            val classifier = GestureClassifier(listener)
            var t = 1000L

            var x = rnd.nextInt(50000) + 5000
            var y = rnd.nextInt(50000) + 5000
            classifier.onPointerEvent(PointerEvent.ACTION_DOWN, 0, x, y, t)

            val moves = rnd.nextInt(20) + 1
            for (m in 0 until moves) {
                t += rnd.nextInt(30) + 5
                x = (x + rnd.nextInt(1000) - 500).coerceIn(0, 65535)
                y = (y + rnd.nextInt(1000) - 500).coerceIn(0, 65535)
                classifier.onPointerEvent(PointerEvent.ACTION_MOVE, 0, x, y, t)
            }

            t += 20L
            if (rnd.nextBoolean()) {
                classifier.onPointerEvent(PointerEvent.ACTION_UP, 0, x, y, t)
            } else {
                classifier.onPointerEvent(PointerEvent.ACTION_CANCEL, 0, x, y, t)
            }

            assertEquals(
                "Trial $trial did not return to IDLE",
                GestureClassifier.State.IDLE,
                classifier.getState()
            )
        }
    }
}
