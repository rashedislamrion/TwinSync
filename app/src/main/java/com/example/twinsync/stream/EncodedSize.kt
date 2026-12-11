package com.example.twinsync.stream

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Computes codec-aligned H.264 encoded dimensions that strictly preserve the host's aspect ratio.
 *
 * Strategy:
 * - Never upscale beyond the host's physical dimensions.
 * - Clamp the long edge to [maxLongEdge] and codec bounds ([maxCodecWidth], [maxCodecHeight]).
 * - Prefer multiples of 16 ([DEFAULT_ALIGNMENT]) for broad hardware encoder compatibility
 *   (including MediaTek Helio A22 and Snapdragon).
 * - Search aligned long-edge candidates slightly below the cap (down to 82% of cap) and pick
 *   the largest candidate whose relative aspect-ratio error is <= [MAX_RELATIVE_ASPECT_ERROR] (0.8%).
 * - Fall back to multiples of 2 ONLY if the caller explicitly supplies a smaller alignment (2)
 *   and alignment 16 cannot meet codec support or aspect bounds.
 */
data class EncodedDimensions(
    val width: Int,
    val height: Int,
    val relativeAspectError: Double
)

object EncodedSize {
    const val DEFAULT_ALIGNMENT = 16
    const val MAX_RELATIVE_ASPECT_ERROR = 0.008 // 0.8%

    fun compute(
        hostW: Int,
        hostH: Int,
        maxLongEdge: Int,
        widthAlign: Int = DEFAULT_ALIGNMENT,
        heightAlign: Int = DEFAULT_ALIGNMENT,
        maxCodecWidth: Int = Int.MAX_VALUE,
        maxCodecHeight: Int = Int.MAX_VALUE,
        minCodecWidth: Int = 16,
        minCodecHeight: Int = 16,
        isSizeSupported: ((Int, Int) -> Boolean)? = null
    ): EncodedDimensions {
        require(hostW > 0 && hostH > 0) { "Host size must be positive: ${hostW}x${hostH}" }
        require(maxLongEdge >= 16) { "maxLongEdge must be >= 16: $maxLongEdge" }

        val wAlign16 = lcmAlign(widthAlign.coerceAtLeast(2), DEFAULT_ALIGNMENT)
        val hAlign16 = lcmAlign(heightAlign.coerceAtLeast(2), DEFAULT_ALIGNMENT)

        val primary = searchBest(
            hostW = hostW,
            hostH = hostH,
            maxLongEdge = maxLongEdge,
            wAlign = wAlign16,
            hAlign = hAlign16,
            maxCodecWidth = maxCodecWidth,
            maxCodecHeight = maxCodecHeight,
            minCodecWidth = minCodecWidth,
            minCodecHeight = minCodecHeight,
            isSizeSupported = isSizeSupported
        )
        if (primary != null && primary.relativeAspectError <= MAX_RELATIVE_ASPECT_ERROR) {
            return primary
        }

        // Fallback to codec-reported alignment (e.g., 2) ONLY if caller explicitly passed < 16
        if (widthAlign < DEFAULT_ALIGNMENT || heightAlign < DEFAULT_ALIGNMENT) {
            val fallback = searchBest(
                hostW = hostW,
                hostH = hostH,
                maxLongEdge = maxLongEdge,
                wAlign = widthAlign.coerceAtLeast(2),
                hAlign = heightAlign.coerceAtLeast(2),
                maxCodecWidth = maxCodecWidth,
                maxCodecHeight = maxCodecHeight,
                minCodecWidth = minCodecWidth,
                minCodecHeight = minCodecHeight,
                isSizeSupported = isSizeSupported
            )
            if (fallback != null && (primary == null || fallback.relativeAspectError < primary.relativeAspectError)) {
                return fallback
            }
        }

        return primary ?: fallbackFloor(hostW, hostH, maxLongEdge, wAlign16, hAlign16, maxCodecWidth, maxCodecHeight)
    }

    private fun searchBest(
        hostW: Int,
        hostH: Int,
        maxLongEdge: Int,
        wAlign: Int,
        hAlign: Int,
        maxCodecWidth: Int,
        maxCodecHeight: Int,
        minCodecWidth: Int,
        minCodecHeight: Int,
        isSizeSupported: ((Int, Int) -> Boolean)?
    ): EncodedDimensions? {
        val landscape = hostW >= hostH
        val targetAspect = hostW.toDouble() / hostH.toDouble()

        val longHost = max(hostW, hostH)
        val longAlign = if (landscape) wAlign else hAlign
        val shortAlign = if (landscape) hAlign else wAlign
        val maxLongBound = if (landscape) {
            min(maxLongEdge, min(longHost, maxCodecWidth))
        } else {
            min(maxLongEdge, min(longHost, maxCodecHeight))
        }
        val maxShortBound = if (landscape) {
            min(hostH, maxCodecHeight)
        } else {
            min(hostW, maxCodecWidth)
        }

        val topLong = floorToAlign(maxLongBound, longAlign)
        if (topLong < longAlign) return null
        val minLongSearch = max(
            if (landscape) minCodecWidth else minCodecHeight,
            floorToAlign((topLong * 0.78).roundToInt(), longAlign).coerceAtLeast(longAlign)
        )

        var bestWithinTol: EncodedDimensions? = null
        var bestOverall: EncodedDimensions? = null

        var longCandidate = topLong
        while (longCandidate >= minLongSearch) {
            val idealShort = if (landscape) {
                longCandidate.toDouble() / targetAspect
            } else {
                longCandidate.toDouble() * targetAspect
            }
            val baseShort = floorToAlign(idealShort.roundToInt(), shortAlign)
            // Check floor, nearest, and ceil aligned short edge
            val shortCandidates = intArrayOf(
                baseShort,
                baseShort + shortAlign,
                baseShort - shortAlign
            )
            for (shortCandidate in shortCandidates) {
                if (shortCandidate <= 0 || shortCandidate > maxShortBound) continue
                val w = if (landscape) longCandidate else shortCandidate
                val h = if (landscape) shortCandidate else longCandidate
                if (w < minCodecWidth || h < minCodecHeight) continue
                if (w > maxCodecWidth || h > maxCodecHeight) continue
                if (max(w, h) > maxLongEdge) continue
                if (isSizeSupported != null && !isSizeSupported(w, h)) continue

                val candidateAspect = w.toDouble() / h.toDouble()
                val relErr = abs(candidateAspect - targetAspect) / targetAspect
                val dim = EncodedDimensions(w, h, relErr)

                if (bestOverall == null || relErr < bestOverall.relativeAspectError) {
                    bestOverall = dim
                }
                if (relErr <= MAX_RELATIVE_ASPECT_ERROR) {
                    // Prefer largest resolution within the 0.8% tolerance, tie-break by lower error
                    if (bestWithinTol == null ||
                        max(w, h) > max(bestWithinTol.width, bestWithinTol.height) ||
                        (max(w, h) == max(bestWithinTol.width, bestWithinTol.height) &&
                            relErr < bestWithinTol.relativeAspectError)
                    ) {
                        bestWithinTol = dim
                    }
                }
            }
            longCandidate -= longAlign
        }

        return bestWithinTol ?: bestOverall
    }

    private fun fallbackFloor(
        hostW: Int,
        hostH: Int,
        maxLongEdge: Int,
        wAlign: Int,
        hAlign: Int,
        maxCodecWidth: Int,
        maxCodecHeight: Int
    ): EncodedDimensions {
        val scale = min(
            1.0,
            min(
                maxLongEdge.toDouble() / max(hostW, hostH).toDouble(),
                min(
                    maxCodecWidth.toDouble() / hostW.toDouble(),
                    maxCodecHeight.toDouble() / hostH.toDouble()
                )
            )
        )
        val w = floorToAlign((hostW * scale).roundToInt(), wAlign).coerceAtLeast(wAlign)
        val h = floorToAlign((hostH * scale).roundToInt(), hAlign).coerceAtLeast(hAlign)
        val targetAr = hostW.toDouble() / hostH.toDouble()
        val relErr = abs((w.toDouble() / h.toDouble()) - targetAr) / targetAr
        return EncodedDimensions(w, h, relErr)
    }

    private fun floorToAlign(value: Int, align: Int): Int = (value / align) * align

    private fun lcmAlign(a: Int, b: Int): Int {
        fun gcd(x: Int, y: Int): Int = if (y == 0) x else gcd(y, x % y)
        return (a / gcd(a, b)) * b
    }
}
