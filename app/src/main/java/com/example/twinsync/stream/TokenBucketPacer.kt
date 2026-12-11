package com.example.twinsync.stream

import java.util.concurrent.locks.LockSupport

/**
 * Token-bucket UDP packet pacer running at [pacingMultiplier] (default 2.5x) of the target
 * bitrate so a 40-60 KB IDR keyframe is spread over several milliseconds instead of a single
 * micro-burst that overflows Wi-Fi hotspot queues.
 */
class TokenBucketPacer(
    initialBitrateKbps: Int,
    private val pacingMultiplier: Double = DEFAULT_PACING_MULTIPLIER,
    private val maxBurstBytes: Double = DEFAULT_MAX_BURST_BYTES,
    private val nanoTimeProvider: () -> Long = { System.nanoTime() },
    private val sleepNanos: (Long) -> Unit = { nanos ->
        if (nanos > 0L) {
            LockSupport.parkNanos(nanos)
        }
    }
) {
    @Volatile
    private var bytesPerSecond: Double = computeRateBytesPerSec(initialBitrateKbps)
    private var tokensBytes: Double = maxBurstBytes
    private var lastRefillNanos: Long = nanoTimeProvider()

    @Synchronized
    fun updateBitrateKbps(bitrateKbps: Int) {
        bytesPerSecond = computeRateBytesPerSec(bitrateKbps)
    }

    @Synchronized
    fun reset() {
        tokensBytes = maxBurstBytes
        lastRefillNanos = nanoTimeProvider()
    }

    /**
     * Acquires [packetBytes] tokens, sleeping the minimum required duration if the bucket
     * is depleted. Never stalls indefinitely (sleep is bounded per call).
     */
    @Synchronized
    fun acquire(packetBytes: Int) {
        if (packetBytes <= 0) return
        val cost = packetBytes.toDouble()
        val rate = bytesPerSecond

        var now = nanoTimeProvider()
        refill(now, rate)

        if (tokensBytes < cost) {
            val deficit = cost - tokensBytes
            val waitNanos = ((deficit / rate) * 1_000_000_000.0).toLong()
                .coerceIn(0L, MAX_SINGLE_WAIT_NANOS)
            if (waitNanos > 0L) {
                sleepNanos(waitNanos)
                now = nanoTimeProvider()
                refill(now, rate)
            }
        }
        tokensBytes = (tokensBytes - cost).coerceAtLeast(-cost)
    }

    fun currentRateBytesPerSec(): Double = bytesPerSecond

    private fun refill(nowNanos: Long, rate: Double) {
        val elapsedNanos = (nowNanos - lastRefillNanos).coerceAtLeast(0L)
        if (elapsedNanos > 0L) {
            val added = (elapsedNanos.toDouble() / 1_000_000_000.0) * rate
            tokensBytes = (tokensBytes + added).coerceAtMost(maxBurstBytes)
            lastRefillNanos = nowNanos
        }
    }

    private fun computeRateBytesPerSec(bitrateKbps: Int): Double {
        val clampedKbps = bitrateKbps.coerceAtLeast(PresetSelector.MIN_BITRATE_KBPS)
        return (clampedKbps * 1000.0 / 8.0) * pacingMultiplier
    }

    companion object {
        const val DEFAULT_PACING_MULTIPLIER = 3.0
        const val DEFAULT_MAX_BURST_BYTES = StreamDatagram.MAX_DATAGRAM_BYTES * 2.0
        private const val MAX_SINGLE_WAIT_NANOS = 100_000_000L // 100 ms hard upper cap
    }
}
