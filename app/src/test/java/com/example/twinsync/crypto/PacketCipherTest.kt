package com.example.twinsync.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.SecureRandom

class PacketCipherTest {

    private fun randomKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

    @Test
    fun sealAndOpenRoundTrip() {
        val key = randomKey()
        val tx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val rx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)

        val sizes = listOf(0, 1, 15, 16, 17, 1536, 32768)
        for (size in sizes) {
            val plain = ByteArray(size) { (it * 31).toByte() }
            val aad = byteArrayOf(0, 0, 1, 2, 0x05)
            val sealed = tx.seal(plain, aad)
            val opened = rx.open(sealed, aad)
            assertArrayEquals("Mismatch for size=$size", plain, opened)
        }
    }

    @Test
    fun tamperEveryBytePositionClassMustFail() {
        val key = randomKey()
        val tx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val aad = byteArrayOf(0x00, 0x00, 0x00, 0x28, 0x01)
        val plain = "TwinSync encrypted payload!".toByteArray()
        val sealed = tx.seal(plain, aad)

        // 1. Flip every byte in header/AAD
        for (i in aad.indices) {
            val rx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
            val badAad = aad.copyOf().apply { this[i] = (this[i].toInt() xor 0x01).toByte() }
            assertThrowsSecurity { rx.open(sealed, badAad) }
        }

        // 2. Flip every byte in counter (bytes 0..7), ciphertext (8..sealed-17), and GCM tag (last 16)
        for (i in sealed.indices) {
            val rx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
            val tampered = sealed.copyOf().apply { this[i] = (this[i].toInt() xor 0x80).toByte() }
            assertThrowsSecurity { rx.open(tampered, aad) }
        }
    }

    @Test
    fun wrongKeyOrWrongChannelFails() {
        val key1 = randomKey()
        val key2 = randomKey()
        val tx = PacketCipher(key1, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val rxWrongKey = PacketCipher(key2, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val rxWrongChannel = PacketCipher(key1, SessionKeys.CHANNEL_CTRL_H2C, ReplayMode.STRICT_MONOTONIC)

        val aad = byteArrayOf(0, 0, 0, 29, 0x02)
        val sealed = tx.seal("hello".toByteArray(), aad)

        assertThrowsSecurity { rxWrongKey.open(sealed, aad) }
        assertThrowsSecurity { rxWrongChannel.open(sealed, aad) }
    }

    @Test
    fun strictMonotonicRejectsReplayAndIgnoresForgedCounterJump() {
        val key = randomKey()
        val tx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val rx = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val aad = byteArrayOf(1, 2, 3, 4, 5)

        val p0 = tx.seal("zero".toByteArray(), aad)
        val p1 = tx.seal("one".toByteArray(), aad)
        val p2 = tx.seal("two".toByteArray(), aad)

        assertArrayEquals("zero".toByteArray(), rx.open(p0, aad))
        // Exact replay of p0 rejected
        assertThrowsReplay { rx.open(p0, aad) }

        // Forged packet with huge counter must fail auth AND NOT shift replay state
        val forged = p1.copyOf()
        PacketCipher.writeLongBE(forged, 0, 999_999L)
        assertThrowsSecurity { rx.open(forged, aad) }

        // Legitimate p1 and p2 still succeed after rejected forgery
        assertArrayEquals("one".toByteArray(), rx.open(p1, aad))
        assertArrayEquals("two".toByteArray(), rx.open(p2, aad))
        assertThrowsReplay { rx.open(p1, aad) }
    }

    @Test
    fun slidingWindow64HandlesOutOfOrderDuplicatesAndTooOld() {
        val key = randomKey()
        val tx = PacketCipher(key, SessionKeys.CHANNEL_MEDIA_H2C, ReplayMode.SLIDING_WINDOW_64)
        val rx = PacketCipher(key, SessionKeys.CHANNEL_MEDIA_H2C, ReplayMode.SLIDING_WINDOW_64)
        val aad = byteArrayOf(0x02, 0x01, 0x00, 0x10, 0x20)

        val packets = Array(130) { idx -> tx.seal("pkt-$idx".toByteArray(), aad) }

        // Receive 10 first, then out-of-order 0, 5, 9, 3
        assertArrayEquals("pkt-10".toByteArray(), rx.open(packets[10], aad))
        assertArrayEquals("pkt-0".toByteArray(), rx.open(packets[0], aad))
        assertArrayEquals("pkt-5".toByteArray(), rx.open(packets[5], aad))
        assertArrayEquals("pkt-9".toByteArray(), rx.open(packets[9], aad))
        assertArrayEquals("pkt-3".toByteArray(), rx.open(packets[3], aad))

        // Duplicates inside window rejected
        assertThrowsReplay { rx.open(packets[5], aad) }
        assertThrowsReplay { rx.open(packets[10], aad) }

        // Advance highest to 70 -> window covers [7..70]; 6 is too old (70 - 6 = 64)
        assertArrayEquals("pkt-70".toByteArray(), rx.open(packets[70], aad))
        assertArrayEquals("pkt-7".toByteArray(), rx.open(packets[7], aad))
        assertThrowsReplay { rx.open(packets[6], aad) }
        assertThrowsReplay { rx.open(packets[1], aad) }

        // Large jump to 129 -> window covers [66..129]; 65 is too old, 66 accepted once
        assertArrayEquals("pkt-129".toByteArray(), rx.open(packets[129], aad))
        assertThrowsReplay { rx.open(packets[65], aad) }
        assertArrayEquals("pkt-66".toByteArray(), rx.open(packets[66], aad))
        assertThrowsReplay { rx.open(packets[66], aad) }
    }

    @Test
    fun noncesNeverRepeatAcrossOneMillionSeals() {
        val key = randomKey()
        val cipher = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC)
        val nonce = ByteArray(PacketCipher.NONCE_BYTES)
        var prevCounter = -1L

        for (i in 0 until 1_000_000) {
            val counter = cipher.nextCounterAndNonce(nonce)
            assertEquals(i.toLong(), counter)
            assertNotEquals(prevCounter, counter)
            prevCounter = counter

            // Verify channel prefix stays intact and counter bytes match big-endian counter
            val readChannel = ((nonce[0].toInt() and 0xFF) shl 24) or
                ((nonce[1].toInt() and 0xFF) shl 16) or
                ((nonce[2].toInt() and 0xFF) shl 8) or
                (nonce[3].toInt() and 0xFF)
            assertEquals(SessionKeys.CHANNEL_CTRL_C2H, readChannel)
            assertEquals(counter, PacketCipher.readLongBE(nonce, 4))
        }
    }

    @Test
    fun counterOverflowForcesRekey() {
        val key = randomKey()
        val cipher = PacketCipher(key, SessionKeys.CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC, maxCounter = 3L)
        val aad = byteArrayOf(1, 2, 3, 4, 5)
        cipher.seal(byteArrayOf(1), aad)
        cipher.seal(byteArrayOf(2), aad)
        cipher.seal(byteArrayOf(3), aad)

        try {
            cipher.seal(byteArrayOf(4), aad)
            fail("Expected CounterOverflowException")
        } catch (_: CounterOverflowException) {
            // expected
        }
    }

    private fun assertThrowsSecurity(block: () -> Unit) {
        try {
            block()
            fail("Expected GeneralSecurityException")
        } catch (_: GeneralSecurityException) {
            // expected
        }
    }

    private fun assertThrowsReplay(block: () -> Unit) {
        try {
            block()
            fail("Expected ReplayException")
        } catch (_: ReplayException) {
            // expected
        }
    }
}
