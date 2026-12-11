package com.example.twinsync.stream

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import kotlin.math.sin

/**
 * Debug/QA-only procedural high-detail surface for video compression, text crispness,
 * gradient banding, and SSIM quality measurement under simulated Wi-Fi degradation.
 */
class DetailChartActivity : Activity() {

    private class DetailView(context: Context) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val radialPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val checkerLight = Paint().apply { color = Color.rgb(220, 224, 230) }
        private val checkerDark = Paint().apply { color = Color.rgb(38, 42, 48) }
        private val fineLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 255, 255, 255)
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        private val hatchPaint = Paint().apply {
            color = Color.rgb(20, 20, 24)
            strokeWidth = 1f
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.LEFT
        }
        private val darkTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 24, 27)
            textAlign = Paint.Align.LEFT
        }
        private val moverPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 87, 34)
        }
        private val dotPaint = Paint()

        private var cachedW = 0
        private var cachedH = 0
        private val startMs = SystemClock.uptimeMillis()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            if (width != cachedW || height != cachedH) {
                cachedW = width
                cachedH = height
                bgPaint.shader = LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(
                        Color.rgb(18, 38, 72),
                        Color.rgb(34, 92, 128),
                        Color.rgb(212, 126, 62),
                        Color.rgb(42, 28, 66)
                    ),
                    floatArrayOf(0f, 0.35f, 0.72f, 1f),
                    Shader.TileMode.CLAMP
                )
                radialPaint.shader = RadialGradient(
                    w * 0.5f, h * 0.28f, w * 0.45f,
                    intArrayOf(Color.rgb(250, 232, 190), Color.rgb(165, 76, 98), Color.argb(0, 0, 0, 0)),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
            }

            // 1. Continuous smooth photo-like gradient background
            canvas.drawRect(0f, 0f, w, h, bgPaint)
            canvas.drawCircle(w * 0.5f, h * 0.28f, w * 0.45f, radialPaint)

            // 2. High-contrast color swatch bar
            val swatchY = h * 0.08f
            val swatchH = h * 0.06f
            val swatches = intArrayOf(
                Color.rgb(239, 68, 68),
                Color.rgb(245, 158, 11),
                Color.rgb(16, 185, 129),
                Color.rgb(59, 130, 246),
                Color.rgb(168, 85, 247),
                Color.rgb(255, 255, 255),
                Color.rgb(128, 128, 128),
                Color.rgb(18, 18, 22)
            )
            val swW = (w - 32f) / swatches.size
            for (i in swatches.indices) {
                dotPaint.color = swatches[i]
                canvas.drawRect(16f + i * swW, swatchY, 16f + (i + 1) * swW - 2f, swatchY + swatchH, dotPaint)
            }

            // 3. Fine 4px micro-texture & diagonal hatch block (exposes macro-blocking immediately)
            val texTop = h * 0.44f
            val texBottom = h * 0.62f
            val cell = 8f
            val cols = ((w * 0.45f) / cell).toInt()
            val rows = ((texBottom - texTop) / cell).toInt()
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val x0 = 16f + c * cell
                    val y0 = texTop + r * cell
                    canvas.drawRect(x0, y0, x0 + cell, y0 + cell, if ((r + c) % 2 == 0) checkerLight else checkerDark)
                }
            }
            val rightStart = w * 0.52f
            var hx = rightStart
            while (hx < w - 16f) {
                canvas.drawLine(hx, texTop, hx + 18f, texBottom, hatchPaint)
                hx += 6f
            }

            // 4. Fine typography card (8sp..16sp small crisp text)
            val cardTop = h * 0.65f
            val cardBottom = h * 0.87f
            canvas.drawRect(16f, cardTop, w - 16f, cardBottom, checkerLight)
            val sizes = floatArrayOf(18f, 22f, 28f, 36f)
            var ty = cardTop + 30f
            for (sz in sizes) {
                darkTextPaint.textSize = sz
                canvas.drawText("TwinSync Detail Chart 1280x720 0123456789 AaBbCcDdEeFf", 28f, ty, darkTextPaint)
                ty += sz + 14f
            }

            // 5. Concentric fine rings + slowly moving bar (drives 30fps capture without skewing SSIM)
            val elapsedSec = (SystemClock.uptimeMillis() - startMs) / 1000f
            val cx = w * 0.5f
            val cy = h * 0.30f
            for (r in 1..6) {
                canvas.drawCircle(cx, cy, r * 24f, fineLinePaint)
            }

            // Very slow gentle indicator motion (~4 px amplitude at 0.25 Hz) + 1px cadence corner dot
            val barY = h * 0.91f
            val barLeft = 24f
            val barW = w - 48f
            canvas.drawRect(barLeft, barY, barLeft + barW, barY + 12f, checkerDark)
            val phase = (0.5f + 0.5f * sin(elapsedSec * 0.4f)).toFloat()
            val sliderX = barLeft + 8f + phase * (barW - 36f)
            canvas.drawRoundRect(RectF(sliderX, barY + 2f, sliderX + 20f, barY + 10f), 4f, 4f, moverPaint)

            // Cadence pixel pulse bottom-right so VirtualDisplay stays active continuously
            dotPaint.color = if (((SystemClock.uptimeMillis() / 33L) % 2L) == 0L) Color.WHITE else Color.rgb(235, 235, 235)
            canvas.drawRect(w - 6f, h - 6f, w, h, dotPaint)

            textPaint.textSize = 20f
            canvas.drawText("DETAIL TEST • STEADY GRADIENT + TEXT", 18f, h * 0.05f, textPaint)

            postInvalidateOnAnimation()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(DetailView(this))
        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            controller.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
