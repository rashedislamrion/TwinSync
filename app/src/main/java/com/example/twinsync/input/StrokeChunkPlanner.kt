package com.example.twinsync.input

import kotlin.math.max

data class PlannedPoint(val x: Float, val y: Float)

data class PlannedStroke(
    val points: List<PlannedPoint>,
    val durationMs: Long,
    val willContinue: Boolean
)

data class PlannedChunk(
    val stroke0: PlannedStroke,
    val stroke1: PlannedStroke? = null,
    val durationMs: Long = stroke0.durationMs,
    val willContinue: Boolean = stroke0.willContinue
)

/**
 * Pure Kotlin chunk generator for live AccessibilityService gesture injection.
 * Slices continuous touch streams into ~40 ms chunks, preserving path continuity,
 * timing / fling velocity, handling starvation holds (up to 1.5 s), and stuck-finger safety (1.5 s / 30 s).
 */
class StrokeChunkPlanner(
    private val chunkDurationMs: Long = DEFAULT_CHUNK_MS,
    private val starvationTimeoutMs: Long = DEFAULT_STARVATION_TIMEOUT_MS,
    private val maxStrokeDurationMs: Long = DEFAULT_MAX_STROKE_DURATION_MS
) {
    private class TimedSample(
        val dtMs: Long,
        val p0: PlannedPoint,
        val p1: PlannedPoint? = null
    )

    private var active = false
    private var isFirstChunk = true
    private var pointerCount = 1

    private var strokeStartTimeMs = 0L
    private var lastSampleTimeMs = 0L
    private var totalPlannedDurationMs = 0L

    private var lastP0 = PlannedPoint(0f, 0f)
    private var lastP1: PlannedPoint? = null

    private val queue = ArrayList<TimedSample>()
    private var endRequested = false

    fun isActive(): Boolean = active

    /**
     * Start a new stroke with initial sample(s).
     */
    fun startStroke(
        currentTimeMs: Long,
        pointerCount: Int,
        initialSamples: List<StrokeSample>,
        hostWidth: Int,
        hostHeight: Int
    ) {
        active = true
        isFirstChunk = true
        endRequested = false
        this.pointerCount = pointerCount.coerceIn(1, 2)
        strokeStartTimeMs = currentTimeMs
        lastSampleTimeMs = currentTimeMs
        totalPlannedDurationMs = 0L
        queue.clear()

        addSamples(currentTimeMs, initialSamples, hostWidth, hostHeight)
        if (queue.isNotEmpty()) {
            lastP0 = queue.first().p0
            lastP1 = queue.first().p1
        }
    }

    /**
     * Add samples received from network.
     */
    fun addSamples(
        currentTimeMs: Long,
        samples: List<StrokeSample>,
        hostWidth: Int,
        hostHeight: Int
    ) {
        if (!active) return
        lastSampleTimeMs = currentTimeMs

        for (s in samples) {
            val p0Wire = s.pointers.getOrNull(0) ?: StrokePointer(0, 0)
            val p0 = PlannedPoint(
                CoordinateMapper.uint16ToHostPixel(p0Wire.x, hostWidth),
                CoordinateMapper.uint16ToHostPixel(p0Wire.y, hostHeight)
            )
            val p1 = if (pointerCount > 1 && s.pointers.size > 1) {
                val p1Wire = s.pointers[1]
                PlannedPoint(
                    CoordinateMapper.uint16ToHostPixel(p1Wire.x, hostWidth),
                    CoordinateMapper.uint16ToHostPixel(p1Wire.y, hostHeight)
                )
            } else null

            queue.add(TimedSample(s.dtMs.toLong(), p0, p1))
        }
    }

    /**
     * Mark the stroke as ended by controller.
     */
    fun endStroke(
        currentTimeMs: Long,
        finalSamples: List<StrokeSample>,
        hostWidth: Int,
        hostHeight: Int
    ) {
        if (!active) return
        addSamples(currentTimeMs, finalSamples, hostWidth, hostHeight)
        endRequested = true
    }

    /**
     * Force abort immediately (link dropped, stream stopped, stuck finger safety, rotation).
     * Returns the aborting chunk (willContinue = false).
     */
    fun forceAbort(): PlannedChunk? {
        if (!active) return null
        active = false
        val s0 = PlannedStroke(listOf(lastP0, lastP0), 1L, willContinue = false)
        val s1 = if (pointerCount > 1 && lastP1 != null) {
            PlannedStroke(listOf(lastP1!!, lastP1!!), 1L, willContinue = false)
        } else null
        queue.clear()
        return PlannedChunk(s0, s1, durationMs = 1L, willContinue = false)
    }

    /**
     * Generates the next chunk to dispatch via AccessibilityService.
     * Returns null if no chunk is ready.
     */
    fun nextChunk(currentTimeMs: Long): PlannedChunk? {
        if (!active) return null

        // 1. Stuck-finger check: max total stroke duration (30s)
        if (totalPlannedDurationMs >= maxStrokeDurationMs) {
            return forceAbort()
        }

        // 2. Starvation check: no samples for > starvationTimeoutMs (1.5s)
        if (!endRequested && (currentTimeMs - lastSampleTimeMs > starvationTimeoutMs)) {
            return forceAbort()
        }

        // 3. If end requested and queue is empty, emit final completion chunk
        if (endRequested && queue.isEmpty()) {
            active = false
            val s0 = PlannedStroke(listOf(lastP0, lastP0), 10L, willContinue = false)
            val s1 = if (pointerCount > 1 && lastP1 != null) {
                PlannedStroke(listOf(lastP1!!, lastP1!!), 10L, willContinue = false)
            } else null
            return PlannedChunk(s0, s1, durationMs = 10L, willContinue = false)
        }

        // 4. If queue is empty but still active, emit starvation hold chunk
        if (queue.isEmpty()) {
            val holdDuration = chunkDurationMs.coerceIn(1L, 250L)
            totalPlannedDurationMs += holdDuration
            val s0 = PlannedStroke(listOf(lastP0, lastP0), holdDuration, willContinue = true)
            val s1 = if (pointerCount > 1 && lastP1 != null) {
                PlannedStroke(listOf(lastP1!!, lastP1!!), holdDuration, willContinue = true)
            } else null
            return PlannedChunk(s0, s1, durationMs = holdDuration, willContinue = true)
        }

        // 5. Build chunk from queue
        val targetEndDt = totalPlannedDurationMs + chunkDurationMs
        val pts0 = ArrayList<PlannedPoint>()
        val pts1 = if (pointerCount > 1) ArrayList<PlannedPoint>() else null

        // Continuity: first point of new chunk MUST match previous chunk end point
        pts0.add(lastP0)
        lastP1?.let { pts1?.add(it) }

        var lastSampleDt = totalPlannedDurationMs
        while (queue.isNotEmpty() && (queue.first().dtMs <= targetEndDt || (endRequested && queue.size == 1))) {
            val sample = queue.removeAt(0)
            pts0.add(sample.p0)
            lastP0 = sample.p0
            if (pts1 != null && sample.p1 != null) {
                pts1.add(sample.p1)
                lastP1 = sample.p1
            }
            lastSampleDt = sample.dtMs
        }

        // Ensure at least 2 points in each path
        if (pts0.size < 2) {
            if (queue.isNotEmpty()) {
                val next = queue.first()
                pts0.add(next.p0)
                lastP0 = next.p0
                if (pts1 != null && next.p1 != null) {
                    pts1.add(next.p1)
                    lastP1 = next.p1
                }
                lastSampleDt = next.dtMs
            } else {
                pts0.add(lastP0)
                lastP1?.let { pts1?.add(it) }
            }
        }

        val rawDuration = max(1L, lastSampleDt - totalPlannedDurationMs)
        val chunkDuration = if (endRequested && queue.isEmpty()) {
            rawDuration.coerceIn(1L, 250L)
        } else {
            rawDuration.coerceIn(10L, 250L)
        }
        totalPlannedDurationMs += chunkDuration

        val willContinue = !(endRequested && queue.isEmpty())
        if (!willContinue) {
            active = false
        }

        val s0 = PlannedStroke(pts0, chunkDuration, willContinue)
        val s1 = if (pts1 != null && pts1.size >= 2) {
            PlannedStroke(pts1, chunkDuration, willContinue)
        } else null

        isFirstChunk = false
        return PlannedChunk(s0, s1, durationMs = chunkDuration, willContinue = willContinue)
    }

    companion object {
        const val DEFAULT_CHUNK_MS = 40L
        const val DEFAULT_STARVATION_TIMEOUT_MS = 1500L
        const val DEFAULT_MAX_STROKE_DURATION_MS = 30_000L
    }
}
