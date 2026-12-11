package com.example.twinsync.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.twinsync.BuildConfig
import com.example.twinsync.crypto.PacketCipher
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host-side audio capture pipeline:
 * - Captures internal device audio via AudioPlaybackCaptureConfiguration (Android 10+ / API 29+)
 * - Encodes with MediaCodec Opus (or AAC fallback)
 * - Transmits 0x04 AUDIO_PACKET UDP datagrams with independent AEAD encryption
 * - Exactly ONE blocking capture thread (zero busy loop, zero cost when idle/muted)
 */
class AudioCapturePipeline(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val streamId: Int,
    private val audioCipher: PacketCipher,
    private val linkEngine: LinkEngine,
    private val udpSendAction: (packet: ByteArray, length: Int) -> Unit,
    private val debugForceAac: Boolean = false
) {
    private val pipelineLock = Any()
    private val isRunning = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)
    private val audioSeq = AtomicInteger(1)

    private var audioRecord: AudioRecord? = null
    private var encoder: MediaCodec? = null
    private var captureThread: Thread? = null

    private var activeCodec = AudioCodec.OPUS
    private var activeEncoderName: String? = null
    private var cachedMinBufSize: Int = -1
    private var csdSent = false
    private var hasSentFirstPacket = false
    @Volatile
    private var lastActiveSoundElapsedMs = 0L
    @Volatile
    private var reportedSilent = false
    private var lastTxClickLogWallMs = 0L
    private val encodedScratch = ByteArray(AudioDatagram.MAX_AUDIO_PAYLOAD_BYTES)

    // Debug hook to inspect captured PCM samples
    var debugPcmTap: ((pcmData: ByteArray, length: Int) -> Unit)? = null

    fun isHardwareActive(): Boolean = synchronized(pipelineLock) {
        audioRecord != null || encoder != null
    }

    fun start() {
        if (isRunning.getAndSet(true)) return

        // 1. Check RECORD_AUDIO runtime permission
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            sendAudioState(AudioState.UNAVAILABLE_PERMISSION)
            isRunning.set(false)
            return
        }

        // 2. Select codec (prefer Opus, fallback to AAC) and cache encoder component name
        val selected = selectAudioCodec()
        if (selected == null) {
            sendAudioState(AudioState.UNAVAILABLE_CODEC)
            isRunning.set(false)
            return
        }
        activeCodec = selected.first
        activeEncoderName = selected.second

        if (!isMuted.get()) {
            startWorkerThread()
        } else {
            sendAudioState(AudioState.MUTED)
        }
    }

    fun setMuted(muted: Boolean) {
        if (isMuted.getAndSet(muted) == muted) return
        if (muted) {
            sendAudioState(AudioState.MUTED)
            if (isRunning.get()) {
                stopWorkerAndHardware()
                if (BuildConfig.AUTOMATION) {
                    android.util.Log.e("TwinSyncAudioHost", "MUTED: audioRecord=${audioRecord != null}, encoder=${encoder != null}")
                }
            }
        } else {
            if (isRunning.get()) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    sendAudioState(AudioState.UNAVAILABLE_PERMISSION)
                    return
                }
                if (BuildConfig.AUTOMATION) {
                    android.util.Log.e("TwinSyncAudioHost", "UNMUTE_REQ: wallMs=${System.currentTimeMillis()}")
                }
                startWorkerThread()
            }
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        lastActiveSoundElapsedMs = 0L
        stopWorkerAndHardware()
    }

    fun checkSilenceTick() {
        val lastSound = lastActiveSoundElapsedMs
        if (!isRunning.get() || isMuted.get() || reportedSilent || lastSound <= 0L) return
        if (SystemClock.elapsedRealtime() - lastSound >= SILENCE_REPORT_DELAY_MS) {
            reportedSilent = true
            sendAudioState(AudioState.SILENT)
        }
    }

    private fun stopWorkerAndHardware() {
        val threadToJoin: Thread?
        synchronized(pipelineLock) {
            threadToJoin = captureThread
            captureThread = null
            // Stop AudioRecord eagerly so any blocking read unblocks immediately
            try {
                audioRecord?.stop()
            } catch (_: Exception) {}
        }
        threadToJoin?.interrupt()
        try {
            threadToJoin?.join(450)
        } catch (_: InterruptedException) {}
        cleanupHardware()
    }

    private fun startWorkerThread() {
        synchronized(pipelineLock) {
            if (captureThread != null || !isRunning.get() || isMuted.get()) return
            csdSent = false
            hasSentFirstPacket = false
            lastActiveSoundElapsedMs = SystemClock.elapsedRealtime()
            reportedSilent = false
            captureThread = Thread({
                runCaptureLoop()
            }, "TwinSync-AudioCap").apply {
                priority = Thread.NORM_PRIORITY + 2
                start()
            }
        }
    }

    private fun runCaptureLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        try {
            val (rec, enc) = initAndStartHardwareParallel()
            if (BuildConfig.AUTOMATION) {
                android.util.Log.e("TwinSyncAudioHost", "CAPTURE_ACTIVE: codec=$activeCodec, wallMs=${System.currentTimeMillis()}")
            }

            val pcmFrameBytes = PCM_FRAME_BYTES // 3840 bytes for 20 ms @ 48kHz stereo 16-bit
            val pcmBuffer = ByteArray(pcmFrameBytes)
            val packetBuffer = ByteArray(AudioDatagram.MAX_DATAGRAM_BYTES)
            val bufferInfo = MediaCodec.BufferInfo()

            while (isRunning.get() && !isMuted.get() && !Thread.currentThread().isInterrupted) {
                // Blocking read from AudioRecord
                var bytesRead = 0
                while (bytesRead < pcmFrameBytes && isRunning.get() && !isMuted.get() && !Thread.currentThread().isInterrupted) {
                    val read = rec.read(pcmBuffer, bytesRead, pcmFrameBytes - bytesRead)
                    if (read <= 0) break
                    bytesRead += read
                }
                if (bytesRead < pcmFrameBytes || isMuted.get() || !isRunning.get()) continue

                if (BuildConfig.AUTOMATION) {
                    val nowWall = System.currentTimeMillis()
                    if (nowWall - lastTxClickLogWallMs >= 250L) {
                        var hasClick = false
                        var idx = 0
                        while (idx + 1 < bytesRead) {
                            val s = ((pcmBuffer[idx].toInt() and 0xFF) or (pcmBuffer[idx + 1].toInt() shl 8)).toShort()
                            if (s > 30000) {
                                hasClick = true
                                break
                            }
                            idx += 4
                        }
                        if (hasClick) {
                            lastTxClickLogWallMs = nowWall
                            android.util.Log.e("TwinSyncAudioHost", "CLICK_TX wallMs=$nowWall")
                        }
                    }
                }

                val nowMicros = SystemClock.elapsedRealtimeNanos() / 1000L
                debugPcmTap?.invoke(pcmBuffer, bytesRead)

                // Zero-allocation PCM energy check for 5-second silence detection
                var sumSq = 0L
                var sampCount = 0
                var si = 0
                while (si + 1 < bytesRead) {
                    val s = ((pcmBuffer[si].toInt() and 0xFF) or (pcmBuffer[si + 1].toInt() shl 8)).toShort().toLong()
                    sumSq += s * s
                    sampCount++
                    si += 4
                }
                val meanSq = if (sampCount > 0) sumSq / sampCount else 0L
                if (meanSq < SILENCE_MEAN_SQ_THRESHOLD) {
                    checkSilenceTick()
                } else {
                    lastActiveSoundElapsedMs = SystemClock.elapsedRealtime()
                    if (reportedSilent) {
                        reportedSilent = false
                        sendAudioState(AudioState.ACTIVE)
                    }
                }

                // Feed into MediaCodec encoder
                val inputIndex = enc.dequeueInputBuffer(10_000L) // 10 ms wait
                if (inputIndex >= 0) {
                    val inputBuf = enc.getInputBuffer(inputIndex)
                    if (inputBuf != null) {
                        inputBuf.clear()
                        inputBuf.put(pcmBuffer, 0, bytesRead)
                        enc.queueInputBuffer(inputIndex, 0, bytesRead, nowMicros, 0)
                    }
                }

                // Drain output from encoder
                var outputIndex = enc.dequeueOutputBuffer(bufferInfo, 0L)
                while (outputIndex >= 0 && isRunning.get()) {
                    val outBuf = enc.getOutputBuffer(outputIndex)
                    if (outBuf != null && bufferInfo.size > 0) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            // Extract CSD and send AUDIO_CONFIG to controller
                            val csdBytes = ByteArray(bufferInfo.size)
                            outBuf.position(bufferInfo.offset)
                            outBuf.get(csdBytes)
                            sendAudioConfig(activeCodec, csdBytes)
                            csdSent = true
                        } else {
                            if (!csdSent && activeCodec == AudioCodec.OPUS) {
                                // Synthesize standard OpusHead CSD if encoder did not emit config buffer
                                sendAudioConfig(AudioCodec.OPUS, OpusCsd.createStandardOpusHead())
                                csdSent = true
                            }

                            val frameLen = bufferInfo.size.coerceAtMost(encodedScratch.size)
                            outBuf.position(bufferInfo.offset)
                            outBuf.get(encodedScratch, 0, frameLen)

                            val seq = audioSeq.getAndIncrement()
                            val ptsLow32 = (bufferInfo.presentationTimeUs and 0xFFFFFFFFL).toInt()

                            val packetLen = AudioDatagram.packAndSeal(
                                cipher = audioCipher,
                                streamId = streamId,
                                audioSeq = seq,
                                flags = 0,
                                ptsMicrosLow32 = ptsLow32,
                                payload = encodedScratch,
                                payloadOffset = 0,
                                payloadLength = frameLen,
                                outPacket = packetBuffer
                            )

                            // Prioritized UDP send
                            udpSendAction(packetBuffer, packetLen)
                            if (!hasSentFirstPacket) {
                                hasSentFirstPacket = true
                                sendAudioState(if (reportedSilent) AudioState.SILENT else AudioState.ACTIVE)
                            }
                        }
                    }
                    enc.releaseOutputBuffer(outputIndex, false)
                    outputIndex = enc.dequeueOutputBuffer(bufferInfo, 0L)
                }
            }
        } catch (e: Exception) {
            if (isRunning.get()) {
                sendAudioState(AudioState.ERROR)
            }
        } finally {
            cleanupHardware()
        }
    }

    private fun initAndStartHardwareParallel(): Pair<AudioRecord, MediaCodec> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("AudioPlaybackCapture requires Android 10+")
        }

        // Start MediaCodec creation/configuration/start concurrently while AudioService registers AudioPlaybackCapture policy
        var encResult: MediaCodec? = null
        var encError: Exception? = null
        val encInitThread = Thread({
            var localEnc: MediaCodec? = null
            try {
                val mime = activeCodec.mimeType
                val codecName = activeEncoderName
                localEnc = if (!codecName.isNullOrEmpty()) {
                    MediaCodec.createByCodecName(codecName)
                } else {
                    MediaCodec.createEncoderByType(mime)
                }
                val format = MediaFormat.createAudioFormat(mime, SAMPLE_RATE, 2).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, BITRATE_BPS)
                    if (activeCodec == AudioCodec.OPUS) {
                        setInteger(MediaFormat.KEY_COMPLEXITY, 0) // Low complexity
                    } else {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    }
                }
                localEnc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                localEnc.start()
                encResult = localEnc
            } catch (e: Exception) {
                try { localEnc?.stop() } catch (_: Exception) {}
                try { localEnc?.release() } catch (_: Exception) {}
                encError = e
            }
        }, "TwinSync-AudEncInit").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }

        var localRec: AudioRecord? = null
        var recError: Exception? = null
        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBufSize = if (cachedMinBufSize > 0) {
                cachedMinBufSize
            } else {
                AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).also { cachedMinBufSize = it }
            }
            val bufferSize = minBufSize.coerceAtLeast(PCM_FRAME_BYTES * 2)

            localRec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .build()
            localRec.startRecording()
        } catch (e: Exception) {
            recError = e
        }

        try {
            encInitThread.join()
        } catch (ie: InterruptedException) {
            try { localRec?.stop() } catch (_: Exception) {}
            try { localRec?.release() } catch (_: Exception) {}
            try { encResult?.stop() } catch (_: Exception) {}
            try { encResult?.release() } catch (_: Exception) {}
            throw ie
        }

        val err = recError ?: encError
        if (err != null || localRec == null || encResult == null) {
            try { localRec?.stop() } catch (_: Exception) {}
            try { localRec?.release() } catch (_: Exception) {}
            try { encResult?.stop() } catch (_: Exception) {}
            try { encResult?.release() } catch (_: Exception) {}
            throw (err ?: IllegalStateException("Audio init failed"))
        }

        synchronized(pipelineLock) {
            audioRecord = localRec
            encoder = encResult
        }
        return localRec to encResult!!
    }

    private fun cleanupHardware() {
        val rec: AudioRecord?
        val enc: MediaCodec?
        synchronized(pipelineLock) {
            rec = audioRecord
            audioRecord = null
            enc = encoder
            encoder = null
        }
        try {
            rec?.stop()
        } catch (_: Exception) {}
        try {
            rec?.release()
        } catch (_: Exception) {}

        try {
            enc?.stop()
        } catch (_: Exception) {}
        try {
            enc?.release()
        } catch (_: Exception) {}
    }

    private fun selectAudioCodec(): Pair<AudioCodec, String>? {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        if (BuildConfig.AUTOMATION && (debugForceAac || forceAacFallback)) {
            val aacName = codecList.codecInfos.firstOrNull {
                it.isEncoder && it.supportedTypes.any { t -> t.equals(AudioCodec.AAC.mimeType, ignoreCase = true) }
            }?.name ?: return null
            return AudioCodec.AAC to aacName
        }

        val opusName = codecList.codecInfos.firstOrNull {
            it.isEncoder && it.supportedTypes.any { t -> t.equals(AudioCodec.OPUS.mimeType, ignoreCase = true) }
        }?.name
        if (opusName != null) return AudioCodec.OPUS to opusName

        val aacName = codecList.codecInfos.firstOrNull {
            it.isEncoder && it.supportedTypes.any { t -> t.equals(AudioCodec.AAC.mimeType, ignoreCase = true) }
        }?.name
        if (aacName != null) return AudioCodec.AAC to aacName

        return null
    }

    private fun sendAudioConfig(codec: AudioCodec, csd: ByteArray) {
        val msg = AudioConfigMessage(
            codec = codec,
            sampleRate = SAMPLE_RATE,
            channels = 2,
            frameMs = 20,
            bitrateKbps = BITRATE_BPS / 1000,
            csd = csd
        )
        if (linkEngine.state.value is LinkState.Connected) {
            linkEngine.send(AudioMessageTypes.AUDIO_CONFIG, msg.encode(), critical = true)
        }
    }

    private fun sendAudioState(state: AudioState) {
        val msg = AudioStateMessage(state)
        if (linkEngine.state.value is LinkState.Connected) {
            linkEngine.send(AudioMessageTypes.AUDIO_STATE, msg.encode(), critical = true)
        }
    }

    companion object {
        @Volatile
        var forceAacFallback: Boolean = false

        const val SAMPLE_RATE = 48000
        const val FRAME_MS = 20
        const val BITRATE_BPS = 64000
        // 48000 samples/sec * 0.02 sec = 960 samples/frame * 2 ch * 2 bytes/sample = 3840 bytes
        const val PCM_FRAME_BYTES = 3840
        private const val SILENCE_MEAN_SQ_THRESHOLD = 64L // RMS < 8 / 32767
        private const val SILENCE_REPORT_DELAY_MS = 5_000L
    }
}
