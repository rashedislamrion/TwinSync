package com.example.twinsync.net

import com.example.twinsync.crypto.PacketCipher
import com.example.twinsync.crypto.ReplayMode
import com.example.twinsync.crypto.SessionKeys
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.security.SecureRandom
import kotlin.random.Random

class FrameCodecTest {

    @Test
    fun encryptedFrameRoundTripAndAadBinding() {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val tx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val rx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val codec = FrameCodec()

        val baos = ByteArrayOutputStream()
        val payload = "binary-control-frame".toByteArray()
        codec.writeEncrypted(baos, tx, ProtocolTypes.HELLO, payload)
        val wire = baos.toByteArray()

        // Valid decode
        val decoded = codec.readEncrypted(ByteArrayInputStream(wire), rx)
        assertEquals(ProtocolTypes.HELLO, decoded.type)
        assertArrayEquals(payload, decoded.payload)

        // Mutating message type byte in 5-byte header MUST fail GCM AAD verification
        val rx2 = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val mutatedHeader = wire.copyOf().apply { this[4] = ProtocolTypes.PING }
        try {
            codec.readEncrypted(ByteArrayInputStream(mutatedHeader), rx2)
            fail("Expected FrameException when header type is tampered")
        } catch (_: FrameException) {
            // expected
        }
    }

    @Test
    fun rejectsZeroOversizeAndTruncatedFrames() {
        val codec = FrameCodec()
        val key = ByteArray(32)
        val rx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)

        // Zero-length pre-auth
        val zeroPre = ByteArray(5).apply { FrameCodec.encodeHeader(this, 0, ProtocolTypes.PAIR_INIT) }
        assertThrowsIo { codec.readPreAuth(ByteArrayInputStream(zeroPre)) }

        // Oversize pre-auth (4097 bytes)
        val overPre = ByteArray(5).apply { FrameCodec.encodeHeader(this, 4097, ProtocolTypes.PAIR_INIT) }
        assertThrowsIo { codec.readPreAuth(ByteArrayInputStream(overPre)) }

        // Oversize post-auth (65537 bytes)
        val overPost = ByteArray(5).apply { FrameCodec.encodeHeader(this, 65537, ProtocolTypes.HELLO) }
        assertThrowsIo { codec.readEncrypted(ByteArrayInputStream(overPost), rx) }

        // Negative length (MSB set = 0x80000001)
        val negLen = byteArrayOf(0x80.toByte(), 0, 0, 1, ProtocolTypes.HELLO)
        assertThrowsIo { codec.readEncrypted(ByteArrayInputStream(negLen), rx) }

        // Truncated header (only 3 bytes)
        assertThrowsEof { codec.readPreAuth(ByteArrayInputStream(byteArrayOf(0, 0, 1))) }

        // Truncated body (header claims 100 bytes, stream has 10)
        val trunc = ByteArray(15).apply { FrameCodec.encodeHeader(this, 100, ProtocolTypes.PAIR_INIT) }
        assertThrowsEof { codec.readPreAuth(ByteArrayInputStream(trunc)) }
    }

    @Test
    fun fuzz10000RandomFramesNeverCrashesOrOverAllocates() {
        val codec = FrameCodec()
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val rx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val rng = Random(42)

        for (i in 0 until 10_000) {
            val len = rng.nextInt(0, 128)
            val data = rng.nextBytes(len)
            // Half as pre-auth, half as post-auth
            try {
                if (i % 2 == 0) {
                    codec.readPreAuth(ByteArrayInputStream(data))
                } else {
                    codec.readEncrypted(ByteArrayInputStream(data), rx)
                }
            } catch (_: IOException) {
                // Expected rejection
            }
        }
        // Verify huge claimed length does not OOM
        val giant = byteArrayOf(0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), ProtocolTypes.HELLO)
        assertThrowsIo { codec.readEncrypted(ByteArrayInputStream(giant), rx) }
    }

    @Test
    fun binaryProtocolMessagesRoundTripAndTruncateStrings() {
        val longName = "X".repeat(200)
        val hello = HelloMessage(
            deviceId = "dev-123",
            displayName = longName,
            model = "SM-S911B",
            appVersion = "1.0",
            role = HelloMessage.ROLE_HOST,
            capabilities = Capabilities.SCREEN_MIRROR or Capabilities.NOTIFICATIONS,
            screenWidthPx = 1080,
            screenHeightPx = 2340,
            densityDpi = 420,
            rotation = 0,
            batteryPercent = 88
        )
        val decoded = HelloMessage.decode(hello.encode())
        assertEquals("dev-123", decoded.deviceId)
        assertEquals(64, decoded.displayName.length)
        assertEquals(1080, decoded.screenWidthPx)
        assertEquals(2340, decoded.screenHeightPx)
        assertEquals(88, decoded.batteryPercent)

        val update = DeviceStateUpdateMessage(72, 1, false, 2340, 1080)
        assertEquals(update, DeviceStateUpdateMessage.decode(update.encode()))

        val ping = PingPongMessage(123456789L, 7)
        assertEquals(ping, PingPongMessage.decode(ping.encode()))

        val bye = ByeMessage(ByeMessage.REASON_USER_DISCONNECT)
        assertEquals(bye, ByeMessage.decode(bye.encode()))
        assertTrue(ProtocolTypes.isControlType(ProtocolTypes.HELLO))
        assertTrue(ProtocolTypes.isPreAuthType(ProtocolTypes.PAIR_INIT))
    }

    private fun assertThrowsIo(block: () -> Unit) {
        try {
            block()
            fail("Expected IOException")
        } catch (_: IOException) {
            // expected
        }
    }

    private fun assertThrowsEof(block: () -> Unit) {
        try {
            block()
            fail("Expected EOFException")
        } catch (_: EOFException) {
            // expected
        }
    }
}
