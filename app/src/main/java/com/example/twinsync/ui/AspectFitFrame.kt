package com.example.twinsync.ui

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * Container that fits its child SurfaceView to the largest centered rectangle
 * preserving the host display aspect ratio without cropping or stretching.
 * Unused space is solid #18181B letterbox bars.
 */
class AspectFitFrame @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var contentWidth: Int = DEFAULT_CONTENT_WIDTH
        private set

    var contentHeight: Int = DEFAULT_CONTENT_HEIGHT
        private set

    private val videoRect = RectF()

    var onVideoRectChanged: ((RectF) -> Unit)? = null

    fun setContentSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (contentWidth == width && contentHeight == height) return
        contentWidth = width
        contentHeight = height
        requestLayout()
    }

    fun getVideoRect(): RectF = RectF(videoRect)

    /**
     * Converts a touch coordinate in this view's space into normalized host coordinates [0.0, 1.0].
     * Returns null when the touch lands on the letterbox bars outside the video rect.
     */
    fun mapTouch(x: Float, y: Float): PointF? {
        if (videoRect.isEmpty) return null
        if (x < videoRect.left || x > videoRect.right || y < videoRect.top || y > videoRect.bottom) {
            return null
        }
        val nx = ((x - videoRect.left) / videoRect.width()).coerceIn(0f, 1f)
        val ny = ((y - videoRect.top) / videoRect.height()).coerceIn(0f, 1f)
        return PointF(nx, ny)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availHeight = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(availWidth, availHeight)

        if (availWidth <= 0 || availHeight <= 0) return

        val (fitW, fitH) = computeFitDimensions(availWidth, availHeight)
        val childWSpec = MeasureSpec.makeMeasureSpec(fitW, MeasureSpec.EXACTLY)
        val childHSpec = MeasureSpec.makeMeasureSpec(fitH, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            getChildAt(i).measure(childWSpec, childHSpec)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val availWidth = right - left
        val availHeight = bottom - top
        if (availWidth <= 0 || availHeight <= 0) {
            videoRect.setEmpty()
            return
        }

        val (fitW, fitH) = computeFitDimensions(availWidth, availHeight)
        val childLeft = (availWidth - fitW) / 2
        val childTop = (availHeight - fitH) / 2
        val childRight = childLeft + fitW
        val childBottom = childTop + fitH

        videoRect.set(
            childLeft.toFloat(),
            childTop.toFloat(),
            childRight.toFloat(),
            childBottom.toFloat()
        )

        for (i in 0 until childCount) {
            getChildAt(i).layout(childLeft, childTop, childRight, childBottom)
        }
        onVideoRectChanged?.invoke(RectF(videoRect))
    }

    private fun computeFitDimensions(availWidth: Int, availHeight: Int): Pair<Int, Int> {
        val contentAspect = contentWidth.toFloat() / contentHeight.toFloat()
        val viewAspect = availWidth.toFloat() / availHeight.toFloat()

        return if (viewAspect > contentAspect) {
            // Available area is wider than content -> pillarbox left/right
            val fitH = availHeight
            val fitW = (availHeight * contentAspect).roundToInt().coerceIn(1, availWidth)
            fitW to fitH
        } else {
            // Available area is taller than content -> letterbox top/bottom
            val fitW = availWidth
            val fitH = (availWidth / contentAspect).roundToInt().coerceIn(1, availHeight)
            fitW to fitH
        }
    }

    companion object {
        const val DEFAULT_CONTENT_WIDTH = 1080
        const val DEFAULT_CONTENT_HEIGHT = 2340
    }
}
