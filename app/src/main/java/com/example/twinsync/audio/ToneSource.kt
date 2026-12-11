package com.example.twinsync.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Diagnostic tone and click source for automated audio pipeline verification.
 * Plays 440 Hz sine wave (or clicks) via AudioTrack configured with USAGE_MEDIA
 * so host AudioPlaybackCaptureConfiguration captures it.
 */
class ToneSource(
    private val sampleRate: Int = 48000,
    private val channelCount: Int = 2
) {
    private val isRunning = AtomicBoolean(false)
    private var playbackThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    fun startSine(frequencyHz: Float = 440f, withClicks: Boolean = false, clickIntervalMs: Long = 500L) {
        if (isRunning.getAndSet(true)) return

        val channelConfig = if (channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBufSize = AudioTrack.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = (minBufSize * 2).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = track
        track.play()

        playbackThread = Thread({
            val frameSize = channelCount
            val chunkFrames = 960 // 20 ms @ 48 kHz
            val buffer = ShortArray(chunkFrames * frameSize)
            var phase = 0.0
            val phaseInc = 2.0 * PI * frequencyHz / sampleRate
            val amplitude = 20000.0 // ~60% full scale
            val clickIntervalFrames = (clickIntervalMs * sampleRate / 1000L).toInt().coerceAtLeast(1)
            var totalFramesWritten = 0L

            while (isRunning.get()) {
                var idx = 0
                for (i in 0 until chunkFrames) {
                    val isClick = withClicks && ((totalFramesWritten + i) % clickIntervalFrames < 48) // 1 ms click pulse
                    val sample = if (isClick) {
                        32000.toShort()
                    } else {
                        (sin(phase) * amplitude).toInt().coerceIn(-32767, 32767).toShort()
                    }
                    phase += phaseInc
                    if (phase >= 2.0 * PI) phase -= 2.0 * PI

                    for (c in 0 until channelCount) {
                        buffer[idx++] = sample
                    }
                }
                totalFramesWritten += chunkFrames
                track.write(buffer, 0, buffer.size)
            }
        }, "ToneSourceThread").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        playbackThread?.interrupt()
        try {
            playbackThread?.join(500)
        } catch (_: Exception) {}
        playbackThread = null

        audioTrack?.let {
            try {
                it.stop()
                it.release()
            } catch (_: Exception) {}
        }
        audioTrack = null
    }

    companion object {
        /**
         * Goertzel algorithm: evaluates magnitude of a single discrete frequency in PCM samples.
         * Pure Kotlin, zero dependencies, blazingly fast.
         */
        fun computeGoertzel(samples: ShortArray, targetFreq: Float, sampleRate: Float): Float {
            val n = samples.size
            if (n == 0) return 0f
            val omega = (2.0 * PI * targetFreq) / sampleRate
            val coeff = (2.0 * cos(omega)).toFloat()
            var q0 = 0f
            var q1 = 0f
            var q2 = 0f

            for (sample in samples) {
                q0 = coeff * q1 - q2 + sample.toFloat()
                q2 = q1
                q1 = q0
            }
            return sqrt((q1 * q1 + q2 * q2 - q1 * q2 * coeff).toDouble()).toFloat()
        }

        /**
         * Verifies whether peak frequency is within [toleranceFraction] (default 2%) of [targetFreq].
         */
        fun verifyFrequencyWithinTolerance(
            samples: ShortArray,
            targetFreq: Float,
            sampleRate: Float = 48000f,
            toleranceFraction: Float = 0.02f
        ): Boolean {
            val peakFreq = estimatePeakFrequencyHz(samples, targetFreq, sampleRate, toleranceFraction)
            if (peakFreq <= 0f) return false
            val lo = targetFreq * (1f - toleranceFraction)
            val hi = targetFreq * (1f + toleranceFraction)
            return peakFreq in lo..hi
        }

        /**
         * Finds the dominant Goertzel frequency around [targetFreq] and checks subharmonic/2nd-harmonic dominance.
         * Returns the measured peak frequency in Hz, or 0f if signal amplitude is too low / off-frequency.
         */
        fun estimatePeakFrequencyHz(
            samples: ShortArray,
            targetFreq: Float,
            sampleRate: Float = 48000f,
            toleranceFraction: Float = 0.02f
        ): Float {
            if (samples.isEmpty()) return 0f
            val targetMag = computeGoertzel(samples, targetFreq, sampleRate)
            val subHarmonic = computeGoertzel(samples, targetFreq * 0.5f, sampleRate)
            val harmonic2 = computeGoertzel(samples, targetFreq * 2.0f, sampleRate)
            if (targetMag <= 1000f || targetMag <= subHarmonic * 1.5f || targetMag <= harmonic2 * 1.2f) {
                return 0f
            }

            // Fine sweep across +/- 10% around targetFreq in 1 Hz steps to locate actual peak
            val minScan = (targetFreq * 0.90f).toInt().coerceAtLeast(20)
            val maxScan = (targetFreq * 1.10f).toInt()
            var bestFreq = targetFreq
            var bestMag = targetMag
            var f = minScan
            while (f <= maxScan) {
                val mag = computeGoertzel(samples, f.toFloat(), sampleRate)
                if (mag > bestMag) {
                    bestMag = mag
                    bestFreq = f.toFloat()
                }
                f += 1
            }
            val lo = targetFreq * (1f - toleranceFraction)
            val hi = targetFreq * (1f + toleranceFraction)
            return if (bestFreq in lo..hi) bestFreq else 0f
        }
    }
}
