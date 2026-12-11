package com.example.twinsync.input

import java.util.concurrent.atomic.AtomicLong

/**
 * Token bucket rate limiter for inbound remote input messages.
 * Enforces a strict ceiling of 300 msgs/s to protect the Host AccessibilityService
 * from input flooding while maintaining low jitter for 60-120 Hz gesture bursts.
 */
class InputRateLimiter(
    val maxTokens: Double = DEFAULT_MAX_TOKENS,
    val refillRatePerSec: Double = DEFAULT_REFILL_RATE_PER_SEC
) {
    private var availableTokens: Double = maxTokens
    private var lastRefillTimeMs: Long = 0L

    @Synchronized
    fun tryAcquire(currentTimeMs: Long = System.currentTimeMillis()): Boolean {
        if (lastRefillTimeMs == 0L) {
            lastRefillTimeMs = currentTimeMs
        } else {
            val elapsedMs = (currentTimeMs - lastRefillTimeMs).coerceAtLeast(0L)
            val addedTokens = (elapsedMs.toDouble() / 1000.0) * refillRatePerSec
            availableTokens = (availableTokens + addedTokens).coerceAtMost(maxTokens)
            lastRefillTimeMs = currentTimeMs
        }

        return if (availableTokens >= 1.0) {
            availableTokens -= 1.0
            true
        } else {
            false
        }
    }

    @Synchronized
    fun reset() {
        availableTokens = maxTokens
        lastRefillTimeMs = 0L
    }

    companion object {
        const val DEFAULT_MAX_TOKENS = 300.0
        const val DEFAULT_REFILL_RATE_PER_SEC = 300.0
    }
}
