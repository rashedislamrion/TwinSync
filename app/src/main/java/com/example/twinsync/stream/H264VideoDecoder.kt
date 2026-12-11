package com.example.twinsync.stream

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * On-demand low-latency H.264 hardware decoder running in async callback mode on ONE dedicated
 * [HandlerThread] and rendering directly to the MirrorActivity [SurfaceView] surface.
 *
 * Key properties:
 * - Max 2 queued input frames; drops older non-key frames if queue builds up to keep latency low.
 * - Immediately releases output buffers to the surface (`releaseOutputBuffer(index, true)`).
 * - Cleanly reconfigures on new `configGeneration` without leaking the prior codec.
 * - Safely detaches/reattaches surface across Activity pauses/rotations and requests a keyframe.
 */
class H264VideoDecoder(
    private val codecSelection: CodecSelection,
    private val onNeedKeyframe: () -> Unit,
    private val onDecoderError: (String) -> Unit,
    private val onFrameRendered: ((ptsMicrosLow32: Int) -> Unit)? = null
) {
    private data class QueuedFrame(
        val data: ByteArray,
        val length: Int,
        val ptsMicrosLow32: Int,
        val isKeyframe: Boolean,
        val enqueuedAtMs: Long
    )

    private val released = AtomicBoolean(false)
    private val handlerThread = HandlerThread(
        "TwinSync-H264Dec",
        android.os.Process.THREAD_PRIORITY_DISPLAY
    ).apply { start() }
    private val handler = Handler(handlerThread.looper)

    private val pendingFrames = ArrayDeque<QueuedFrame>(MAX_QUEUED_FRAMES + 1)
    private val availableInputIndices = ArrayDeque<Int>(8)
    private val enqueuedTimestamps = HashMap<Long, Long>(8)

    private var codec: MediaCodec? = null
    private var currentSurface: Surface? = null
    private var currentConfig: StreamConfigMessage? = null
    private var awaitingFirstKeyframe = true
    private var monoPtsUs: Long = 1_000L

    private val decodedCount = AtomicInteger(0)
    private val droppedQueueCount = AtomicInteger(0)
    private val lastQueueMs = AtomicInteger(0)
    private val lastRenderedPtsLow32 = AtomicInteger(0)
    private val totalDecodedEver = AtomicLong(0L)
    private val lastRenderedMonoMs = AtomicLong(0L)
    private val freezeOver400Ms = AtomicLong(0L)

    fun codecName(): String = codecSelection.name
    fun totalFramesDecoded(): Long = totalDecodedEver.get()
    fun lastRenderedPtsLow32(): Int = lastRenderedPtsLow32.get()

    fun consumeFreezeMs(): Long {
        val now = System.nanoTime() / 1_000_000L
        val prev = lastRenderedMonoMs.get()
        var accumulated = freezeOver400Ms.getAndSet(0L)
        if (prev > 0L) {
            val tailGap = now - prev
            if (tailGap > 400L) {
                accumulated += (tailGap - 400L)
                lastRenderedMonoMs.set(now - 400L)
            }
        }
        return accumulated.coerceAtMost(1_000L)
    }

    fun consumeDecodedStats(): Triple<Int, Int, Int> {
        val decoded = decodedCount.getAndSet(0)
        val dropped = droppedQueueCount.getAndSet(0)
        val qMs = lastQueueMs.get()
        return Triple(decoded, dropped, qMs)
    }

    fun configure(config: StreamConfigMessage) {
        if (released.get()) return
        handler.post {
            if (released.get()) return@post
            val prev = currentConfig
            val needsReconfig = prev == null ||
                prev.streamId != config.streamId ||
                prev.configGeneration != config.configGeneration ||
                prev.encodedWidth != config.encodedWidth ||
                prev.encodedHeight != config.encodedHeight ||
                !prev.spsPpsBlob.contentEquals(config.spsPpsBlob)
            currentConfig = config
            if (needsReconfig && currentSurface?.isValid == true) {
                recreateCodecOnHandler(config, currentSurface!!)
            }
        }
    }

    fun attachSurface(surface: Surface) {
        if (released.get()) return
        handler.post {
            if (released.get()) return@post
            if (!surface.isValid) return@post
            currentSurface = surface
            val cfg = currentConfig
            if (cfg != null) {
                recreateCodecOnHandler(cfg, surface)
                onNeedKeyframe()
            }
        }
    }

    fun detachSurface() {
        if (released.get()) return
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                currentSurface = null
                stopCodecOnHandler()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            try {
                latch.await(500L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }
    }

    fun enqueueFrame(frame: ReassembledFrame) {
        if (released.get()) return
        val nowMs = System.nanoTime() / 1_000_000L
        val qf = QueuedFrame(
            data = frame.data,
            length = frame.length,
            ptsMicrosLow32 = frame.ptsMicrosLow32,
            isKeyframe = frame.isKeyframe,
            enqueuedAtMs = nowMs
        )
        handler.post {
            if (released.get()) return@post
            if (codec == null) return@post

            if (awaitingFirstKeyframe) {
                if (!qf.isKeyframe) {
                    droppedQueueCount.incrementAndGet()
                    return@post
                }
                awaitingFirstKeyframe = false
            }

            // Keep queue strictly bounded to MAX_QUEUED_FRAMES (2); drop oldest non-key frames first
            while (pendingFrames.size >= MAX_QUEUED_FRAMES) {
                val dropped = dropOldestNonKeyFrame()
                if (!dropped) {
                    // All queued are keyframes; drop oldest to favor freshest keyframe
                    pendingFrames.pollFirst()
                }
                droppedQueueCount.incrementAndGet()
            }

            pendingFrames.addLast(qf)
            drainInputQueueOnHandler()
        }
    }

    private fun dropOldestNonKeyFrame(): Boolean {
        val iter = pendingFrames.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            if (!item.isKeyframe) {
                iter.remove()
                return true
            }
        }
        return false
    }

    private fun recreateCodecOnHandler(config: StreamConfigMessage, surface: Surface) {
        stopCodecOnHandler()
        if (!surface.isValid) return

        val mediaCodec = try {
            MediaCodec.createByCodecName(codecSelection.name)
        } catch (e: Exception) {
            onDecoderError("Decoder create failed: ${e.message ?: "unknown"}")
            return
        }

        val callback = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                if (released.get() || mc !== codec) return
                availableInputIndices.addLast(index)
                drainInputQueueOnHandler()
            }

            override fun onOutputBufferAvailable(
                mc: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo
            ) {
                if (released.get() || mc !== codec) return
                val enqueuedMs = enqueuedTimestamps.remove(info.presentationTimeUs)
                if (enqueuedMs != null) {
                    val nowMs = System.nanoTime() / 1_000_000L
                    lastQueueMs.set((nowMs - enqueuedMs).toInt().coerceAtLeast(0))
                }
                val renderedPtsLow32 = (info.presentationTimeUs and 0xFFFFFFFFL).toInt()
                try {
                    mc.releaseOutputBuffer(index, true)
                    val renderNowMs = System.nanoTime() / 1_000_000L
                    val prevRenderMs = lastRenderedMonoMs.getAndSet(renderNowMs)
                    if (prevRenderMs > 0L) {
                        val gap = renderNowMs - prevRenderMs
                        if (gap > 400L) {
                            freezeOver400Ms.addAndGet(gap - 400L)
                        }
                    }
                    decodedCount.incrementAndGet()
                    totalDecodedEver.incrementAndGet()
                    lastRenderedPtsLow32.set(renderedPtsLow32)
                    onFrameRendered?.invoke(renderedPtsLow32)
                } catch (_: Exception) {
                }
            }

            override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                if (released.get() || mc !== codec) return
                onDecoderError("Decoder error: ${e.diagnosticInfo}")
            }

            override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                // Direct SurfaceView rendering handles output format automatically
            }
        }

        try {
            mediaCodec.setCallback(callback, handler)
            configureDecoderWithFallback(mediaCodec, config, surface)
            mediaCodec.start()
            codec = mediaCodec
            awaitingFirstKeyframe = true
        } catch (e: Exception) {
            try {
                mediaCodec.release()
            } catch (_: Exception) {
            }
            onDecoderError("Decoder configure failed: ${e.message ?: "unknown"}")
        }
    }

    private fun configureDecoderWithFallback(
        mediaCodec: MediaCodec,
        config: StreamConfigMessage,
        surface: Surface
    ) {
        val full = buildDecoderFormat(config, includeLowLatency = true, includeOperatingRate = true)
        try {
            mediaCodec.configure(full, surface, null, 0)
            return
        } catch (_: Exception) {
        }

        val noOpRate = buildDecoderFormat(config, includeLowLatency = true, includeOperatingRate = false)
        try {
            mediaCodec.configure(noOpRate, surface, null, 0)
            return
        } catch (_: Exception) {
        }

        val minimal = buildDecoderFormat(config, includeLowLatency = false, includeOperatingRate = false)
        mediaCodec.configure(minimal, surface, null, 0)
    }

    private fun buildDecoderFormat(
        config: StreamConfigMessage,
        includeLowLatency: Boolean,
        includeOperatingRate: Boolean
    ): MediaFormat {
        val fmt = MediaFormat.createVideoFormat(
            CodecCapabilitiesProbe.MIME_AVC,
            config.encodedWidth.coerceAtLeast(16),
            config.encodedHeight.coerceAtLeast(16)
        )
        val (sps, pps) = H264ConfigParser.splitAnnexB(config.spsPpsBlob)
        if (sps != null && sps.isNotEmpty()) {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        }
        if (pps != null && pps.isNotEmpty()) {
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        }
        if (includeLowLatency) {
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        if (includeOperatingRate) {
            fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(config.fps * 2, 60))
        }
        return fmt
    }

    private fun drainInputQueueOnHandler() {
        val mc = codec ?: return
        while (availableInputIndices.isNotEmpty() && pendingFrames.isNotEmpty()) {
            val index = availableInputIndices.pollFirst() ?: break
            val frame = pendingFrames.pollFirst() ?: break
            try {
                val inputBuf = mc.getInputBuffer(index) ?: continue
                inputBuf.clear()
                if (frame.length > inputBuf.capacity()) {
                    mc.queueInputBuffer(index, 0, 0, 0L, 0)
                    droppedQueueCount.incrementAndGet()
                    continue
                }
                inputBuf.put(frame.data, 0, frame.length)
                // Encode original low-32 pts into presentationTimeUs (non-negative monotonic fallback if 0)
                val ptsUs = if (frame.ptsMicrosLow32 != 0) {
                    frame.ptsMicrosLow32.toLong() and 0xFFFFFFFFL
                } else {
                    monoPtsUs.also { monoPtsUs += 33_333L }
                }
                if (enqueuedTimestamps.size > 16) {
                    enqueuedTimestamps.clear()
                }
                enqueuedTimestamps[ptsUs] = frame.enqueuedAtMs
                val flags = if (frame.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                mc.queueInputBuffer(index, 0, frame.length, ptsUs, flags)
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun stopCodecOnHandler() {
        pendingFrames.clear()
        availableInputIndices.clear()
        enqueuedTimestamps.clear()
        val mc = codec
        codec = null
        if (mc != null) {
            try {
                mc.stop()
            } catch (_: Exception) {
            }
            try {
                mc.release()
            } catch (_: Exception) {
            }
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                currentSurface = null
                currentConfig = null
                stopCodecOnHandler()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            try {
                latch.await(750L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }
        handlerThread.quitSafely()
        try {
            handlerThread.join(500L)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        const val MAX_QUEUED_FRAMES = 2
    }
}
