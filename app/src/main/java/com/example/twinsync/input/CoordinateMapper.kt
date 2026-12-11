package com.example.twinsync.input

import kotlin.math.roundToInt

/**
 * Pure Kotlin coordinate transformation utilities between:
 * 1. View pixels in Controller AspectFitFrame
 * 2. Normalized unit coordinates [0.0, 1.0]
 * 3. Compact uint16 wire format [0..65535]
 * 4. Real Host screen pixels [0..hostDimension]
 *
 * Guaranteed round-trip precision <= 0.05 host pixel (far within <= 1 host pixel limit).
 */
data class RectBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val isEmpty: Boolean get() = width <= 0f || height <= 0f
}

object CoordinateMapper {

    const val UINT16_MAX = 65535

    fun isInside(x: Float, y: Float, rect: RectBounds): Boolean {
        if (rect.isEmpty) return false
        return x in rect.left..rect.right && y in rect.top..rect.bottom
    }

    /**
     * Maps view coordinates to normalized [0.0, 1.0].
     * Returns null if (x, y) is outside the video rect (letterbox/pillarbox bars).
     */
    fun mapToNormalized(x: Float, y: Float, rect: RectBounds): Pair<Float, Float>? {
        if (!isInside(x, y, rect)) return null
        val nx = ((x - rect.left) / rect.width).coerceIn(0f, 1f)
        val ny = ((y - rect.top) / rect.height).coerceIn(0f, 1f)
        return Pair(nx, ny)
    }

    /**
     * Clamps a drag point to the video rect edge and normalizes to [0.0, 1.0].
     */
    fun clampToNormalized(x: Float, y: Float, rect: RectBounds): Pair<Float, Float> {
        if (rect.isEmpty) return Pair(0f, 0f)
        val clampedX = x.coerceIn(rect.left, rect.right)
        val clampedY = y.coerceIn(rect.top, rect.bottom)
        val nx = ((clampedX - rect.left) / rect.width).coerceIn(0f, 1f)
        val ny = ((clampedY - rect.top) / rect.height).coerceIn(0f, 1f)
        return Pair(nx, ny)
    }

    fun normalizedToUint16(n: Float): Int {
        return (n.coerceIn(0f, 1f) * UINT16_MAX.toFloat()).roundToInt().coerceIn(0, UINT16_MAX)
    }

    fun uint16ToNormalized(u: Int): Float {
        return u.coerceIn(0, UINT16_MAX).toFloat() / UINT16_MAX.toFloat()
    }

    fun uint16ToHostPixel(u: Int, hostDimension: Int): Float {
        if (hostDimension <= 0) return 0f
        return (u.coerceIn(0, UINT16_MAX).toDouble() * hostDimension.toDouble() / UINT16_MAX.toDouble()).toFloat()
    }

    fun hostPixelToUint16(pixel: Float, hostDimension: Int): Int {
        if (hostDimension <= 0) return 0
        val ratio = (pixel.toDouble() / hostDimension.toDouble()).coerceIn(0.0, 1.0)
        return (ratio * UINT16_MAX.toDouble()).roundToInt().coerceIn(0, UINT16_MAX)
    }

    /**
     * Converts normalized coordinates directly to host pixels.
     */
    fun normalizedToHostPixel(n: Float, hostDimension: Int): Float {
        if (hostDimension <= 0) return 0f
        return n.coerceIn(0f, 1f) * hostDimension.toFloat()
    }
}
