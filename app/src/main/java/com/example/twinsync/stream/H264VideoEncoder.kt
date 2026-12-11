package com.example.twinsync.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-demand hardware H.264 encoder fed via an input [Surface] (VirtualDisplay or debug Canvas).
 * Runs one dedicated blocking output-drain thread (zero busy loops, zero idle overhead).
 */
class H264VideoEncoder(
    val codecSelection: CodecSelection,
    val width: Int,
    val height: Int,
    val fps: Int,
    initialBitrateKbps: Int,
    val bitrateMode: Int = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
    val profile: Int = codecSelection.preferredProfile,
    val level: Int = codecSelection.preferredLevel,
    val useLowLatencyExtras: Boolean = true,
    val stepNumber: Int = 1,
    private val onConfigReady: (spsPpsBlob: ByteArray, profile: Int, level: Int) -> Unit,
    private val onEncodedFrame: (
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsMicros: Long,
        isKeyframe: Boolean,
        isConfigRepeat: Boolean
    ) -> Unit,
    private val onEncoderError: (String) -> Unit
) {
    private val codecLock = Any()
    private val running = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var drainThread: Thread? = null

    @Volatile
    private var cachedSpsPps: ByteArray = ByteArray(0)
    @Volatile
    private var configDelivered = false

    val inputSurface: Surface
        get() = checkNotNull(surface) { "Encoder not started" }

    val configuredProfile: Int = codecSelection.preferredProfile
    val configuredLevel: Int = codecSelection.preferredLevel

    fun start(bitrateKbps: Int = initialBitrateKbpsParam) {
        if (released.get() || !running.compareAndSet(false, true)) return
        val mediaCodec = MediaCodec.createByCodecName(codecSelection.name)
        try {
            configureWithFallback(mediaCodec, bitrateKbps)
            val inputSurf = mediaCodec.createInputSurface()
            mediaCodec.start()
            synchronized(codecLock) {
                codec = mediaCodec
                surface = inputSurf
            }
            drainThread = Thread({ runDrainLoop(mediaCodec) }, "TwinSync-H264Enc").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            running.set(false)
            try {
                mediaCodec.release()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private val initialBitrateKbpsParam = initialBitrateKbps

    private fun configureWithFallback(mediaCodec: MediaCodec, bitrateKbps: Int) {
        // Attempt 1: configured profile/level, bitrateMode and lowLatencyExtras
        val targetFormat = buildFormat(
            bitrateKbps = bitrateKbps,
            targetBitrateMode = bitrateMode,
            includeProfileLevel = profile > 0 && level > 0,
            includeLowLatencyExtras = useLowLatencyExtras
        )
        try {
            mediaCodec.configure(targetFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return
        } catch (_: Exception) {
        }

        // Attempt 2: without explicit profile/level
        val noProfileFormat = buildFormat(
            bitrateKbps = bitrateKbps,
            targetBitrateMode = bitrateMode,
            includeProfileLevel = false,
            includeLowLatencyExtras = useLowLatencyExtras
        )
        try {
            mediaCodec.configure(noProfileFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return
        } catch (_: Exception) {
        }

        // Attempt 3: minimal surface AVC format
        val minimalFormat = buildFormat(
            bitrateKbps = bitrateKbps,
            targetBitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            includeProfileLevel = false,
            includeLowLatencyExtras = false
        )
        mediaCodec.configure(minimalFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    private fun buildFormat(
        bitrateKbps: Int,
        targetBitrateMode: Int,
        includeProfileLevel: Boolean,
        includeLowLatencyExtras: Boolean
    ): MediaFormat {
        return MediaFormat.createVideoFormat(CodecCapabilitiesProbe.MIME_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps.coerceAtLeast(PresetSelector.MIN_BITRATE_KBPS) * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceIn(10, 60))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_BITRATE_MODE, targetBitrateMode)

            if (includeLowLatencyExtras) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_AFTER_US)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                }
                if (codecSelection.supportsIntraRefresh) {
                    setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, fps.coerceIn(10, 60) * 2)
                }
                setInteger("prepend-sps-pps-to-idr-frames", 1)
            }
            if (includeProfileLevel) {
                setInteger(MediaFormat.KEY_PROFILE, profile)
                setInteger(MediaFormat.KEY_LEVEL, level)
            }
        }
    }

    fun requestKeyFrame() {
        synchronized(codecLock) {
            val c = codec ?: return
            if (!running.get() || released.get()) return
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                c.setParameters(params)
            } catch (_: Exception) {
            }
        }
    }

    fun updateBitrateKbps(bitrateKbps: Int) {
        synchronized(codecLock) {
            val c = codec ?: return
            if (!running.get() || released.get()) return
            try {
                val params = Bundle().apply {
                    putInt(
                        MediaCodec.PARAMETER_KEY_VIDEO_BITRATE,
                        bitrateKbps.coerceAtLeast(PresetSelector.MIN_BITRATE_KBPS) * 1000
                    )
                }
                c.setParameters(params)
            } catch (_: Exception) {
            }
        }
    }

    private fun runDrainLoop(mediaCodec: MediaCodec) {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        } catch (_: Throwable) {
        }
        val info = MediaCodec.BufferInfo()
        var scratch = ByteArray(INITIAL_SCRATCH_BYTES)

        while (running.get() && !released.get()) {
            val outIndex = try {
                mediaCodec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            } catch (e: IllegalStateException) {
                if (running.get() && !released.get()) {
                    onEncoderError("Encoder dequeue failed: ${e.message ?: "illegal state"}")
                }
                break
            } catch (e: Exception) {
                if (running.get() && !released.get()) {
                    onEncoderError("Encoder error: ${e.message ?: "unknown"}")
                }
                break
            }

            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue

                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = try {
                        mediaCodec.outputFormat
                    } catch (_: Exception) {
                        null
                    }
                    if (fmt != null) {
                        val sps = copyByteBuffer(fmt.getByteBuffer("csd-0"))
                        val pps = copyByteBuffer(fmt.getByteBuffer("csd-1"))
                        val combined = H264ConfigParser.combineAnnexB(sps, pps)
                        if (combined.isNotEmpty() && combined.size <= StreamMessageTypes.MAX_SPS_PPS_BYTES) {
                            cachedSpsPps = combined
                            if (!configDelivered) {
                                configDelivered = true
                                onConfigReady(combined, configuredProfile, configuredLevel)
                            }
                        }
                    }
                }

                outIndex >= 0 -> {
                    try {
                        val outBuf = mediaCodec.getOutputBuffer(outIndex)
                        if (outBuf != null && info.size > 0) {
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)

                            if (isConfig) {
                                val cfg = ByteArray(info.size)
                                outBuf.get(cfg)
                                if (cfg.size <= StreamMessageTypes.MAX_SPS_PPS_BYTES) {
                                    cachedSpsPps = cfg
                                    if (!configDelivered) {
                                        configDelivered = true
                                        onConfigReady(cfg, configuredProfile, configuredLevel)
                                    }
                                }
                            } else {
                                val spsPps = cachedSpsPps
                                val needPrepend = isKey && spsPps.isNotEmpty() && !startsWithSps(outBuf, info.offset, info.size)
                                val totalLen = info.size + if (needPrepend) spsPps.size else 0
                                if (totalLen <= FrameReassembler.MAX_FRAME_BYTES) {
                                    if (scratch.size < totalLen) {
                                        scratch = ByteArray(totalLen)
                                    }
                                    var writeOff = 0
                                    if (needPrepend) {
                                        System.arraycopy(spsPps, 0, scratch, 0, spsPps.size)
                                        writeOff = spsPps.size
                                    }
                                    outBuf.position(info.offset)
                                    outBuf.get(scratch, writeOff, info.size)
                                    onEncodedFrame(
                                        scratch,
                                        0,
                                        totalLen,
                                        info.presentationTimeUs,
                                        isKey,
                                        needPrepend
                                    )
                                }
                            }
                        }
                    } finally {
                        try {
                            mediaCodec.releaseOutputBuffer(outIndex, false)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    private fun startsWithSps(buf: ByteBuffer, offset: Int, size: Int): Boolean {
        if (size < 5) return false
        val b0 = buf.get(offset).toInt()
        val b1 = buf.get(offset + 1).toInt()
        val b2 = buf.get(offset + 2).toInt()
        val b3 = buf.get(offset + 3).toInt()
        return if (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 1) {
            (buf.get(offset + 4).toInt() and 0x1F) == 7
        } else if (b0 == 0 && b1 == 0 && b2 == 1) {
            (b3 and 0x1F) == 7
        } else {
            false
        }
    }

    private fun copyByteBuffer(buf: ByteBuffer?): ByteArray? {
        if (buf == null) return null
        val dup = buf.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        running.set(false)
        val threadToJoin = drainThread
        drainThread = null
        threadToJoin?.interrupt()
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.join(100L)
            } catch (_: InterruptedException) {
            }
        }
        synchronized(codecLock) {
            val c = codec
            val s = surface
            codec = null
            surface = null
            if (c != null) {
                try {
                    c.stop()
                } catch (_: Exception) {
                }
                try {
                    c.release()
                } catch (_: Exception) {
                }
            }
            if (s != null) {
                try {
                    s.release()
                } catch (_: Exception) {
                }
            }
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread() && threadToJoin.isAlive) {
            threadToJoin.interrupt()
            try {
                threadToJoin.join(500L)
            } catch (_: InterruptedException) {
            }
        }
    }

    companion object {
        const val I_FRAME_INTERVAL_SEC = 8
        const val REPEAT_FRAME_AFTER_US = 500_000
        private const val DEQUEUE_TIMEOUT_US = 25_000L
        private const val INITIAL_SCRATCH_BYTES = 131_072 // 128 KB
    }
}
