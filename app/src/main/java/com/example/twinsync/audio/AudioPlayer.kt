package com.example.twinsync.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import com.example.twinsync.BuildConfig
import com.example.twinsync.crypto.PacketCipher
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Controller-side audio player:
 * - Decodes Opus (or AAC fallback) MediaCodec frames
 * - Adaptive JitterBuffer with underrun counting and click-free fade
 * - Output to low-latency AudioTrack (PERFORMANCE_MODE_LOW_LATENCY)
 * - Reports 1 Hz AUDIO_STATS back to host
 */
class AudioPlayer(
    private val linkEngine: LinkEngine,
    private val audioCipher: PacketCipher,
    private val onAudioRateTick: ((pktsPerSec: Int, codecLabel: String) -> Unit)? = null
) {
    private val isRunning = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)

    private val jitterBuffer = JitterBuffer(
        initialTargetDelayMs = JitterBuffer.DEFAULT_TARGET_DELAY_MS,
        minDelayMs = JitterBuffer.MIN_DELAY_MS,
        maxDelayMs = JitterBuffer.MAX_DELAY_MS,
        frameDurationMs = JitterBuffer.DEFAULT_FRAME_DURATION_MS
    )
    private var decoder: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var playoutThread: Thread? = null

    private var activeConfig: AudioConfigMessage? = null
    private val parsedHeader = ParsedAudioHeader()
    private val rxLock = Any()
    private val rxPlainScratch = ByteArray(AudioDatagram.MAX_AUDIO_PAYLOAD_BYTES)
    private val packetsInWindow = java.util.concurrent.atomic.AtomicInteger(0)

    private val latestAudioPtsMicros = AtomicLong(0L)
    private var lastStatsReportMs = 0L
    private val totalEncodedBytes = AtomicLong(0L)

    // Debug hook to tap decoded PCM samples for frequency / latency verification
    var debugDecodedPcmTap: ((pcmData: ByteArray, length: Int, ptsMicros: Long) -> Unit)? = null

    fun getLatestAudioPtsMicros(): Long = latestAudioPtsMicros.get()
    fun getUnderruns(): Int = jitterBuffer.underruns
    fun getLateDropped(): Int = jitterBuffer.lateDropped
    fun getBufferedMs(): Int = jitterBuffer.getBufferedDurationMs().toInt()

    fun configure(config: AudioConfigMessage) {
        activeConfig = config
    }

    fun start() {
        if (isRunning.getAndSet(true)) return
        val config = activeConfig ?: AudioConfigMessage(AudioCodec.OPUS)

        playoutThread = Thread({
            runPlayoutLoop(config)
        }, "TwinSync-AudioPlay").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
        try {
            audioTrack?.setVolume(if (muted) 0f else 1f)
        } catch (_: Exception) {}
    }

    /**
     * Feed an encrypted incoming UDP audio datagram from network into jitter buffer.
     */
    fun onIncomingDatagram(packet: ByteArray, offset: Int, length: Int) {
        if (!isRunning.get()) return

        try {
            val plainLen: Int
            val seq: Int
            val ptsMicros: Long
            val frameCopy: ByteArray
            synchronized(rxLock) {
                plainLen = AudioDatagram.openAndUnpack(
                    cipher = audioCipher,
                    packet = packet,
                    offset = offset,
                    length = length,
                    headerOut = parsedHeader,
                    outPayload = rxPlainScratch
                )
                seq = parsedHeader.audioSeq
                ptsMicros = (parsedHeader.ptsMicrosLow32.toLong() and 0xFFFFFFFFL)
                frameCopy = rxPlainScratch.copyOf(plainLen)
            }
            totalEncodedBytes.addAndGet(plainLen.toLong())
            packetsInWindow.incrementAndGet()
            val nowMs = SystemClock.uptimeMillis()

            jitterBuffer.push(
                audioSeq = seq,
                ptsMicros = ptsMicros,
                data = frameCopy,
                arrivalTimeMs = nowMs
            )
        } catch (_: Exception) {
            // Malformed or tampered packet silently dropped
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        playoutThread?.interrupt()
        try {
            playoutThread?.join(500)
        } catch (_: InterruptedException) {}
        playoutThread = null

        cleanupHardware()
        jitterBuffer.reset()
    }

    private fun runPlayoutLoop(config: AudioConfigMessage) {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        try {
            initHardware(config)
            val track = audioTrack ?: return
            val dec = decoder ?: return

            track.play()
            dec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            val outPcmBuffer = ByteArray(4096)
            var lastPcmSample: Short = 0
            var inStarvation = false
            var pendingPacket: AudioPacket? = null

            while (isRunning.get() && !Thread.currentThread().isInterrupted) {
                val nowMs = SystemClock.uptimeMillis()

                // Check 1 Hz stats reporting
                if (nowMs - lastStatsReportMs >= 1000L) {
                    lastStatsReportMs = nowMs
                    sendAudioStats()
                }

                // Poll packet atomically first, then dequeue MediaCodec input buffer so an inIdx is never orphaned.
                var fedAny = false
                while (isRunning.get()) {
                    val packet = pendingPacket ?: jitterBuffer.poll(nowMs) ?: break
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) {
                        pendingPacket = packet
                        break
                    }
                    pendingPacket = null
                    inStarvation = false
                    fedAny = true
                    latestAudioPtsMicros.set(packet.ptsMicros)
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(packet.data)
                        dec.queueInputBuffer(inIdx, 0, packet.data.size, packet.ptsMicros, 0)
                    } else {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                    }
                }
                if (!fedAny && pendingPacket == null && jitterBuffer.size() == 0) {
                    if (jitterBuffer.underruns > 0 && !inStarvation) {
                        inStarvation = true
                        val silence = JitterBuffer.generateSilenceWithFade(lastPcmSample)
                        track.write(silence, 0, silence.size)
                    }
                }

                // Drain decoded PCM from decoder
                var outIdx = dec.dequeueOutputBuffer(bufferInfo, 0L)
                while (outIdx >= 0 && isRunning.get()) {
                    val outBuf = dec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        val pcmLen = bufferInfo.size.coerceAtMost(outPcmBuffer.size)
                        outBuf.position(bufferInfo.offset)
                        outBuf.get(outPcmBuffer, 0, pcmLen)

                        // Remember last sample for smooth underrun fade
                        if (pcmLen >= 2) {
                            lastPcmSample = ((outPcmBuffer[pcmLen - 2].toInt() and 0xFF) or
                                (outPcmBuffer[pcmLen - 1].toInt() shl 8)).toShort()
                        }

                        // Debug tap for test verification
                        debugDecodedPcmTap?.invoke(outPcmBuffer, pcmLen, bufferInfo.presentationTimeUs)
                        if (BuildConfig.AUTOMATION) {
                            globalDecodedPcmTap?.invoke(outPcmBuffer, pcmLen, bufferInfo.presentationTimeUs)
                            recordDecodedAudioTelemetry(outPcmBuffer, pcmLen, bufferInfo.presentationTimeUs)
                        }

                        if (!isMuted.get()) {
                            track.write(outPcmBuffer, 0, pcmLen)
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    outIdx = dec.dequeueOutputBuffer(bufferInfo, 0L)
                }
                if (!fedAny) {
                    Thread.sleep(4)
                }
            }
        } catch (e: Exception) {
            if (BuildConfig.AUTOMATION) {
                android.util.Log.e("TwinSyncAudioTap", "AudioPlayer loop error: ${e.message}", e)
            }
        } finally {
            cleanupHardware()
        }
    }

    private fun initHardware(config: AudioConfigMessage) {
        // Configure AudioTrack
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(config.sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val minBuf = AudioTrack.getMinBufferSize(
            config.sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf.coerceAtLeast(3840 * 2))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = track

        // Configure MediaCodec Decoder
        val mime = config.codec.mimeType
        val dec = MediaCodec.createDecoderByType(mime)
        val mediaFormat = MediaFormat.createAudioFormat(mime, config.sampleRate, config.channels)

        if (config.codec == AudioCodec.OPUS) {
            val csdBuffers = OpusCsd.buildCsdBuffers(config.csd)
            mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csdBuffers.csd0))
            mediaFormat.setByteBuffer("csd-1", ByteBuffer.wrap(csdBuffers.csd1))
            mediaFormat.setByteBuffer("csd-2", ByteBuffer.wrap(csdBuffers.csd2))
        } else if (config.codec == AudioCodec.AAC && config.csd.isNotEmpty()) {
            mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(config.csd))
        }

        dec.configure(mediaFormat, null, null, 0)
        decoder = dec
    }

    private val telemetrySampleAccumulator = ShortArray(4800)
    private var telemetrySamplesCount = 0
    private var lastTelemetryLogTime = 0L
    private var totalDecodedBytes = 0L
    private var telemetryStartTime = 0L
    private var lastRxClickLogWallMs = 0L
    private var lastDecodedWallMs = 0L

    private fun recordDecodedAudioTelemetry(pcmBytes: ByteArray, len: Int, ptsUs: Long) {
        val now = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        if (telemetryStartTime == 0L) telemetryStartTime = now
        if (lastDecodedWallMs > 0L && nowWall - lastDecodedWallMs > 500L) {
            android.util.Log.e("TwinSyncAudioTap", "AUDIO_RESUMED wallMs=$nowWall gapMs=${nowWall - lastDecodedWallMs}")
        }
        lastDecodedWallMs = nowWall
        totalDecodedBytes += len

        val samplesInPacket = len / 2
        var hasClick = false
        for (i in 0 until samplesInPacket) {
            val sample = ((pcmBytes[i * 2].toInt() and 0xFF) or (pcmBytes[i * 2 + 1].toInt() shl 8)).toShort()
            if (sample > 25000) {
                hasClick = true
            }
            if (i % 2 == 0 && telemetrySamplesCount < telemetrySampleAccumulator.size) {
                telemetrySampleAccumulator[telemetrySamplesCount++] = sample
            }
        }

        if (hasClick && nowWall - lastRxClickLogWallMs >= 250L) {
            lastRxClickLogWallMs = nowWall
            android.util.Log.e("TwinSyncAudioTap", "CLICK_RX wallMs=$nowWall")
        }

        if (now - lastTelemetryLogTime >= 2000L && telemetrySamplesCount >= 2400) {
            lastTelemetryLogTime = now
            val copy = telemetrySampleAccumulator.copyOf(telemetrySamplesCount)
            val peakHz = ToneSource.estimatePeakFrequencyHz(copy, 440f, 48000f, 0.02f)
            val freqPass = peakHz in 431.2f..448.8f
            var sumSq = 0.0
            for (j in 0 until telemetrySamplesCount) {
                val s = telemetrySampleAccumulator[j].toDouble()
                sumSq += s * s
            }
            val rms = kotlin.math.sqrt(sumSq / telemetrySamplesCount)
            val elapsedSec = ((now - telemetryStartTime) / 1000.0).coerceAtLeast(0.1)
            val encodedBitrateBps = (totalEncodedBytes.get() * 8 / elapsedSec).toInt()
            val pcmBitrateBps = (totalDecodedBytes * 8 / elapsedSec).toInt()

            android.util.Log.e(
                "TwinSyncAudioTap",
                "TELEMETRY: codec=${activeConfig?.codec ?: AudioCodec.OPUS}, peakHz=${peakHz.toInt()}, freq440Pass=$freqPass, rms=${rms.toInt()}, underruns=${jitterBuffer.underruns}, encodedBitrateBps=$encodedBitrateBps, pcmBitrateBps=$pcmBitrateBps, bufferMs=${jitterBuffer.getBufferedDurationMs()}"
            )
            telemetrySamplesCount = 0
        }
    }

    private fun cleanupHardware() {
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null

        try {
            decoder?.stop()
            decoder?.release()
        } catch (_: Exception) {}
        decoder = null
    }

    private fun sendAudioStats() {
        val pktsPerSec = packetsInWindow.getAndSet(0)
        onAudioRateTick?.invoke(pktsPerSec, activeConfig?.codec?.name ?: "")
        val stats = AudioStatsMessage(
            underruns = jitterBuffer.underruns,
            bufferMs = jitterBuffer.getBufferedDurationMs().toInt(),
            lateDropped = jitterBuffer.lateDropped
        )
        if (linkEngine.state.value is LinkState.Connected) {
            linkEngine.send(AudioMessageTypes.AUDIO_STATS, stats.encode(), critical = false)
        }
    }

    companion object {
        @Volatile
        var globalDecodedPcmTap: ((pcmData: ByteArray, length: Int, ptsMicros: Long) -> Unit)? = null
    }
}
