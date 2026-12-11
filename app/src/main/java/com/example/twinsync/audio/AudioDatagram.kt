package com.example.twinsync.audio

import com.example.twinsync.crypto.PacketCipher
import com.example.twinsync.stream.StreamDatagram

/**
 * Transport helpers for 0x04 AUDIO_PACKET UDP datagrams:
 * - 27-byte authenticated clear header (bound as AEAD AAD)
 * - Explicit 8-byte monotonic counter inside header (bytes 6..13)
 * - Independent HKDF key and channel ID, 256-entry replay window
 * - One encoded audio frame per datagram (strictly <= 1200 bytes)
 */
data class ParsedAudioHeader(
    var streamId: Int = 0,
    var counter: Long = 0L,
    var audioSeq: Int = 0,
    var flags: Int = 0,
    var ptsMicrosLow32: Int = 0
)

object AudioDatagram {

    const val TYPE_AUDIO_PACKET: Byte = 0x04
    const val HEADER_BYTES = StreamDatagram.HEADER_BYTES // 27
    const val TAG_BYTES = PacketCipher.TAG_BYTES // 16
    const val MAX_DATAGRAM_BYTES = StreamDatagram.MAX_DATAGRAM_BYTES // 1200
    const val MAX_AUDIO_PAYLOAD_BYTES = MAX_DATAGRAM_BYTES - HEADER_BYTES - TAG_BYTES // 1157

    fun writeHeader(
        dest: ByteArray,
        offset: Int,
        streamId: Int,
        audioSeq: Int,
        flags: Int,
        ptsMicrosLow32: Int
    ) {
        dest[offset] = TYPE_AUDIO_PACKET
        dest[offset + 1] = StreamDatagram.VERSION
        StreamDatagram.writeIntBE(dest, offset + 2, streamId)
        // [6..13] counter is written by PacketCipher.sealDetached
        StreamDatagram.writeIntBE(dest, offset + 14, audioSeq)
        dest[offset + 18] = 0
        dest[offset + 19] = 0
        dest[offset + 20] = 0
        dest[offset + 21] = 0
        dest[offset + 22] = flags.toByte()
        StreamDatagram.writeIntBE(dest, offset + 23, ptsMicrosLow32)
    }

    fun parseHeader(src: ByteArray, offset: Int, length: Int, out: ParsedAudioHeader): Boolean {
        if (length < HEADER_BYTES + TAG_BYTES || length > MAX_DATAGRAM_BYTES) return false
        if (src[offset] != TYPE_AUDIO_PACKET) return false
        if (src[offset + 1] != StreamDatagram.VERSION) return false

        out.streamId = StreamDatagram.readIntBE(src, offset + 2)
        out.counter = PacketCipher.readLongBE(src, offset + StreamDatagram.COUNTER_OFFSET)
        out.audioSeq = StreamDatagram.readIntBE(src, offset + 14)
        out.flags = src[offset + 22].toInt() and 0xFF
        out.ptsMicrosLow32 = StreamDatagram.readIntBE(src, offset + 23)
        return true
    }

    /**
     * Packs and encrypts an audio frame into [outPacket] (must be >= [MAX_DATAGRAM_BYTES]).
     * Returns total datagram length in bytes.
     */
    fun packAndSeal(
        cipher: PacketCipher,
        streamId: Int,
        audioSeq: Int,
        flags: Int,
        ptsMicrosLow32: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLength: Int,
        outPacket: ByteArray,
        outOffset: Int = 0
    ): Int {
        require(payloadLength in 0..MAX_AUDIO_PAYLOAD_BYTES) {
            "Audio payload too large: $payloadLength > $MAX_AUDIO_PAYLOAD_BYTES"
        }
        writeHeader(outPacket, outOffset, streamId, audioSeq, flags, ptsMicrosLow32)
        val ciphertextLen = cipher.sealDetached(
            plaintext = payload,
            plainOffset = payloadOffset,
            plainLen = payloadLength,
            header = outPacket,
            headerOffset = outOffset,
            headerLen = HEADER_BYTES,
            counterOffsetInHeader = StreamDatagram.COUNTER_OFFSET,
            outDest = outPacket,
            outOffset = outOffset + HEADER_BYTES
        )
        return HEADER_BYTES + ciphertextLen
    }

    /**
     * Authenticates and decrypts an incoming datagram.
     * Returns decrypted audio payload length in bytes.
     */
    fun openAndUnpack(
        cipher: PacketCipher,
        packet: ByteArray,
        offset: Int,
        length: Int,
        headerOut: ParsedAudioHeader,
        outPayload: ByteArray,
        outPayloadOffset: Int = 0
    ): Int {
        if (!parseHeader(packet, offset, length, headerOut)) {
            throw IllegalArgumentException("Malformed audio datagram header")
        }
        val ciphertextLen = length - HEADER_BYTES
        return cipher.openDetached(
            counter = headerOut.counter,
            cipherSrc = packet,
            cipherOffset = offset + HEADER_BYTES,
            cipherLen = ciphertextLen,
            header = packet,
            headerOffset = offset,
            headerLen = HEADER_BYTES,
            outDest = outPayload,
            outOffset = outPayloadOffset
        )
    }
}
