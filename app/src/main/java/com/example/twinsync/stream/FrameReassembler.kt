package com.example.twinsync.stream

import java.util.BitSet

/**
 * Completed reassembled H.264 access unit delivered by [FrameReassembler].
 * Note: [data] is an independent copy sized to [length] (or exact slice) ready for decoder input.
 */
data class ReassembledFrame(
    val frameSeq: Int,
    val data: ByteArray,
    val length: Int,
    val isKeyframe: Boolean,
    val isConfigRepeat: Boolean,
    val ptsMicrosLow32: Int
)

data class ReassemblerResult(
    val completedFrame: ReassembledFrame?,
    val needsKeyframe: Boolean,
    val droppedIncompleteFrames: Int
)

data class ReassemblerStatsSnapshot(
    val framesCompleted: Int,
    val framesDropped: Int,
    val packetsReceived: Long,
    val packetsExpected: Long,
    val bytesReceived: Long,
    val lossPercent: Float
)

/**
 * Pure bounded-memory H.264 frame reassembler for UDP video fragments:
 * - Holds at most [MAX_IN_FLIGHT_FRAMES] (3) incomplete frames in fixed preallocated buffers.
 * - Drops older incomplete frames immediately when a newer frame completes.
 * - Detects any missing reference frame (gap in frameSeq or evicted incomplete frame) and sets
 *   [needsKeyframe] = true until a complete keyframe arrives.
 * - Enforces strict bounds on [fragCount], [fragIndex], and frame size ([MAX_FRAME_BYTES]) so
 *   malicious or fuzzed datagrams can never cause OOM or out-of-bounds copies.
 */
class FrameReassembler(
    private val maxInFlightFrames: Int = MAX_IN_FLIGHT_FRAMES,
    private val maxFrameBytes: Int = MAX_FRAME_BYTES,
    private val suppressCorruptInterFrames: Boolean = true,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val nackHoldMs: Long = 0L
) {
    private val maxFrags = maxFrameBytes / StreamDatagram.MAX_PAYLOAD_BYTES

    private class FrameSlot(maxFrameBytes: Int, maxFrags: Int) {
        var inUse: Boolean = false
        var frameSeq: Int = 0
        var fragCount: Int = 0
        var receivedCount: Int = 0
        var flags: Int = 0
        var ptsMicrosLow32: Int = 0
        var lastFragLen: Int = -1
        var chunkSize: Int = StreamDatagram.MAX_PAYLOAD_BYTES
        var firstSeenAtMs: Long = 0L
        var lastProgressAtMs: Long = 0L
        var lastNackSentMs: Long = 0L
        var nackAttempts: Int = 0
        var highestFragSeen: Int = -1
        val receivedMask = BitSet(maxFrags)
        val fragMissingSinceMs = LongArray(maxFrags)
        val fragLastNackMs = LongArray(maxFrags)
        val fragNackAttempts = ByteArray(maxFrags)
        val buffer = ByteArray(maxFrameBytes)

        fun reset() {
            val clearLen = fragCount.coerceIn(0, fragMissingSinceMs.size)
            if (clearLen > 0) {
                java.util.Arrays.fill(fragMissingSinceMs, 0, clearLen, 0L)
                java.util.Arrays.fill(fragLastNackMs, 0, clearLen, 0L)
                java.util.Arrays.fill(fragNackAttempts, 0, clearLen, 0.toByte())
            }
            inUse = false
            frameSeq = 0
            fragCount = 0
            receivedCount = 0
            flags = 0
            ptsMicrosLow32 = 0
            lastFragLen = -1
            chunkSize = StreamDatagram.MAX_PAYLOAD_BYTES
            firstSeenAtMs = 0L
            lastProgressAtMs = 0L
            lastNackSentMs = 0L
            nackAttempts = 0
            highestFragSeen = -1
            receivedMask.clear()
        }
    }

    private val slots = Array(maxInFlightFrames) { FrameSlot(maxFrameBytes, maxFrags) }

    private var hasCompletedAny = false
    private var lastCompletedSeq = 0
    private var completedAheadMask = 0L
    private var waitingForKeyframe = false

    // Rolling stats since last consumeStats() — accounted strictly at frame retire/evict/gap time
    private var intervalFramesCompleted = 0
    private var intervalFramesDropped = 0
    private var intervalPacketsReceived = 0L
    private var intervalPacketsExpected = 0L
    private var intervalBytesReceived = 0L
    private var lastAvgFragsPerFrame = 4

    // Track expected packets per frameSeq we've seen in this interval
    private var highestSeenSeq = 0
    private var hasSeenAny = false

    @Synchronized
    fun reset() {
        for (slot in slots) slot.reset()
        hasCompletedAny = false
        lastCompletedSeq = 0
        completedAheadMask = 0L
        waitingForKeyframe = false
        hasSeenAny = false
        highestSeenSeq = 0
        lastAvgFragsPerFrame = 4
        resetIntervalCounters()
    }

    fun activeSlotCount(): Int {
        var count = 0
        for (slot in slots) if (slot.inUse) count++
        return count
    }

    fun isWaitingForKeyframe(): Boolean = waitingForKeyframe

    @Synchronized
    fun onFragment(
        frameSeq: Int,
        fragIndex: Int,
        fragCount: Int,
        flags: Int,
        ptsMicrosLow32: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLen: Int
    ): ReassemblerResult {
        // Strict bounds validation (fuzz-proof)
        if (fragCount <= 0 || fragCount > maxFrags) {
            return ReassemblerResult(null, waitingForKeyframe, 0)
        }
        if (fragIndex < 0 || fragIndex >= fragCount) {
            return ReassemblerResult(null, waitingForKeyframe, 0)
        }
        if (payloadLen < 0 || payloadLen > StreamDatagram.MAX_PAYLOAD_BYTES) {
            return ReassemblerResult(null, waitingForKeyframe, 0)
        }
        if (payloadOffset < 0 || payloadOffset + payloadLen > payload.size) {
            return ReassemblerResult(null, waitingForKeyframe, 0)
        }
        // Non-last fragments in a multi-fragment frame must carry the standard chunk size
        if (fragCount > 1 && fragIndex < fragCount - 1 && payloadLen == 0) {
            return ReassemblerResult(null, waitingForKeyframe, 0)
        }

        var droppedNow = 0
        val nowMs = clockMs()
        var slot = findSlot(frameSeq)

        // Ignore stale fragments only if we don't already have an active in-flight slot for this frameSeq
        if (slot == null && hasCompletedAny && (seqDiff(frameSeq, lastCompletedSeq) <= 0 || isAheadCompleted(frameSeq))) {
            return ReassemblerResult(null, waitingForKeyframe, 0)
        }

        if (!hasSeenAny || seqDiff(frameSeq, highestSeenSeq) > 0) {
            highestSeenSeq = frameSeq
            hasSeenAny = true
        }

        // While recovering from a dropped reference, reserve all reassembly slots & NACK budget
        // strictly for IDR Keyframes rather than wasting slots on un-decodable inter-frames.
        if (waitingForKeyframe && suppressCorruptInterFrames && (flags and StreamDatagram.FLAG_KEYFRAME) == 0) {
            return ReassemblerResult(null, true, 0)
        }

        if (slot == null) {
            slot = findFreeSlot()
            if (slot == null) {
                // Evict oldest incomplete slot, preferring non-keyframes over a fresh keyframe awaiting NACK
                val victim = findEvictableSlot(nowMs)!!
                if (seqDiff(frameSeq, victim.frameSeq) < 0) {
                    return ReassemblerResult(null, waitingForKeyframe, 0)
                }
                intervalPacketsExpected += victim.fragCount.toLong()
                intervalPacketsReceived += victim.receivedCount.toLong()
                intervalFramesDropped++
                droppedNow++
                waitingForKeyframe = true
                victim.reset()
                slot = victim
            }
            slot.inUse = true
            slot.frameSeq = frameSeq
            slot.fragCount = fragCount
            slot.flags = flags
            slot.ptsMicrosLow32 = ptsMicrosLow32
            slot.firstSeenAtMs = nowMs
            slot.lastProgressAtMs = nowMs
            slot.lastNackSentMs = 0L
            slot.nackAttempts = 0
            slot.highestFragSeen = -1
            slot.chunkSize = if (fragCount > 1 && fragIndex < fragCount - 1) {
                payloadLen
            } else {
                StreamDatagram.MAX_PAYLOAD_BYTES
            }
        } else {
            // Mismatched fragCount on same frameSeq -> reject malformed fragment
            if (slot.fragCount != fragCount) {
                return ReassemblerResult(null, waitingForKeyframe, droppedNow)
            }
            if (fragCount > 1 && fragIndex < fragCount - 1) {
                if (slot.receivedCount == 0 || slot.chunkSize == StreamDatagram.MAX_PAYLOAD_BYTES) {
                    slot.chunkSize = payloadLen
                } else if (payloadLen != slot.chunkSize) {
                    return ReassemblerResult(null, waitingForKeyframe, droppedNow)
                }
            }
            // Merge flags (keyframe/config bits)
            slot.flags = slot.flags or (flags and (StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_CONFIG_REPEAT))
        }

        if (slot.receivedMask.get(fragIndex)) {
            // Duplicate fragment within same frame
            return ReassemblerResult(null, waitingForKeyframe, droppedNow)
        }

        val destOffset = fragIndex * slot.chunkSize
        if (destOffset < 0 || destOffset + payloadLen > maxFrameBytes) {
            return ReassemblerResult(null, waitingForKeyframe, droppedNow)
        }

        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOffset, slot.buffer, destOffset, payloadLen)
        }
        slot.receivedMask.set(fragIndex)
        slot.receivedCount++
        slot.lastProgressAtMs = nowMs
        slot.fragMissingSinceMs[fragIndex] = 0L
        for (fi in 0 until fragIndex) {
            if (!slot.receivedMask.get(fi) && slot.fragMissingSinceMs[fi] == 0L) {
                slot.fragMissingSinceMs[fi] = nowMs
            }
        }
        if (fragIndex > slot.highestFragSeen) {
            slot.highestFragSeen = fragIndex
        }
        intervalBytesReceived += payloadLen

        if (fragIndex == fragCount - 1) {
            slot.lastFragLen = payloadLen
        }

        if (slot.receivedCount < slot.fragCount) {
            return ReassemblerResult(null, waitingForKeyframe, droppedNow)
        }

        // Frame complete!
        val totalLen = if (slot.fragCount == 1) {
            slot.lastFragLen.coerceAtLeast(0)
        } else {
            (slot.fragCount - 1) * slot.chunkSize + slot.lastFragLen.coerceAtLeast(0)
        }
        if (totalLen < 0 || totalLen > maxFrameBytes) {
            intervalPacketsExpected += slot.fragCount.toLong()
            intervalPacketsReceived += slot.receivedCount.toLong()
            slot.reset()
            return ReassemblerResult(null, waitingForKeyframe, droppedNow)
        }

        val isKeyframe = (slot.flags and StreamDatagram.FLAG_KEYFRAME) != 0
        val isConfigRepeat = (slot.flags and StreamDatagram.FLAG_CONFIG_REPEAT) != 0
        val completedFrags = slot.fragCount
        if (!isKeyframe) {
            lastAvgFragsPerFrame = completedFrags.coerceIn(1, 12)
        }
        val outData = slot.buffer.copyOf(totalLen)
        val completed = ReassembledFrame(
            frameSeq = slot.frameSeq,
            data = outData,
            length = totalLen,
            isKeyframe = isKeyframe,
            isConfigRepeat = isConfigRepeat,
            ptsMicrosLow32 = slot.ptsMicrosLow32
        )
        val completedSeq = slot.frameSeq
        slot.reset()
        intervalPacketsExpected += completedFrags.toLong()
        intervalPacketsReceived += completedFrags.toLong()

        // In legacy test mode (nackHoldMs == 0L) or when a fresh IDR Keyframe completes, immediately
        // evict older incomplete slots; in NACK recovery mode keep up to maxInFlightFrames slots alive
        // so single/few lost packets can recover over 15..120ms without stalling waitingForKeyframe.
        var hasProtectedOlderSlot = false
        var droppedFromSlotsNow = 0
        for (other in slots) {
            if (!other.inUse || seqDiff(other.frameSeq, completedSeq) >= 0) continue
            val otherProgressAgeMs = (nowMs - other.lastProgressAtMs).coerceAtLeast(0L)
            val otherTotalAgeMs = (nowMs - other.firstSeenAtMs).coerceAtLeast(0L)
            val otherIsKeyframe = (other.flags and StreamDatagram.FLAG_KEYFRAME) != 0
            val holdLimit = if (otherIsKeyframe) maxOf(nackHoldMs, 600L) else nackHoldMs
            if (nackHoldMs > 0L && !isKeyframe && otherProgressAgeMs < holdLimit && otherTotalAgeMs < 900L) {
                hasProtectedOlderSlot = true
                continue
            }
            intervalPacketsExpected += other.fragCount.toLong()
            intervalPacketsReceived += other.receivedCount.toLong()
            other.reset()
            intervalFramesDropped++
            droppedNow++
            droppedFromSlotsNow++
        }

        val seqGap = if (hasCompletedAny && !hasProtectedOlderSlot) {
            countMissingBefore(completedSeq)
        } else {
            0
        }
        val hadDroppedReference = seqGap > 0 || droppedNow > 0
        if (!isKeyframe && seqGap > droppedFromSlotsNow) {
            val unseenFrames = seqGap - droppedFromSlotsNow
            intervalFramesDropped += unseenFrames
            intervalPacketsExpected += unseenFrames.toLong() * lastAvgFragsPerFrame.coerceAtLeast(1)
        }

        if (isKeyframe || !hasCompletedAny) {
            hasCompletedAny = true
            lastCompletedSeq = completedSeq
            completedAheadMask = 0L
        } else if (!hasProtectedOlderSlot) {
            advanceCompletedTo(completedSeq)
        } else {
            markCompletedAhead(completedSeq)
        }
        intervalFramesCompleted++

        if (isKeyframe) {
            waitingForKeyframe = false
        } else if (hadDroppedReference) {
            waitingForKeyframe = true
        }

        val deliverable = if (suppressCorruptInterFrames && waitingForKeyframe) {
            null
        } else {
            completed
        }

        return ReassemblerResult(
            completedFrame = deliverable,
            needsKeyframe = waitingForKeyframe,
            droppedIncompleteFrames = droppedNow
        )
    }

    /**
     * Scans in-flight incomplete frames for missing fragments ready for UDP NACK retransmission.
     * Waits [reorderGraceMs] (15ms) before requesting NACK and ignores frames older than [maxAgeMs] (120ms).
     */
    @Synchronized
    fun hasIncompleteKeyframe(nowMs: Long, maxAgeMs: Long = 600L): Boolean {
        for (slot in slots) {
            if (!slot.inUse) continue
            if ((slot.flags and StreamDatagram.FLAG_KEYFRAME) == 0) continue
            if (slot.receivedCount >= slot.fragCount) continue
            if ((nowMs - slot.firstSeenAtMs) <= maxAgeMs) return true
        }
        return false
    }

    @Synchronized
    fun collectNackCandidates(
        nowMs: Long,
        reorderGraceMs: Long = 15L,
        maxAgeMs: Long = 400L,
        cooldownMs: Long = 55L,
        maxEntries: Int = 24,
        outSeqs: IntArray,
        outFrags: IntArray
    ): Int {
        var count = 0
        val cap = minOf(maxEntries, outSeqs.size, outFrags.size)
        for (slot in slots) {
            if (!slot.inUse || slot.receivedCount >= slot.fragCount) continue
            val isKf = (slot.flags and StreamDatagram.FLAG_KEYFRAME) != 0
            val totalAgeMs = nowMs - slot.firstSeenAtMs
            val maxSlotSpanMs = if (isKf) 1_600L else 450L
            if (totalAgeMs > maxSlotSpanMs) continue
            val newerFrameArrived = hasSeenAny && seqDiff(highestSeenSeq, slot.frameSeq) > 0
            val higherFragSeen = slot.highestFragSeen >= 1
            if (!newerFrameArrived && !higherFragSeen) continue

            val maxAttempts = if (isKf) 5 else 3
            val upper = if (newerFrameArrived) slot.fragCount else slot.highestFragSeen + 1
            for (fi in 0 until minOf(upper, slot.fragCount)) {
                if (slot.receivedMask.get(fi)) continue
                var missingSince = slot.fragMissingSinceMs[fi]
                if (missingSince == 0L) {
                    missingSince = slot.lastProgressAtMs.takeIf { it > 0L } ?: nowMs
                    slot.fragMissingSinceMs[fi] = missingSince
                }
                val gapAgeMs = nowMs - missingSince
                if (gapAgeMs < reorderGraceMs || gapAgeMs > maxAgeMs) continue
                val attempts = slot.fragNackAttempts[fi].toInt() and 0xFF
                if (attempts >= maxAttempts || (nowMs - slot.fragLastNackMs[fi]) < cooldownMs) continue
                outSeqs[count] = slot.frameSeq
                outFrags[count] = fi
                count++
                slot.fragLastNackMs[fi] = nowMs
                slot.fragNackAttempts[fi] = (attempts + 1).toByte()
                slot.lastNackSentMs = nowMs
                if (count >= cap) break
            }
            if (count >= cap) break
        }
        return count
    }

    @Synchronized
    fun consumeStats(): ReassemblerStatsSnapshot {
        val expected = intervalPacketsExpected.coerceAtLeast(intervalPacketsReceived)
        val lossPct = if (expected > 0L) {
            ((expected - intervalPacketsReceived).coerceAtLeast(0L).toFloat() * 100f) / expected.toFloat()
        } else if (intervalFramesDropped > 0 && intervalFramesCompleted == 0) {
            100f
        } else {
            0f
        }
        val snapshot = ReassemblerStatsSnapshot(
            framesCompleted = intervalFramesCompleted,
            framesDropped = intervalFramesDropped,
            packetsReceived = intervalPacketsReceived,
            packetsExpected = expected,
            bytesReceived = intervalBytesReceived,
            lossPercent = lossPct.coerceIn(0f, 100f)
        )
        resetIntervalCounters()
        return snapshot
    }

    private fun resetIntervalCounters() {
        intervalFramesCompleted = 0
        intervalFramesDropped = 0
        intervalPacketsReceived = 0L
        intervalPacketsExpected = 0L
        intervalBytesReceived = 0L
    }

    private fun findSlot(frameSeq: Int): FrameSlot? {
        for (slot in slots) {
            if (slot.inUse && slot.frameSeq == frameSeq) return slot
        }
        return null
    }

    private fun findFreeSlot(): FrameSlot? {
        for (slot in slots) {
            if (!slot.inUse) return slot
        }
        return null
    }

    private fun findEvictableSlot(nowMs: Long): FrameSlot? {
        var oldestNonProtected: FrameSlot? = null
        var oldestAny: FrameSlot? = null
        for (slot in slots) {
            if (!slot.inUse) continue
            if (oldestAny == null || seqDiff(slot.frameSeq, oldestAny.frameSeq) < 0) {
                oldestAny = slot
            }
            val isFreshKf = (slot.flags and StreamDatagram.FLAG_KEYFRAME) != 0 &&
                (nowMs - slot.firstSeenAtMs) < 180L
            if (!isFreshKf && (oldestNonProtected == null || seqDiff(slot.frameSeq, oldestNonProtected.frameSeq) < 0)) {
                oldestNonProtected = slot
            }
        }
        return oldestNonProtected ?: oldestAny
    }

    private fun isAheadCompleted(frameSeq: Int): Boolean {
        val offset = seqDiff(frameSeq, lastCompletedSeq) - 1
        return offset in 0..61 && (completedAheadMask and (1L shl offset)) != 0L
    }

    private fun markCompletedAhead(frameSeq: Int) {
        val offset = seqDiff(frameSeq, lastCompletedSeq) - 1
        if (offset in 0..61) {
            completedAheadMask = completedAheadMask or (1L shl offset)
        }
    }

    private fun countMissingBefore(frameSeq: Int): Int {
        val gap = seqDiff(frameSeq, lastCompletedSeq) - 1
        if (gap <= 0) return 0
        var missing = 0
        for (k in 0 until minOf(gap, 62)) {
            if ((completedAheadMask and (1L shl k)) == 0L) {
                missing++
            }
        }
        if (gap > 62) {
            missing += gap - 62
        }
        return missing
    }

    private fun advanceCompletedTo(frameSeq: Int) {
        val diff = seqDiff(frameSeq, lastCompletedSeq)
        if (diff > 0) {
            completedAheadMask = if (diff >= 63) 0L else (completedAheadMask ushr diff)
            lastCompletedSeq = frameSeq
            while ((completedAheadMask and 1L) != 0L) {
                lastCompletedSeq++
                completedAheadMask = completedAheadMask ushr 1
            }
        }
    }

    companion object {
        const val MAX_IN_FLIGHT_FRAMES = 3
        const val MAX_FRAME_BYTES = 384 * 1024 // 384 KB upper bound (supports 250 KB+ IDR frames safely)

        private fun seqDiff(a: Int, b: Int): Int = a - b
    }
}

/**
 * Rate-limits outgoing KEYFRAME_REQUEST control messages with exponential backoff
 * (400 -> 800 -> 1600 -> 3200 ms) so packet bursts cannot flood the host,
 * resetting cleanly to 400 ms once an IDR keyframe arrives.
 */
class KeyframeRequestLimiter(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val maxIntervalMs: Long = DEFAULT_MAX_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var lastSentMs: Long = Long.MIN_VALUE
    private var currentIntervalMs: Long = minIntervalMs

    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clockMs()
        if (lastSentMs == Long.MIN_VALUE) {
            lastSentMs = now
            currentIntervalMs = minIntervalMs
            return true
        }
        if (now - lastSentMs >= currentIntervalMs) {
            lastSentMs = now
            currentIntervalMs = minOf(currentIntervalMs * 2L, maxIntervalMs)
            return true
        }
        return false
    }

    @Synchronized
    fun onKeyframeReceived() {
        currentIntervalMs = minIntervalMs
        lastSentMs = Long.MIN_VALUE
    }

    @Synchronized
    fun reset() {
        currentIntervalMs = minIntervalMs
        lastSentMs = Long.MIN_VALUE
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS = 400L
        const val DEFAULT_MAX_INTERVAL_MS = 3_200L
    }
}
