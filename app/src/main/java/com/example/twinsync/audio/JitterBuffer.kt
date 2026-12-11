package com.example.twinsync.audio

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Pure Kotlin adaptive audio jitter buffer:
 * - Target delay: 60 ms (3 frames of 20 ms)
 * - Adaptive delay bounds: 40 ms .. 200 ms based on exponential moving average jitter
 * - Late packet dropping (arrival PTS < playout target)
 * - Overflow catch-up (drops oldest packets if buffered delay > 200 ms)
 * - Underrun tracking with click-free fade-to-silence generation
 */
data class AudioPacket(
    val audioSeq: Int,
    val ptsMicros: Long,
    val data: ByteArray,
    val arrivalTimeMs: Long
) : Comparable<AudioPacket> {
    override fun compareTo(other: AudioPacket): Int {
        // Handle sequence number wrap-around safely
        val diff = (audioSeq - other.audioSeq)
        return when {
            diff < -1_000_000 -> 1
            diff > 1_000_000 -> -1
            else -> diff.compareTo(0)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioPacket) return false
        return audioSeq == other.audioSeq &&
            ptsMicros == other.ptsMicros &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = audioSeq
        result = 31 * result + ptsMicros.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

class JitterBuffer(
    val initialTargetDelayMs: Long = DEFAULT_TARGET_DELAY_MS,
    val minDelayMs: Long = MIN_DELAY_MS,
    val maxDelayMs: Long = MAX_DELAY_MS,
    val frameDurationMs: Long = DEFAULT_FRAME_DURATION_MS
) {
    private val queue = PriorityQueue<AudioPacket>()

    private var targetDelayMs = initialTargetDelayMs
    private var smoothedJitterMs = 0.0

    private var playoutBaseArrivalMs = -1L
    private var playoutBasePtsMs = -1L
    private var lastReceivedArrivalMs = -1L
    private var lastReceivedPtsMs = -1L
    private var consecutiveLateDrops = 0

    var underruns: Int = 0
        private set
    var lateDropped: Int = 0
        private set
    var overflowDropped: Int = 0
        private set
    var totalPlayed: Int = 0
        private set

    @Synchronized
    fun size(): Int = queue.size

    @Synchronized
    fun getTargetDelayMs(): Long = targetDelayMs

    @Synchronized
    fun getBufferedDurationMs(): Long = queue.size * frameDurationMs

    /**
     * Inserts an incoming audio packet.
     * Computes inter-arrival jitter, drops late packets, and catches up on overflow.
     */
    @Synchronized
    fun push(
        audioSeq: Int,
        ptsMicros: Long,
        data: ByteArray,
        arrivalTimeMs: Long
    ): Boolean {
        val ptsMs = ptsMicros / 1000L

        // Initialize or resync playout clock anchor on first packet or long silence/mute gap (> 500 ms)
        val arrivalDelta = if (lastReceivedArrivalMs >= 0L) (arrivalTimeMs - lastReceivedArrivalMs).coerceAtLeast(0L) else 0L
        if (playoutBaseArrivalMs < 0L || (arrivalDelta > 500L && queue.isEmpty())) {
            resetAnchorAndEnqueueLocked(audioSeq, ptsMicros, ptsMs, data, arrivalTimeMs)
            return true
        }

        val ptsDelta = (ptsMs - lastReceivedPtsMs).coerceAtLeast(0L)
        val jitterSample = abs(arrivalDelta - ptsDelta).toDouble()
        smoothedJitterMs = 0.875 * smoothedJitterMs + 0.125 * jitterSample
        targetDelayMs = (minDelayMs + (smoothedJitterMs * 2.0).roundToLong()).coerceIn(minDelayMs, maxDelayMs)

        lastReceivedArrivalMs = arrivalTimeMs
        lastReceivedPtsMs = ptsMs

        // Check if packet is late (playout time has already passed)
        val scheduledPlayTimeMs = playoutBaseArrivalMs + targetDelayMs + (ptsMs - playoutBasePtsMs)
        if (arrivalTimeMs > scheduledPlayTimeMs + (frameDurationMs / 2)) {
            lateDropped++
            consecutiveLateDrops++
            // If sustained clock skew pushes all packets late for >5 consecutive frames, rebase playout anchor
            if (consecutiveLateDrops >= CONSECUTIVE_LATE_RESYNC_THRESHOLD) {
                resetAnchorAndEnqueueLocked(audioSeq, ptsMicros, ptsMs, data, arrivalTimeMs)
                return true
            }
            return false
        }

        consecutiveLateDrops = 0
        queue.add(AudioPacket(audioSeq, ptsMicros, data.copyOf(), arrivalTimeMs))

        // Check overflow catch-up: if buffer duration > maxDelayMs, drop oldest
        val maxPackets = (maxDelayMs / frameDurationMs).toInt()
        while (queue.size > maxPackets) {
            queue.poll()
            overflowDropped++
        }

        return true
    }

    private fun resetAnchorAndEnqueueLocked(
        audioSeq: Int,
        ptsMicros: Long,
        ptsMs: Long,
        data: ByteArray,
        arrivalTimeMs: Long
    ) {
        queue.clear()
        playoutBaseArrivalMs = arrivalTimeMs
        playoutBasePtsMs = ptsMs
        lastReceivedArrivalMs = arrivalTimeMs
        lastReceivedPtsMs = ptsMs
        smoothedJitterMs = 0.0
        targetDelayMs = initialTargetDelayMs
        consecutiveLateDrops = 0
        queue.add(AudioPacket(audioSeq, ptsMicros, data.copyOf(), arrivalTimeMs))
    }

    @Synchronized
    fun hasReady(currentTimeMs: Long): Boolean {
        if (playoutBaseArrivalMs < 0L || queue.isEmpty()) return false
        val next = queue.peek() ?: return false
        val nextPtsMs = next.ptsMicros / 1000L
        val scheduledPlayTimeMs = playoutBaseArrivalMs + targetDelayMs + (nextPtsMs - playoutBasePtsMs)
        return currentTimeMs >= scheduledPlayTimeMs - (frameDurationMs / 4)
    }

    /**
     * Polls the next packet ready for playout at [currentTimeMs].
     * Returns null on starvation (underrun).
     */
    @Synchronized
    fun poll(currentTimeMs: Long): AudioPacket? {
        if (playoutBaseArrivalMs < 0L) {
            return null // Not started yet
        }

        if (queue.isEmpty()) {
            underruns++
            return null
        }

        val next = queue.peek() ?: return null
        val nextPtsMs = next.ptsMicros / 1000L
        var scheduledPlayTimeMs = playoutBaseArrivalMs + targetDelayMs + (nextPtsMs - playoutBasePtsMs)

        // Positive clock drift guard: if buffered duration exceeds targetDelayMs and the oldest frame
        // has waited at least targetDelayMs since its own arrival, rebase forward instead of overflowing.
        if (currentTimeMs < scheduledPlayTimeMs - (frameDurationMs / 4) &&
            queue.size * frameDurationMs > targetDelayMs &&
            currentTimeMs >= next.arrivalTimeMs + targetDelayMs
        ) {
            playoutBaseArrivalMs = currentTimeMs - targetDelayMs
            playoutBasePtsMs = nextPtsMs
            scheduledPlayTimeMs = currentTimeMs
        }

        // Ready if current time >= scheduled play time
        return if (currentTimeMs >= scheduledPlayTimeMs - (frameDurationMs / 4)) {
            totalPlayed++
            queue.poll()
        } else {
            // Buffer is holding frame for jitter absorption
            null
        }
    }

    /**
     * Resets playout clock and drops buffered frames.
     */
    @Synchronized
    fun reset() {
        queue.clear()
        playoutBaseArrivalMs = -1L
        playoutBasePtsMs = -1L
        lastReceivedArrivalMs = -1L
        lastReceivedPtsMs = -1L
        smoothedJitterMs = 0.0
        targetDelayMs = initialTargetDelayMs
        consecutiveLateDrops = 0
    }

    companion object {
        const val DEFAULT_TARGET_DELAY_MS = 40L // 2 frames
        const val MIN_DELAY_MS = 40L // 2 frames
        const val MAX_DELAY_MS = 120L // 6 frames
        const val DEFAULT_FRAME_DURATION_MS = 20L
        const val CONSECUTIVE_LATE_RESYNC_THRESHOLD = 5

        /**
         * Generates a 48 kHz stereo 16-bit PCM silence frame with a smooth decay
         * from [lastPcmSample] down to zero to prevent audible clicks on underrun.
         */
        fun generateSilenceWithFade(
            lastPcmSample: Short = 0,
            frameDurationMs: Int = 20,
            sampleRate: Int = 48000
        ): ByteArray {
            val totalSamples = (sampleRate * frameDurationMs) / 1000 // e.g. 960 for 20 ms
            val totalBytes = totalSamples * 4 // stereo 16-bit = 4 bytes/sample
            val buf = ByteArray(totalBytes)
            if (lastPcmSample.toInt() == 0) return buf

            // Fade out over the first 64 samples (~1.3 ms)
            val fadeSamples = 64.coerceAtMost(totalSamples)
            val initial = lastPcmSample.toFloat()
            for (i in 0 until fadeSamples) {
                val factor = 1.0f - (i.toFloat() / fadeSamples.toFloat())
                val value = (initial * factor).toInt().toShort()
                val offset = i * 4
                // Left channel (LE)
                buf[offset] = (value.toInt() and 0xFF).toByte()
                buf[offset + 1] = ((value.toInt() ushr 8) and 0xFF).toByte()
                // Right channel (LE)
                buf[offset + 2] = (value.toInt() and 0xFF).toByte()
                buf[offset + 3] = ((value.toInt() ushr 8) and 0xFF).toByte()
            }
            return buf
        }
    }
}
