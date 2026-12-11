package com.example.twinsync.stream

import android.media.MediaCodecInfo
import android.view.Surface
import com.example.twinsync.diag.EventLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class EncoderStep(val stepNumber: Int, val description: String) {
    STEP_1_HW_MAIN_CBR(1, "HW AVC Main VBR low-latency"),
    STEP_2_HW_BASELINE_MINIMAL(2, "HW AVC Baseline CBR minimal"),
    STEP_3_HW_VBR(3, "HW AVC VBR"),
    STEP_4_HW_75_PERCENT(4, "HW AVC 75% scaled"),
    STEP_5_SW_AVC(5, "SW AVC fallback")
}

data class EncoderConfig(
    val step: EncoderStep,
    val codecSelection: CodecSelection,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val profile: Int,
    val level: Int,
    val bitrateMode: Int,
    val useLowLatencyExtras: Boolean
) {
    val isSoftware: Boolean get() = !codecSelection.isHardware || step == EncoderStep.STEP_5_SW_AVC
}

interface VideoEncoder {
    val config: EncoderConfig
    val inputSurface: Surface
    fun start()
    fun requestKeyFrame()
    fun updateBitrateKbps(bitrateKbps: Int)
    fun release()
}

interface EncoderFactory {
    fun createEncoder(
        config: EncoderConfig,
        onConfigReady: (spsPpsBlob: ByteArray, profile: Int, level: Int) -> Unit,
        onEncodedFrame: (
            data: ByteArray,
            offset: Int,
            length: Int,
            ptsMicros: Long,
            isKeyframe: Boolean,
            isConfigRepeat: Boolean
        ) -> Unit,
        onEncoderError: (String) -> Unit
    ): VideoEncoder
}

interface VideoDecoder {
    val codecSelection: CodecSelection
    val isSoftware: Boolean get() = !codecSelection.isHardware
    fun configure(config: StreamConfigMessage)
    fun attachSurface(surface: Surface)
    fun detachSurface()
    fun enqueueFrame(frame: ReassembledFrame)
    fun consumeDecodedStats(): Triple<Int, Int, Int>
    fun totalFramesDecoded(): Long
    fun lastRenderedPtsLow32(): Int
    fun release()
}

interface DecoderFactory {
    fun createDecoder(
        codecSelection: CodecSelection,
        onNeedKeyframe: () -> Unit,
        onDecoderError: (String) -> Unit,
        onFrameRendered: ((ptsMicrosLow32: Int) -> Unit)? = null
    ): VideoDecoder
}

object CodecLadderPlanner {

    fun planEncoderStep(
        step: EncoderStep,
        realWidth: Int,
        realHeight: Int,
        profile: ResolvedStreamProfile,
        hwCodec: CodecSelection?,
        swCodec: CodecSelection?
    ): EncoderConfig? {
        return when (step) {
            EncoderStep.STEP_1_HW_MAIN_CBR -> {
                val codec = hwCodec ?: return null
                val dim = EncodedSize.compute(
                    hostW = realWidth,
                    hostH = realHeight,
                    maxLongEdge = profile.maxLongEdge,
                    widthAlign = codec.widthAlignment,
                    heightAlign = codec.heightAlignment,
                    maxCodecWidth = codec.maxWidth,
                    maxCodecHeight = codec.maxHeight
                ) { w, h -> codec.isSizeSupported(w, h) }
                val prof = if (codec.preferredProfile > 0) codec.preferredProfile else MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                EncoderConfig(
                    step = step,
                    codecSelection = codec,
                    width = dim.width,
                    height = dim.height,
                    fps = profile.fps,
                    bitrateKbps = profile.bitrateKbps,
                    profile = prof,
                    level = codec.preferredLevel,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    useLowLatencyExtras = true
                )
            }
            EncoderStep.STEP_2_HW_BASELINE_MINIMAL -> {
                val codec = hwCodec ?: return null
                val dim = EncodedSize.compute(
                    hostW = realWidth,
                    hostH = realHeight,
                    maxLongEdge = profile.maxLongEdge,
                    widthAlign = codec.widthAlignment,
                    heightAlign = codec.heightAlignment,
                    maxCodecWidth = codec.maxWidth,
                    maxCodecHeight = codec.maxHeight
                ) { w, h -> codec.isSizeSupported(w, h) }
                EncoderConfig(
                    step = step,
                    codecSelection = codec,
                    width = dim.width,
                    height = dim.height,
                    fps = profile.fps,
                    bitrateKbps = profile.bitrateKbps,
                    profile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    level = 0,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    useLowLatencyExtras = false
                )
            }
            EncoderStep.STEP_3_HW_VBR -> {
                val codec = hwCodec ?: return null
                val dim = EncodedSize.compute(
                    hostW = realWidth,
                    hostH = realHeight,
                    maxLongEdge = profile.maxLongEdge,
                    widthAlign = codec.widthAlignment,
                    heightAlign = codec.heightAlignment,
                    maxCodecWidth = codec.maxWidth,
                    maxCodecHeight = codec.maxHeight
                ) { w, h -> codec.isSizeSupported(w, h) }
                EncoderConfig(
                    step = step,
                    codecSelection = codec,
                    width = dim.width,
                    height = dim.height,
                    fps = profile.fps,
                    bitrateKbps = profile.bitrateKbps,
                    profile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    level = 0,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    useLowLatencyExtras = false
                )
            }
            EncoderStep.STEP_4_HW_75_PERCENT -> {
                val codec = hwCodec ?: return null
                val targetLongEdge = ((profile.maxLongEdge * 3) / 4).coerceAtLeast(360)
                val dim = EncodedSize.compute(
                    hostW = realWidth,
                    hostH = realHeight,
                    maxLongEdge = targetLongEdge,
                    widthAlign = codec.widthAlignment,
                    heightAlign = codec.heightAlignment,
                    maxCodecWidth = codec.maxWidth,
                    maxCodecHeight = codec.maxHeight
                ) { w, h -> codec.isSizeSupported(w, h) }
                EncoderConfig(
                    step = step,
                    codecSelection = codec,
                    width = dim.width,
                    height = dim.height,
                    fps = profile.fps,
                    bitrateKbps = (profile.bitrateKbps * 3) / 4,
                    profile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    level = 0,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    useLowLatencyExtras = false
                )
            }
            EncoderStep.STEP_5_SW_AVC -> {
                val codec = swCodec ?: return null
                val targetLongEdge = minOf(profile.maxLongEdge, 960)
                val dim = EncodedSize.compute(
                    hostW = realWidth,
                    hostH = realHeight,
                    maxLongEdge = targetLongEdge,
                    widthAlign = codec.widthAlignment,
                    heightAlign = codec.heightAlignment,
                    maxCodecWidth = codec.maxWidth,
                    maxCodecHeight = codec.maxHeight
                ) { w, h -> codec.isSizeSupported(w, h) }
                EncoderConfig(
                    step = step,
                    codecSelection = codec,
                    width = dim.width,
                    height = dim.height,
                    fps = minOf(profile.fps, 20),
                    bitrateKbps = minOf(profile.bitrateKbps, 1100),
                    profile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    level = 0,
                    bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                    useLowLatencyExtras = false
                )
            }
        }
    }

    fun planAllSteps(
        realWidth: Int,
        realHeight: Int,
        profile: ResolvedStreamProfile,
        hwCodec: CodecSelection?,
        swCodec: CodecSelection?
    ): List<EncoderConfig> {
        val list = mutableListOf<EncoderConfig>()
        for (step in EncoderStep.values()) {
            val cfg = planEncoderStep(step, realWidth, realHeight, profile, hwCodec, swCodec)
            if (cfg != null) {
                list.add(cfg)
            }
        }
        return list
    }
}

class DefaultEncoderFactory : EncoderFactory {
    override fun createEncoder(
        config: EncoderConfig,
        onConfigReady: (spsPpsBlob: ByteArray, profile: Int, level: Int) -> Unit,
        onEncodedFrame: (
            data: ByteArray,
            offset: Int,
            length: Int,
            ptsMicros: Long,
            isKeyframe: Boolean,
            isConfigRepeat: Boolean
        ) -> Unit,
        onEncoderError: (String) -> Unit
    ): VideoEncoder {
        val raw = H264VideoEncoder(
            codecSelection = config.codecSelection,
            width = config.width,
            height = config.height,
            fps = config.fps,
            initialBitrateKbps = config.bitrateKbps,
            bitrateMode = config.bitrateMode,
            profile = config.profile,
            level = config.level,
            useLowLatencyExtras = config.useLowLatencyExtras,
            stepNumber = config.step.stepNumber,
            onConfigReady = onConfigReady,
            onEncodedFrame = onEncodedFrame,
            onEncoderError = onEncoderError
        )
        return object : VideoEncoder {
            override val config: EncoderConfig = config
            override val inputSurface: Surface get() = raw.inputSurface
            override fun start() = raw.start(config.bitrateKbps)
            override fun requestKeyFrame() = raw.requestKeyFrame()
            override fun updateBitrateKbps(bitrateKbps: Int) = raw.updateBitrateKbps(bitrateKbps)
            override fun release() = raw.release()
        }
    }
}

class DefaultDecoderFactory : DecoderFactory {
    override fun createDecoder(
        codecSelection: CodecSelection,
        onNeedKeyframe: () -> Unit,
        onDecoderError: (String) -> Unit,
        onFrameRendered: ((ptsMicrosLow32: Int) -> Unit)?
    ): VideoDecoder {
        val raw = H264VideoDecoder(
            codecSelection = codecSelection,
            onNeedKeyframe = onNeedKeyframe,
            onDecoderError = onDecoderError,
            onFrameRendered = onFrameRendered
        )
        return object : VideoDecoder {
            override val codecSelection: CodecSelection = codecSelection
            override fun configure(config: StreamConfigMessage) = raw.configure(config)
            override fun attachSurface(surface: Surface) = raw.attachSurface(surface)
            override fun detachSurface() = raw.detachSurface()
            override fun enqueueFrame(frame: ReassembledFrame) =
                raw.enqueueFrame(frame)
            override fun consumeDecodedStats(): Triple<Int, Int, Int> = raw.consumeDecodedStats()
            override fun totalFramesDecoded(): Long = raw.totalFramesDecoded()
            override fun lastRenderedPtsLow32(): Int = raw.lastRenderedPtsLow32()
            override fun release() = raw.release()
        }
    }
}
