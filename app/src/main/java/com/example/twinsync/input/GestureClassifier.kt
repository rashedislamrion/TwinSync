package com.example.twinsync.input

import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot

/**
 * Pure Kotlin gesture classifier converting continuous pointer events into:
 * - TAP (count 1, or count 2 for double tap)
 * - STROKE (BEGIN, MOVE batches, END, CANCEL) for 1 or 2 pointers
 *
 * Fully testable in JVM unit tests via synthetic event streams and onTimeTick().
 */
interface GestureListener {
    fun onTap(x: Int, y: Int, pressMs: Int, count: Int)
    fun onStroke(gestureId: Int, phase: StrokePhase, pointerCount: Int, samples: List<StrokeSample>)
}

class GestureClassifier(
    private val listener: GestureListener,
    private val touchSlopUint16: Int = DEFAULT_TOUCH_SLOP_UINT16
) {
    private val gestureSeq = AtomicInteger(1)

    private var state = State.IDLE

    // Pending tap candidate for double-tap detection
    private var lastTapX = 0
    private var lastTapY = 0
    private var lastTapTimeMs = 0L

    // For active stroke / pending classification
    private var downX = 0
    private var downY = 0
    private var downTimeMs = 0L
    private var gestureStartTimeMs = 0L
    private var currentGestureId = 0

    // Buffered points during PENDING_CLASSIFICATION
    private val pendingSamples = ArrayList<StrokeSample>()

    // Buffered MOVE samples during ACTIVE_STROKE (coalescing)
    private val moveBuffer = ArrayList<StrokeSample>()
    private var lastFlushTimeMs = 0L

    // Latest known positions
    private var lastX0 = 0
    private var lastY0 = 0
    private var lastX1 = 0
    private var lastY1 = 0

    enum class State {
        IDLE,
        PENDING_CLASSIFICATION,
        ACTIVE_STROKE_1P,
        ACTIVE_STROKE_2P
    }

    fun getState(): State = state

    /**
     * Process a pointer event in uint16 coordinates [0..65535].
     */
    fun onPointerEvent(
        action: Int,
        pointerId: Int,
        x: Int,
        y: Int,
        timeMs: Long,
        secondPointer: StrokePointer? = null
    ) {
        val safeX = x.coerceIn(0, 65535)
        val safeY = y.coerceIn(0, 65535)

        // Check if long press timer elapsed before this event
        checkLongPress(timeMs)

        when (action) {
            PointerEvent.ACTION_DOWN -> handleDown(safeX, safeY, timeMs)
            PointerEvent.ACTION_POINTER_DOWN -> handlePointerDown(safeX, safeY, timeMs, secondPointer)
            PointerEvent.ACTION_MOVE -> handleMove(safeX, safeY, timeMs, secondPointer)
            PointerEvent.ACTION_POINTER_UP -> handlePointerUp(timeMs)
            PointerEvent.ACTION_UP -> handleUp(safeX, safeY, timeMs)
            PointerEvent.ACTION_CANCEL -> handleCancel(timeMs)
        }
    }

    /**
     * Time tick hook for long-press trigger when finger is stationary.
     */
    fun onTimeTick(timeMs: Long) {
        checkLongPress(timeMs)
    }

    private fun checkLongPress(timeMs: Long) {
        if (state == State.PENDING_CLASSIFICATION) {
            if (timeMs - downTimeMs >= LONG_PRESS_TIMEOUT_MS) {
                // Trigger Long Press: transition to ACTIVE_STROKE_1P and emit STROKE BEGIN
                state = State.ACTIVE_STROKE_1P
                currentGestureId = nextGestureId()
                gestureStartTimeMs = downTimeMs

                val beginSamples = ArrayList<StrokeSample>(pendingSamples.size + 1)
                beginSamples.add(StrokeSample(0, listOf(StrokePointer(downX, downY))))
                for (s in pendingSamples) {
                    val dt = (s.dtMs).coerceIn(0, 65535)
                    beginSamples.add(StrokeSample(dt, s.pointers))
                }
                pendingSamples.clear()
                moveBuffer.clear()
                lastFlushTimeMs = timeMs

                listener.onStroke(
                    gestureId = currentGestureId,
                    phase = StrokePhase.BEGIN,
                    pointerCount = 1,
                    samples = beginSamples
                )
            }
        }
    }

    private fun handleDown(x: Int, y: Int, timeMs: Long) {
        if (state != State.IDLE) {
            // Force end any stale gesture
            handleCancel(timeMs)
        }
        state = State.PENDING_CLASSIFICATION
        downX = x
        downY = y
        lastX0 = x
        lastY0 = y
        downTimeMs = timeMs
        pendingSamples.clear()
        moveBuffer.clear()
    }

    private fun handlePointerDown(
        x: Int,
        y: Int,
        timeMs: Long,
        secondPointer: StrokePointer?
    ) {
        val p1X = secondPointer?.x ?: x
        val p1Y = secondPointer?.y ?: y
        lastX1 = p1X
        lastY1 = p1Y

        when (state) {
            State.PENDING_CLASSIFICATION -> {
                // Rule (d): Second finger down before first gesture was classified -> 2-pointer STROKE BEGIN immediately
                state = State.ACTIVE_STROKE_2P
                currentGestureId = nextGestureId()
                gestureStartTimeMs = timeMs
                pendingSamples.clear()
                moveBuffer.clear()
                lastFlushTimeMs = timeMs

                val initialSample = StrokeSample(
                    dtMs = 0,
                    pointers = listOf(StrokePointer(downX, downY), StrokePointer(p1X, p1Y))
                )
                listener.onStroke(
                    gestureId = currentGestureId,
                    phase = StrokePhase.BEGIN,
                    pointerCount = 2,
                    samples = listOf(initialSample)
                )
            }

            State.ACTIVE_STROKE_1P -> {
                // Rule (e): Second finger joining already running 1-finger stroke:
                // END 1-finger stroke at last point, then BEGIN 2-pointer stroke from current positions
                flushMoveBuffer(force = true)
                val endSample = StrokeSample(
                    dtMs = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535),
                    pointers = listOf(StrokePointer(lastX0, lastY0))
                )
                listener.onStroke(
                    gestureId = currentGestureId,
                    phase = StrokePhase.END,
                    pointerCount = 1,
                    samples = listOf(endSample)
                )

                // Begin 2-pointer stroke
                state = State.ACTIVE_STROKE_2P
                currentGestureId = nextGestureId()
                gestureStartTimeMs = timeMs
                moveBuffer.clear()
                lastFlushTimeMs = timeMs

                val begin2p = StrokeSample(
                    dtMs = 0,
                    pointers = listOf(StrokePointer(lastX0, lastY0), StrokePointer(p1X, p1Y))
                )
                listener.onStroke(
                    gestureId = currentGestureId,
                    phase = StrokePhase.BEGIN,
                    pointerCount = 2,
                    samples = listOf(begin2p)
                )
            }

            else -> Unit
        }
    }

    private fun handleMove(
        x: Int,
        y: Int,
        timeMs: Long,
        secondPointer: StrokePointer?
    ) {
        lastX0 = x
        lastY0 = y
        if (secondPointer != null) {
            lastX1 = secondPointer.x
            lastY1 = secondPointer.y
        }

        when (state) {
            State.PENDING_CLASSIFICATION -> {
                val dist = hypot((x - downX).toDouble(), (y - downY).toDouble())
                if (dist >= touchSlopUint16) {
                    // Rule (b): movement beyond slop => STROKE BEGIN containing original DOWN and every buffered sample
                    state = State.ACTIVE_STROKE_1P
                    currentGestureId = nextGestureId()
                    gestureStartTimeMs = downTimeMs

                    val beginSamples = ArrayList<StrokeSample>(pendingSamples.size + 2)
                    beginSamples.add(StrokeSample(0, listOf(StrokePointer(downX, downY))))
                    for (s in pendingSamples) {
                        beginSamples.add(s)
                    }
                    val currentDt = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535)
                    beginSamples.add(StrokeSample(currentDt, listOf(StrokePointer(x, y))))

                    pendingSamples.clear()
                    moveBuffer.clear()
                    lastFlushTimeMs = timeMs

                    listener.onStroke(
                        gestureId = currentGestureId,
                        phase = StrokePhase.BEGIN,
                        pointerCount = 1,
                        samples = beginSamples
                    )
                } else {
                    // Still within slop: buffer sample
                    val dt = (timeMs - downTimeMs).toInt().coerceIn(0, 65535)
                    pendingSamples.add(StrokeSample(dt, listOf(StrokePointer(x, y))))
                }
            }

            State.ACTIVE_STROKE_1P -> {
                val dt = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535)
                moveBuffer.add(StrokeSample(dt, listOf(StrokePointer(x, y))))
                if (timeMs - lastFlushTimeMs >= COALESCE_INTERVAL_MS || moveBuffer.size >= InputMessageTypes.MAX_SAMPLES_PER_STROKE) {
                    flushMoveBuffer(force = false)
                    lastFlushTimeMs = timeMs
                }
            }

            State.ACTIVE_STROKE_2P -> {
                val dt = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535)
                val ptrs = listOf(
                    StrokePointer(x, y),
                    StrokePointer(secondPointer?.x ?: lastX1, secondPointer?.y ?: lastY1)
                )
                moveBuffer.add(StrokeSample(dt, ptrs))
                if (timeMs - lastFlushTimeMs >= COALESCE_INTERVAL_MS || moveBuffer.size >= InputMessageTypes.MAX_SAMPLES_PER_STROKE) {
                    flushMoveBuffer(force = false)
                    lastFlushTimeMs = timeMs
                }
            }

            State.IDLE -> Unit
        }
    }

    private fun handlePointerUp(timeMs: Long) {
        if (state == State.ACTIVE_STROKE_2P) {
            // Multi-touch gesture ends when a pointer lifts
            flushMoveBuffer(force = true)
            val dt = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535)
            val endSample = StrokeSample(
                dtMs = dt,
                pointers = listOf(StrokePointer(lastX0, lastY0), StrokePointer(lastX1, lastY1))
            )
            listener.onStroke(
                gestureId = currentGestureId,
                phase = StrokePhase.END,
                pointerCount = 2,
                samples = listOf(endSample)
            )
            state = State.IDLE
        }
    }

    private fun handleUp(x: Int, y: Int, timeMs: Long) {
        when (state) {
            State.PENDING_CLASSIFICATION -> {
                val durationMs = timeMs - downTimeMs
                val dist = hypot((x - downX).toDouble(), (y - downY).toDouble())
                if (durationMs < TAP_MAX_DURATION_MS && dist < touchSlopUint16) {
                    // Rule (a): TAP!
                    val pressMs = durationMs.toInt().coerceIn(20, 120)
                    val tapDist = hypot((x - lastTapX).toDouble(), (y - lastTapY).toDouble())
                    val isDoubleTap = (timeMs - lastTapTimeMs <= DOUBLE_TAP_MAX_INTERVAL_MS) &&
                        (tapDist < touchSlopUint16 * 1.5)

                    if (isDoubleTap) {
                        listener.onTap(x, y, pressMs, count = 2)
                        lastTapX = 0
                        lastTapY = 0
                        lastTapTimeMs = 0L
                    } else {
                        listener.onTap(x, y, pressMs, count = 1)
                        lastTapX = x
                        lastTapY = y
                        lastTapTimeMs = timeMs
                    }
                } else {
                    // Was held or moved, emit short stroke
                    currentGestureId = nextGestureId()
                    gestureStartTimeMs = downTimeMs
                    val samples = listOf(
                        StrokeSample(0, listOf(StrokePointer(downX, downY))),
                        StrokeSample(durationMs.toInt().coerceIn(0, 65535), listOf(StrokePointer(x, y)))
                    )
                    listener.onStroke(currentGestureId, StrokePhase.BEGIN, 1, samples)
                    listener.onStroke(currentGestureId, StrokePhase.END, 1, samples.takeLast(1))
                }
                pendingSamples.clear()
                moveBuffer.clear()
                state = State.IDLE
            }

            State.ACTIVE_STROKE_1P -> {
                flushMoveBuffer(force = true)
                val dt = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535)
                val endSample = StrokeSample(dt, listOf(StrokePointer(x, y)))
                listener.onStroke(
                    gestureId = currentGestureId,
                    phase = StrokePhase.END,
                    pointerCount = 1,
                    samples = listOf(endSample)
                )
                state = State.IDLE
            }

            State.ACTIVE_STROKE_2P -> {
                flushMoveBuffer(force = true)
                val dt = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535)
                val endSample = StrokeSample(
                    dt,
                    listOf(StrokePointer(x, y), StrokePointer(lastX1, lastY1))
                )
                listener.onStroke(
                    gestureId = currentGestureId,
                    phase = StrokePhase.END,
                    pointerCount = 2,
                    samples = listOf(endSample)
                )
                state = State.IDLE
            }

            State.IDLE -> Unit
        }
    }

    private fun handleCancel(timeMs: Long) {
        if (state == State.ACTIVE_STROKE_1P || state == State.ACTIVE_STROKE_2P) {
            val pCount = if (state == State.ACTIVE_STROKE_2P) 2 else 1
            val dt = (timeMs - gestureStartTimeMs).toInt().coerceIn(0, 65535)
            val cancelSample = if (pCount == 2) {
                StrokeSample(dt, listOf(StrokePointer(lastX0, lastY0), StrokePointer(lastX1, lastY1)))
            } else {
                StrokeSample(dt, listOf(StrokePointer(lastX0, lastY0)))
            }
            listener.onStroke(
                gestureId = currentGestureId,
                phase = StrokePhase.CANCEL,
                pointerCount = pCount,
                samples = listOf(cancelSample)
            )
        }
        pendingSamples.clear()
        moveBuffer.clear()
        state = State.IDLE
    }

    private fun flushMoveBuffer(force: Boolean) {
        if (moveBuffer.isEmpty()) return
        val pCount = if (state == State.ACTIVE_STROKE_2P) 2 else 1
        while (moveBuffer.isNotEmpty()) {
            val chunk = moveBuffer.take(InputMessageTypes.MAX_SAMPLES_PER_STROKE)
            for (i in chunk.indices) {
                moveBuffer.removeAt(0)
            }
            listener.onStroke(
                gestureId = currentGestureId,
                phase = StrokePhase.MOVE,
                pointerCount = pCount,
                samples = chunk
            )
        }
    }

    private fun nextGestureId(): Int {
        val next = gestureSeq.getAndIncrement() and 0xFFFF
        return if (next == 0) 1 else next
    }

    companion object {
        const val DEFAULT_TOUCH_SLOP_UINT16 = 600 // ~0.9% of screen
        const val TAP_MAX_DURATION_MS = 180L
        const val DOUBLE_TAP_MAX_INTERVAL_MS = 250L
        const val LONG_PRESS_TIMEOUT_MS = 350L
        const val COALESCE_INTERVAL_MS = 16L // ~60 Hz
    }
}
