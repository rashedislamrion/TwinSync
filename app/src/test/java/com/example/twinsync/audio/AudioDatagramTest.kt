package com.example.twinsync.audio

import com.example.twinsync.crypto.PacketCipher
import com.example.twinsync.crypto.ReplayException
import com.example.twinsync.crypto.ReplayMode
import com.example.twinsync.crypto.SessionKeys
import com.example.twinsync.stream.StreamDatagram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.Random

class AudioDatagramTest {

    private fun createTestCipher(channelId: Int = SessionKeys.CHANNEL_AUDIO_H2C): PacketCipher {
        val key = ByteArray(32) { (it + 1).toByte() }
        return PacketCipher(key, channelId, ReplayMode.SLIDING_WINDOW_256)
    }

    @Test
    fun testAudioDatagramRoundTrip() {
        val sendCipher = createTestCipher()
        val recvCipher = createTestCipher()

        val pcmPayload = ByteArray(160) { (it * 3).toByte() }
        val packetBuf = ByteArray(1200)

        val packetLen = AudioDatagram.packAndSeal(
            cipher = sendCipher,
            streamId = 1234,
            audioSeq = 1,
            flags = 0,
            ptsMicrosLow32 = 45000,
            payload = pcmPayload,
            payloadOffset = 0,
            payloadLength = pcmPayload.size,
            outPacket = packetBuf
        )

        assertEquals(27 + pcmPayload.size + 16, packetLen)

        val headerOut = ParsedAudioHeader()
        val decrypted = ByteArray(pcmPayload.size)
        val plainLen = AudioDatagram.openAndUnpack(
            cipher = recvCipher,
            packet = packetBuf,
            offset = 0,
            length = packetLen,
            headerOut = headerOut,
            outPayload = decrypted
        )

        assertEquals(pcmPayload.size, plainLen)
        assertEquals(1234, headerOut.streamId)
        assertEquals(1, headerOut.audioSeq)
        assertEquals(45000, headerOut.ptsMicrosLow32)
        assertTrue(pcmPayload.contentEquals(decrypted))
    }

    @Test
    fun testAeadTamperOnHeaderByteClasses() {
        val testIndices = listOf(
            0, // type
            1, // version
            2, // streamId byte
            6, // counter byte
            14, // audioSeq byte
            22, // flags byte
            23 // ptsMicrosLow32 byte
        )

        for (targetIndex in testIndices) {
            val sendCipher = createTestCipher()
            val recvCipher = createTestCipher()

            val pcmPayload = ByteArray(80) { 0x55.toByte() }
            val packetBuf = ByteArray(1200)

            val packetLen = AudioDatagram.packAndSeal(
                cipher = sendCipher,
                streamId = 5555,
                audioSeq = 10,
                flags = 0,
                ptsMicrosLow32 = 100000,
                payload = pcmPayload,
                payloadOffset = 0,
                payloadLength = pcmPayload.size,
                outPacket = packetBuf
            )

            // Tamper 1 bit
            packetBuf[targetIndex] = (packetBuf[targetIndex].toInt() xor 0x01).toByte()

            val headerOut = ParsedAudioHeader()
            val decrypted = ByteArray(pcmPayload.size)
            try {
                AudioDatagram.openAndUnpack(
                    cipher = recvCipher,
                    packet = packetBuf,
                    offset = 0,
                    length = packetLen,
                    headerOut = headerOut,
                    outPayload = decrypted
                )
                fail("Expected tamper at header index $targetIndex to fail decryption")
            } catch (_: GeneralSecurityException) {
                // PASS
            } catch (_: IllegalArgumentException) {
                // PASS (header validation failure)
            }
        }
    }

    @Test
    fun testReplayProtectionRejectsDuplicates() {
        val sendCipher = createTestCipher()
        val recvCipher = createTestCipher()

        val pcmPayload = ByteArray(80) { 0x11.toByte() }
        val packetBuf = ByteArray(1200)

        val packetLen = AudioDatagram.packAndSeal(
            cipher = sendCipher,
            streamId = 1,
            audioSeq = 1,
            flags = 0,
            ptsMicrosLow32 = 20000,
            payload = pcmPayload,
            payloadOffset = 0,
            payloadLength = pcmPayload.size,
            outPacket = packetBuf
        )

        val headerOut = ParsedAudioHeader()
        val decrypted = ByteArray(pcmPayload.size)

        // First pass succeeds
        AudioDatagram.openAndUnpack(recvCipher, packetBuf, 0, packetLen, headerOut, decrypted)

        // Second pass (replay) must be rejected
        try {
            AudioDatagram.openAndUnpack(recvCipher, packetBuf, 0, packetLen, headerOut, decrypted)
            fail("Expected replay to be rejected")
        } catch (_: ReplayException) {
            // PASS
        }
    }

    @Test
    fun testKeyAndChannelSeparationFromVideo() {
        // Video cipher uses CHANNEL_MEDIA_H2C, Audio cipher uses CHANNEL_AUDIO_H2C
        val audioCipher = createTestCipher(SessionKeys.CHANNEL_AUDIO_H2C)
        val videoCipher = createTestCipher(SessionKeys.CHANNEL_MEDIA_H2C)

        val pcmPayload = ByteArray(64) { 0x42.toByte() }
        val packetBuf = ByteArray(1200)

        val packetLen = AudioDatagram.packAndSeal(
            cipher = audioCipher,
            streamId = 10,
            audioSeq = 1,
            flags = 0,
            ptsMicrosLow32 = 1000,
            payload = pcmPayload,
            payloadOffset = 0,
            payloadLength = pcmPayload.size,
            outPacket = packetBuf
        )

        // Attempting to decrypt with video cipher must fail (nonce channel mismatch or key mismatch)
        val headerOut = ParsedAudioHeader()
        val decrypted = ByteArray(64)
        try {
            AudioDatagram.openAndUnpack(videoCipher, packetBuf, 0, packetLen, headerOut, decrypted)
            fail("Video cipher must NOT be able to open audio datagram")
        } catch (_: GeneralSecurityException) {
            // PASS
        }
    }
}
