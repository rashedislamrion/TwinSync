package com.example.twinsync.stream

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.example.twinsync.BuildConfig
import kotlin.math.max

data class CodecSelection(
    val name: String,
    val isHardware: Boolean,
    val maxWidth: Int,
    val maxHeight: Int,
    val widthAlignment: Int,
    val heightAlignment: Int,
    val maxFps: Int,
    val preferredProfile: Int,
    val preferredLevel: Int,
    val videoCapabilities: MediaCodecInfo.VideoCapabilities?,
    val supportsIntraRefresh: Boolean = false
) {
    val maxLongEdge: Int get() = max(maxWidth, maxHeight)

    fun isSizeSupported(width: Int, height: Int): Boolean {
        val vc = videoCapabilities ?: return true
        return try {
            vc.isSizeSupported(width, height)
        } catch (_: Exception) {
            true
        }
    }
}

/**
 * Metadata-only H.264 hardware capability probe using MediaCodecList (instantiates zero codecs).
 *
 * Policy:
 * - Strictly prefers hardware-accelerated codecs (isHardwareAccelerated && not c2.android/OMX.google).
 * - In RELEASE builds: refuses software encoders so phones without HW H.264 report NO_HW_ENCODER.
 * - In DEBUG builds ONLY: allows software/goldfish fallback so Android emulators can run full
 *   MediaCodec encode/decode verification loops.
 */
object CodecCapabilitiesProbe {
    const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC

    fun findEncoder(allowDebugSoftwareFallback: Boolean = BuildConfig.AUTOMATION): CodecSelection? {
        return findCodec(isEncoder = true, allowSoftwareFallback = allowDebugSoftwareFallback)
    }

    fun findDecoder(allowDebugSoftwareFallback: Boolean = BuildConfig.AUTOMATION): CodecSelection? {
        return findCodec(isEncoder = false, allowSoftwareFallback = allowDebugSoftwareFallback)
    }

    fun findHardwareEncoder(): CodecSelection? = findCodec(isEncoder = true, allowSoftwareFallback = false)
    fun findSoftwareEncoder(): CodecSelection? = findSoftwareOnlyCodec(isEncoder = true)
    fun findHardwareDecoder(): CodecSelection? = findCodec(isEncoder = false, allowSoftwareFallback = false)
    fun findSoftwareDecoder(): CodecSelection? = findSoftwareOnlyCodec(isEncoder = false)

    fun findSoftwareOnlyCodec(isEncoder: Boolean): CodecSelection? {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Exception) {
            return null
        }
        var bestSw: CodecSelection? = null
        for (info in infos) {
            if (info.isEncoder != isEncoder) continue
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias) continue
            if (!info.supportedTypes.any { it.equals(MIME_AVC, ignoreCase = true) }) continue
            val caps = try {
                info.getCapabilitiesForType(MIME_AVC)
            } catch (_: Exception) {
                continue
            }
            val vc = caps.videoCapabilities ?: continue
            if (!isHardwareCodec(info)) {
                val selection = buildSelection(info.name, false, caps, vc)
                val isGoldfish = info.name.contains("goldfish", ignoreCase = true)
                val bestIsGoldfish = bestSw?.name?.contains("goldfish", ignoreCase = true) == true
                if (bestSw == null || (isGoldfish && !bestIsGoldfish)) {
                    bestSw = selection
                }
            }
        }
        return bestSw
    }

    fun probeLocalCaps(
        context: Context,
        allowDebugSoftwareFallback: Boolean = BuildConfig.AUTOMATION
    ): StreamCapsMessage {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice ?: false
        val memClass = am?.memoryClass ?: 128

        val enc = findEncoder(allowDebugSoftwareFallback)
        val dec = findDecoder(allowDebugSoftwareFallback)

        return StreamCapsMessage(
            isLowRamDevice = isLowRam,
            memoryClassMb = memClass,
            hwH264EncoderMaxLongEdge = (enc?.maxLongEdge ?: 0).coerceAtMost(4096),
            hwH264EncoderMaxFps = (enc?.maxFps ?: 0).coerceAtMost(60),
            hwH264DecoderMaxLongEdge = (dec?.maxLongEdge ?: 0).coerceAtMost(4096),
            encoderName = (enc?.name ?: "none").take(60),
            decoderName = (dec?.name ?: "none").take(60)
        )
    }

    private fun findCodec(isEncoder: Boolean, allowSoftwareFallback: Boolean): CodecSelection? {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Exception) {
            return null
        }

        var bestHw: CodecSelection? = null
        var bestSw: CodecSelection? = null

        for (info in infos) {
            if (info.isEncoder != isEncoder) continue
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias) continue
            if (!info.supportedTypes.any { it.equals(MIME_AVC, ignoreCase = true) }) continue

            val caps = try {
                info.getCapabilitiesForType(MIME_AVC)
            } catch (_: Exception) {
                continue
            }
            val vc = caps.videoCapabilities ?: continue
            val isHw = isHardwareCodec(info)
            val selection = buildSelection(info.name, isHw, caps, vc)

            if (isHw) {
                if (bestHw == null || selection.maxLongEdge > bestHw.maxLongEdge) {
                    bestHw = selection
                }
            } else if (allowSoftwareFallback) {
                // Prefer goldfish (emulator) over pure c2.android/OMX.google software codec
                val isGoldfish = info.name.contains("goldfish", ignoreCase = true)
                val bestIsGoldfish = bestSw?.name?.contains("goldfish", ignoreCase = true) == true
                if (bestSw == null || (isGoldfish && !bestIsGoldfish)) {
                    bestSw = selection
                }
            }
        }

        return bestHw ?: bestSw
    }

    private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        val name = info.name.lowercase()
        if (name.startsWith("c2.android.") ||
            name.startsWith("omx.google.") ||
            name.startsWith("c2.google.") ||
            name.startsWith("omx.ffmpeg.")
        ) {
            return false
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            true
        }
    }

    private fun buildSelection(
        name: String,
        isHardware: Boolean,
        caps: MediaCodecInfo.CodecCapabilities,
        vc: MediaCodecInfo.VideoCapabilities
    ): CodecSelection {
        val maxW = vc.supportedWidths.upper.coerceIn(320, 4096)
        val maxH = vc.supportedHeights.upper.coerceIn(320, 4096)
        val wAlign = vc.widthAlignment.coerceIn(2, 64)
        val hAlign = vc.heightAlignment.coerceIn(2, 64)
        val maxFps = vc.supportedFrameRates.upper.coerceIn(15, 60)

        var mainMaxLevel = 0
        var baselineMaxLevel = 0
        for (pl in caps.profileLevels) {
            when (pl.profile) {
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain -> {
                    if (pl.level > mainMaxLevel) mainMaxLevel = pl.level
                }
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline -> {
                    if (pl.level > baselineMaxLevel) baselineMaxLevel = pl.level
                }
            }
        }

        val (profile, level) = when {
            mainMaxLevel > 0 -> {
                val capped = minOf(mainMaxLevel, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain to capped
            }
            baselineMaxLevel > 0 -> {
                val capped = minOf(baselineMaxLevel, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline to capped
            }
            else -> 0 to 0
        }

        val supportsIntra = try {
            caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_IntraRefresh)
        } catch (_: Exception) {
            false
        }

        return CodecSelection(
            name = name,
            isHardware = isHardware,
            maxWidth = maxW,
            maxHeight = maxH,
            widthAlignment = wAlign,
            heightAlignment = hAlign,
            maxFps = maxFps,
            preferredProfile = profile,
            preferredLevel = level,
            videoCapabilities = vc,
            supportsIntraRefresh = supportsIntra
        )
    }
}
