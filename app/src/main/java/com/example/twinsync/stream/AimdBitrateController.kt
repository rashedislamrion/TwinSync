package com.example.twinsync.stream

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class BitrateAdaptation(
    val changed: Boolean,
    val bitrateKbps: Int,
    val fpsCap: Int
)

/**
 * Adaptive bitrate & FPS-cap controller driven by 1-second STREAM_STATS reports:
 * - Sustained loss > 5% for 2s (or spike > 10%) -> reduce bitrate by 28% (emergency floor 450 kbps); lower fps cap near floor
 * - loss < 2% & stable RTT for 2 s               -> increase bitrate by +25% up to maxBitrateKbps and restore fps cap
 * - 2% <= loss <= 5%                             -> hold steady
 */
class AimdBitrateController(
    initialTargetBitrateKbps: Int,
    initialTargetFps: Int,
    private val minBitrateKbps: Int = PresetSelector.EMERGENCY_MIN_BITRATE_KBPS,
    private val initialMaxBitrateKbps: Int = max(initialTargetBitrateKbps, PresetSelector.MAX_AUTO_BITRATE_KBPS),
    private val lossHighThresholdPercent: Float = 5.0f,
    private val lossSpikeThresholdPercent: Float = 10.0f,
    private val lossLowThresholdPercent: Float = 2.0f,
    private val recoveryWindowSeconds: Int = 2
) {
    var targetBitrateKbps: Int = initialTargetBitrateKbps.coerceAtLeast(minBitrateKbps)
        private set
    var maxBitrateKbps: Int = initialMaxBitrateKbps.coerceAtLeast(targetBitrateKbps)
        private set
    var currentBitrateKbps: Int = targetBitrateKbps
        private set
    var targetFps: Int = initialTargetFps.coerceAtLeast(PresetSelector.MIN_FPS)
        private set
    var currentFpsCap: Int = targetFps
        private set

    private var consecutiveLowLossSeconds: Int = 0
    private var consecutiveHighLossSeconds: Int = 0
    private var baselineRttMs: Int = 0

    @Synchronized
    fun setTarget(newTargetBitrateKbps: Int, newTargetFps: Int, newMaxBitrateKbps: Int = newTargetBitrateKbps) {
        targetBitrateKbps = newTargetBitrateKbps.coerceAtLeast(minBitrateKbps)
        maxBitrateKbps = newMaxBitrateKbps.coerceAtLeast(targetBitrateKbps)
        targetFps = newTargetFps.coerceAtLeast(PresetSelector.MIN_FPS)
        currentBitrateKbps = targetBitrateKbps
        currentFpsCap = targetFps
        consecutiveLowLossSeconds = 0
        consecutiveHighLossSeconds = 0
    }

    @Synchronized
    fun onStats(lossPercent: Float, rttMs: Int = 0): BitrateAdaptation {
        val clampedLoss = lossPercent.coerceIn(0f, 100f)
        val prevBitrate = currentBitrateKbps
        val prevFps = currentFpsCap

        if (rttMs > 0) {
            baselineRttMs = if (baselineRttMs == 0) rttMs else min(baselineRttMs, rttMs)
        }
        val rttStable = rttMs <= 0 || rttMs <= max(90, (baselineRttMs * 2.2).roundToInt() + 25)

        if (clampedLoss > lossHighThresholdPercent) {
            consecutiveLowLossSeconds = 0
            consecutiveHighLossSeconds++
            if (consecutiveHighLossSeconds >= 2 || clampedLoss > lossSpikeThresholdPercent) {
                currentBitrateKbps = max(
                    minBitrateKbps,
                    (currentBitrateKbps * 0.72).roundToInt()
                )
                if (currentBitrateKbps <= minBitrateKbps + 400) {
                    val minFpsFloor = max(PresetSelector.MIN_FPS, targetFps - 10)
                    currentFpsCap = max(minFpsFloor, currentFpsCap - 5)
                }
                return BitrateAdaptation(
                    changed = (currentBitrateKbps != prevBitrate || currentFpsCap != prevFps),
                    bitrateKbps = currentBitrateKbps,
                    fpsCap = currentFpsCap
                )
            }
            return BitrateAdaptation(false, currentBitrateKbps, currentFpsCap)
        }

        consecutiveHighLossSeconds = 0

        if (clampedLoss < lossLowThresholdPercent && rttStable) {
            consecutiveLowLossSeconds++
            if (consecutiveLowLossSeconds >= recoveryWindowSeconds) {
                consecutiveLowLossSeconds = 0
                if (currentBitrateKbps < maxBitrateKbps) {
                    val stepped = max(
                        currentBitrateKbps + 120,
                        (currentBitrateKbps * 1.25).roundToInt()
                    )
                    currentBitrateKbps = min(maxBitrateKbps, stepped)
                }
                if (currentFpsCap < targetFps) {
                    currentFpsCap = min(targetFps, currentFpsCap + 5)
                }
                return BitrateAdaptation(
                    changed = (currentBitrateKbps != prevBitrate || currentFpsCap != prevFps),
                    bitrateKbps = currentBitrateKbps,
                    fpsCap = currentFpsCap
                )
            }
            return BitrateAdaptation(false, currentBitrateKbps, currentFpsCap)
        }

        // Neutral zone [1%, 4%] or elevated RTT: reset low-loss streak, hold current bitrate
        consecutiveLowLossSeconds = 0
        return BitrateAdaptation(false, currentBitrateKbps, currentFpsCap)
    }
}
