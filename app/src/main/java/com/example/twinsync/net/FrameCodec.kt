package com.example.twinsync.net

import com.example.twinsync.crypto.PacketCipher
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException

class FrameException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class WireFrame(
    val type: Byte,
    val payload: ByteArray
)

/**
 * Framed binary wire codec:
 *   [4-byte big-endian body length][1-byte message type][body]
 *
 * The 5-byte header (length + type) is passed as AES-256-GCM AAD on post-auth frames.
 * Enforces strict frame bounds (4 KB pre-auth, 64 KB post-auth) and rejects zero-length frames.
 * Reusable internal scratch buffers avoid repeated large allocations on low-RAM Go devices.
 */
class FrameCodec(
    private val maxPreAuthBytes: Int = MAX_PRE_AUTH_LENGTH,
    private val maxPostAuthBytes: Int = MAX_POST_AUTH_LENGTH
) {
    private val readHeader = ByteArray(HEADER_SIZE)
    private val writeHeader = ByteArray(HEADER_SIZE)
    private var readScratch: ByteArray? = null

    private fun borrowReadBuffer(requiredSize: Int, limit: Int): ByteArray {
        val current = readScratch
        if (current != null && current.size >= requiredSize) {
            return current
        }
        val allocSize = minOf(maxOf(requiredSize, 4096), limit)
        return ByteArray(allocSize).also { readScratch = it }
    }

    @Throws(IOException::class)
    fun writePreAuth(out: OutputStream, type: Byte, body: ByteArray) {
        if (!ProtocolTypes.isPreAuthType(type)) {
            throw FrameException("Non-handshake type 0x${(type.toInt() and 0xFF).toString(16)} forbidden in pre-auth")
        }
        if (body.isEmpty() || body.size > maxPreAuthBytes) {
            throw FrameException("Invalid pre-auth body length: ${body.size}")
        }
        encodeHeader(writeHeader, body.size, type)
        out.write(writeHeader, 0, HEADER_SIZE)
        out.write(body, 0, body.size)
        out.flush()
    }

    @Throws(IOException::class)
    fun readPreAuth(inp: InputStream): WireFrame {
        readFullyOrThrow(inp, readHeader, HEADER_SIZE)
        val length = decodeLength(readHeader)
        val type = readHeader[4]
        if (length <= 0 || length > maxPreAuthBytes) {
            throw FrameException("Invalid pre-auth frame length: $length (limit=$maxPreAuthBytes)")
        }
        if (!ProtocolTypes.isPreAuthType(type)) {
            throw FrameException("Disallowed pre-auth frame type: 0x${(type.toInt() and 0xFF).toString(16)}")
        }
        val scratch = borrowReadBuffer(length, maxPreAuthBytes)
        readFullyOrThrow(inp, scratch, length)
        return WireFrame(type, scratch.copyOf(length))
    }

    @Throws(IOException::class, GeneralSecurityException::class)
    fun writeEncrypted(out: OutputStream, cipher: PacketCipher, type: Byte, plaintext: ByteArray) {
        if (ProtocolTypes.isPreAuthType(type)) {
            throw FrameException("Handshake frame type forbidden after authentication")
        }
        val sealedLen = plaintext.size + PacketCipher.OVERHEAD_BYTES
        if (sealedLen <= 0 || sealedLen > maxPostAuthBytes) {
            throw FrameException("Post-auth frame length out of bounds: $sealedLen")
        }
        encodeHeader(writeHeader, sealedLen, type)
        val sealed = cipher.seal(plaintext, writeHeader)
        if (sealed.size != sealedLen) {
            throw FrameException("Cipher length mismatch: expected $sealedLen, got ${sealed.size}")
        }
        out.write(writeHeader, 0, HEADER_SIZE)
        out.write(sealed, 0, sealed.size)
        out.flush()
    }

    @Throws(IOException::class, GeneralSecurityException::class)
    fun readEncrypted(inp: InputStream, cipher: PacketCipher): WireFrame {
        readFullyOrThrow(inp, readHeader, HEADER_SIZE)
        val length = decodeLength(readHeader)
        val type = readHeader[4]
        if (length < PacketCipher.OVERHEAD_BYTES || length > maxPostAuthBytes) {
            throw FrameException("Invalid post-auth frame length: $length (limit=$maxPostAuthBytes)")
        }
        if (ProtocolTypes.isPreAuthType(type)) {
            throw FrameException("Pre-auth frame type rejected on authenticated channel")
        }
        val scratch = borrowReadBuffer(length, maxPostAuthBytes)
        readFullyOrThrow(inp, scratch, length)
        val body = scratch.copyOf(length)
        val plaintext = try {
            cipher.open(body, readHeader)
        } catch (e: GeneralSecurityException) {
            throw FrameException("Frame authentication or replay check failed: ${e.message}", e)
        }
        return WireFrame(type, plaintext)
    }

    companion object {
        const val HEADER_SIZE = 5
        const val MAX_PRE_AUTH_LENGTH = 4 * 1024
        const val MAX_POST_AUTH_LENGTH = 64 * 1024

        fun encodeHeader(dest: ByteArray, length: Int, type: Byte) {
            dest[0] = (length ushr 24).toByte()
            dest[1] = (length ushr 16).toByte()
            dest[2] = (length ushr 8).toByte()
            dest[3] = length.toByte()
            dest[4] = type
        }

        fun decodeLength(header: ByteArray): Int {
            return ((header[0].toInt() and 0xFF) shl 24) or
                ((header[1].toInt() and 0xFF) shl 16) or
                ((header[2].toInt() and 0xFF) shl 8) or
                (header[3].toInt() and 0xFF)
        }

        private fun readFullyOrThrow(inp: InputStream, dest: ByteArray, length: Int) {
            var offset = 0
            while (offset < length) {
                val n = inp.read(dest, offset, length - offset)
                if (n < 0) {
                    throw EOFException("Stream ended after $offset of $length bytes")
                }
                offset += n
            }
        }
    }
}
