package com.example.twinsync.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.example.twinsync.BuildConfig
import com.example.twinsync.R
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.audio.AudioState
import com.example.twinsync.databinding.ActivityMirrorBinding
import com.example.twinsync.input.InputCapsMessage
import com.example.twinsync.input.KeyAction
import com.example.twinsync.input.MotionEventAdapter
import com.example.twinsync.input.RectBounds
import com.example.twinsync.input.RemoteTouchSink
import com.example.twinsync.input.TextMode
import com.example.twinsync.link.LinkState
import com.example.twinsync.stream.StreamTelemetrySnapshot
import com.example.twinsync.stream.StreamUiPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

class MirrorActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityMirrorBinding
    private lateinit var app: TwinSyncApp

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideTelemetryRunnable = Runnable { setTelemetryVisible(false) }

    private var uiScope: CoroutineScope? = null
    private var liveDotAnimator: ObjectAnimator? = null
    private var pillCollapsed = false
    private var surfaceReady = false
    private var isLiveStreamMode = false
    private var isDebugLoopbackMode = false

    private var hostDeviceName = "POCKET HOST"
    private var lastCutoutTopPx = 0

    private fun updateTopBannerMargin() {
        val lp = binding.topBannerStack.layoutParams as? FrameLayout.LayoutParams ?: return
        val offsetDp = if (binding.telemetryStrip.isVisible) 58 else 24
        val targetTop = lastCutoutTopPx + dpToPx(offsetDp)
        if (lp.topMargin != targetTop) {
            lp.topMargin = targetTop
            binding.topBannerStack.layoutParams = lp
        }
    }
    private var profileBadge = "540P 25FPS"
    private var latencyMs = 0
    private var hostRealWidth = AspectFitFrame.DEFAULT_CONTENT_WIDTH
    private var hostRealHeight = AspectFitFrame.DEFAULT_CONTENT_HEIGHT

    private lateinit var touchSink: TouchSink
    private lateinit var remoteTouchSink: RemoteTouchSink
    private var lastBackPressMs = 0L
    private var twoFingerGestureActive = false
    private var trackingSinglePointer = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#242429")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF5722")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#32323A")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A1A1AA")
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)

        app = application as TwinSyncApp
        binding = ActivityMirrorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configureWindow()
        readExtras()
        setupSurface()
        setupTelemetry()
        setupTouchPassthrough()
        setupHudPill()
        setupBackNavigation()

        if (BuildConfig.AUTOMATION && isDebugLoopbackMode) {
            debugActiveInstance = this
            if (intent.getBooleanExtra(EXTRA_DEBUG_HIDE_CHROME, false)) {
                binding.telemetryStrip.isVisible = false
                binding.telemetryHandle.isVisible = false
                binding.hudPillContainer.isVisible = false
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (isLiveStreamMode) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            uiScope = scope
            scope.launch {
                combine(
                    app.streamCoordinator.phase,
                    app.streamCoordinator.telemetry,
                    app.linkEngine.state
                ) { phase, tel, link ->
                    Triple(phase, tel, link)
                }.collect { (phase, tel, link) ->
                    renderLiveState(phase, tel, link)
                }
            }
            scope.launch {
                app.streamCoordinator.inputCaps.collect { caps ->
                    renderInputCaps(caps)
                }
            }
            scope.launch {
                app.streamCoordinator.audioState.collect { audioState ->
                    renderAudioState(audioState)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.streamCoordinator.isAppForeground = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode()
        startLiveDotPulse()
        if (binding.telemetryStrip.isVisible) {
            scheduleTelemetryAutoHide()
        }
    }

    override fun onPause() {
        super.onPause()
        app.streamCoordinator.isAppForeground = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStop() {
        super.onStop()
        uiScope?.cancel()
        uiScope = null
        stopLiveDotPulse()
        mainHandler.removeCallbacks(hideTelemetryRunnable)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hideTelemetryRunnable)
        stopLiveDotPulse()
        if (BuildConfig.AUTOMATION && debugActiveInstance === this) {
            debugSurfaceCallbacks?.onSurfaceDetached()
            debugActiveInstance = null
        }
        if (isLiveStreamMode && !isChangingConfigurations) {
            app.streamCoordinator.detachMirrorSurface()
            if (!isFinishing && app.streamCoordinator.phase.value is StreamUiPhase.Live) {
                app.streamCoordinator.stopStreamFromController(sendStopControl = true)
            }
        }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveMode()
        binding.hudPillContainer.translationX = 0f
        binding.aspectFitFrame.requestLayout()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = SystemClock.uptimeMillis()
                if (now - lastBackPressMs <= 2000L) {
                    closeMirrorAndFinish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this@MirrorActivity, R.string.press_back_again_to_close, Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun closeMirrorAndFinish() {
        if (isLiveStreamMode) {
            app.streamCoordinator.stopStreamFromController(sendStopControl = true)
        }
        finish()
    }

    private fun configureWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.mirrorRoot) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            lastCutoutTopPx = cutout.top
            val topMargin = cutout.top + dpToPx(12)
            (binding.telemetryStrip.layoutParams as FrameLayout.LayoutParams).apply {
                this.topMargin = topMargin
                binding.telemetryStrip.layoutParams = this
            }
            (binding.telemetryHandle.layoutParams as FrameLayout.LayoutParams).apply {
                this.topMargin = cutout.top
                binding.telemetryHandle.layoutParams = this
            }
            updateTopBannerMargin()
            insets
        }
    }

    private fun applyImmersiveMode() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun readExtras() {
        hostDeviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
            ?.uppercase(Locale.US)
            ?: "POCKET HOST"
        profileBadge = intent.getStringExtra(EXTRA_PROFILE_BADGE) ?: "540P 25FPS"
        latencyMs = intent.getIntExtra(EXTRA_LATENCY_MS, 0)
        isDebugLoopbackMode = BuildConfig.AUTOMATION && intent.getBooleanExtra(EXTRA_DEBUG_LOOPBACK, false)
        isLiveStreamMode = !isDebugLoopbackMode &&
            (intent.getBooleanExtra(EXTRA_LIVE_STREAM, false) ||
                app.streamCoordinator.phase.value is StreamUiPhase.Live)

        val contentW = intent.getIntExtra(
            EXTRA_CONTENT_WIDTH,
            AspectFitFrame.DEFAULT_CONTENT_WIDTH
        )
        val contentH = intent.getIntExtra(
            EXTRA_CONTENT_HEIGHT,
            AspectFitFrame.DEFAULT_CONTENT_HEIGHT
        )
        hostRealWidth = contentW
        hostRealHeight = contentH
        binding.aspectFitFrame.setContentSize(contentW, contentH)
    }

    private fun setupSurface() {
        binding.mirrorSurface.holder.addCallback(this)
        binding.aspectFitFrame.onVideoRectChanged = { rectF ->
            if (surfaceReady && !isLiveStreamMode && !isDebugLoopbackMode) {
                drawPlaceholderFrame(binding.mirrorSurface.holder)
            }
            updateGestureExclusionRects(rectF)
        }
    }

    private fun updateGestureExclusionRects(rectF: RectF) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !rectF.isEmpty) {
            val density = resources.displayMetrics.density
            val maxExclusionHeightPx = (200f * density).roundToInt()
            val exclusionWidthPx = (32f * density).roundToInt()
            val rectHeight = rectF.height().toInt()
            val h = min(maxExclusionHeightPx, rectHeight)
            val top = (rectF.top + (rectHeight - h) / 2).toInt()
            val bottom = top + h
            val leftRect = Rect(rectF.left.toInt(), top, (rectF.left + exclusionWidthPx).toInt(), bottom)
            val rightRect = Rect((rectF.right - exclusionWidthPx).toInt(), top, rectF.right.toInt(), bottom)
            binding.aspectFitFrame.systemGestureExclusionRects = listOf(leftRect, rightRect)
        }
    }

    private fun setupTelemetry() {
        binding.tvMirrorDevice.text = "POCKET MIRROR: $hostDeviceName"
        binding.tvMirrorLatency.text = "NET ${latencyMs}MS"
        binding.tvMirrorProfile.text = profileBadge
        binding.tvMirrorCipher.text = "AES-256"
        val isSwEnc = app.streamCoordinator.telemetry.value.encoderName.let {
            it.contains("c2.android", ignoreCase = true) ||
            it.contains("omx.google", ignoreCase = true) ||
            it.contains("goldfish", ignoreCase = true)
        }
        binding.tvMirrorSwEncoder.isVisible = isSwEnc

        binding.telemetryHandle.setOnClickListener {
            setTelemetryVisible(true)
        }
        binding.telemetryStrip.setOnClickListener {
            setTelemetryVisible(false)
        }

        if (!isDebugLoopbackMode) {
            setTelemetryVisible(true)
        }
    }

    private fun renderLiveState(
        phase: StreamUiPhase,
        tel: StreamTelemetrySnapshot,
        link: LinkState
    ) {
        val peerName = (link as? LinkState.Connected)?.peer?.displayName?.uppercase(Locale.US)
            ?: hostDeviceName
        binding.tvMirrorDevice.text = "POCKET MIRROR: $peerName"
        binding.tvMirrorLatency.text = "RTT ${tel.rttMs}MS"
        binding.tvMirrorCipher.text = "AES-256"
        val isSwEnc = app.streamCoordinator.telemetry.value.encoderName.let {
            it.contains("c2.android", ignoreCase = true) ||
            it.contains("omx.google", ignoreCase = true) ||
            it.contains("goldfish", ignoreCase = true)
        }
        binding.tvMirrorSwEncoder.isVisible = isSwEnc

        when (phase) {
            is StreamUiPhase.Live -> {
                val cfg = phase.config
                remoteTouchSink.streamId = cfg.streamId
                remoteTouchSink.configGeneration = cfg.configGeneration
                hostRealWidth = cfg.hostRealWidth.coerceAtLeast(1)
                hostRealHeight = cfg.hostRealHeight.coerceAtLeast(1)
                binding.aspectFitFrame.setContentSize(cfg.encodedWidth, cfg.encodedHeight)

                val shortEdge = min(cfg.encodedWidth, cfg.encodedHeight)
                val fpsShown = if (tel.measuredFps > 0) tel.measuredFps else cfg.fps
                val lossInt = kotlin.math.round(tel.lossPercent).toInt()
                binding.tvMirrorProfile.text = if (tel.receivedKbps > 0) {
                    "${shortEdge}P ${fpsShown}FPS · ${tel.receivedKbps}K · ${lossInt}%L"
                } else {
                    "${shortEdge}P ${fpsShown}FPS"
                }

                val isLinkLost = phase.reconnecting || tel.reconnecting
                binding.tvMirrorReconnecting.isVisible = isLinkLost
                binding.tvMirrorWeakSignal.isVisible = !isLinkLost && tel.weakSignal
                binding.tvInfoHostStatus.text = "${cfg.encodedWidth}x${cfg.encodedHeight} (HOST ${cfg.hostRealWidth}x${cfg.hostRealHeight})"
                binding.tvInfoAudioBuffer.text = String.format(
                    Locale.US,
                    "%d KBPS · LOSS %.1f%% · Q %dMS",
                    tel.receivedKbps,
                    tel.lossPercent,
                    tel.decoderQueueMs
                )
            }

            is StreamUiPhase.Standby, is StreamUiPhase.Error -> {
                finish()
            }

            else -> Unit
        }
    }

    /**
     * Debug-only helper allowing SelfTest3Runner to resize AspectFitFrame mid-stream
     * (simulating host rotation) and inspect exact rendered video bounds.
     */
    fun debugUpdateContentSize(encodedWidth: Int, encodedHeight: Int, badge: String? = null) {
        if (!BuildConfig.AUTOMATION) return
        runOnUiThread {
            binding.aspectFitFrame.setContentSize(encodedWidth, encodedHeight)
            if (badge != null) {
                binding.tvMirrorProfile.text = badge
            }
        }
    }

    fun debugGetVideoRect() = binding.aspectFitFrame.getVideoRect()

    fun debugGetCurrentSurface(): Surface? =
        if (surfaceReady) binding.mirrorSurface.holder.surface else null

    private fun setTelemetryVisible(visible: Boolean) {
        mainHandler.removeCallbacks(hideTelemetryRunnable)
        binding.telemetryStrip.isVisible = visible
        binding.telemetryHandle.isVisible = !visible
        updateTopBannerMargin()
        if (visible) {
            scheduleTelemetryAutoHide()
        }
    }

    private fun scheduleTelemetryAutoHide() {
        mainHandler.removeCallbacks(hideTelemetryRunnable)
        mainHandler.postDelayed(hideTelemetryRunnable, TELEMETRY_HIDE_DELAY_MS)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchPassthrough() {
        remoteTouchSink = RemoteTouchSink(app.linkEngine)
        touchSink = object : TouchSink {
            override fun onDown(nx: Float, ny: Float) {}
            override fun onMove(nx: Float, ny: Float) {}
            override fun onUp(nx: Float, ny: Float) {}
        }
        binding.tvInfoLastTouch.text = "Idle"

        binding.aspectFitFrame.setOnTouchListener { _, event ->
            android.util.Log.i("TwinSyncMirror", "onTouch: action=${event.actionMasked}, x=${event.x}, y=${event.y}, isViewOnly=${remoteTouchSink.isViewOnly}")
            if (binding.mirrorInfoSheet.isVisible && event.actionMasked == MotionEvent.ACTION_DOWN) {
                binding.mirrorInfoSheet.isVisible = false
            }

            val pEvents = MotionEventAdapter.fromMotionEvent(event)
            val vRect = binding.aspectFitFrame.getVideoRect()
            val bounds = RectBounds(vRect.left, vRect.top, vRect.right, vRect.bottom)

            for (pe in pEvents) {
                remoteTouchSink.processPointerEvent(pe, bounds)
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN -> {
                    binding.touchRingOverlay.showTouch(event.x, event.y, dimmed = remoteTouchSink.isViewOnly)
                    binding.tvInfoLastTouch.text = String.format(Locale.US, "%.0f, %.0f", event.x, event.y)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    binding.touchRingOverlay.hideTouch()
                }
            }
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupHudPill() {
        binding.btnHudBack.setOnClickListener {
            remoteTouchSink.sendKey(KeyAction.BACK)
        }
        binding.btnHudHome.setOnClickListener {
            remoteTouchSink.sendKey(KeyAction.HOME)
        }
        binding.btnHudRecents.setOnClickListener {
            remoteTouchSink.sendKey(KeyAction.RECENTS)
        }
        binding.btnHudAudio.setOnClickListener {
            val isMuted = app.streamCoordinator.audioState.value == AudioState.MUTED
            app.streamCoordinator.setAudioMutedFromController(!isMuted)
        }
        binding.btnHudInfo.setOnClickListener {
            binding.mirrorInfoSheet.isVisible = !binding.mirrorInfoSheet.isVisible
        }
        binding.btnHudClose.setOnClickListener {
            closeMirrorAndFinish()
        }

        binding.btnInfoNotifications.setOnClickListener {
            remoteTouchSink.sendKey(KeyAction.NOTIFICATIONS)
        }
        binding.btnInfoQuickSettings.setOnClickListener {
            remoteTouchSink.sendKey(KeyAction.QUICK_SETTINGS)
        }
        binding.btnInfoLockScreen.setOnClickListener {
            remoteTouchSink.sendKey(KeyAction.LOCK_SCREEN)
        }
        binding.btnInfoType.setOnClickListener {
            showTypeDialog()
        }
        binding.btnInfoSessionReport.setOnClickListener {
            com.example.twinsync.diag.SessionReportBuilder.copyToClipboard(this, "Mirror info sheet")
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        attachDragOrTap(
            handleView = binding.btnHudCollapse,
            touchSlop = touchSlop,
            onTap = { setPillCollapsed(true) }
        )

        attachDragOrTap(
            handleView = binding.hudPillCollapsed,
            touchSlop = touchSlop,
            onTap = { setPillCollapsed(false) }
        )
    }

    private fun showTypeDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.type_dialog_hint)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            val pad = (14f * resources.displayMetrics.density).roundToInt()
            setPadding(pad, pad, pad, pad)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(R.string.type_dialog_title)
            .setView(input)
            .setPositiveButton(R.string.type_btn_send) { _, _ ->
                val txt = input.text.toString()
                if (txt.isNotEmpty()) {
                    remoteTouchSink.sendText(TextMode.APPEND, txt)
                }
            }
            .setNeutralButton(R.string.type_btn_backspace) { _, _ ->
                remoteTouchSink.sendText(TextMode.BACKSPACE, "")
            }
            .setNegativeButton(R.string.type_btn_clear) { _, _ ->
                remoteTouchSink.sendText(TextMode.CLEAR, "")
            }
            .create()
        SafeKeyEvents.attachToDialog(dlg)
        dlg.show()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        SafeKeyEvents.dispatchSafe(event) { super.dispatchKeyEvent(event) }

    private fun renderInputCaps(caps: InputCapsMessage) {
        val allowed = caps.remoteControlAllowed && caps.accessibilityConnected
        remoteTouchSink.isViewOnly = !allowed
        val alpha = if (allowed) 1.0f else 0.4f
        binding.btnHudBack.alpha = alpha
        binding.btnHudHome.alpha = alpha
        binding.btnHudRecents.alpha = alpha
        binding.btnHudBack.isEnabled = allowed
        binding.btnHudHome.isEnabled = allowed
        binding.btnHudRecents.isEnabled = allowed
        binding.btnHudBack.isClickable = allowed
        binding.btnHudHome.isClickable = allowed
        binding.btnHudRecents.isClickable = allowed

        binding.tvViewOnlyBanner.isVisible = !allowed
        if (!allowed) {
            binding.tvViewOnlyBanner.text = if (!caps.accessibilityConnected) {
                getString(R.string.host_a11y_off_banner)
            } else {
                getString(R.string.view_only_banner)
            }
        }
    }

    private fun renderAudioState(state: AudioState) {
        val iconRes = when (state) {
            AudioState.ACTIVE, AudioState.SILENT -> R.drawable.ic_volume
            else -> R.drawable.ic_volume_off
        }
        val tintRes = when (state) {
            AudioState.ACTIVE -> R.color.accent_signal
            else -> R.color.text_secondary
        }
        binding.btnHudAudio.setImageResource(iconRes)
        binding.btnHudAudio.setColorFilter(ContextCompat.getColor(this, tintRes))

        val badgeText = when (state) {
            AudioState.ACTIVE, AudioState.MUTED -> null
            AudioState.SILENT -> getString(R.string.mirror_audio_silent)
            AudioState.UNAVAILABLE_PERMISSION -> getString(R.string.mirror_audio_needs_mic)
            AudioState.UNAVAILABLE_CODEC -> getString(R.string.mirror_audio_no_codec)
            AudioState.UNAVAILABLE_BLOCKED -> getString(R.string.mirror_audio_blocked)
            AudioState.ERROR -> getString(R.string.mirror_audio_error)
        }
        binding.tvMirrorAudioStatus.isVisible = badgeText != null
        if (badgeText != null) {
            binding.tvMirrorAudioStatus.text = badgeText
            binding.tvMirrorAudioStatus.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (state == AudioState.UNAVAILABLE_PERMISSION) R.color.accent_signal else R.color.text_primary
                )
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragOrTap(
        handleView: View,
        touchSlop: Int,
        onTap: () -> Unit
    ) {
        var downRawX = 0f
        var startTranslationX = 0f
        var dragging = false

        handleView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    startTranslationX = binding.hudPillContainer.translationX
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    if (!dragging && abs(dx) > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxShift = (
                            (binding.mirrorRoot.width - binding.hudPillContainer.width) / 2f -
                                dpToPx(12)
                            ).coerceAtLeast(0f)
                        binding.hudPillContainer.translationX =
                            (startTranslationX + dx).coerceIn(-maxShift, maxShift)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        onTap()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private fun setPillCollapsed(collapsed: Boolean) {
        pillCollapsed = collapsed
        binding.hudPillExpanded.isVisible = !collapsed
        binding.hudPillCollapsed.isVisible = collapsed
        if (collapsed) {
            binding.mirrorInfoSheet.isVisible = false
        }
        binding.hudPillContainer.post {
            val maxShift = (
                (binding.mirrorRoot.width - binding.hudPillContainer.width) / 2f -
                    dpToPx(12)
                ).coerceAtLeast(0f)
            binding.hudPillContainer.translationX =
                binding.hudPillContainer.translationX.coerceIn(-maxShift, maxShift)
        }
    }

    private fun startLiveDotPulse() {
        stopLiveDotPulse()
        liveDotAnimator = ObjectAnimator.ofFloat(binding.dotMirrorLive, View.ALPHA, 1.0f, 0.3f).apply {
            duration = 800L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopLiveDotPulse() {
        liveDotAnimator?.cancel()
        liveDotAnimator = null
        binding.dotMirrorLive.alpha = 1.0f
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        when {
            isDebugLoopbackMode && BuildConfig.AUTOMATION -> {
                debugSurfaceCallbacks?.onSurfaceAttached(holder.surface)
            }
            isLiveStreamMode -> {
                app.streamCoordinator.attachMirrorSurface(holder.surface)
            }
            else -> {
                drawPlaceholderFrame(holder)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        if (!isLiveStreamMode && !isDebugLoopbackMode) {
            drawPlaceholderFrame(holder)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        when {
            isDebugLoopbackMode && BuildConfig.AUTOMATION -> {
                debugSurfaceCallbacks?.onSurfaceDetached()
            }
            isLiveStreamMode -> {
                app.streamCoordinator.detachMirrorSurface()
            }
        }
    }

    private fun drawPlaceholderFrame(holder: SurfaceHolder) {
        val canvas = holder.lockCanvas() ?: return
        try {
            val w = canvas.width.toFloat()
            val h = canvas.height.toFloat()
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            canvas.drawLine(w / 2f, 0f, w / 2f, h, gridPaint)
            canvas.drawLine(0f, h / 2f, w, h / 2f, gridPaint)

            val inset = borderPaint.strokeWidth / 2f
            canvas.drawRect(inset, inset, w - inset, h - inset, borderPaint)

            val density = resources.displayMetrics.density
            titlePaint.textSize = (15f * density).coerceAtMost(w * 0.06f)
            subPaint.textSize = (11f * density).coerceAtMost(w * 0.045f)

            val cx = w / 2f
            val cy = h / 2f
            canvas.drawText("TWINSYNC MIRROR SURFACE", cx, cy - 16f * density, titlePaint)
            canvas.drawText(
                "HOST ${binding.aspectFitFrame.contentWidth} x ${binding.aspectFitFrame.contentHeight}",
                cx,
                cy + 10f * density,
                subPaint
            )
            canvas.drawText(
                "SURFACE ${canvas.width} x ${canvas.height} • ZERO CROP",
                cx,
                cy + 30f * density,
                subPaint
            )
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).roundToInt()

    interface DebugSurfaceCallbacks {
        fun onSurfaceAttached(surface: Surface)
        fun onSurfaceDetached()
    }

    companion object {
        const val EXTRA_DEVICE_NAME = "extra_device_name"
        const val EXTRA_PROFILE_BADGE = "extra_profile_badge"
        const val EXTRA_AUDIO_ENABLED = "extra_audio_enabled"
        const val EXTRA_LATENCY_MS = "extra_latency_ms"
        const val EXTRA_CONTENT_WIDTH = "extra_content_width"
        const val EXTRA_CONTENT_HEIGHT = "extra_content_height"
        const val EXTRA_LIVE_STREAM = "extra_live_stream"
        const val EXTRA_DEBUG_LOOPBACK = "extra_debug_loopback"
        const val EXTRA_DEBUG_HIDE_CHROME = "extra_debug_hide_chrome"

        private const val TELEMETRY_HIDE_DELAY_MS = 3000L

        @Volatile
        var debugActiveInstance: MirrorActivity? = null

        @Volatile
        var debugSurfaceCallbacks: DebugSurfaceCallbacks? = null

        fun createIntent(
            context: Context,
            deviceName: String,
            profileBadge: String,
            audioEnabled: Boolean,
            latencyMs: Int,
            contentWidth: Int = AspectFitFrame.DEFAULT_CONTENT_WIDTH,
            contentHeight: Int = AspectFitFrame.DEFAULT_CONTENT_HEIGHT,
            liveStream: Boolean = false
        ): Intent = Intent(context, MirrorActivity::class.java).apply {
            putExtra(EXTRA_DEVICE_NAME, deviceName)
            putExtra(EXTRA_PROFILE_BADGE, profileBadge)
            putExtra(EXTRA_AUDIO_ENABLED, audioEnabled)
            putExtra(EXTRA_LATENCY_MS, latencyMs)
            putExtra(EXTRA_CONTENT_WIDTH, contentWidth)
            putExtra(EXTRA_CONTENT_HEIGHT, contentHeight)
            putExtra(EXTRA_LIVE_STREAM, liveStream)
        }
    }
}
