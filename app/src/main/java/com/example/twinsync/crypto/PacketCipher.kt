package com.example.twinsync.crypto

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ReplayException(message: String) : GeneralSecurityException(message)
class CounterOverflowException(message: String) : GeneralSecurityException(message)

/**
 * Directional AES-256-GCM packet cipher with deterministic 12-byte nonces:
 *   [4-byte big-endian channelId][8-byte big-endian monotonic counter]
 *
 * Supports both:
 * - [seal] / [open] (and allocation-free [sealInto]) where wire format is:
 *     [8-byte big-endian counter][ciphertext || 16-byte GCM auth tag]
 * - [sealDetached] / [openDetached] for UDP media datagrams where the 8-byte counter
 *   lives inside the clear datagram header (which is authenticated as AAD) and ciphertext
 *   is written directly into a preallocated packet buffer with zero intermediate allocations.
 */
class PacketCipher(
    keyBytes: ByteArray,
    val channelId: Int,
    replayMode: ReplayMode = ReplayMode.STRICT_MONOTONIC,
    private val maxCounter: Long = DEFAULT_MAX_COUNTER
) {
    init {
        require(keyBytes.size == KEY_BYTES) { "AES-256 key must be $KEY_BYTES bytes" }
        require(maxCounter > 0L) { "maxCounter must be positive" }
    }

    private val rawKey: ByteArray = keyBytes.copyOf()
    private val keySpec = SecretKeySpec(rawKey, "AES")
    private val replayTracker: ReplayTracker = when (replayMode) {
        ReplayMode.STRICT_MONOTONIC -> StrictMonotonicTracker()
        ReplayMode.SLIDING_WINDOW_64 -> SlidingReplayWindow(SlidingReplayWindow.WINDOW_SIZE_64)
        ReplayMode.SLIDING_WINDOW_256 -> SlidingReplayWindow(SlidingReplayWindow.WINDOW_SIZE_256)
    }

    private val sealCipher: Cipher = Cipher.getInstance(TRANSFORMATION)
    private val openCipher: Cipher = Cipher.getInstance(TRANSFORMATION)
    private val sealNonce = ByteArray(NONCE_BYTES)
    private val openNonce = ByteArray(NONCE_BYTES)

    private var sendCounter: Long = 0L
    @Volatile
    private var destroyed = false

    @Synchronized
    fun nextCounterAndNonce(outNonce: ByteArray): Long {
        check(!destroyed) { "PacketCipher has been destroyed" }
        require(outNonce.size == NONCE_BYTES) { "Nonce buffer must be $NONCE_BYTES bytes" }
        if (sendCounter >= maxCounter) {
            throw CounterOverflowException("Nonce counter reached limit ($maxCounter); re-key required")
        }
        val counter = sendCounter++
        writeNonce(outNonce, channelId, counter)
        return counter
    }

    @Synchronized
    fun seal(plaintext: ByteArray, aad: ByteArray = EMPTY_AAD): ByteArray {
        val out = ByteArray(OVERHEAD_BYTES + plaintext.size)
        val written = sealInto(plaintext, 0, plaintext.size, aad, 0, aad.size, out, 0)
        return if (written == out.size) out else out.copyOf(written)
    }

    /**
     * Allocation-free array-offset equivalent of [seal]: writes
     * `[8-byte counter][ciphertext || 16-byte tag]` directly into [outDest] at [outOffset]
     * and returns total bytes written. Produces output byte-for-byte identical to [seal].
     */
    @Synchronized
    fun sealInto(
        plaintext: ByteArray,
        plainOffset: Int,
        plainLen: Int,
        aad: ByteArray,
        aadOffset: Int,
        aadLen: Int,
        outDest: ByteArray,
        outOffset: Int
    ): Int {
        val counter = nextCounterAndNonce(sealNonce)
        sealCipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, sealNonce))
        if (aadLen > 0) {
            sealCipher.updateAAD(aad, aadOffset, aadLen)
        }
        writeLongBE(outDest, outOffset, counter)
        val cipherBytes = sealCipher.doFinal(plaintext, plainOffset, plainLen, outDest, outOffset + COUNTER_BYTES)
        return COUNTER_BYTES + cipherBytes
    }

    /**
     * Allocation-free UDP datagram seal path: allocates the next monotonic counter,
     * writes it into [header] at [counterOffsetInHeader], authenticates [header] as AAD,
     * and writes `[ciphertext || 16-byte tag]` directly into [outDest] at [outOffset].
     * Returns number of ciphertext+tag bytes written.
     */
    @Synchronized
    fun sealDetached(
        plaintext: ByteArray,
        plainOffset: Int,
        plainLen: Int,
        header: ByteArray,
        headerOffset: Int,
        headerLen: Int,
        counterOffsetInHeader: Int,
        outDest: ByteArray,
        outOffset: Int
    ): Int {
        val counter = nextCounterAndNonce(sealNonce)
        writeLongBE(header, headerOffset + counterOffsetInHeader, counter)
        sealCipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, sealNonce))
        if (headerLen > 0) {
            sealCipher.updateAAD(header, headerOffset, headerLen)
        }
        return sealCipher.doFinal(plaintext, plainOffset, plainLen, outDest, outOffset)
    }

    /**
     * Allocation-free UDP datagram open path: validates [counter] against the replay window
     * before decrypting, verifies AES-256-GCM tag over [header] AAD, writes plaintext into
     * [outDest] at [outOffset], and records [counter] ONLY on success.
     */
    @Synchronized
    fun openDetached(
        counter: Long,
        cipherSrc: ByteArray,
        cipherOffset: Int,
        cipherLen: Int,
        header: ByteArray,
        headerOffset: Int,
        headerLen: Int,
        outDest: ByteArray,
        outOffset: Int
    ): Int {
        check(!destroyed) { "PacketCipher has been destroyed" }
        if (cipherLen < TAG_BYTES) {
            throw GeneralSecurityException("Ciphertext too short: $cipherLen bytes")
        }
        if (!replayTracker.canAccept(counter)) {
            throw ReplayException("Rejected replayed or out-of-window counter: $counter")
        }
        writeNonce(openNonce, channelId, counter)
        openCipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, openNonce))
        if (headerLen > 0) {
            openCipher.updateAAD(header, headerOffset, headerLen)
        }
        val plainLen = openCipher.doFinal(cipherSrc, cipherOffset, cipherLen, outDest, outOffset)
        replayTracker.record(counter)
        return plainLen
    }

    @Synchronized
    fun open(sealed: ByteArray, aad: ByteArray = EMPTY_AAD): ByteArray {
        check(!destroyed) { "PacketCipher has been destroyed" }
        if (sealed.size < OVERHEAD_BYTES) {
            throw GeneralSecurityException("Ciphertext too short: ${sealed.size} bytes")
        }
        val counter = readLongBE(sealed, 0)
        if (!replayTracker.canAccept(counter)) {
            throw ReplayException("Rejected replayed or out-of-window counter: $counter")
        }

        writeNonce(openNonce, channelId, counter)
        openCipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, openNonce))
        if (aad.isNotEmpty()) {
            openCipher.updateAAD(aad)
        }
        val plaintext = openCipher.doFinal(sealed, COUNTER_BYTES, sealed.size - COUNTER_BYTES)
        replayTracker.record(counter)
        return plaintext
    }

    @Synchronized
    fun destroy() {
        destroyed = true
        Hkdf.wipe(rawKey, sealNonce, openNonce)
    }

    companion object {
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val COUNTER_BYTES = 8
        const val TAG_BITS = 128
        const val TAG_BYTES = TAG_BITS / 8
        const val OVERHEAD_BYTES = COUNTER_BYTES + TAG_BYTES
        const val DEFAULT_MAX_COUNTER = 1L shl 48
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private val EMPTY_AAD = ByteArray(0)

        fun writeNonce(dest: ByteArray, channelId: Int, counter: Long) {
            dest[0] = (channelId ushr 24).toByte()
            dest[1] = (channelId ushr 16).toByte()
            dest[2] = (channelId ushr 8).toByte()
            dest[3] = channelId.toByte()
            writeLongBE(dest, 4, counter)
        }

        fun writeLongBE(dest: ByteArray, offset: Int, value: Long) {
            dest[offset] = (value ushr 56).toByte()
            dest[offset + 1] = (value ushr 48).toByte()
            dest[offset + 2] = (value ushr 40).toByte()
            dest[offset + 3] = (value ushr 32).toByte()
            dest[offset + 4] = (value ushr 24).toByte()
            dest[offset + 5] = (value ushr 16).toByte()
            dest[offset + 6] = (value ushr 8).toByte()
            dest[offset + 7] = value.toByte()
        }

        fun readLongBE(src: ByteArray, offset: Int): Long {
            return ((src[offset].toLong() and 0xFFL) shl 56) or
                ((src[offset + 1].toLong() and 0xFFL) shl 48) or
                ((src[offset + 2].toLong() and 0xFFL) shl 40) or
                ((src[offset + 3].toLong() and 0xFFL) shl 32) or
                ((src[offset + 4].toLong() and 0xFFL) shl 24) or
                ((src[offset + 5].toLong() and 0xFFL) shl 16) or
                ((src[offset + 6].toLong() and 0xFFL) shl 8) or
                (src[offset + 7].toLong() and 0xFFL)
        }
    }
}
