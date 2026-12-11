package com.example.twinsync.notif

import com.example.twinsync.net.BinaryCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * Compact binary notification bridge protocol using reserved message types 0x10..0x1F.
 * Every encoded packet is strictly bounded under 2 KB (max 0x10 packet ~940 bytes).
 */
object NotifTypes {
    const val NOTIF_POSTED: Byte = 0x10
    const val NOTIF_REMOVED: Byte = 0x11
    const val NOTIF_ACTION: Byte = 0x12
    const val NOTIF_ACK: Byte = 0x13
    const val MUTE_APP: Byte = 0x14

    const val FLAG_IS_CALL = 1 shl 0
    const val FLAG_HAS_REPLY = 1 shl 1
    const val FLAG_IS_REPLAY = 1 shl 2

    const val ACTION_DISMISS: Byte = 1
    const val ACTION_REPLY: Byte = 2
    const val ACTION_OPEN: Byte = 3

    const val ACK_OK: Byte = 0
    const val ACK_NOT_FOUND: Byte = 1
    const val ACK_REPLY_FAILED: Byte = 2
    const val ACK_NOT_AVAILABLE: Byte = 3

    const val MAX_PACKET_BYTES = 2048
}

data class NotifPostedMessage(
    val hostNotifId: Int,
    val pkg: String,
    val appName: String,
    val title: String,
    val body: String,
    val timeMs: Long,
    val flags: Int
) {
    val isCall: Boolean get() = (flags and NotifTypes.FLAG_IS_CALL) != 0
    val hasReply: Boolean get() = (flags and NotifTypes.FLAG_HAS_REPLY) != 0
    val isReplay: Boolean get() = (flags and NotifTypes.FLAG_IS_REPLAY) != 0

    fun encode(): ByteArray {
        val safePkg = Utf8Truncator.truncate(pkg, Utf8Truncator.MAX_PKG_BYTES)
        val safeApp = Utf8Truncator.truncate(appName, Utf8Truncator.MAX_APP_NAME_BYTES)
        val safeTitle = Utf8Truncator.truncate(title, Utf8Truncator.MAX_TITLE_BYTES)
        val safeBody = Utf8Truncator.truncate(body, Utf8Truncator.MAX_BODY_BYTES)

        val baos = ByteArrayOutputStream(256)
        val out = DataOutputStream(baos)
        out.writeInt(hostNotifId)
        BinaryCodec.writeBoundedUtf8(out, safePkg, Utf8Truncator.MAX_PKG_BYTES)
        BinaryCodec.writeBoundedUtf8(out, safeApp, Utf8Truncator.MAX_APP_NAME_BYTES)
        BinaryCodec.writeBoundedUtf8(out, safeTitle, Utf8Truncator.MAX_TITLE_BYTES)
        BinaryCodec.writeBoundedUtf8(out, safeBody, Utf8Truncator.MAX_BODY_BYTES)
        out.writeLong(timeMs)
        out.writeByte(flags and 0xFF)
        out.flush()
        val bytes = baos.toByteArray()
        check(bytes.size <= NotifTypes.MAX_PACKET_BYTES) {
            "Encoded NOTIF_POSTED exceeds 2 KB limit: ${bytes.size}"
        }
        return bytes
    }

    companion object {
        fun decode(payload: ByteArray): NotifPostedMessage {
            require(payload.size <= NotifTypes.MAX_PACKET_BYTES) { "NOTIF_POSTED exceeds 2 KB" }
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val id = inp.readInt()
            val pkg = BinaryCodec.readBoundedUtf8(inp, Utf8Truncator.MAX_PKG_BYTES)
            val appName = BinaryCodec.readBoundedUtf8(inp, Utf8Truncator.MAX_APP_NAME_BYTES)
            val title = BinaryCodec.readBoundedUtf8(inp, Utf8Truncator.MAX_TITLE_BYTES)
            val body = BinaryCodec.readBoundedUtf8(inp, Utf8Truncator.MAX_BODY_BYTES)
            val timeMs = inp.readLong()
            val flags = inp.readUnsignedByte()
            return NotifPostedMessage(id, pkg, appName, title, body, timeMs, flags)
        }
    }
}

data class NotifRemovedMessage(
    val hostNotifId: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(4)
        DataOutputStream(baos).writeInt(hostNotifId)
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): NotifRemovedMessage {
            if (payload.size < 4) throw EOFException("Truncated NOTIF_REMOVED")
            return NotifRemovedMessage(DataInputStream(ByteArrayInputStream(payload)).readInt())
        }
    }
}

data class NotifActionMessage(
    val hostNotifId: Int,
    val action: Byte,
    val replyText: String = ""
) {
    fun encode(): ByteArray {
        val safeReply = Utf8Truncator.truncate(replyText, Utf8Truncator.MAX_REPLY_BYTES)
        val baos = ByteArrayOutputStream(64)
        val out = DataOutputStream(baos)
        out.writeInt(hostNotifId)
        out.writeByte(action.toInt())
        BinaryCodec.writeBoundedUtf8(out, safeReply, Utf8Truncator.MAX_REPLY_BYTES)
        out.flush()
        val bytes = baos.toByteArray()
        check(bytes.size <= NotifTypes.MAX_PACKET_BYTES) {
            "Encoded NOTIF_ACTION exceeds 2 KB limit: ${bytes.size}"
        }
        return bytes
    }

    companion object {
        fun decode(payload: ByteArray): NotifActionMessage {
            require(payload.size <= NotifTypes.MAX_PACKET_BYTES) { "NOTIF_ACTION exceeds 2 KB" }
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val id = inp.readInt()
            val action = inp.readByte()
            val reply = BinaryCodec.readBoundedUtf8(inp, Utf8Truncator.MAX_REPLY_BYTES)
            return NotifActionMessage(id, action, reply)
        }
    }
}

data class NotifAckMessage(
    val hostNotifId: Int,
    val result: Byte
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(5)
        val out = DataOutputStream(baos)
        out.writeInt(hostNotifId)
        out.writeByte(result.toInt())
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): NotifAckMessage {
            if (payload.size < 5) throw EOFException("Truncated NOTIF_ACK")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return NotifAckMessage(inp.readInt(), inp.readByte())
        }
    }
}

data class MuteAppMessage(
    val pkg: String
) {
    fun encode(): ByteArray {
        val safePkg = Utf8Truncator.truncate(pkg, Utf8Truncator.MAX_PKG_BYTES)
        val baos = ByteArrayOutputStream(64)
        val out = DataOutputStream(baos)
        BinaryCodec.writeBoundedUtf8(out, safePkg, Utf8Truncator.MAX_PKG_BYTES)
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): MuteAppMessage {
            require(payload.size <= NotifTypes.MAX_PACKET_BYTES) { "MUTE_APP exceeds 2 KB" }
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return MuteAppMessage(BinaryCodec.readBoundedUtf8(inp, Utf8Truncator.MAX_PKG_BYTES))
        }
    }
}
