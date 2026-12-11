package com.example.twinsync.stream

import com.example.twinsync.net.BinaryCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException

/**
 * Control-channel message types for on-demand screen mirroring (range 0x20..0x27).
 * Types 0x28..0x2F are reserved for future audio/media extensions (Prompt 5).
 * Every control message payload is compact binary and strictly < 1 KB.
 */
object StreamMessageTypes {
    const val STREAM_CAPS: Byte = 0x20
    const val STREAM_REQUEST: Byte = 0x21
    const val STREAM_STATE: Byte = 0x22
    const val STREAM_CONFIG: Byte = 0x23
    const val KEYFRAME_REQUEST: Byte = 0x24
    const val STREAM_STATS: Byte = 0x25
    const val QUALITY_CHANGE: Byte = 0x26
    const val STREAM_STOP: Byte = 0x27
    // 0x28..0x2F reserved (audio etc.)

    const val MAX_CONTROL_PAYLOAD_BYTES = 1024
    const val MAX_SPS_PPS_BYTES = 256
    const val MAX_CODEC_NAME_BYTES = 64
}

enum class StreamPreset(
    val code: Byte,
    val displayName: String,
    val maxLongEdge: Int,
    val fps: Int,
    val bitrateKbps: Int
) {
    LITE(0, "LITE", 1024, 20, 900),
    ECO(1, "ECO", 1200, 25, 1500),
    SHARP(2, "SHARP", 1600, 30, 3000),
    AUTO(3, "AUTO", 1200, 30, 2800);

    companion object {
        fun fromCode(code: Byte): StreamPreset = entries.firstOrNull { it.code == code } ?: AUTO
    }
}

enum class StreamStateCode(val code: Byte) {
    WAITING_CONSENT(0),
    ACCEPTED(1),
    DENIED(2),
    STARTED(3),
    STOPPED(4),
    ERROR(5);

    companion object {
        fun fromCode(code: Byte): StreamStateCode =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown StreamStateCode: $code")
    }
}

enum class StreamReasonCode(val code: Byte) {
    NONE(0),
    CONSENT_DENIED(1),
    PROJECTION_STOPPED_BY_SYSTEM(2),
    SCREEN_LOCKED_OR_OFF(3),
    ENCODER_FAILED(4),
    NO_HW_ENCODER(5),
    TIMEOUT(6),
    BUSY(7);

    companion object {
        fun fromCode(code: Byte): StreamReasonCode =
            entries.firstOrNull { it.code == code } ?: NONE
    }
}

data class StreamCapsMessage(
    val isLowRamDevice: Boolean,
    val memoryClassMb: Int,
    val hwH264EncoderMaxLongEdge: Int,
    val hwH264EncoderMaxFps: Int,
    val hwH264DecoderMaxLongEdge: Int,
    val encoderName: String,
    val decoderName: String
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(160)
        val out = DataOutputStream(baos)
        out.writeBoolean(isLowRamDevice)
        out.writeShort(memoryClassMb.coerceIn(0, 65535))
        out.writeShort(hwH264EncoderMaxLongEdge.coerceIn(0, 65535))
        out.writeByte(hwH264EncoderMaxFps.coerceIn(0, 255))
        out.writeShort(hwH264DecoderMaxLongEdge.coerceIn(0, 65535))
        BinaryCodec.writeBoundedUtf8(out, encoderName, StreamMessageTypes.MAX_CODEC_NAME_BYTES)
        BinaryCodec.writeBoundedUtf8(out, decoderName, StreamMessageTypes.MAX_CODEC_NAME_BYTES)
        out.flush()
        return baos.toByteArray().also { checkSize(it) }
    }

    companion object {
        fun decode(payload: ByteArray): StreamCapsMessage {
            checkSize(payload)
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return StreamCapsMessage(
                isLowRamDevice = inp.readBoolean(),
                memoryClassMb = inp.readUnsignedShort(),
                hwH264EncoderMaxLongEdge = inp.readUnsignedShort(),
                hwH264EncoderMaxFps = inp.readUnsignedByte(),
                hwH264DecoderMaxLongEdge = inp.readUnsignedShort(),
                encoderName = BinaryCodec.readBoundedUtf8(inp, StreamMessageTypes.MAX_CODEC_NAME_BYTES),
                decoderName = BinaryCodec.readBoundedUtf8(inp, StreamMessageTypes.MAX_CODEC_NAME_BYTES)
            )
        }
    }
}

data class StreamRequestMessage(
    val preset: StreamPreset,
    val maxLongEdge: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val viewportWidth: Int,
    val viewportHeight: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(16)
        val out = DataOutputStream(baos)
        out.writeByte(preset.code.toInt())
        out.writeShort(maxLongEdge.coerceIn(0, 65535))
        out.writeByte(fps.coerceIn(1, 255))
        out.writeShort(bitrateKbps.coerceIn(0, 65535))
        out.writeShort(viewportWidth.coerceIn(0, 65535))
        out.writeShort(viewportHeight.coerceIn(0, 65535))
        out.flush()
        return baos.toByteArray().also { checkSize(it) }
    }

    companion object {
        fun decode(payload: ByteArray): StreamRequestMessage {
            checkSize(payload)
            if (payload.size < 10) throw EOFException("Truncated STREAM_REQUEST")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return StreamRequestMessage(
                preset = StreamPreset.fromCode(inp.readByte()),
                maxLongEdge = inp.readUnsignedShort(),
                fps = inp.readUnsignedByte(),
                bitrateKbps = inp.readUnsignedShort(),
                viewportWidth = inp.readUnsignedShort(),
                viewportHeight = inp.readUnsignedShort()
            )
        }
    }
}

data class StreamStateMessage(
    val state: StreamStateCode,
    val reason: StreamReasonCode = StreamReasonCode.NONE
) {
    fun encode(): ByteArray = byteArrayOf(state.code, reason.code)

    companion object {
        fun decode(payload: ByteArray): StreamStateMessage {
            checkSize(payload)
            if (payload.size < 2) throw EOFException("Truncated STREAM_STATE")
            return StreamStateMessage(
                state = StreamStateCode.fromCode(payload[0]),
                reason = StreamReasonCode.fromCode(payload[1])
            )
        }
    }
}

data class StreamConfigMessage(
    val streamId: Int,
    val configGeneration: Int,
    val udpPort: Int,
    val encodedWidth: Int,
    val encodedHeight: Int,
    val hostRealWidth: Int,
    val hostRealHeight: Int,
    val rotation: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val profile: Int,
    val level: Int,
    val spsPpsBlob: ByteArray
) {
    init {
        require(spsPpsBlob.size <= StreamMessageTypes.MAX_SPS_PPS_BYTES) {
            "SPS/PPS blob too large: ${spsPpsBlob.size} > ${StreamMessageTypes.MAX_SPS_PPS_BYTES}"
        }
    }

    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(32 + spsPpsBlob.size)
        val out = DataOutputStream(baos)
        out.writeInt(streamId)
        out.writeInt(configGeneration)
        out.writeShort(udpPort and 0xFFFF)
        out.writeShort(encodedWidth.coerceIn(0, 65535))
        out.writeShort(encodedHeight.coerceIn(0, 65535))
        out.writeShort(hostRealWidth.coerceIn(0, 65535))
        out.writeShort(hostRealHeight.coerceIn(0, 65535))
        out.writeByte(rotation and 0xFF)
        out.writeByte(fps.coerceIn(1, 255))
        out.writeShort(bitrateKbps.coerceIn(0, 65535))
        out.writeInt(profile)
        out.writeInt(level)
        out.writeShort(spsPpsBlob.size)
        if (spsPpsBlob.isNotEmpty()) {
            out.write(spsPpsBlob)
        }
        out.flush()
        return baos.toByteArray().also { checkSize(it) }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StreamConfigMessage) return false
        return streamId == other.streamId &&
            configGeneration == other.configGeneration &&
            udpPort == other.udpPort &&
            encodedWidth == other.encodedWidth &&
            encodedHeight == other.encodedHeight &&
            hostRealWidth == other.hostRealWidth &&
            hostRealHeight == other.hostRealHeight &&
            rotation == other.rotation &&
            fps == other.fps &&
            bitrateKbps == other.bitrateKbps &&
            profile == other.profile &&
            level == other.level &&
            spsPpsBlob.contentEquals(other.spsPpsBlob)
    }

    override fun hashCode(): Int {
        var r = streamId
        r = 31 * r + configGeneration
        r = 31 * r + udpPort
        r = 31 * r + encodedWidth
        r = 31 * r + encodedHeight
        r = 31 * r + hostRealWidth
        r = 31 * r + hostRealHeight
        r = 31 * r + rotation
        r = 31 * r + fps
        r = 31 * r + bitrateKbps
        r = 31 * r + profile
        r = 31 * r + level
        r = 31 * r + spsPpsBlob.contentHashCode()
        return r
    }

    companion object {
        fun decode(payload: ByteArray): StreamConfigMessage {
            checkSize(payload)
            if (payload.size < 32) throw EOFException("Truncated STREAM_CONFIG")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            val streamId = inp.readInt()
            val configGeneration = inp.readInt()
            val udpPort = inp.readUnsignedShort()
            val encodedWidth = inp.readUnsignedShort()
            val encodedHeight = inp.readUnsignedShort()
            val hostRealWidth = inp.readUnsignedShort()
            val hostRealHeight = inp.readUnsignedShort()
            val rotation = inp.readUnsignedByte()
            val fps = inp.readUnsignedByte()
            val bitrateKbps = inp.readUnsignedShort()
            val profile = inp.readInt()
            val level = inp.readInt()
            val blobLen = inp.readUnsignedShort()
            if (blobLen > StreamMessageTypes.MAX_SPS_PPS_BYTES) {
                throw IllegalArgumentException("SPS/PPS length $blobLen exceeds limit")
            }
            val blob = ByteArray(blobLen)
            if (blobLen > 0) {
                inp.readFully(blob)
            }
            return StreamConfigMessage(
                streamId = streamId,
                configGeneration = configGeneration,
                udpPort = udpPort,
                encodedWidth = encodedWidth,
                encodedHeight = encodedHeight,
                hostRealWidth = hostRealWidth,
                hostRealHeight = hostRealHeight,
                rotation = rotation,
                fps = fps,
                bitrateKbps = bitrateKbps,
                profile = profile,
                level = level,
                spsPpsBlob = blob
            )
        }
    }
}

data class KeyframeRequestMessage(
    val streamId: Int,
    val reason: Byte = REASON_LOSS
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(5)
        val out = DataOutputStream(baos)
        out.writeInt(streamId)
        out.writeByte(reason.toInt())
        return baos.toByteArray()
    }

    companion object {
        const val REASON_LOSS: Byte = 0
        const val REASON_SURFACE_REATTACH: Byte = 1
        const val REASON_INITIAL: Byte = 2

        fun decode(payload: ByteArray): KeyframeRequestMessage {
            checkSize(payload)
            if (payload.size < 5) throw EOFException("Truncated KEYFRAME_REQUEST")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return KeyframeRequestMessage(
                streamId = inp.readInt(),
                reason = inp.readByte()
            )
        }
    }
}

data class StreamStatsMessage(
    val streamId: Int,
    val receivedKbps: Int,
    val lossPercent: Float,
    val framesDecoded: Int,
    val framesDropped: Int,
    val decoderQueueMs: Int,
    val rttMs: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(28)
        val out = DataOutputStream(baos)
        out.writeInt(streamId)
        out.writeInt(receivedKbps.coerceAtLeast(0))
        out.writeFloat(lossPercent.coerceIn(0f, 100f))
        out.writeInt(framesDecoded.coerceAtLeast(0))
        out.writeInt(framesDropped.coerceAtLeast(0))
        out.writeInt(decoderQueueMs.coerceAtLeast(0))
        out.writeInt(rttMs.coerceAtLeast(0))
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): StreamStatsMessage {
            checkSize(payload)
            if (payload.size < 28) throw EOFException("Truncated STREAM_STATS")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return StreamStatsMessage(
                streamId = inp.readInt(),
                receivedKbps = inp.readInt(),
                lossPercent = inp.readFloat(),
                framesDecoded = inp.readInt(),
                framesDropped = inp.readInt(),
                decoderQueueMs = inp.readInt(),
                rttMs = inp.readInt()
            )
        }
    }
}

data class QualityChangeMessage(
    val preset: StreamPreset,
    val maxLongEdge: Int,
    val fps: Int,
    val bitrateKbps: Int
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(8)
        val out = DataOutputStream(baos)
        out.writeByte(preset.code.toInt())
        out.writeShort(maxLongEdge.coerceIn(0, 65535))
        out.writeByte(fps.coerceIn(1, 255))
        out.writeShort(bitrateKbps.coerceIn(0, 65535))
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): QualityChangeMessage {
            checkSize(payload)
            if (payload.size < 6) throw EOFException("Truncated QUALITY_CHANGE")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return QualityChangeMessage(
                preset = StreamPreset.fromCode(inp.readByte()),
                maxLongEdge = inp.readUnsignedShort(),
                fps = inp.readUnsignedByte(),
                bitrateKbps = inp.readUnsignedShort()
            )
        }
    }
}

data class StreamStopMessage(
    val streamId: Int,
    val reason: StreamReasonCode = StreamReasonCode.NONE
) {
    fun encode(): ByteArray {
        val baos = ByteArrayOutputStream(5)
        val out = DataOutputStream(baos)
        out.writeInt(streamId)
        out.writeByte(reason.code.toInt())
        return baos.toByteArray()
    }

    companion object {
        fun decode(payload: ByteArray): StreamStopMessage {
            checkSize(payload)
            if (payload.size < 5) throw EOFException("Truncated STREAM_STOP")
            val inp = DataInputStream(ByteArrayInputStream(payload))
            return StreamStopMessage(
                streamId = inp.readInt(),
                reason = StreamReasonCode.fromCode(inp.readByte())
            )
        }
    }
}

/**
 * Helper to split an Annex-B SPS+PPS blob into separate csd-0 (SPS) and csd-1 (PPS) buffers
 * for MediaCodec H.264 decoder configuration.
 */
object H264ConfigParser {
    data class SpsPps(val sps: ByteArray?, val pps: ByteArray?)

    fun splitAnnexB(blob: ByteArray): SpsPps {
        if (blob.isEmpty()) return SpsPps(null, null)
        val starts = ArrayList<Int>(4)
        var i = 0
        while (i <= blob.size - 3) {
            if (blob[i].toInt() == 0 && blob[i + 1].toInt() == 0) {
                if (i + 3 < blob.size && blob[i + 2].toInt() == 0 && blob[i + 3].toInt() == 1) {
                    starts.add(i)
                    i += 4
                    continue
                } else if (blob[i + 2].toInt() == 1) {
                    starts.add(i)
                    i += 3
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return SpsPps(blob.copyOf(), null)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in starts.indices) {
            val start = starts[idx]
            val end = if (idx + 1 < starts.size) starts[idx + 1] else blob.size
            val headerLen = if (start + 3 < end &&
                blob[start + 2].toInt() == 0 &&
                blob[start + 3].toInt() == 1
            ) 4 else 3
            if (start + headerLen < end) {
                val nalType = blob[start + headerLen].toInt() and 0x1F
                val nal = blob.copyOfRange(start, end)
                when (nalType) {
                    7 -> if (sps == null) sps = nal
                    8 -> if (pps == null) pps = nal
                }
            }
        }
        return SpsPps(sps, pps)
    }

    fun combineAnnexB(sps: ByteArray?, pps: ByteArray?): ByteArray {
        val s = sps ?: ByteArray(0)
        val p = pps ?: ByteArray(0)
        val out = ByteArray(s.size + p.size)
        if (s.isNotEmpty()) System.arraycopy(s, 0, out, 0, s.size)
        if (p.isNotEmpty()) System.arraycopy(p, 0, out, s.size, p.size)
        return out
    }
}

private fun checkSize(payload: ByteArray) {
    require(payload.size <= StreamMessageTypes.MAX_CONTROL_PAYLOAD_BYTES) {
        "Stream control payload too large: ${payload.size} > ${StreamMessageTypes.MAX_CONTROL_PAYLOAD_BYTES}"
    }
}
