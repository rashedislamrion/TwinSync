package com.example.twinsync.stream

import kotlin.math.min
import kotlin.math.roundToInt

data class ResolvedStreamProfile(
    val preset: StreamPreset,
    val maxLongEdge: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val sharpAllowed: Boolean
)

/**
 * Pure preset negotiation and capability clamping for Host/Controller pairs.
 *
 * Rules:
 * - LITE: 1024 long edge, 20 fps, 900 kbps
 * - ECO (default): 1200 long edge (~540p), 25 fps, 1500 kbps
 * - SHARP: 1600 long edge (~720p), 30 fps, 3000 kbps — ONLY if neither side isLowRamDevice
 * - Default per pair: LITE when HOST is low-RAM (e.g. Tecno Pop 6 Pro), otherwise ECO.
 * - Final parameters are clamped by both peers' STREAM_CAPS.
 */
object PresetSelector {
    const val MIN_BITRATE_KBPS = 800
    const val EMERGENCY_MIN_BITRATE_KBPS = 450
    const val MAX_AUTO_BITRATE_KBPS = 5000
    const val MIN_FPS = 10
    const val MIN_LONG_EDGE = 320

    fun isSharpAllowed(hostCaps: StreamCapsMessage?, controllerCaps: StreamCapsMessage?): Boolean {
        val hostLowRam = hostCaps?.isLowRamDevice ?: false
        if (hostLowRam) return false
        val ctrlLowRam = controllerCaps?.isLowRamDevice ?: false
        if (!ctrlLowRam) return true
        // Low-RAM controllers (e.g. Tecno BE8 with MTK HW decoder) can decode 720p@30 smoothly
        val ctrlHwDecEdge = controllerCaps?.hwH264DecoderMaxLongEdge ?: 0
        return ctrlHwDecEdge >= 1280
    }

    fun defaultPreset(hostCaps: StreamCapsMessage?, controllerCaps: StreamCapsMessage?): StreamPreset {
        return if (hostCaps?.isLowRamDevice == true) {
            StreamPreset.LITE
        } else {
            StreamPreset.AUTO
        }
    }

    fun allowedPresets(hostCaps: StreamCapsMessage?, controllerCaps: StreamCapsMessage?): List<StreamPreset> {
        return if (isSharpAllowed(hostCaps, controllerCaps)) {
            listOf(StreamPreset.AUTO, StreamPreset.LITE, StreamPreset.ECO, StreamPreset.SHARP)
        } else {
            listOf(StreamPreset.LITE, StreamPreset.ECO)
        }
    }

    fun resolve(
        requested: StreamPreset?,
        hostCaps: StreamCapsMessage?,
        controllerCaps: StreamCapsMessage?
    ): ResolvedStreamProfile {
        val sharpAllowed = isSharpAllowed(hostCaps, controllerCaps)
        val effectivePreset = when {
            requested == null -> defaultPreset(hostCaps, controllerCaps)
            requested == StreamPreset.SHARP && !sharpAllowed -> StreamPreset.ECO
            else -> requested
        }

        val isLowRamHost = hostCaps?.isLowRamDevice == true
        var longEdge = if ((effectivePreset == StreamPreset.AUTO || effectivePreset == StreamPreset.LITE) && isLowRamHost) {
            1024
        } else {
            effectivePreset.maxLongEdge
        }
        hostCaps?.hwH264EncoderMaxLongEdge?.takeIf { it >= MIN_LONG_EDGE }?.let {
            longEdge = min(longEdge, it)
        }
        controllerCaps?.hwH264DecoderMaxLongEdge?.takeIf { it >= MIN_LONG_EDGE }?.let {
            longEdge = min(longEdge, it)
        }
        longEdge = longEdge.coerceAtLeast(MIN_LONG_EDGE)

        val baseFps = if ((effectivePreset == StreamPreset.AUTO || effectivePreset == StreamPreset.LITE) && isLowRamHost) {
            24
        } else {
            effectivePreset.fps
        }
        var fps = baseFps
        hostCaps?.hwH264EncoderMaxFps?.takeIf { it >= MIN_FPS }?.let {
            fps = min(fps, it)
        }
        fps = fps.coerceAtLeast(MIN_FPS)

        // Proportionally scale bitrate down if longEdge or fps was clamped below preset targets
        val targetRefBitrate = if ((effectivePreset == StreamPreset.AUTO || effectivePreset == StreamPreset.LITE) && isLowRamHost) {
            1400
        } else {
            effectivePreset.bitrateKbps
        }
        val edgeScale = longEdge.toDouble() / effectivePreset.maxLongEdge.toDouble()
        val fpsScale = fps.toDouble() / baseFps.toDouble()
        val combinedScale = (edgeScale * edgeScale * 0.65 + fpsScale * 0.35).coerceIn(0.3, 1.0)
        val bitrate = (targetRefBitrate * combinedScale)
            .roundToInt()
            .coerceIn(MIN_BITRATE_KBPS, targetRefBitrate)

        return ResolvedStreamProfile(
            preset = effectivePreset,
            maxLongEdge = longEdge,
            fps = fps,
            bitrateKbps = bitrate,
            sharpAllowed = sharpAllowed
        )
    }

    fun maxBitrateForPreset(preset: StreamPreset, hostCaps: StreamCapsMessage?): Int {
        val isLowRamHost = hostCaps?.isLowRamDevice == true
        return when (preset) {
            StreamPreset.AUTO -> if (isLowRamHost) 2800 else MAX_AUTO_BITRATE_KBPS
            StreamPreset.SHARP -> 5000
            StreamPreset.ECO -> if (isLowRamHost) 2800 else 2500
            StreamPreset.LITE -> if (isLowRamHost) 2800 else 1500
        }
    }
}
