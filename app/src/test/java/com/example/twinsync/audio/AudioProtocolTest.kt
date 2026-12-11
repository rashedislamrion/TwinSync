package com.example.twinsync.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class AudioProtocolTest {

    @Test
    fun testAudioConfigRoundTrip() {
        val csd = OpusCsd.createStandardOpusHead(312)
        val original = AudioConfigMessage(
            codec = AudioCodec.OPUS,
            sampleRate = 48000,
            channels = 2,
            frameMs = 20,
            bitrateKbps = 64,
            csd = csd
        )
        val enc = original.encode()
        assertTrue("Encoded size must be < 1 KB", enc.size < 1024)

        val dec = AudioConfigMessage.decode(enc)
        assertEquals(original, dec)

        // AAC test
        val aacConfig = AudioConfigMessage(
            codec = AudioCodec.AAC,
            sampleRate = 48000,
            channels = 2,
            frameMs = 23,
            bitrateKbps = 64,
            csd = byteArrayOf(0x11, 0x90.toByte()) // AudioSpecificConfig for 48kHz stereo LC
        )
        val aacDec = AudioConfigMessage.decode(aacConfig.encode())
        assertEquals(aacConfig, aacDec)
    }

    @Test
    fun testAudioControlRoundTrip() {
        for (cmd in AudioCommand.entries) {
            val msg = AudioControlMessage(cmd)
            val enc = msg.encode()
            assertTrue(enc.size < 1024)
            val dec = AudioControlMessage.decode(enc)
            assertEquals(cmd, dec.command)
        }
    }

    @Test
    fun testAudioStateRoundTrip() {
        for (st in AudioState.entries) {
            val msg = AudioStateMessage(st)
            val enc = msg.encode()
            assertTrue(enc.size < 1024)
            val dec = AudioStateMessage.decode(enc)
            assertEquals(st, dec.state)
        }
        assertEquals(6.toByte(), AudioState.SILENT.code)
        assertEquals(AudioState.SILENT, AudioState.fromCode(6.toByte()))
    }

    @Test
    fun testAudioStatsRoundTrip() {
        val original = AudioStatsMessage(
            underruns = 2,
            bufferMs = 60,
            lateDropped = 1
        )
        val enc = original.encode()
        assertTrue(enc.size < 1024)
        val dec = AudioStatsMessage.decode(enc)
        assertEquals(original, dec)
    }

    @Test
    fun test10000MalformedFuzzNeverCrashes() {
        val rnd = Random(54321)
        for (i in 0 until 10_000) {
            val len = rnd.nextInt(256)
            val garbage = ByteArray(len)
            rnd.nextBytes(garbage)

            try {
                AudioConfigMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                AudioControlMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                AudioStateMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                AudioStatsMessage.decode(garbage)
            } catch (_: Exception) {}
        }
    }
}
