package com.example.twinsync.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputRateLimiterTest {

    @Test
    fun testBurstUpTo300ThenReject() {
        val limiter = InputRateLimiter(maxTokens = 300.0, refillRatePerSec = 300.0)
        val t = 1000L

        // Consume 300 tokens in burst
        for (i in 0 until 300) {
            assertTrue("Token $i should be acquired", limiter.tryAcquire(t))
        }

        // 301st token at same millisecond should be rejected
        assertFalse("301st token should be rejected", limiter.tryAcquire(t))
        assertFalse("302nd token should be rejected", limiter.tryAcquire(t))
    }

    @Test
    fun testRefillOverTime() {
        val limiter = InputRateLimiter(maxTokens = 300.0, refillRatePerSec = 300.0)
        var t = 1000L

        // Drain all 300 tokens
        for (i in 0 until 300) {
            limiter.tryAcquire(t)
        }
        assertFalse(limiter.tryAcquire(t))

        // Advance 100 ms -> should refill ~30 tokens
        t += 100L
        var acquired = 0
        while (limiter.tryAcquire(t)) {
            acquired++
        }
        assertTrue("Should have refilled ~30 tokens, got $acquired", acquired in 28..32)

        // Advance 1000 ms -> should refill up to cap of 300
        t += 1000L
        var fullBurst = 0
        while (limiter.tryAcquire(t)) {
            fullBurst++
        }
        assertTrue("Should cap at 300 tokens, got $fullBurst", fullBurst in 299..300)
    }
}
