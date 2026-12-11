package com.example.twinsync.audio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * Control-channel message definitions for Device Audio Streaming (range 0x28..0x2B).
 * Compact binary, strictly < 1 KB.
 */
object AudioMessageTypes {
    const val AUDIO_CONFIG: Byte = 0x28
    const val AUDIO_CONTROL: Byte = 0x29
    const val AUDIO_STATE: Byte = 0x2A
    const val AUDIO_STATS: Byte = 0x2B

    const val MAX_AUDIO_CONTROL_PAYLOAD_BYTES = 1024
    const val MAX_CSD_BYTES = 128
}

enum class AudioCodec(val code: Byte, val mimeType: String) {
    OPUS(0, "audio/opus"),
    AAC(1, "audio/mp4a-latm");

    companion object {
        fun fromCode(code: Byte): AudioCodec =
            entries.firstOrNull { it.code == code } ?: OPUS
    }
}

enum class AudioCommand(val code: Byte) {
    ENABLE(0),
    DISABLE(1);

    companion object {
        fun fromCode(code: Byte): AudioCommand =
            entries.firstOrNull { it.code == code } ?: ENABLE
    }
}

enum class AudioState(val code: Byte) {
    ACTIVE(0),
    MUTED(1),
    UNAVAILABLE_PERMISSION(2),
    UNAVAILABLE_CODEC(3),
    UNAVAILABLE_BLOCKED(4),
    ERROR(5),
    SILENT(6);

    companion object {
        fun fromCode(code: Byte): AudioState =
            entries.firstOrNull { it.code == code } ?: ERROR
    }
}

data class AudioConfigMessage(
    val codec: AudioCodec,
    val sampleRate: Int = 48000,
    val channels: Int = 2,
    val frameMs: Int = 20,
    val bitrateKbps: Int = 64,
    val csd: ByteArray = ByteArray(0)
) {
    fun encode(): ByteArray {
        val safeCsd = if (csd.size > AudioMessageTypes.MAX_CSD_BYTES) {
            csd.copyOf(AudioMessageTypes.MAX_CSD_BYTES)
        } else csd

        val baos = ByteArrayOutputStream(32 + safeCsd.size)
        val out = DataOutputStream(baos)
        out.writeByte(codec.code.toInt())
        out.writeInt(sampleRate)
        out.writeByte(channels)
        out.writeByte(frameMs)
        out.writeInt(bitrateKbps)
        out.writeShort(safeCsd.size)
        out.write(safeCsd)
        out.flush()
        return baos.toByteArray()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioConfigMessage) return false
        return codec == other.codec &&
            sampleRate == other.sampleRate &&
            channels == other.channels &&
            frameMs == other.frameMs &&
            bitrateKbps == other.bitrateKbps &&
            csd.contentEquals(other.csd)
    }

    override fun hashCode(): Int {
        var result = codec.hashCode()
        result = 31 * result + sampleRate
        result = 31 * result + channels
        result = 31 * result + frameMs
        result = 31 * result + bitrateKbps
        result = 31 * result + csd.contentHashCode()
        return result
    }

    companion object {
        fun decode(payload: ByteArray): AudioConfigMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val codec = AudioCodec.fromCode(inp.readByte())
            val sampleRate = inp.readInt()
            val channels = inp.readByte().toInt() and 0xFF
            val frameMs = inp.readByte().toInt() and 0xFF
            val bitrate = inp.readInt()
            val csdLen = inp.readUnsignedShort().coerceAtMost(AudioMessageTypes.MAX_CSD_BYTES)
            val csd = ByteArray(csdLen)
            inp.readFully(csd)
            return AudioConfigMessage(codec, sampleRate, channels, frameMs, bitrate, csd)
        }
    }
}

data class AudioControlMessage(val command: AudioCommand) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(4)
        val out = DataOutputStream(baos)
        out.writeByte(command.code.toInt())
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): AudioControlMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return AudioControlMessage(AudioCommand.fromCode(inp.readByte()))
        }
    }
}

data class AudioStateMessage(val state: AudioState) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(4)
        val out = DataOutputStream(baos)
        out.writeByte(state.code.toInt())
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): AudioStateMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return AudioStateMessage(AudioState.fromCode(inp.readByte()))
        }
    }
}

data class AudioStatsMessage(
    val underruns: Int,
    val bufferMs: Int,
    val lateDropped: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(16)
        val out = DataOutputStream(baos)
        out.writeInt(underruns)
        out.writeShort(bufferMs.coerceIn(0, 65535))
        out.writeInt(lateDropped)
        out.flush()
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): AudioStatsMessage {
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val underruns = inp.readInt()
            val bufferMs = inp.readUnsignedShort()
            val lateDropped = inp.readInt()
            return AudioStatsMessage(underruns, bufferMs, lateDropped)
        }
    }
}
