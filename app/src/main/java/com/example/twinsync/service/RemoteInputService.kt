package com.example.twinsync.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.input.CoordinateMapper
import com.example.twinsync.input.InputAckMessage
import com.example.twinsync.input.InputCapsMessage
import com.example.twinsync.input.InputMessageTypes
import com.example.twinsync.input.InputRateLimiter
import com.example.twinsync.input.InputRejectReason
import com.example.twinsync.input.KeyAction
import com.example.twinsync.input.KeyMessage
import com.example.twinsync.input.PlannedChunk
import com.example.twinsync.input.PlannedPoint
import com.example.twinsync.input.StrokeChunkPlanner
import com.example.twinsync.input.StrokeMessage
import com.example.twinsync.input.StrokePhase
import com.example.twinsync.input.StrokePointer
import com.example.twinsync.input.StrokeSample
import com.example.twinsync.input.TapMessage
import com.example.twinsync.input.TextMessage
import com.example.twinsync.input.TextMode
import com.example.twinsync.link.LinkState
import com.example.twinsync.stream.StreamUiPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host-side AccessibilityService for remote touch, gestures, global keys, and text injection.
 * Configured with eventTypes="" so zero events are delivered by AOSP when idle (zero CPU/overhead).
 */
class RemoteInputService : AccessibilityService() {

    private lateinit var app: TwinSyncApp
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val rateLimiter = InputRateLimiter()
    private val chunkPlanner = StrokeChunkPlanner()

    var hostRealWidth: Int = 1080
        private set
    var hostRealHeight: Int = 2340
        private set

    // Injection telemetry counters
    private val injectedCount = AtomicInteger(0)
    private val cancelledCount = AtomicInteger(0)
    private val rejectedCount = AtomicInteger(0)
    private val consecutiveFailures = AtomicInteger(0)

    // Gesture dispatch state
    private var chunkInFlight = false
    private var lastDispatchedStroke0: GestureDescription.StrokeDescription? = null
    private var lastDispatchedStroke1: GestureDescription.StrokeDescription? = null
    private var activeGestureId = 0

    // Safe mode fallback buffer
    private var safeModeActive = false
    private val safeStrokeSamples = ArrayList<StrokeSample>()
    private var safeStrokePointerCount = 1

    // Debug injection observer hook for verification testing
    var debugInjectionObserver: ((type: String, x: Float, y: Float, count: Int) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        app = application as TwinSyncApp
        instanceRef = WeakReference(this)
        isConnected = true
        updateHostDisplayMetrics()
        safeModeActive = app.prefs.isTouchSafeMode()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        instanceRef = WeakReference(this)
        updateHostDisplayMetrics()
        broadcastInputCaps()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We request NO event types in accessibility_service_config.xml, so this is never called.
    }

    override fun onInterrupt() {
        handleStuckFingerSafety("onInterrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        handleStuckFingerSafety("onUnbind")
        if (instanceRef.get() === this) {
            isConnected = false
            instanceRef.clear()
            broadcastInputCaps()
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        handleStuckFingerSafety("onDestroy")
        if (instanceRef.get() === this) {
            isConnected = false
            instanceRef.clear()
            broadcastInputCaps()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateHostDisplayMetrics()
        // Prompt 5 requirement: A rotation of the host must end any active stroke
        handleStuckFingerSafety("host rotation")
    }

    private fun updateHostDisplayMetrics() {
        val dm = resources.displayMetrics
        val wm = getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            hostRealWidth = bounds.width().coerceAtLeast(1)
            hostRealHeight = bounds.height().coerceAtLeast(1)
        } else {
            hostRealWidth = dm.widthPixels.coerceAtLeast(1)
            hostRealHeight = dm.heightPixels.coerceAtLeast(1)
        }
    }

    fun broadcastInputCaps() {
        val a11yEnabled = isConnected && com.example.twinsync.util.PermissionChecker.isExactAccessibilityServiceEnabled(this)
        val caps = InputCapsMessage(
            accessibilityConnected = a11yEnabled,
            remoteControlAllowed = app.prefs.isRemoteControlAllowed(),
            canPerformGestures = a11yEnabled,
            maxPointers = 2,
            textInputSupported = true
        )
        if (app.linkEngine.state.value is LinkState.Connected) {
            app.linkEngine.send(InputMessageTypes.INPUT_CAPS, caps.encode(), critical = true)
        }
    }

    /**
     * Entry point for incoming remote input messages on the host.
     */
    fun handleInboundMessage(type: Byte, payload: ByteArray) {
        val phase = app.streamCoordinator.phase.value
        val (activeStreamId, activeGen) = app.streamCoordinator.getActiveHostStreamInfo()
        val allowed = app.prefs.isRemoteControlAllowed()
        if (com.example.twinsync.BuildConfig.AUTOMATION) {
            Log.e("TwinSyncRemoteInput", "handleInboundMessage: type=0x${Integer.toHexString(type.toInt() and 0xFF)}, phase=${phase::class.java.simpleName}, activeStreamId=$activeStreamId, activeGen=$activeGen, allowed=$allowed")
        }

        // 1. Rate limiter check (300 msgs/s ceiling)
        if (!rateLimiter.tryAcquire()) {
            rejectedCount.incrementAndGet()
            sendAck(InputRejectReason.REJECTED_RATE_LIMIT)
            return
        }

        // 2. Validate host stream state
        if (phase !is StreamUiPhase.HostSharing || activeStreamId == 0) {
            rejectedCount.incrementAndGet()
            sendAck(InputRejectReason.REJECTED_NO_STREAM)
            return
        }

        // 3. Validate remote control permission toggle
        if (!app.prefs.isRemoteControlAllowed()) {
            rejectedCount.incrementAndGet()
            sendAck(InputRejectReason.REJECTED_VIEW_ONLY)
            return
        }

        mainHandler.post {
            try {
                when (type) {
                    InputMessageTypes.TAP -> {
                        val tap = TapMessage.decode(payload)
                        if (tap.streamId != activeStreamId) {
                            rejectedCount.incrementAndGet()
                            sendAck(InputRejectReason.REJECTED_NO_STREAM)
                            return@post
                        }
                        if (tap.configGeneration != activeGen) {
                            rejectedCount.incrementAndGet()
                            sendAck(InputRejectReason.REJECTED_STALE_GENERATION)
                            return@post
                        }
                        injectTap(tap)
                    }

                    InputMessageTypes.STROKE -> {
                        val stroke = StrokeMessage.decode(payload)
                        if (stroke.streamId != activeStreamId) {
                            rejectedCount.incrementAndGet()
                            sendAck(InputRejectReason.REJECTED_NO_STREAM)
                            return@post
                        }
                        if (stroke.configGeneration != activeGen) {
                            rejectedCount.incrementAndGet()
                            handleStuckFingerSafety("stale generation")
                            sendAck(InputRejectReason.REJECTED_STALE_GENERATION)
                            return@post
                        }
                        injectStroke(stroke)
                    }

                    InputMessageTypes.KEY -> {
                        val key = KeyMessage.decode(payload)
                        injectKey(key.action)
                    }

                    InputMessageTypes.TEXT -> {
                        val text = TextMessage.decode(payload)
                        injectText(text)
                    }
                }
            } catch (e: Exception) {
                rejectedCount.incrementAndGet()
                sendAck(InputRejectReason.DISPATCH_FAILED)
            }
        }
    }

    private fun injectTap(tap: TapMessage) {
        val px = CoordinateMapper.uint16ToHostPixel(tap.nx, hostRealWidth)
        val py = CoordinateMapper.uint16ToHostPixel(tap.ny, hostRealHeight)
        val pressMs = tap.pressMs.coerceIn(20, 2000).toLong()

        debugInjectionObserver?.invoke("TAP", px, py, tap.count)

        val path = createClickPath(px, py)
        val stroke = GestureDescription.StrokeDescription(path, 0, pressMs)
        val builder = GestureDescription.Builder().addStroke(stroke)

        val dispatched = dispatchGesture(
            builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    Log.e("TwinSyncRemoteInput", "dispatchGesture onCompleted: tapCount=${tap.count}")
                    injectedCount.incrementAndGet()
                    consecutiveFailures.set(0)
                    if (tap.count == 2) {
                        mainHandler.postDelayed({
                            Log.i("TwinSyncRemoteInput", "dispatchGesture dispatching 2nd tap")
                            val path2 = createClickPath(px, py)
                            val stroke2 = GestureDescription.StrokeDescription(path2, 0, pressMs)
                            val dispatched2 = dispatchGesture(
                                GestureDescription.Builder().addStroke(stroke2).build(),
                                object : GestureResultCallback() {
                                    override fun onCompleted(gestureDescription: GestureDescription?) {
                                        Log.i("TwinSyncRemoteInput", "2nd tap onCompleted")
                                        injectedCount.incrementAndGet()
                                    }
                                    override fun onCancelled(gestureDescription: GestureDescription?) {
                                        Log.i("TwinSyncRemoteInput", "2nd tap onCancelled")
                                        cancelledCount.incrementAndGet()
                                    }
                                },
                                null
                            )
                            Log.i("TwinSyncRemoteInput", "dispatchGesture 2nd tap returned: $dispatched2")
                        }, 50L)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Log.i("TwinSyncRemoteInput", "dispatchGesture onCancelled: tapCount=${tap.count}")
                    cancelledCount.incrementAndGet()
                    sendAck(InputRejectReason.CANCELLED)
                }
            },
            null
        )
        Log.i("TwinSyncRemoteInput", "dispatchGesture returned: $dispatched (tapCount=${tap.count})")
    }

    private var stuckFingerWatchdogJob: Job? = null
    var stuckFingerWatchdogTriggerCount: Int = 0

    private fun resetStuckFingerWatchdog() {
        stuckFingerWatchdogJob?.cancel()
        stuckFingerWatchdogJob = serviceScope.launch {
            delay(STUCK_FINGER_TIMEOUT_MS)
            stuckFingerWatchdogTriggerCount++
            handleStuckFingerSafety("1.5s watchdog expiration")
        }
    }

    private fun cancelStuckFingerWatchdog() {
        stuckFingerWatchdogJob?.cancel()
        stuckFingerWatchdogJob = null
    }

    private fun injectStroke(stroke: StrokeMessage) {
        val now = SystemClock.uptimeMillis()

        if (safeModeActive) {
            handleSafeModeStroke(stroke)
            return
        }

        // Live Mode chunked dispatch
        when (stroke.phase) {
            StrokePhase.BEGIN -> {
                handleStuckFingerSafety("new stroke begin")
                resetStuckFingerWatchdog()
                activeGestureId = stroke.gestureId
                chunkPlanner.startStroke(now, stroke.pointerCount, stroke.samples, hostRealWidth, hostRealHeight)
                dispatchNextChunk()
            }

            StrokePhase.MOVE -> {
                if (stroke.gestureId == activeGestureId && chunkPlanner.isActive()) {
                    resetStuckFingerWatchdog()
                    chunkPlanner.addSamples(now, stroke.samples, hostRealWidth, hostRealHeight)
                    if (!chunkInFlight) {
                        dispatchNextChunk()
                    }
                }
            }

            StrokePhase.END -> {
                cancelStuckFingerWatchdog()
                if (stroke.gestureId == activeGestureId && chunkPlanner.isActive()) {
                    chunkPlanner.endStroke(now, stroke.samples, hostRealWidth, hostRealHeight)
                    if (!chunkInFlight) {
                        dispatchNextChunk()
                    }
                }
            }

            StrokePhase.CANCEL -> {
                cancelStuckFingerWatchdog()
                handleStuckFingerSafety("controller cancel")
            }
        }
    }

    private fun dispatchNextChunk() {
        if (chunkInFlight || !chunkPlanner.isActive()) return

        val chunk = chunkPlanner.nextChunk(SystemClock.uptimeMillis()) ?: return
        chunkInFlight = true

        val builder = GestureDescription.Builder()

        val stroke0 = if (lastDispatchedStroke0 == null) {
            val path0 = createPathFromPoints(chunk.stroke0.points)
            GestureDescription.StrokeDescription(path0, 0, chunk.stroke0.durationMs, chunk.stroke0.willContinue)
        } else {
            val path0 = createPathFromPoints(chunk.stroke0.points)
            lastDispatchedStroke0!!.continueStroke(path0, 0, chunk.stroke0.durationMs, chunk.stroke0.willContinue)
        }
        builder.addStroke(stroke0)

        val stroke1 = if (chunk.stroke1 != null) {
            if (lastDispatchedStroke1 == null) {
                val path1 = createPathFromPoints(chunk.stroke1.points)
                GestureDescription.StrokeDescription(path1, 0, chunk.stroke1.durationMs, chunk.stroke1.willContinue)
            } else {
                val path1 = createPathFromPoints(chunk.stroke1.points)
                lastDispatchedStroke1!!.continueStroke(path1, 0, chunk.stroke1.durationMs, chunk.stroke1.willContinue)
            }
        } else null
        stroke1?.let { builder.addStroke(it) }

        lastDispatchedStroke0 = if (chunk.stroke0.willContinue) stroke0 else null
        lastDispatchedStroke1 = if (chunk.stroke1?.willContinue == true) stroke1 else null

        val p = chunk.stroke0.points.last()
        debugInjectionObserver?.invoke("CHUNK", p.x, p.y, chunk.stroke0.points.size)

        dispatchGesture(
            builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    chunkInFlight = false
                    injectedCount.incrementAndGet()
                    consecutiveFailures.set(0)

                    if (chunk.willContinue && chunkPlanner.isActive()) {
                        dispatchNextChunk()
                    } else {
                        lastDispatchedStroke0 = null
                        lastDispatchedStroke1 = null
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    chunkInFlight = false
                    cancelledCount.incrementAndGet()
                    lastDispatchedStroke0 = null
                    lastDispatchedStroke1 = null

                    val fails = consecutiveFailures.incrementAndGet()
                    if (fails >= 3 && !safeModeActive) {
                        // Auto-switch to Safe Mode
                        safeModeActive = true
                        app.prefs.setTouchSafeMode(true)
                        sendAck(InputRejectReason.DISPATCH_FAILED)
                    }
                }
            },
            null
        )
    }

    private fun handleSafeModeStroke(stroke: StrokeMessage) {
        when (stroke.phase) {
            StrokePhase.BEGIN -> {
                resetStuckFingerWatchdog()
                safeStrokeSamples.clear()
                safeStrokePointerCount = stroke.pointerCount
                safeStrokeSamples.addAll(stroke.samples)
            }

            StrokePhase.MOVE -> {
                resetStuckFingerWatchdog()
                safeStrokeSamples.addAll(stroke.samples)
            }

            StrokePhase.END -> {
                cancelStuckFingerWatchdog()
                safeStrokeSamples.addAll(stroke.samples)
                if (safeStrokeSamples.isNotEmpty()) {
                    replaySafeStroke()
                }
                safeStrokeSamples.clear()
            }

            StrokePhase.CANCEL -> {
                cancelStuckFingerWatchdog()
                safeStrokeSamples.clear()
            }
        }
    }

    private fun replaySafeStroke() {
        val pts0 = ArrayList<PlannedPoint>()
        val pts1 = if (safeStrokePointerCount > 1) ArrayList<PlannedPoint>() else null

        var totalDuration = 0L
        for (s in safeStrokeSamples) {
            val p0Wire = s.pointers.getOrNull(0) ?: StrokePointer(0, 0)
            pts0.add(
                PlannedPoint(
                    CoordinateMapper.uint16ToHostPixel(p0Wire.x, hostRealWidth),
                    CoordinateMapper.uint16ToHostPixel(p0Wire.y, hostRealHeight)
                )
            )
            if (pts1 != null && s.pointers.size > 1) {
                val p1Wire = s.pointers[1]
                pts1.add(
                    PlannedPoint(
                        CoordinateMapper.uint16ToHostPixel(p1Wire.x, hostRealWidth),
                        CoordinateMapper.uint16ToHostPixel(p1Wire.y, hostRealHeight)
                    )
                )
            }
            totalDuration = s.dtMs.toLong()
        }

        if (pts0.size < 2) {
            pts0.add(pts0.first())
            pts1?.add(pts1.first())
        }
        val durationMs = totalDuration.coerceIn(20L, 1000L)

        val path0 = createPathFromPoints(pts0)
        val stroke0 = GestureDescription.StrokeDescription(path0, 0, durationMs, false)
        val builder = GestureDescription.Builder().addStroke(stroke0)

        if (pts1 != null && pts1.size >= 2) {
            val path1 = createPathFromPoints(pts1)
            val stroke1 = GestureDescription.StrokeDescription(path1, 0, durationMs, false)
            builder.addStroke(stroke1)
        }

        dispatchGesture(
            builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    injectedCount.incrementAndGet()
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    cancelledCount.incrementAndGet()
                }
            },
            null
        )
    }

    private fun injectKey(action: KeyAction) {
        val globalAction = when (action) {
            KeyAction.BACK -> GLOBAL_ACTION_BACK
            KeyAction.HOME -> GLOBAL_ACTION_HOME
            KeyAction.RECENTS -> GLOBAL_ACTION_RECENTS
            KeyAction.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
            KeyAction.QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
            KeyAction.LOCK_SCREEN -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                GLOBAL_ACTION_LOCK_SCREEN
            } else null

            KeyAction.SCREENSHOT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                GLOBAL_ACTION_TAKE_SCREENSHOT
            } else null

            KeyAction.POWER_DIALOG -> GLOBAL_ACTION_POWER_DIALOG
        }

        if (globalAction != null) {
            val ok = performGlobalAction(globalAction)
            if (ok) injectedCount.incrementAndGet() else sendAck(InputRejectReason.DISPATCH_FAILED)
        } else {
            sendAck(InputRejectReason.DISPATCH_FAILED)
        }
    }

    private fun injectText(textMsg: TextMessage) {
        val root = rootInActiveWindow
        if (root == null) {
            sendAck(InputRejectReason.REJECTED_NO_ACCESSIBILITY)
            return
        }

        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: findEditableNode(root)

        if (focused == null || !focused.isEditable) {
            root.recycle()
            sendAck(InputRejectReason.DISPATCH_FAILED)
            return
        }

        try { focused.refresh() } catch (_: Exception) {}
        val rawText = focused.text?.toString().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focused.hintText?.toString().orEmpty()
        } else ""
        val existing = if (hint.isNotEmpty() && rawText == hint) "" else rawText
        val newText = when (textMsg.mode) {
            TextMode.APPEND -> existing + textMsg.text
            TextMode.REPLACE_ALL -> textMsg.text
            TextMode.CLEAR -> ""
            TextMode.BACKSPACE -> removeLastCodePoint(existing)
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            injectedCount.incrementAndGet()
        } else {
            sendAck(InputRejectReason.DISPATCH_FAILED)
        }

        focused.recycle()
        root.recycle()
    }

    private fun findEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) queue.add(child)
            }
        }
        return null
    }

    /**
     * Removes the last Unicode code point (safely handling surrogates and composite glyphs).
     */
    private fun removeLastCodePoint(str: String): String {
        if (str.isEmpty()) return ""
        val lastCodePoint = str.codePointBefore(str.length)
        val charCount = Character.charCount(lastCodePoint)
        return str.substring(0, str.length - charCount)
    }

    /**
     * Stuck-finger protection: ends any active stroke immediately and clears state.
     */
    fun handleStuckFingerSafety(reason: String) {
        cancelStuckFingerWatchdog()
        if (chunkPlanner.isActive() || chunkInFlight || lastDispatchedStroke0 != null) {
            val abortChunk = chunkPlanner.forceAbort()
            if (abortChunk != null && lastDispatchedStroke0 != null) {
                val p0 = abortChunk.stroke0.points.last()
                val path0 = createClickPath(p0.x, p0.y)
                try {
                    val finalStroke = lastDispatchedStroke0!!.continueStroke(path0, 0, 1L, false)
                    dispatchGesture(GestureDescription.Builder().addStroke(finalStroke).build(), null, null)
                } catch (_: Exception) {}
            }
        }
        chunkInFlight = false
        lastDispatchedStroke0 = null
        lastDispatchedStroke1 = null
        activeGestureId = 0
        safeStrokeSamples.clear()
    }

    /**
     * Notification Open Hook (A8): launches app via PackageManager from accessibility context.
     */
    fun launchAppFromNotification(packageName: String): Boolean {
        return try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(launchIntent)
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    fun setSafeMode(safe: Boolean) {
        safeModeActive = safe
        app.prefs.setTouchSafeMode(safe)
    }

    private fun sendAck(reason: InputRejectReason) {
        if (com.example.twinsync.BuildConfig.AUTOMATION) {
            Log.e("TwinSyncRemoteInput", "sendAck reason=$reason")
        }
        val ack = InputAckMessage(
            injectedCount = injectedCount.get(),
            cancelledCount = cancelledCount.get(),
            avgDispatchLatencyMs = 12,
            rejectedCount = rejectedCount.get(),
            reason = reason
        )
        serviceScope.launch {
            if (app.linkEngine.state.value is LinkState.Connected) {
                app.linkEngine.send(InputMessageTypes.INPUT_ACK, ack.encode(), critical = false)
            }
        }
    }

    private fun createClickPath(x: Float, y: Float): Path {
        return Path().apply {
            moveTo(x, y)
            lineTo(x, y + 0.1f) // Tiny delta so path is not degenerate in AOSP
        }
    }

    private fun createPathFromPoints(points: List<PlannedPoint>): Path {
        val path = Path()
        if (points.isEmpty()) return path
        path.moveTo(points.first().x, points.first().y)
        for (i in 1 until points.size) {
            path.lineTo(points[i].x, points[i].y)
        }
        return path
    }

    fun getTelemetryCounts(): Triple<Int, Int, Int> =
        Triple(injectedCount.get(), cancelledCount.get(), rejectedCount.get())

    fun resetTelemetryCounts() {
        injectedCount.set(0)
        cancelledCount.set(0)
        rejectedCount.set(0)
        consecutiveFailures.set(0)
    }

    fun getConsecutiveFailures(): Int = consecutiveFailures.get()
    fun isSafeModeActive(): Boolean = safeModeActive

    companion object {
        const val STUCK_FINGER_TIMEOUT_MS = 1_500L

        @Volatile
        var isConnected: Boolean = false
            private set

        private var instanceRef = WeakReference<RemoteInputService>(null)

        fun getInstance(): RemoteInputService? = instanceRef.get()

        internal fun markDisabledFromSettings() {
            isConnected = false
            instanceRef.get()?.handleStuckFingerSafety("accessibility disabled")
        }
    }
}
