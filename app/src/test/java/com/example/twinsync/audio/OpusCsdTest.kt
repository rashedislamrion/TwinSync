package com.example.twinsync.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OpusCsdTest {

    @Test
    fun testOpusHeadCreationAndParsing() {
        val head = OpusCsd.createStandardOpusHead(preSkipSamples = 312, sampleRate = 48000, channels = 2)
        assertEquals(OpusCsd.OPUS_HEAD_SIZE, head.size)
        assertTrue(OpusCsd.isOpusHead(head))

        val parsedPreSkip = OpusCsd.parsePreSkipSamples(head)
        assertEquals(312, parsedPreSkip)
    }

    @Test
    fun testPreSkipNanosecondsBitExact() {
        // 312 samples at 48000 Hz: (312 * 1_000_000_000) / 48000 = 6,500,000 ns (6.5 ms)
        val ns312 = OpusCsd.preSkipSamplesToNanoseconds(312)
        assertEquals(6_500_000L, ns312)

        // 3840 samples at 48000 Hz: (3840 * 1_000_000_000) / 48000 = 80,000,000 ns (80 ms)
        val ns3840 = OpusCsd.preSkipSamplesToNanoseconds(3840)
        assertEquals(80_000_000L, ns3840)

        // 960 samples at 48000 Hz: (960 * 1_000_000_000) / 48000 = 20,000,000 ns (20 ms)
        val ns960 = OpusCsd.preSkipSamplesToNanoseconds(960)
        assertEquals(20_000_000L, ns960)
    }

    @Test
    fun testCsdBuffersBuildBitExact() {
        val head = OpusCsd.createStandardOpusHead(preSkipSamples = 312)
        val buffers = OpusCsd.buildCsdBuffers(head)

        // csd-0 matches OpusHead
        assertEquals(19, buffers.csd0.size)
        assertTrue(buffers.csd0.contentEquals(head))

        // csd-1 is 8 bytes little-endian long for 6,500,000 ns
        assertEquals(8, buffers.csd1.size)
        val decodedCsd1 = ByteBuffer.wrap(buffers.csd1).order(ByteOrder.LITTLE_ENDIAN).long
        assertEquals(6_500_000L, decodedCsd1)

        // csd-2 is 8 bytes little-endian long for 80,000,000 ns
        assertEquals(8, buffers.csd2.size)
        val decodedCsd2 = ByteBuffer.wrap(buffers.csd2).order(ByteOrder.LITTLE_ENDIAN).long
        assertEquals(80_000_000L, decodedCsd2)
    }
}
