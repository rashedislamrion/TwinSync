package com.example.twinsync.stream

import com.example.twinsync.crypto.PacketCipher
import java.security.GeneralSecurityException
import java.util.concurrent.ArrayBlockingQueue

/**
 * UDP media datagram format (strictly <= 1200 bytes to prevent IP fragmentation on hotspots):
 *
 * Clear header (27 bytes, authenticated as AEAD AAD):
 *   [0]      type            (0x01 VIDEO_FRAGMENT, 0x02 HELLO, 0x03 KEEPALIVE)
 *   [1]      version         (0x01)
 *   [2..5]   streamId        (Int BE)
 *   [6..13]  counter         (Long BE, explicit packet counter used in AES-GCM nonce)
 *   [14..17] frameSeq        (Int BE)
 *   [18..19] fragIndex       (UShort BE)
 *   [20..21] fragCount       (UShort BE)
 *   [22]     flags           (bit0=KEYFRAME, bit1=CONFIG_REPEAT, bit2=LAST_FRAG)
 *   [23..26] ptsMicrosLow32  (Int BE)
 *
 * Encrypted body:
 *   [27 .. 27 + payloadLen + 16 - 1] AES-256-GCM ciphertext || 16-byte auth tag
 */
object StreamDatagram {
    const val VERSION: Byte = 0x01

    const val TYPE_VIDEO_FRAGMENT: Byte = 0x01
    const val TYPE_HELLO: Byte = 0x02
    const val TYPE_KEEPALIVE: Byte = 0x03
    const val TYPE_AUDIO_PACKET: Byte = 0x04
    const val TYPE_NACK: Byte = 0x05

    const val FLAG_KEYFRAME: Int = 1 shl 0
    const val FLAG_CONFIG_REPEAT: Int = 1 shl 1
    const val FLAG_LAST_FRAG: Int = 1 shl 2

    const val HEADER_BYTES = 27
    const val COUNTER_OFFSET = 6
    const val TAG_BYTES = PacketCipher.TAG_BYTES // 16
    const val MAX_DATAGRAM_BYTES = 1200
    const val MAX_PAYLOAD_BYTES = MAX_DATAGRAM_BYTES - HEADER_BYTES - TAG_BYTES // 1157
    const val MIN_DATAGRAM_BYTES = HEADER_BYTES + TAG_BYTES // 43

    data class ParsedHeader(
        var type: Byte = 0,
        var version: Byte = 0,
        var streamId: Int = 0,
        var counter: Long = 0L,
        var frameSeq: Int = 0,
        var fragIndex: Int = 0,
        var fragCount: Int = 0,
        var flags: Int = 0,
        var ptsMicrosLow32: Int = 0
    ) {
        val isKeyframe: Boolean get() = (flags and FLAG_KEYFRAME) != 0
        val isConfigRepeat: Boolean get() = (flags and FLAG_CONFIG_REPEAT) != 0
        val isLastFrag: Boolean get() = (flags and FLAG_LAST_FRAG) != 0
    }

    fun writeHeader(
        dest: ByteArray,
        offset: Int,
        type: Byte,
        streamId: Int,
        frameSeq: Int,
        fragIndex: Int,
        fragCount: Int,
        flags: Int,
        ptsMicrosLow32: Int
    ) {
        dest[offset] = type
        dest[offset + 1] = VERSION
        writeIntBE(dest, offset + 2, streamId)
        // [6..13] counter is written by PacketCipher.sealDetached
        writeIntBE(dest, offset + 14, frameSeq)
        dest[offset + 18] = (fragIndex ushr 8).toByte()
        dest[offset + 19] = fragIndex.toByte()
        dest[offset + 20] = (fragCount ushr 8).toByte()
        dest[offset + 21] = fragCount.toByte()
        dest[offset + 22] = flags.toByte()
        writeIntBE(dest, offset + 23, ptsMicrosLow32)
    }

    fun parseHeader(src: ByteArray, offset: Int, length: Int, out: ParsedHeader): Boolean {
        if (length < MIN_DATAGRAM_BYTES || length > MAX_DATAGRAM_BYTES) return false
        val version = src[offset + 1]
        if (version != VERSION) return false
        out.type = src[offset]
        out.version = version
        out.streamId = readIntBE(src, offset + 2)
        out.counter = PacketCipher.readLongBE(src, offset + COUNTER_OFFSET)
        out.frameSeq = readIntBE(src, offset + 14)
        out.fragIndex = ((src[offset + 18].toInt() and 0xFF) shl 8) or (src[offset + 19].toInt() and 0xFF)
        out.fragCount = ((src[offset + 20].toInt() and 0xFF) shl 8) or (src[offset + 21].toInt() and 0xFF)
        out.flags = src[offset + 22].toInt() and 0xFF
        out.ptsMicrosLow32 = readIntBE(src, offset + 23)
        return true
    }

    /**
     * Allocation-free seal of a datagram into [outPacket] (must be >= [MAX_DATAGRAM_BYTES]).
     * Returns total datagram length in bytes.
     */
    fun sealInto(
        cipher: PacketCipher,
        type: Byte,
        streamId: Int,
        frameSeq: Int,
        fragIndex: Int,
        fragCount: Int,
        flags: Int,
        ptsMicrosLow32: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLen: Int,
        outPacket: ByteArray
    ): Int {
        require(payloadLen in 0..MAX_PAYLOAD_BYTES) {
            "Datagram payload $payloadLen exceeds MAX_PAYLOAD_BYTES ($MAX_PAYLOAD_BYTES)"
        }
        require(outPacket.size >= HEADER_BYTES + payloadLen + TAG_BYTES) {
            "Output buffer too small"
        }
        writeHeader(
            dest = outPacket,
            offset = 0,
            type = type,
            streamId = streamId,
            frameSeq = frameSeq,
            fragIndex = fragIndex,
            fragCount = fragCount,
            flags = flags,
            ptsMicrosLow32 = ptsMicrosLow32
        )
        val cipherLen = cipher.sealDetached(
            plaintext = payload,
            plainOffset = payloadOffset,
            plainLen = payloadLen,
            header = outPacket,
            headerOffset = 0,
            headerLen = HEADER_BYTES,
            counterOffsetInHeader = COUNTER_OFFSET,
            outDest = outPacket,
            outOffset = HEADER_BYTES
        )
        return HEADER_BYTES + cipherLen
    }

    /**
     * Allocation-free open/verify of a received datagram.
     * Parses header into [outHeader] and writes decrypted plaintext into [outPlaintext] at [outOffset].
     * Throws [GeneralSecurityException] on AEAD/replay failure or malformed packet.
     */
    fun openInto(
        cipher: PacketCipher,
        packet: ByteArray,
        packetOffset: Int,
        packetLen: Int,
        expectedStreamId: Int,
        outHeader: ParsedHeader,
        outPlaintext: ByteArray,
        outOffset: Int = 0
    ): Int {
        if (!parseHeader(packet, packetOffset, packetLen, outHeader)) {
            throw GeneralSecurityException("Invalid datagram header or length: $packetLen")
        }
        if (outHeader.streamId != expectedStreamId) {
            throw GeneralSecurityException("Stream ID mismatch")
        }
        val cipherLen = packetLen - HEADER_BYTES
        if (cipherLen < TAG_BYTES) {
            throw GeneralSecurityException("Truncated datagram body")
        }
        return cipher.openDetached(
            counter = outHeader.counter,
            cipherSrc = packet,
            cipherOffset = packetOffset + HEADER_BYTES,
            cipherLen = cipherLen,
            header = packet,
            headerOffset = packetOffset,
            headerLen = HEADER_BYTES,
            outDest = outPlaintext,
            outOffset = outOffset
        )
    }

    fun writeIntBE(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value ushr 24).toByte()
        dest[offset + 1] = (value ushr 16).toByte()
        dest[offset + 2] = (value ushr 8).toByte()
        dest[offset + 3] = value.toByte()
    }

    fun readIntBE(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)
    }
}

/**
 * Fixed-size preallocated pool of 1200-byte datagram buffers to eliminate per-packet GC pressure.
 */
class DatagramBufferPool(
    capacity: Int = 32,
    private val bufferSize: Int = StreamDatagram.MAX_DATAGRAM_BYTES
) {
    private val pool = ArrayBlockingQueue<ByteArray>(capacity)

    init {
        repeat(capacity) {
            pool.offer(ByteArray(bufferSize))
        }
    }

    fun borrow(): ByteArray = pool.poll() ?: ByteArray(bufferSize)

    fun release(buffer: ByteArray) {
        if (buffer.size == bufferSize) {
            pool.offer(buffer)
        }
    }
}
