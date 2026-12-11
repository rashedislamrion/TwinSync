package com.example.twinsync.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ToneSourceGoertzelTest {

    private fun generateSine(freqHz: Float, sampleRate: Int = 48000, samplesCount: Int = 4800): ShortArray {
        return ShortArray(samplesCount) { i ->
            (sin(2.0 * PI * freqHz * i / sampleRate) * 20000.0).toInt().toShort()
        }
    }

    @Test
    fun test440HzPassesWithin2Percent() {
        assertTrue(ToneSource.verifyFrequencyWithinTolerance(generateSine(440f), 440f, 48000f))
        assertTrue(ToneSource.verifyFrequencyWithinTolerance(generateSine(445f), 440f, 48000f))
        assertTrue(ToneSource.verifyFrequencyWithinTolerance(generateSine(435f), 440f, 48000f))
    }

    @Test
    fun testOffFrequencyOutside2PercentFails() {
        assertFalse(ToneSource.verifyFrequencyWithinTolerance(generateSine(410f), 440f, 48000f))
        assertFalse(ToneSource.verifyFrequencyWithinTolerance(generateSine(470f), 440f, 48000f))
        assertFalse(ToneSource.verifyFrequencyWithinTolerance(generateSine(220f), 440f, 48000f))
    }
}
