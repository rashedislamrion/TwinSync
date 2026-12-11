package com.example.twinsync.stream

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.Surface
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Debug-only Canvas test-pattern generator that draws directly onto an [H264VideoEncoder]
 * input Surface at a target frame rate:
 * - Crisp outer white border (#FFFFFF)
 * - Four solid corner squares: Red (top-left), Green (top-right), Blue (bottom-left), Yellow (bottom-right)
 * - Moving orange bar sweeping across the frame
 * - Frame counter and millisecond timestamp painted at center
 */
class TestPatternSource(
    private val surface: Surface,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val frameDrawTimeMap: ConcurrentHashMap<Int, Long>? = null,
    private val highEntropyMetricsBand: Boolean = false
) {
    private val running = AtomicBoolean(false)
    private val frameCounter = AtomicInteger(0)
    private var thread: Thread? = null

    private val bgPaint = Paint().apply {
        color = Color.rgb(32, 32, 36)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val redPaint = Paint().apply { color = Color.rgb(255, 0, 0); style = Paint.Style.FILL }
    private val greenPaint = Paint().apply { color = Color.rgb(0, 255, 0); style = Paint.Style.FILL }
    private val bluePaint = Paint().apply { color = Color.rgb(0, 0, 255); style = Paint.Style.FILL }
    private val yellowPaint = Paint().apply { color = Color.rgb(255, 255, 0); style = Paint.Style.FILL }
    private val barPaint = Paint().apply { color = Color.rgb(255, 87, 34); style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val tilePaint = Paint().apply { style = Paint.Style.FILL }

    fun framesDrawn(): Int = frameCounter.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ runDrawLoop() }, "TwinSync-TestPattern").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        val t = thread
        thread = null
        t?.interrupt()
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(500L)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun runDrawLoop() {
        val frameIntervalNs = 1_000_000_000L / fps.coerceIn(5, 60)
        var nextFrameNs = System.nanoTime()

        while (running.get() && surface.isValid) {
            val nowNs = System.nanoTime()
            if (nowNs < nextFrameNs) {
                val sleepMs = (nextFrameNs - nowNs) / 1_000_000L
                if (sleepMs > 0L) {
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            nextFrameNs += frameIntervalNs
            val drift = System.nanoTime() - nextFrameNs
            if (drift > frameIntervalNs * 3) {
                nextFrameNs = System.nanoTime() + frameIntervalNs
            }

            val canvas: Canvas = try {
                surface.lockCanvas(null)
            } catch (_: Exception) {
                break
            } ?: continue

            try {
                val count = frameCounter.incrementAndGet()
                val drawMs = System.nanoTime() / 1_000_000L
                frameDrawTimeMap?.let { map ->
                    if (map.size > 128) map.clear()
                    map[count] = drawMs
                }
                drawPattern(canvas, count, drawMs)
            } finally {
                try {
                    surface.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun drawPattern(canvas: Canvas, frameNum: Int, drawMs: Long) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Four distinct solid corner squares right inside the white perimeter border
        val sq = (minOf(w, h) * 0.14f).coerceIn(36f, 120f)
        val borderInset = 3f

        // Top-Left: RED
        canvas.drawRect(borderInset, borderInset, borderInset + sq, borderInset + sq, redPaint)
        // Top-Right: GREEN
        canvas.drawRect(w - borderInset - sq, borderInset, w - borderInset, borderInset + sq, greenPaint)
        // Bottom-Left: BLUE
        canvas.drawRect(borderInset, h - borderInset - sq, borderInset + sq, h - borderInset, bluePaint)
        // Bottom-Right: YELLOW
        canvas.drawRect(w - borderInset - sq, h - borderInset - sq, w - borderInset, h - borderInset, yellowPaint)

        // Moving orange bar sweeping vertically across the middle band
        val bandTop = h * 0.25f
        val bandHeight = h * 0.50f
        if (highEntropyMetricsBand) {
            // Moving textured grid inside a bounded center region so CBR encoders hit target bitrate cleanly
            val bandTopTex = h * 0.32f
            val bandBotTex = h * 0.68f
            val cell = 44f
            var y = bandTopTex
            var row = 0
            while (y < bandBotTex) {
                var x = w * 0.14f
                var col = 0
                while (x < w * 0.86f) {
                    val v = ((frameNum * 37 + row * 73 + col * 131) xor (frameNum * 17)) and 0xFF
                    val g = ((frameNum * 53 + row * 19 + col * 97)) and 0xFF
                    val b = ((frameNum * 29 + row * 61 + col * 43)) and 0xFF
                    tilePaint.color = Color.rgb(v, g, b)
                    canvas.drawRect(x, y, (x + cell).coerceAtMost(w * 0.86f), (y + cell).coerceAtMost(bandBotTex), tilePaint)
                    x += cell
                    col++
                }
                y += cell
                row++
            }
        }
        val phase = ((frameNum % 60) / 60f)
        val barY = bandTop + phase * bandHeight
        canvas.drawRect(w * 0.12f, barY, w * 0.88f, barY + (h * 0.03f).coerceAtLeast(10f), barPaint)

        // Frame counter + timestamp
        textPaint.textSize = (minOf(w, h) * 0.055f).coerceIn(18f, 42f)
        canvas.drawText(
            String.format(Locale.US, "FRAME #%04d  %dx%d", frameNum, width, height),
            w / 2f,
            h * 0.46f,
            textPaint
        )
        canvas.drawText(
            String.format(Locale.US, "TS %d MS", drawMs),
            w / 2f,
            h * 0.54f,
            textPaint
        )

        // Crisp outer white border right on pixel edges (drawn last so corners never overwrite it)
        val halfStroke = borderPaint.strokeWidth / 2f
        canvas.drawRect(halfStroke, halfStroke, w - halfStroke, h - halfStroke, borderPaint)
    }
}
