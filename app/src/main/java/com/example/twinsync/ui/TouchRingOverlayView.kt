package com.example.twinsync.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Lightweight touch feedback overlay drawn inside AspectFitFrame:
 * - Flat 14 dp orange ring (#FF5722, stroke 1.5 dp, zero shadow, zero glow, zero blur)
 * - Rendered only while a finger is touching down
 * - Dimmed (alpha 0.4) when in VIEW ONLY mode
 */
class TouchRingOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val ringRadiusPx = 7f * density // 14 dp diameter -> 7 dp radius
    private val strokeWidthPx = 1.5f * density

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF5722")
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }

    private var touchActive = false
    private var touchX = 0f
    private var touchY = 0f
    private var isDimmed = false

    init {
        // Will not draw if touch is not active
        setWillNotDraw(false)
    }

    fun showTouch(x: Float, y: Float, dimmed: Boolean = false) {
        touchActive = true
        touchX = x
        touchY = y
        isDimmed = dimmed
        ringPaint.alpha = if (dimmed) 100 else 255
        invalidate()
    }

    fun hideTouch() {
        if (touchActive) {
            touchActive = false
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (touchActive) {
            canvas.drawCircle(touchX, touchY, ringRadiusPx, ringPaint)
        }
    }
}
