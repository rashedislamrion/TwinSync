package com.example.twinsync.input

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.hypot

/**
 * Diagnostic target activity for automated remote touch and gesture verification (selftest4).
 * Provides:
 * - 5x5 grid of clickable targets spanning the full screen (corners, edges, center)
 * - Long-press detector
 * - Double-tap detector
 * - Scrollable list for fling and drag verification
 * - EditText for text and emoji injection
 * - MotionEvent recorder for exact coordinate accuracy verification
 */
class TouchTargetActivity : AppCompatActivity() {

    data class MotionRecord(
        val action: Int,
        val x: Float,
        val y: Float,
        val timeMs: Long,
        val pointerCount: Int
    )

    private lateinit var etInput: EditText
    private lateinit var tvStatus: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: android.view.GestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        activeInstance = this
        tappedButtons.clear()
        longPressed = false
        doubleTapped = false
        lastRecordedText = ""
        scrollDeltaY = 0f
        dragTargetHit = false
        dragFinalDistance = 9999f
        pinchScaleFactor = 1.0f
        recordedEvents.clear()

        val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)

        gestureDetector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                doubleTapped = true
                tvStatus.text = "DOUBLE_TAP_DETECTED"
                return true
            }
        })

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                pinchScaleFactor *= detector.scaleFactor
                tvStatus.text = "PINCH_SCALE: $pinchScaleFactor"
                return true
            }
        })

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#18181B"))
            setPadding(16, 16, 16, 16)
        }

        tvStatus = TextView(this).apply {
            text = "TouchTarget Ready"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.MONOSPACE
        }
        root.addView(tvStatus)

        etInput = EditText(this).apply {
            id = View.generateViewId()
            hint = ""
            showSoftInputOnFocus = false
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setBackgroundColor(Color.parseColor("#27272A"))
            textSize = 14f
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    lastRecordedText = s?.toString().orEmpty()
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        inputEditTextId = etInput.id
        root.addView(etInput)

        // Special detector buttons
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
        }

        val btnLongPress = Button(this).apply {
            text = "Long Press Target"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#3F3F46"))
            setOnLongClickListener {
                longPressed = true
                tvStatus.text = "LONG_PRESS_DETECTED"
                true
            }
        }
        actionsRow.addView(btnLongPress, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        var lastTapTime = 0L
        val btnDoubleTap = Button(this).apply {
            text = "Double Tap Target"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#3F3F46"))
            setOnClickListener {
                val now = System.currentTimeMillis()
                if (now - lastTapTime < 500L) {
                    doubleTapped = true
                    tvStatus.text = "DOUBLE_TAP_DETECTED"
                }
                lastTapTime = now
            }
        }
        actionsRow.addView(btnDoubleTap, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(actionsRow)

        // 5x5 Target Grid spanning full width
        val grid = GridLayout(this).apply {
            rowCount = 5
            columnCount = 5
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { topMargin = 8 }
        }

        for (r in 0 until 5) {
            for (c in 0 until 5) {
                val tag = "B_${r}_${c}"
                val btn = Button(this).apply {
                    text = "${r},${c}"
                    textSize = 10f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(if ((r + c) % 2 == 0) Color.parseColor("#27272A") else Color.parseColor("#3F3F46"))
                    setOnClickListener {
                        tappedButtons.add(tag)
                        tvStatus.text = "Tapped: $tag"
                    }
                }
                val params = GridLayout.LayoutParams().apply {
                    width = 0
                    height = 0
                    rowSpec = GridLayout.spec(r, 1f)
                    columnSpec = GridLayout.spec(c, 1f)
                }
                grid.addView(btn, params)
            }
        }
        root.addView(grid)

        // Scrollable container for scroll & fling verification
        scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                120
            ).apply { topMargin = 8 }
            setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                scrollDeltaY += (scrollY - oldScrollY)
                android.util.Log.e("TouchTargetActivity", "SCROLL_DELTA y=$scrollDeltaY")
            }
        }
        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        for (i in 0 until 30) {
            val tv = TextView(this).apply {
                text = "Scroll Item #$i"
                setTextColor(Color.LTGRAY)
                textSize = 12f
                setPadding(8, 8, 8, 8)
            }
            scrollContent.addView(tv)
        }
        scrollView.addView(scrollContent)
        root.addView(scrollView)

        // Draggable box & drop zone for live drag verification
        val dragContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                140
            ).apply { topMargin = 8 }
            setBackgroundColor(Color.parseColor("#27272A"))
        }

        val targetZone = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(80, 80).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                rightMargin = 24
            }
            setBackgroundColor(Color.parseColor("#065F46")) // green target
        }
        dragContainer.addView(targetZone)

        val dragBox = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(80, 80).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                leftMargin = 24
            }
            setBackgroundColor(Color.parseColor("#EA580C")) // orange draggable box
            var dX = 0f
            var dY = 0f
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dX = view.x - event.rawX
                        dY = view.y - event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        view.animate().x(event.rawX + dX).y(event.rawY + dY).setDuration(0).start()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val dist = hypot(view.x - targetZone.x, view.y - targetZone.y)
                        dragFinalDistance = dist
                        if (dist < 60f) {
                            dragTargetHit = true
                            tvStatus.text = "DRAG_TARGET_HIT"
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        dragContainer.addView(dragBox)
        root.addView(dragContainer)

        setContentView(root)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        android.util.Log.e("TouchTargetActivity", "dispatchTouchEvent: action=${ev.actionMasked}, x=${ev.rawX}, y=${ev.rawY}")
        scaleDetector.onTouchEvent(ev)
        val gdHandled = gestureDetector.onTouchEvent(ev)
        android.util.Log.i("TouchTargetActivity", "gestureDetector returned: $gdHandled, doubleTapped=$doubleTapped")
        recordedEvents.add(
            MotionRecord(
                action = ev.actionMasked,
                x = ev.rawX,
                y = ev.rawY,
                timeMs = ev.eventTime,
                pointerCount = ev.pointerCount
            )
        )
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var activeInstance: TouchTargetActivity? = null
        @Volatile
        var inputEditTextId: Int = 0

        val tappedButtons = CopyOnWriteArrayList<String>()
        @Volatile
        var longPressed = false
        @Volatile
        var doubleTapped = false
        @Volatile
        var lastRecordedText = ""
        @Volatile
        var scrollDeltaY = 0f
        @Volatile
        var dragTargetHit = false
        @Volatile
        var dragFinalDistance = 9999f
        @Volatile
        var pinchScaleFactor = 1.0f
        val recordedEvents = CopyOnWriteArrayList<MotionRecord>()
    }
}
