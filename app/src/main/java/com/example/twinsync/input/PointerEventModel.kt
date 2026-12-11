package com.example.twinsync.input

import android.view.MotionEvent

/**
 * Plain-data representation of touch pointer events.
 * Decouples gesture classification from Android's android.view.MotionEvent
 * so all gesture and stroke logic is 100% unit-testable in pure JVM tests.
 */
data class PointerSample(val x: Float, val y: Float)

data class PointerEvent(
    val action: Int,
    val pointerId: Int, // 0 or 1
    val x: Float,
    val y: Float,
    val timeMs: Long,
    val secondPointer: PointerSample? = null
) {
    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_MOVE = 1
        const val ACTION_UP = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 4
        const val ACTION_POINTER_UP = 5
    }
}

object MotionEventAdapter {

    /**
     * Converts an Android MotionEvent into a list of PointerEvents,
     * unrolling historical samples for high-fidelity stroke capture.
     * Only pointer indices 0 and 1 are tracked; a 3rd finger is ignored.
     */
    fun fromMotionEvent(event: MotionEvent): List<PointerEvent> {
        val actionMasked = event.actionMasked
        val result = ArrayList<PointerEvent>(event.historySize + 1)

        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pid = event.getPointerId(0)
                if (pid in 0..1) {
                    result.add(
                        PointerEvent(
                            action = PointerEvent.ACTION_DOWN,
                            pointerId = pid,
                            x = event.x,
                            y = event.y,
                            timeMs = event.eventTime
                        )
                    )
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val actionIndex = event.actionIndex
                val pid = event.getPointerId(actionIndex)
                if (pid in 0..1) {
                    val otherIndex = if (actionIndex == 0) 1 else 0
                    val secondPtr = if (event.pointerCount > 1 && otherIndex < event.pointerCount) {
                        PointerSample(event.getX(otherIndex), event.getY(otherIndex))
                    } else null

                    result.add(
                        PointerEvent(
                            action = PointerEvent.ACTION_POINTER_DOWN,
                            pointerId = pid,
                            x = event.getX(actionIndex),
                            y = event.getY(actionIndex),
                            timeMs = event.eventTime,
                            secondPointer = secondPtr
                        )
                    )
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount.coerceAtMost(2)
                // First process historical samples if any
                for (h in 0 until event.historySize) {
                    val histTime = event.getHistoricalEventTime(h)
                    val p0Id = event.getPointerId(0)
                    if (p0Id in 0..1) {
                        val p0X = event.getHistoricalX(0, h)
                        val p0Y = event.getHistoricalY(0, h)
                        val p1 = if (count > 1) {
                            PointerSample(event.getHistoricalX(1, h), event.getHistoricalY(1, h))
                        } else null
                        result.add(
                            PointerEvent(
                                action = PointerEvent.ACTION_MOVE,
                                pointerId = p0Id,
                                x = p0X,
                                y = p0Y,
                                timeMs = histTime,
                                secondPointer = p1
                            )
                        )
                    }
                }
                // Process current sample
                val p0Id = event.getPointerId(0)
                if (p0Id in 0..1) {
                    val p1 = if (count > 1) {
                        PointerSample(event.getX(1), event.getY(1))
                    } else null
                    result.add(
                        PointerEvent(
                            action = PointerEvent.ACTION_MOVE,
                            pointerId = p0Id,
                            x = event.getX(0),
                            y = event.getY(0),
                            timeMs = event.eventTime,
                            secondPointer = p1
                        )
                    )
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val actionIndex = event.actionIndex
                val pid = event.getPointerId(actionIndex)
                if (pid in 0..1) {
                    result.add(
                        PointerEvent(
                            action = PointerEvent.ACTION_POINTER_UP,
                            pointerId = pid,
                            x = event.getX(actionIndex),
                            y = event.getY(actionIndex),
                            timeMs = event.eventTime
                        )
                    )
                }
            }

            MotionEvent.ACTION_UP -> {
                val pid = event.getPointerId(0)
                if (pid in 0..1) {
                    result.add(
                        PointerEvent(
                            action = PointerEvent.ACTION_UP,
                            pointerId = pid,
                            x = event.x,
                            y = event.y,
                            timeMs = event.eventTime
                        )
                    )
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                result.add(
                    PointerEvent(
                        action = PointerEvent.ACTION_CANCEL,
                        pointerId = 0,
                        x = event.x,
                        y = event.y,
                        timeMs = event.eventTime
                    )
                )
            }
        }
        return result
    }
}
