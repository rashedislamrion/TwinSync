package com.example.twinsync.net

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Compact binary control & handshake protocol definitions.
 * Uses DataInput/DataOutput with length-prefixed bounded UTF-8 strings (no JSON).
 */
object ProtocolTypes {
    // Post-auth control messages (0x01..0x0F)
    const val HELLO: Byte = 0x01
    const val PING: Byte = 0x02
    const val PONG: Byte = 0x03
    const val BYE: Byte = 0x04
    const val DEVICE_STATE_UPDATE: Byte = 0x05
    const val SWAP_ROLES: Byte = 0x06

    // Reserved ranges for Prompts 3-5
    val RANGE_CONTROL = 0x01..0x0F
    val RANGE_NOTIFICATIONS = 0x10..0x1F
    val RANGE_STREAM_CONTROL = 0x20..0x2F
    val RANGE_REMOTE_INPUT = 0x30..0x3F

    // Pre-auth handshake messages (0x70..0x7F) - plaintext ONLY during pre-auth
    const val PAIR_INIT: Byte = 0x70
    const val PAIR_COMMIT: Byte = 0x71
    const val PAIR_NONCE: Byte = 0x72
    const val PAIR_REVEAL: Byte = 0x73
    const val PAIR_CONFIRM: Byte = 0x74
    const val PAIR_ABORT: Byte = 0x75
    const val PAIR_QR_PROOF: Byte = 0x76
    const val PAIR_QR_ACK: Byte = 0x77

    const val AUTH_HELLO: Byte = 0x78
    const val AUTH_CHALLENGE: Byte = 0x79
    const val AUTH_RESPONSE: Byte = 0x7A
    const val AUTH_OK: Byte = 0x7B
    const val AUTH_FAIL: Byte = 0x7C

    val RANGE_PRE_AUTH = 0x70..0x7F

    fun isPreAuthType(type: Byte): Boolean = (type.toInt() and 0xFF) in RANGE_PRE_AUTH
    fun isControlType(type: Byte): Boolean = (type.toInt() and 0xFF) in RANGE_CONTROL
    fun isPriorityType(type: Byte): Boolean {
        val v = type.toInt() and 0xFF
        return v in RANGE_CONTROL || v in RANGE_REMOTE_INPUT || v == 0x20 || v == 0x21 || v == 0x22 || v == 0x23 || v == 0x26
    }
}

data class SwapRolesMessage(
    val op: Byte,
    val hostListenPort: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(5)
        val out = DataOutputStream(baos)
        out.writeByte(op.toInt())
        out.writeInt(hostListenPort)
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        const val OP_REQUEST: Byte = 1
        const val OP_ACK: Byte = 2

        fun decode(payload: ByteArray): SwapRolesMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val op = inp.readByte()
            val port = inp.readInt()
            return SwapRolesMessage(op, port)
        }
    }
}

object Capabilities {
    const val NOTIFICATIONS = 1 shl 0
    const val SCREEN_MIRROR = 1 shl 1
    const val AUDIO_CAPTURE = 1 shl 2
    const val REMOTE_TOUCH = 1 shl 3
}

data class HelloMessage(
    val deviceId: String,
    val displayName: String,
    val model: String,
    val appVersion: String,
    val role: Byte, // 1 = Controller, 2 = Host
    val capabilities: Int,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val densityDpi: Int,
    val rotation: Int,
    val batteryPercent: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(192)
        val out = DataOutputStream(baos)
        BinaryCodec.writeBoundedUtf8(out, deviceId, MAX_ID_BYTES)
        BinaryCodec.writeBoundedUtf8(out, displayName, MAX_NAME_BYTES)
        BinaryCodec.writeBoundedUtf8(out, model, MAX_MODEL_BYTES)
        BinaryCodec.writeBoundedUtf8(out, appVersion, MAX_VERSION_BYTES)
        out.writeByte(role.toInt())
        out.writeInt(capabilities)
        out.writeInt(screenWidthPx)
        out.writeInt(screenHeightPx)
        out.writeInt(densityDpi)
        out.writeByte(rotation)
        out.writeByte(batteryPercent.coerceIn(-1, 100))
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        const val ROLE_CONTROLLER: Byte = 1
        const val ROLE_HOST: Byte = 2
        private const val MAX_ID_BYTES = 64
        private const val MAX_NAME_BYTES = 64
        private const val MAX_MODEL_BYTES = 64
        private const val MAX_VERSION_BYTES = 32

        fun decode(payload: ByteArray): HelloMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return HelloMessage(
                deviceId = BinaryCodec.readBoundedUtf8(inp, MAX_ID_BYTES),
                displayName = BinaryCodec.readBoundedUtf8(inp, MAX_NAME_BYTES),
                model = BinaryCodec.readBoundedUtf8(inp, MAX_MODEL_BYTES),
                appVersion = BinaryCodec.readBoundedUtf8(inp, MAX_VERSION_BYTES),
                role = inp.readByte(),
                capabilities = inp.readInt(),
                screenWidthPx = inp.readInt(),
                screenHeightPx = inp.readInt(),
                densityDpi = inp.readInt(),
                rotation = inp.readByte().toInt(),
                batteryPercent = inp.readByte().toInt()
            )
        }
    }
}

data class PingPongMessage(
    val timestampMs: Long,
    val seq: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(12)
        val out = DataOutputStream(baos)
        out.writeLong(timestampMs)
        out.writeInt(seq)
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): PingPongMessage {
            if (payload.size < 12) throw EOFException("Truncated PING/PONG")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return PingPongMessage(inp.readLong(), inp.readInt())
        }
    }
}

data class ByeMessage(
    val reasonCode: Byte = REASON_USER_DISCONNECT
) {
    fun encode(): ByteArray = byteArrayOf(reasonCode)

    companion object {
        const val REASON_USER_DISCONNECT: Byte = 0
        const val REASON_REKEY_REQUIRED: Byte = 1
        const val REASON_ROLE_SWITCH: Byte = 2

        fun decode(payload: ByteArray): ByeMessage {
            if (payload.isEmpty()) throw EOFException("Empty BYE")
            return ByeMessage(payload[0])
        }
    }
}

data class DeviceStateUpdateMessage(
    val batteryPercent: Int,
    val rotation: Int,
    val screenOn: Boolean,
    val screenWidthPx: Int,
    val screenHeightPx: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(11)
        val out = DataOutputStream(baos)
        out.writeByte(batteryPercent.coerceIn(-1, 100))
        out.writeByte(rotation)
        out.writeBoolean(screenOn)
        out.writeInt(screenWidthPx)
        out.writeInt(screenHeightPx)
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): DeviceStateUpdateMessage {
            if (payload.size < 11) throw EOFException("Truncated DEVICE_STATE_UPDATE")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return DeviceStateUpdateMessage(
                batteryPercent = inp.readByte().toInt(),
                rotation = inp.readByte().toInt(),
                screenOn = inp.readBoolean(),
                screenWidthPx = inp.readInt(),
                screenHeightPx = inp.readInt()
            )
        }
    }
}

object BinaryCodec {
    fun writeBoundedUtf8(out: DataOutputStream, text: String, maxBytes: Int) {
        val raw = text.toByteArray(StandardCharsets.UTF_8)
        val len = minOf(raw.size, maxBytes)
        out.writeShort(len)
        if (len > 0) {
            out.write(raw, 0, len)
        }
    }

    fun readBoundedUtf8(inp: DataInputStream, maxBytes: Int): String {
        val len = inp.readUnsignedShort()
        if (len > maxBytes) {
            throw IllegalArgumentException("String length $len exceeds bound $maxBytes")
        }
        val buf = ByteArray(len)
        if (len > 0) {
            inp.readFully(buf)
        }
        return String(buf, StandardCharsets.UTF_8)
    }

    fun writeFixedBytes(out: DataOutputStream, bytes: ByteArray, expectedLen: Int) {
        require(bytes.size == expectedLen) { "Expected $expectedLen bytes, got ${bytes.size}" }
        out.write(bytes)
    }

    fun readFixedBytes(inp: DataInputStream, expectedLen: Int): ByteArray {
        val buf = ByteArray(expectedLen)
        inp.readFully(buf)
        return buf
    }
}

data class IncomingMessage(
    val type: Byte,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IncomingMessage) return false
        return type == other.type && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * type.toInt() + payload.contentHashCode()
}

/**
 * Allows future feature modules (Notifications, Stream Control, Remote Input)
 * to subscribe to decrypted frames by message type range.
 */
class MessageDispatcher {

    private data class Registration(
        val range: IntRange,
        val handler: suspend (IncomingMessage) -> Unit
    )

    private val registrations = CopyOnWriteArrayList<Registration>()

    fun registerRange(range: IntRange, handler: suspend (IncomingMessage) -> Unit): () -> Unit {
        val reg = Registration(range, handler)
        registrations.add(reg)
        return { registrations.remove(reg) }
    }

    fun registerType(type: Byte, handler: suspend (IncomingMessage) -> Unit): () -> Unit {
        val code = type.toInt() and 0xFF
        return registerRange(code..code, handler)
    }

    suspend fun dispatch(message: IncomingMessage) {
        val code = message.type.toInt() and 0xFF
        for (reg in registrations) {
            if (code in reg.range) {
                reg.handler(message)
            }
        }
    }
}
