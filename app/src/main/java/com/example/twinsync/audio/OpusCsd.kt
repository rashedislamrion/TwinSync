package com.example.twinsync.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin parser and generator for Opus Codec-Specific Data (CSD) buffers
 * required by Android MediaCodec Opus decoder:
 *
 * - csd-0: 19-byte OpusHead identification header (RFC 7845)
 * - csd-1: 8-byte little-endian long: Codec delay (pre-skip) in nanoseconds at 48 kHz
 * - csd-2: 8-byte little-endian long: Seek pre-roll in nanoseconds (standard 80,000,000 ns = 80 ms)
 */
data class OpusCsdBuffers(
    val csd0: ByteArray,
    val csd1: ByteArray,
    val csd2: ByteArray,
    val preSkipNs: Long,
    val seekPreRollNs: Long = OpusCsd.DEFAULT_SEEK_PREROLL_NS
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpusCsdBuffers) return false
        return csd0.contentEquals(other.csd0) &&
            csd1.contentEquals(other.csd1) &&
            csd2.contentEquals(other.csd2) &&
            preSkipNs == other.preSkipNs &&
            seekPreRollNs == other.seekPreRollNs
    }

    override fun hashCode(): Int {
        var result = csd0.contentHashCode()
        result = 31 * result + csd1.contentHashCode()
        result = 31 * result + csd2.contentHashCode()
        result = 31 * result + preSkipNs.hashCode()
        result = 31 * result + seekPreRollNs.hashCode()
        return result
    }
}

object OpusCsd {

    const val OPUS_HEAD_SIZE = 19
    const val DEFAULT_SEEK_PREROLL_NS = 80_000_000L // 80 ms
    const val SAMPLE_RATE_HZ = 48000L
    private val OPUS_MAGIC = byteArrayOf(0x4F, 0x70, 0x75, 0x73, 0x48, 0x65, 0x61, 0x64) // "OpusHead"

    /**
     * Checks if [data] starts with the 8-byte "OpusHead" magic.
     */
    fun isOpusHead(data: ByteArray): Boolean {
        if (data.size < 8) return false
        for (i in 0 until 8) {
            if (data[i] != OPUS_MAGIC[i]) return false
        }
        return true
    }

    /**
     * Extracts pre-skip samples from byte 10..11 of [opusHead] (little-endian uint16).
     */
    fun parsePreSkipSamples(opusHead: ByteArray): Int {
        require(opusHead.size >= 12) { "OpusHead must be at least 12 bytes, got ${opusHead.size}" }
        require(isOpusHead(opusHead)) { "Invalid OpusHead magic" }
        return (opusHead[10].toInt() and 0xFF) or ((opusHead[11].toInt() and 0xFF) shl 8)
    }

    /**
     * Converts pre-skip samples to nanoseconds at 48,000 Hz.
     */
    fun preSkipSamplesToNanoseconds(preSkipSamples: Int): Long {
        return (preSkipSamples.toLong() * 1_000_000_000L) / SAMPLE_RATE_HZ
    }

    /**
     * Encodes a 64-bit long into an 8-byte little-endian byte array.
     */
    fun encodeLongLe(value: Long): ByteArray {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong(value)
        return buf.array()
    }

    /**
     * Decodes an 8-byte little-endian byte array into a 64-bit long.
     */
    fun decodeLongLe(bytes: ByteArray, offset: Int = 0): Long {
        require(bytes.size >= offset + 8) { "Need at least 8 bytes, got ${bytes.size - offset}" }
        val buf = ByteBuffer.wrap(bytes, offset, 8).order(ByteOrder.LITTLE_ENDIAN)
        return buf.long
    }

    /**
     * Creates standard 19-byte RFC 7845 OpusHead header.
     */
    fun createStandardOpusHead(
        preSkipSamples: Int = 312,
        sampleRate: Int = 48000,
        channels: Int = 2
    ): ByteArray {
        val head = ByteArray(OPUS_HEAD_SIZE)
        System.arraycopy(OPUS_MAGIC, 0, head, 0, 8)
        head[8] = 1 // Version 1
        head[9] = channels.coerceIn(1, 2).toByte()
        // Pre-skip (little-endian u16)
        head[10] = (preSkipSamples and 0xFF).toByte()
        head[11] = ((preSkipSamples ushr 8) and 0xFF).toByte()
        // Sample rate (little-endian u32)
        head[12] = (sampleRate and 0xFF).toByte()
        head[13] = ((sampleRate ushr 8) and 0xFF).toByte()
        head[14] = ((sampleRate ushr 16) and 0xFF).toByte()
        head[15] = ((sampleRate ushr 24) and 0xFF).toByte()
        // Output gain = 0 (int16 LE)
        head[16] = 0
        head[17] = 0
        // Mapping family = 0
        head[18] = 0
        return head
    }

    /**
     * Builds complete csd-0, csd-1, csd-2 buffers bit-exactly from [opusHead].
     */
    fun buildCsdBuffers(opusHead: ByteArray): OpusCsdBuffers {
        val safeHead = if (isOpusHead(opusHead)) {
            opusHead
        } else {
            createStandardOpusHead()
        }
        val preSkipSamples = parsePreSkipSamples(safeHead)
        val preSkipNs = preSkipSamplesToNanoseconds(preSkipSamples)
        val csd1 = encodeLongLe(preSkipNs)
        val csd2 = encodeLongLe(DEFAULT_SEEK_PREROLL_NS)
        return OpusCsdBuffers(
            csd0 = safeHead,
            csd1 = csd1,
            csd2 = csd2,
            preSkipNs = preSkipNs,
            seekPreRollNs = DEFAULT_SEEK_PREROLL_NS
        )
    }
}
