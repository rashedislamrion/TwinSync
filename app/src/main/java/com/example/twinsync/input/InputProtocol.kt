package com.example.twinsync.input

import com.example.twinsync.notif.Utf8Truncator
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.charset.StandardCharsets

/**
 * Binary protocol definitions for Remote Touch Control (range 0x30..0x3F).
 * All messages are compact binary, bounded, and strictly < 1 KB.
 */
object InputMessageTypes {
    const val INPUT_CAPS: Byte = 0x30
    const val TAP: Byte = 0x31
    const val STROKE: Byte = 0x32
    const val KEY: Byte = 0x33
    const val TEXT: Byte = 0x34
    const val INPUT_ACK: Byte = 0x35

    const val MAX_INPUT_PAYLOAD_BYTES = 1024
    const val MAX_SAMPLES_PER_STROKE = 8
    const val MAX_TEXT_BYTES = 512
}

enum class StrokePhase(val code: Byte) {
    BEGIN(0),
    MOVE(1),
    END(2),
    CANCEL(3);

    companion object {
        fun fromCode(code: Byte): StrokePhase =
            entries.firstOrNull { it.code == code } ?: CANCEL
    }
}

enum class KeyAction(val code: Byte) {
    BACK(0),
    HOME(1),
    RECENTS(2),
    NOTIFICATIONS(3),
    QUICK_SETTINGS(4),
    LOCK_SCREEN(5),
    SCREENSHOT(6),
    POWER_DIALOG(7);

    companion object {
        fun fromCode(code: Byte): KeyAction =
            entries.firstOrNull { it.code == code } ?: BACK
    }
}

enum class TextMode(val code: Byte) {
    APPEND(0),
    REPLACE_ALL(1),
    BACKSPACE(2),
    CLEAR(3);

    companion object {
        fun fromCode(code: Byte): TextMode =
            entries.firstOrNull { it.code == code } ?: APPEND
    }
}

enum class InputRejectReason(val code: Byte) {
    NONE(0),
    REJECTED_NO_STREAM(1),
    REJECTED_VIEW_ONLY(2),
    REJECTED_STALE_GENERATION(3),
    REJECTED_RATE_LIMIT(4),
    REJECTED_NO_ACCESSIBILITY(5),
    DISPATCH_FAILED(6),
    CANCELLED(7);

    companion object {
        fun fromCode(code: Byte): InputRejectReason =
            entries.firstOrNull { it.code == code } ?: NONE
    }
}

data class InputCapsMessage(
    val accessibilityConnected: Boolean,
    val remoteControlAllowed: Boolean,
    val canPerformGestures: Boolean,
    val maxPointers: Int = 2,
    val textInputSupported: Boolean = true
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(16)
        val out = DataOutputStream(baos)
        out.writeBoolean(accessibilityConnected)
        out.writeBoolean(remoteControlAllowed)
        out.writeBoolean(canPerformGestures)
        out.writeByte(maxPointers.coerceIn(1, 2))
        out.writeBoolean(textInputSupported)
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): InputCapsMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val connected = inp.readBoolean()
            val remoteControl = inp.readBoolean()
            val gestures = inp.readBoolean()
            val pointers = inp.readByte().toInt() and 0xFF
            val text = inp.readBoolean()
            return InputCapsMessage(
                accessibilityConnected = connected,
                remoteControlAllowed = remoteControl,
                canPerformGestures = gestures,
                maxPointers = pointers.coerceIn(1, 2),
                textInputSupported = text
            )
        }
    }
}

data class TapMessage(
    val streamId: Int,
    val configGeneration: Int,
    val nx: Int, // uint16 0..65535
    val ny: Int, // uint16 0..65535
    val pressMs: Int, // 20..120
    val count: Int // 1 or 2
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(24)
        val out = DataOutputStream(baos)
        out.writeInt(streamId)
        out.writeInt(configGeneration)
        out.writeShort(nx.coerceIn(0, 65535))
        out.writeShort(ny.coerceIn(0, 65535))
        out.writeShort(pressMs.coerceIn(20, 2000))
        out.writeByte(count.coerceIn(1, 2))
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): TapMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val sid = inp.readInt()
            val gen = inp.readInt()
            val x = inp.readUnsignedShort()
            val y = inp.readUnsignedShort()
            val press = inp.readUnsignedShort().coerceIn(20, 2000)
            val cnt = (inp.readByte().toInt() and 0xFF).coerceIn(1, 2)
            return TapMessage(sid, gen, x, y, press, cnt)
        }
    }
}

data class StrokePointer(val x: Int, val y: Int) // uint16 0..65535

data class StrokeSample(
    val dtMs: Int, // u16 since BEGIN
    val pointers: List<StrokePointer> // 1 or 2 pointers
)

data class StrokeMessage(
    val streamId: Int,
    val configGeneration: Int,
    val gestureId: Int, // u16
    val phase: StrokePhase,
    val pointerCount: Int, // 1 or 2
    val samples: List<StrokeSample> // max 8 samples
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(128)
        val out = DataOutputStream(baos)
        out.writeInt(streamId)
        out.writeInt(configGeneration)
        out.writeShort(gestureId and 0xFFFF)
        out.writeByte(phase.code.toInt())
        val pCount = pointerCount.coerceIn(1, 2)
        out.writeByte(pCount)
        val safeSamples = samples.take(InputMessageTypes.MAX_SAMPLES_PER_STROKE)
        out.writeByte(safeSamples.size)
        for (sample in safeSamples) {
            out.writeShort(sample.dtMs.coerceIn(0, 65535))
            for (p in 0 until pCount) {
                val ptr = sample.pointers.getOrNull(p) ?: StrokePointer(0, 0)
                out.writeShort(ptr.x.coerceIn(0, 65535))
                out.writeShort(ptr.y.coerceIn(0, 65535))
            }
        }
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): StrokeMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val sid = inp.readInt()
            val gen = inp.readInt()
            val gid = inp.readUnsignedShort()
            val phase = StrokePhase.fromCode(inp.readByte())
            val pCount = (inp.readByte().toInt() and 0xFF).coerceIn(1, 2)
            val sampleCount = (inp.readByte().toInt() and 0xFF).coerceAtMost(InputMessageTypes.MAX_SAMPLES_PER_STROKE)
            val sampleList = ArrayList<StrokeSample>(sampleCount)
            for (i in 0 until sampleCount) {
                val dt = inp.readUnsignedShort()
                val ptrs = ArrayList<StrokePointer>(pCount)
                for (p in 0 until pCount) {
                    val px = inp.readUnsignedShort()
                    val py = inp.readUnsignedShort()
                    ptrs.add(StrokePointer(px, py))
                }
                sampleList.add(StrokeSample(dt, ptrs))
            }
            return StrokeMessage(sid, gen, gid, phase, pCount, sampleList)
        }
    }
}

data class KeyMessage(val action: KeyAction) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(4)
        val out = DataOutputStream(baos)
        out.writeByte(action.code.toInt())
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): KeyMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return KeyMessage(KeyAction.fromCode(inp.readByte()))
        }
    }
}

data class TextMessage(
    val mode: TextMode,
    val text: String
) {
    fun encode(): ByteArray {
        val truncated = Utf8Truncator.truncate(text, InputMessageTypes.MAX_TEXT_BYTES)
        val textBytes = truncated.toByteArray(StandardCharsets.UTF_8)
        val baos = ByteArrayOutputStream(8 + textBytes.size)
        val out = DataOutputStream(baos)
        out.writeByte(mode.code.toInt())
        out.writeShort(textBytes.size)
        out.write(textBytes)
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): TextMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val mode = TextMode.fromCode(inp.readByte())
            val len = inp.readUnsignedShort().coerceAtMost(InputMessageTypes.MAX_TEXT_BYTES)
            val bytes = ByteArray(len)
            inp.readFully(bytes)
            val raw = String(bytes, StandardCharsets.UTF_8)
            val safe = Utf8Truncator.truncate(raw, InputMessageTypes.MAX_TEXT_BYTES)
            return TextMessage(mode, safe)
        }
    }
}

data class InputAckMessage(
    val injectedCount: Int,
    val cancelledCount: Int,
    val avgDispatchLatencyMs: Int,
    val rejectedCount: Int,
    val reason: InputRejectReason
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(24)
        val out = DataOutputStream(baos)
        out.writeInt(injectedCount)
        out.writeInt(cancelledCount)
        out.writeShort(avgDispatchLatencyMs.coerceIn(0, 65535))
        out.writeInt(rejectedCount)
        out.writeByte(reason.code.toInt())
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): InputAckMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val injected = inp.readInt()
            val cancelled = inp.readInt()
            val lat = inp.readUnsignedShort()
            val rejected = inp.readInt()
            val reason = InputRejectReason.fromCode(inp.readByte())
            return InputAckMessage(injected, cancelled, lat, rejected, reason)
        }
    }
}
