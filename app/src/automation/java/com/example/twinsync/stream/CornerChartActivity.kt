package com.example.twinsync.stream

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController

class CornerChartActivity : Activity() {

    private class ChartView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // Black background
            canvas.drawColor(Color.BLACK)

            val boxW = (w * 0.25f).coerceAtLeast(60f)
            val boxH = (h * 0.25f).coerceAtLeast(60f)

            // Top-Left: Red
            paint.color = Color.RED
            canvas.drawRect(RectF(0f, 0f, boxW, boxH), paint)

            // Top-Right: Green
            paint.color = Color.GREEN
            canvas.drawRect(RectF(w - boxW, 0f, w, boxH), paint)

            // Bottom-Left: Blue
            paint.color = Color.BLUE
            canvas.drawRect(RectF(0f, h - boxH, boxW, h), paint)

            // Bottom-Right: Yellow
            paint.color = Color.YELLOW
            canvas.drawRect(RectF(w - boxW, h - boxH, w, h), paint)

            // 1px white border around perimeter
            canvas.drawRect(RectF(1f, 1f, w - 1f, h - 1f), borderPaint)

            // Continuously invalidate so VirtualDisplay emits new frames for video streaming tests
            postInvalidateOnAnimation()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val chartView = ChartView(this)
        setContentView(chartView)

        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            controller.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
