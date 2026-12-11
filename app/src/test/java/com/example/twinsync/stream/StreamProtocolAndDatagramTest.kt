package com.example.twinsync.stream

import com.example.twinsync.crypto.PacketCipher
import com.example.twinsync.crypto.ReplayException
import com.example.twinsync.crypto.ReplayMode
import com.example.twinsync.crypto.SessionKeys
import com.example.twinsync.crypto.SlidingReplayWindow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException

class StreamProtocolAndDatagramTest {

    @Test
    fun controlMessages0x20Through0x27RoundTripAndStayUnder1KB() {
        val caps = StreamCapsMessage(
            isLowRamDevice = true,
            memoryClassMb = 96,
            hwH264EncoderMaxLongEdge = 1280,
            hwH264EncoderMaxFps = 30,
            hwH264DecoderMaxLongEdge = 1920,
            encoderName = "OMX.MTK.VIDEO.ENCODER.AVC",
            decoderName = "OMX.MTK.VIDEO.DECODER.AVC"
        )
        val capsBytes = caps.encode()
        assertTrue(capsBytes.size < 1024)
        assertEquals(caps, StreamCapsMessage.decode(capsBytes))

        val req = StreamRequestMessage(StreamPreset.ECO, 1200, 25, 1500, 720, 1600)
        val reqBytes = req.encode()
        assertTrue(reqBytes.size < 1024)
        assertEquals(req, StreamRequestMessage.decode(reqBytes))

        for (state in StreamStateCode.entries) {
            for (reason in StreamReasonCode.entries) {
                val st = StreamStateMessage(state, reason)
                val b = st.encode()
                assertTrue(b.size < 1024)
                assertEquals(st, StreamStateMessage.decode(b))
            }
        }

        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val blob = H264ConfigParser.combineAnnexB(sps, pps)
        val cfg = StreamConfigMessage(
            streamId = 0x12345678,
            configGeneration = 3,
            udpPort = 49152,
            encodedWidth = 544,
            encodedHeight = 1184,
            hostRealWidth = 1080,
            hostRealHeight = 2340,
            rotation = 1,
            fps = 25,
            bitrateKbps = 1500,
            profile = 2,
            level = 2048,
            spsPpsBlob = blob
        )
        val cfgBytes = cfg.encode()
        assertTrue(cfgBytes.size < 1024)
        assertEquals(cfg, StreamConfigMessage.decode(cfgBytes))

        val parsed = H264ConfigParser.splitAnnexB(blob)
        assertArrayEquals(sps, parsed.sps)
        assertArrayEquals(pps, parsed.pps)

        val kf = KeyframeRequestMessage(0x12345678, KeyframeRequestMessage.REASON_LOSS)
        assertEquals(kf, KeyframeRequestMessage.decode(kf.encode()))

        val stats = StreamStatsMessage(0x12345678, 1450, 1.75f, 25, 1, 8, 12)
        assertEquals(stats, StreamStatsMessage.decode(stats.encode()))

        val qc = QualityChangeMessage(StreamPreset.SHARP, 1600, 30, 3000)
        assertEquals(qc, QualityChangeMessage.decode(qc.encode()))

        val stop = StreamStopMessage(0x12345678, StreamReasonCode.SCREEN_LOCKED_OR_OFF)
        assertEquals(stop, StreamStopMessage.decode(stop.encode()))
    }

    @Test(expected = IllegalArgumentException::class)
    fun streamConfigRejectsOversizedSpsPpsBlob() {
        StreamConfigMessage(
            streamId = 1,
            configGeneration = 1,
            udpPort = 5000,
            encodedWidth = 544,
            encodedHeight = 1184,
            hostRealWidth = 1080,
            hostRealHeight = 2340,
            rotation = 0,
            fps = 25,
            bitrateKbps = 1500,
            profile = 1,
            level = 1,
            spsPpsBlob = ByteArray(257)
        )
    }

    @Test
    fun allocationFreeSealIntoMatchesLegacySealByteForByte() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val legacyCipher = PacketCipher(key, SessionKeys.CHANNEL_MEDIA_H2C, ReplayMode.SLIDING_WINDOW_256)
        val fastCipher = PacketCipher(key, SessionKeys.CHANNEL_MEDIA_H2C, ReplayMode.SLIDING_WINDOW_256)
        val recvCipher = PacketCipher(key, SessionKeys.CHANNEL_MEDIA_H2C, ReplayMode.SLIDING_WINDOW_256)

        val outBuf = ByteArray(4096)
        val payloads = listOf(
            ByteArray(0),
            "hello".toByteArray(),
            ByteArray(1157) { (it and 0xFF).toByte() }
        )
        val aads = listOf(
            ByteArray(0),
            ByteArray(27) { (it + 1).toByte() }
        )

        for (plain in payloads) {
            for (aad in aads) {
                val expected = legacyCipher.seal(plain, aad)
                val written = fastCipher.sealInto(plain, 0, plain.size, aad, 0, aad.size, outBuf, 16)
                val actual = outBuf.copyOfRange(16, 16 + written)
                assertArrayEquals("sealInto must equal seal byte-for-byte", expected, actual)
                assertArrayEquals(plain, recvCipher.open(actual, aad))
            }
        }
    }

    @Test
    fun slidingReplayWindow256AcceptsOutOfOrderOnceAndRejectsReplaysAndTooOld() {
        val window = SlidingReplayWindow(SlidingReplayWindow.WINDOW_SIZE_256)
        assertEquals(256, window.windowSize)

        // Receive highest = 300 first
        assertTrue(window.canAccept(300))
        window.record(300)

        // Exact lower edge of 256-entry window: 300 - 255 = 45 -> accepted once
        assertTrue(window.canAccept(45))
        window.record(45)
        assertFalse("Duplicate edge packet must be rejected", window.canAccept(45))

        // Too old: 44 is 256 behind 300 -> rejected
        assertFalse(window.canAccept(44))
        assertFalse(window.canAccept(0))

        // Out-of-order across all four 64-bit bitmap words inside [45..300]
        val ooo = listOf(299L, 237L, 236L, 173L, 172L, 109L, 108L, 46L)
        for (c in ooo) {
            assertTrue("Counter $c within 256 window must be accepted", window.canAccept(c))
            window.record(c)
            assertFalse("Replay of counter $c must be rejected", window.canAccept(c))
        }

        // Slide forward past 300 by 200 -> highest = 500; old edge 244 rejected, 245 accepted
        assertTrue(window.canAccept(500))
        window.record(500)
        assertFalse(window.canAccept(244))
        assertTrue(window.canAccept(245))
        window.record(245)
        assertFalse(window.canAccept(245))

        // Giant jump > 256 clears window cleanly
        assertTrue(window.canAccept(2000))
        window.record(2000)
        assertFalse(window.canAccept(500))
        assertFalse(window.canAccept(1744))
        assertTrue(window.canAccept(1745))
    }

    @Test
    fun datagramHeaderAeadRejectsTamperOnEveryHeaderByteClassAndBody() {
        val pairingKey = ByteArray(32) { (it + 11).toByte() }
        val nHost = ByteArray(16) { (it + 1).toByte() }
        val nCtrl = ByteArray(16) { (it + 21).toByte() }
        val hostSession = SessionKeys.derive(pairingKey, nHost, nCtrl, isHost = true)
        val ctrlSession = SessionKeys.derive(pairingKey, nHost, nCtrl, isHost = false)

        val streamId = 0x55AA1234
        val hostMedia = hostSession.deriveStreamMediaCiphers(streamId, isHost = true)
        val ctrlMedia = ctrlSession.deriveStreamMediaCiphers(streamId, isHost = false)

        val payload = ByteArray(512) { (it * 3).toByte() }
        val pkt = ByteArray(StreamDatagram.MAX_DATAGRAM_BYTES)
        val pktLen = StreamDatagram.sealInto(
            cipher = hostMedia.sendCipher,
            type = StreamDatagram.TYPE_VIDEO_FRAGMENT,
            streamId = streamId,
            frameSeq = 42,
            fragIndex = 1,
            fragCount = 4,
            flags = StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_CONFIG_REPEAT,
            ptsMicrosLow32 = 12345678,
            payload = payload,
            payloadOffset = 0,
            payloadLen = payload.size,
            outPacket = pkt
        )
        assertTrue(pktLen <= StreamDatagram.MAX_DATAGRAM_BYTES)

        // Representative byte index for EVERY header field class + ciphertext + auth tag
        val tamperIndices = listOf(
            0,  // type
            1,  // version
            2,  // streamId
            6,  // counter (high)
            13, // counter (low)
            14, // frameSeq
            18, // fragIndex
            20, // fragCount
            22, // flags
            23, // ptsMicrosLow32
            StreamDatagram.HEADER_BYTES + 10, // ciphertext
            pktLen - 1 // GCM tag
        )

        val hdr = StreamDatagram.ParsedHeader()
        val plainOut = ByteArray(StreamDatagram.MAX_PAYLOAD_BYTES)

        for (idx in tamperIndices) {
            val tampered = pkt.copyOf(pktLen)
            tampered[idx] = (tampered[idx].toInt() xor 0x01).toByte()
            try {
                StreamDatagram.openInto(
                    cipher = ctrlMedia.recvCipher,
                    packet = tampered,
                    packetOffset = 0,
                    packetLen = pktLen,
                    expectedStreamId = streamId,
                    outHeader = hdr,
                    outPlaintext = plainOut
                )
                fail("Expected AEAD/header rejection for tampered byte at index $idx")
            } catch (_: GeneralSecurityException) {
                // Expected!
            }
        }

        // Untampered packet must STILL succeed (tampered attempts did not pollute replay window)
        val plainLen = StreamDatagram.openInto(
            cipher = ctrlMedia.recvCipher,
            packet = pkt,
            packetOffset = 0,
            packetLen = pktLen,
            expectedStreamId = streamId,
            outHeader = hdr,
            outPlaintext = plainOut
        )
        assertEquals(payload.size, plainLen)
        assertArrayEquals(payload, plainOut.copyOf(plainLen))
        assertEquals(42, hdr.frameSeq)
        assertEquals(1, hdr.fragIndex)
        assertEquals(4, hdr.fragCount)
        assertTrue(hdr.isKeyframe)
        assertTrue(hdr.isConfigRepeat)

        // Exact replay must fail with ReplayException
        try {
            StreamDatagram.openInto(
                cipher = ctrlMedia.recvCipher,
                packet = pkt,
                packetOffset = 0,
                packetLen = pktLen,
                expectedStreamId = streamId,
                outHeader = hdr,
                outPlaintext = plainOut
            )
            fail("Expected ReplayException on exact replay")
        } catch (_: ReplayException) {
            // Expected!
        }

        // Reflection back to host recv cipher must fail (separate directional key)
        try {
            StreamDatagram.openInto(
                cipher = hostMedia.recvCipher,
                packet = pkt,
                packetOffset = 0,
                packetLen = pktLen,
                expectedStreamId = streamId,
                outHeader = hdr,
                outPlaintext = plainOut
            )
            fail("Expected reflection rejection")
        } catch (_: GeneralSecurityException) {
            // Expected!
        }

        assertNotNull(hostMedia)
        hostMedia.destroy()
        ctrlMedia.destroy()
        hostSession.destroy()
        ctrlSession.destroy()
    }
}
