package com.example.twinsync.stream

import com.example.twinsync.service.ScreenShareService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamIdGenerationTest {

    @Test
    fun maskedStreamIdIsAlwaysStrictlyPositive() {
        val inputs = intArrayOf(
            0,
            -1,
            Int.MIN_VALUE,
            -1888703259,
            1,
            42,
            Int.MAX_VALUE
        )
        for (raw in inputs) {
            val out = ScreenShareService.positiveStreamIdFromRaw(raw)
            assertTrue("Expected positive streamId for raw=$raw, got $out", out > 0)
        }
        assertEquals(1, ScreenShareService.positiveStreamIdFromRaw(0))
        assertEquals(1, ScreenShareService.positiveStreamIdFromRaw(Int.MIN_VALUE))
        assertEquals(Int.MAX_VALUE, ScreenShareService.positiveStreamIdFromRaw(-1))
    }
}
