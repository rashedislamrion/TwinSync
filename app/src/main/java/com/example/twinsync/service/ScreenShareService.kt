package com.example.twinsync.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.twinsync.BuildConfig
import com.example.twinsync.R
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.diag.EventLog
import com.example.twinsync.audio.AudioCapturePipeline
import com.example.twinsync.audio.AudioCommand
import com.example.twinsync.audio.AudioMessageTypes
import com.example.twinsync.audio.AudioState
import com.example.twinsync.audio.ToneSource
import com.example.twinsync.link.LinkState
import com.example.twinsync.stream.AimdBitrateController
import com.example.twinsync.stream.CodecCapabilitiesProbe
import com.example.twinsync.stream.CodecLadderPlanner
import com.example.twinsync.stream.CodecSelection
import com.example.twinsync.stream.EncoderConfig
import com.example.twinsync.stream.EncodedSize
import com.example.twinsync.stream.H264VideoEncoder
import com.example.twinsync.stream.PresetSelector
import com.example.twinsync.stream.RealDatagramTransport
import com.example.twinsync.stream.ResolvedStreamProfile
import com.example.twinsync.stream.StreamConfigMessage
import com.example.twinsync.stream.StreamReasonCode
import com.example.twinsync.stream.StreamStateCode
import com.example.twinsync.stream.UdpMediaChannel
import com.example.twinsync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Host-side ForegroundService (foregroundServiceType="mediaProjection") that owns MediaProjection,
 * VirtualDisplay, H264VideoEncoder, host UdpMediaChannel, and streaming-only SCREEN_DIM_WAKE_LOCK.
 *
 * Strictly ON-DEMAND: only runs while actively streaming (or explicitly armed by the host user).
 * Follows mandatory Android 14+ ordering:
 *   user consent -> startForeground(MEDIA_PROJECTION) -> getMediaProjection
 *   -> registerCallback -> createVirtualDisplay.
 */
class ScreenShareService : Service() {

    private lateinit var app: TwinSyncApp
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val secureRandom = SecureRandom()

    private val stateLock = Any()
    private val pipelineLock = Any()
    private val isForeground = AtomicBoolean(false)
    private val isStreaming = AtomicBoolean(false)
    private val isArmedIdle = AtomicBoolean(false)
    private val configGeneration = AtomicInteger(0)

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: H264VideoEncoder? = null
    private var udpChannel: UdpMediaChannel? = null
    private var screenDimWakeLock: PowerManager.WakeLock? = null
    private var aimdController: AimdBitrateController? = null
    private var audioPipeline: AudioCapturePipeline? = null
    private var toneSource: ToneSource? = null

    val currentStreamId: Int get() = activeStreamId
    val currentConfigGeneration: Int get() = configGeneration.get()

    private var activeStreamId: Int = 0
    private var activeProfile: ResolvedStreamProfile? = null
    private var activeEncoderCaps: CodecSelection? = null
    private var activeControllerName: String = "Controller"
    private var lastRealWidth: Int = 0
    private var lastRealHeight: Int = 0
    private var lastRotation: Int = 0
    private var lastEncodedWidth: Int = 0
    private var lastEncodedHeight: Int = 0

    private var displayListenerRegistered = false
    private var screenOffReceiverRegistered = false
    private var linkWatchJob: Job? = null
    private var disconnectTimerJob: Job? = null
    private var configFallbackJob: Job? = null

    private val resizeDebounceRunnable = Runnable {
        serviceScope.launch(Dispatchers.Default) {
            handleHostDisplayResizeIfChanged()
        }
    }

    private val autoDisarmRunnable = Runnable {
        if (isArmedIdle.get() && !isStreaming.get()) {
            teardownEverything(
                notifyController = false,
                stopReason = StreamReasonCode.TIMEOUT,
                allowStayArmed = false
            )
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && isStreaming.get()) {
                scheduleDebouncedResize()
            }
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                teardownEverything(
                    notifyController = isStreaming.get(),
                    stopReason = StreamReasonCode.SCREEN_LOCKED_OR_OFF,
                    allowStayArmed = false
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as TwinSyncApp
        activeInstance = this
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_START_WITH_CONSENT -> {
                val requestId = intent.getLongExtra(EXTRA_REQUEST_ID, 0L)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val consentData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_CONSENT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_CONSENT_DATA)
                }

                // Mandatory Android 14+ step 1: promote to mediaProjection FGS BEFORE getMediaProjection
                val peerName = (app.linkEngine.state.value as? LinkState.Connected)?.peer?.displayName
                    ?: "Controller"
                activeControllerName = peerName

                if (!enterForeground(buildSharingNotification(peerName, armedOnly = false))) {
                    app.streamCoordinator.onHostCaptureError(
                        requestId,
                        StreamReasonCode.ENCODER_FAILED,
                        "Unable to start mediaProjection foreground service"
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (consentData == null) {
                    app.streamCoordinator.onHostConsentDenied(requestId)
                    teardownEverything(notifyController = false, stopReason = StreamReasonCode.CONSENT_DENIED, allowStayArmed = false)
                    return START_NOT_STICKY
                }

                serviceScope.launch(Dispatchers.Default) {
                    beginCaptureWithConsent(requestId, resultCode, consentData)
                }
            }

            ACTION_STOP_FROM_NOTIFICATION -> {
                teardownEverything(
                    notifyController = isStreaming.get(),
                    stopReason = StreamReasonCode.NONE,
                    allowStayArmed = false
                )
            }

            else -> {
                if (!isStreaming.get() && !isArmedIdle.get()) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun enterForeground(notification: Notification): Boolean {
        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
            isForeground.set(true)
            true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            false
        } catch (e: SecurityException) {
            false
        } catch (e: IllegalStateException) {
            false
        }
    }

    private fun beginCaptureWithConsent(requestId: Long, resultCode: Int, consentData: Intent) {
        val pending = app.streamCoordinator.consumePendingHostRequest(requestId)
        if (pending == null) {
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.TIMEOUT, allowStayArmed = false)
            return
        }

        // Check host screen state before creating capture pipeline
        if (isScreenOffOrLocked()) {
            app.streamCoordinator.onHostCaptureError(
                requestId,
                StreamReasonCode.SCREEN_LOCKED_OR_OFF,
                "Host screen is off or locked"
            )
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.SCREEN_LOCKED_OR_OFF, allowStayArmed = false)
            return
        }

        val encCaps = CodecCapabilitiesProbe.findEncoder()
        if (encCaps == null) {
            app.streamCoordinator.onHostCaptureError(
                requestId,
                StreamReasonCode.NO_HW_ENCODER,
                "No hardware H.264 encoder available on host"
            )
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.NO_HW_ENCODER, allowStayArmed = false)
            return
        }

        val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (projMgr == null) {
            app.streamCoordinator.onHostCaptureError(
                requestId,
                StreamReasonCode.ENCODER_FAILED,
                "MediaProjectionManager unavailable"
            )
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
            return
        }

        // Step 2: obtain MediaProjection using single-use consent Intent
        val projection = try {
            projMgr.getMediaProjection(resultCode, consentData)
        } catch (e: SecurityException) {
            app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.CONSENT_DENIED, "MediaProjection permission rejected")
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.CONSENT_DENIED, allowStayArmed = false)
            return
        } catch (e: IllegalStateException) {
            app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.ENCODER_FAILED, "MediaProjection invalid state")
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
            return
        }

        if (projection == null) {
            app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.CONSENT_DENIED, "MediaProjection returned null")
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.CONSENT_DENIED, allowStayArmed = false)
            return
        }

        // Step 3: register MediaProjection.Callback BEFORE createVirtualDisplay (mandatory API 34+)
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                teardownEverything(
                    notifyController = isStreaming.get(),
                    stopReason = StreamReasonCode.PROJECTION_STOPPED_BY_SYSTEM,
                    allowStayArmed = false
                )
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (isStreaming.get() && width > 0 && height > 0) {
                    scheduleDebouncedResize()
                }
            }
        }
        try {
            projection.registerCallback(cb, mainHandler)
        } catch (e: Exception) {
            try {
                projection.stop()
            } catch (_: Exception) {
            }
            app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.ENCODER_FAILED, "Projection callback failed")
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
            return
        }

        synchronized(stateLock) {
            mediaProjection = projection
            projectionCallback = cb
            activeEncoderCaps = encCaps
        }

        registerScreenOffReceiver()
        app.streamCoordinator.sendStreamState(StreamStateCode.ACCEPTED, StreamReasonCode.NONE)
        startPipelineLocked(pending.profile, reuseExistingVirtualDisplay = false, requestId = requestId)
    }

    /**
     * Starts a new stream immediately when the service is already armed (MediaProjection +
     * VirtualDisplay kept alive with surface=null).
     */
    fun startFromArmed(requestId: Long, profile: ResolvedStreamProfile): Boolean {
        if (!isArmedIdle.get() || mediaProjection == null || virtualDisplay == null) {
            return false
        }
        if (isScreenOffOrLocked()) {
            teardownEverything(
                notifyController = true,
                stopReason = StreamReasonCode.SCREEN_LOCKED_OR_OFF,
                allowStayArmed = false
            )
            return false
        }
        mainHandler.removeCallbacks(autoDisarmRunnable)
        isArmedIdle.set(false)
        val peerName = (app.linkEngine.state.value as? LinkState.Connected)?.peer?.displayName
            ?: "Controller"
        activeControllerName = peerName
        updateNotification(buildSharingNotification(peerName, armedOnly = false))
        app.streamCoordinator.sendStreamState(StreamStateCode.ACCEPTED, StreamReasonCode.NONE)

        serviceScope.launch(Dispatchers.Default) {
            startPipelineLocked(profile, reuseExistingVirtualDisplay = true, requestId = requestId)
        }
        return true
    }

    private fun startPipelineLocked(
        profile: ResolvedStreamProfile,
        reuseExistingVirtualDisplay: Boolean,
        requestId: Long
    ) {
        synchronized(pipelineLock) {
            val encCaps = activeEncoderCaps ?: CodecCapabilitiesProbe.findEncoder()
        if (encCaps == null) {
            app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.NO_HW_ENCODER, "No HW encoder")
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.NO_HW_ENCODER, allowStayArmed = false)
            return
        }

        val streamId = nextNonZeroStreamId()
        val ciphers = app.linkEngine.deriveStreamMediaCiphers(streamId)
        if (ciphers == null) {
            app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.ENCODER_FAILED, "Link disconnected")
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
            return
        }

        val connectedPeer = (app.linkEngine.state.value as? LinkState.Connected)?.peer
        val debugLocalPort = if (BuildConfig.AUTOMATION) app.streamCoordinator.debugUdpLocalPort else null
        val debugPeerHost = if (BuildConfig.AUTOMATION) app.streamCoordinator.debugUdpPeerHost else null
        val transport = try {
            RealDatagramTransport(
                networkBinder = app.networkBinder,
                targetPeerHost = debugPeerHost ?: connectedPeer?.hostAddress,
                localBindPort = debugLocalPort ?: 0
            )
        } catch (e: Exception) {
            ciphers.destroy()
            app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.ENCODER_FAILED, "UDP bind failed")
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
            return
        }

        val channel = UdpMediaChannel(
            streamId = streamId,
            isHost = true,
            ciphers = ciphers,
            transport = transport,
            initialBitrateKbps = profile.bitrateKbps,
            peerHostIp = debugPeerHost,
            peerUdpPort = if (BuildConfig.AUTOMATION) (app.streamCoordinator.debugUdpPeerPort ?: 0) else 0,
            onHostPeerAuthenticated = {
                synchronized(stateLock) { encoder?.requestKeyFrame() }
            },
            onHostResumedFromPause = {
                synchronized(stateLock) { encoder?.requestKeyFrame() }
            },
            onPeerTimeout = {
                serviceScope.launch(Dispatchers.Default) {
                    teardownEverything(
                        notifyController = true,
                        stopReason = StreamReasonCode.TIMEOUT,
                        allowStayArmed = true
                    )
                }
            },
            isControlLinkAlive = { app.linkEngine.state.value is LinkState.Connected }
        )
        channel.start()

        val (realW, realH, dpi, rot) = readHostDisplayMetrics()
        val hwEnc = CodecCapabilitiesProbe.findHardwareEncoder()
        val swEnc = CodecCapabilitiesProbe.findSoftwareEncoder()
        val plannedSteps = CodecLadderPlanner.planAllSteps(realW, realH, profile, hwEnc, swEnc)

        if (plannedSteps.isEmpty()) {
            channel.close()
            EventLog.log("VideoEnc", "No encoders available in ladder")
            app.streamCoordinator.onHostCaptureError(
                requestId,
                StreamReasonCode.NO_HW_ENCODER,
                "No hardware or software H.264 encoder available"
            )
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.NO_HW_ENCODER, allowStayArmed = false)
            return
        }

        val gen = configGeneration.incrementAndGet()
        val configSent = AtomicBoolean(false)
        var startedEncoder: H264VideoEncoder? = null
        var selectedConfig: EncoderConfig? = null

        for (cfg in plannedSteps) {
            EventLog.log("VideoEnc", "Attempting Step ${cfg.step.stepNumber}: ${cfg.step.description} (${cfg.width}x${cfg.height} @ ${cfg.fps}fps ${cfg.bitrateKbps}k)")
            val candidate = H264VideoEncoder(
                codecSelection = cfg.codecSelection,
                width = cfg.width,
                height = cfg.height,
                fps = cfg.fps,
                initialBitrateKbps = cfg.bitrateKbps,
                bitrateMode = cfg.bitrateMode,
                profile = cfg.profile,
                level = cfg.level,
                useLowLatencyExtras = cfg.useLowLatencyExtras,
                stepNumber = cfg.step.stepNumber,
                onConfigReady = { spsPps, prof, lvl ->
                    if (configSent.compareAndSet(false, true)) {
                        configFallbackJob?.cancel()
                        val streamCfg = StreamConfigMessage(
                            streamId = streamId,
                            configGeneration = gen,
                            udpPort = channel.localPort,
                            encodedWidth = cfg.width,
                            encodedHeight = cfg.height,
                            hostRealWidth = realW,
                            hostRealHeight = realH,
                            rotation = rot,
                            fps = cfg.fps,
                            bitrateKbps = cfg.bitrateKbps,
                            profile = prof,
                            level = lvl,
                            spsPpsBlob = spsPps
                        )
                        EventLog.log("VideoEnc", "Step ${cfg.step.stepNumber} active: config ready")
                        app.streamCoordinator.onHostStreamConfigReady(streamCfg, profile, cfg.codecSelection.name)
                    }
                },
                onEncodedFrame = { data, offset, length, ptsUs, isKey, isConfigRepeat ->
                    channel.sendEncodedFrame(data, offset, length, ptsUs, isKey, isConfigRepeat)
                },
                onEncoderError = { msg ->
                    EventLog.log("VideoEnc", "Step ${cfg.step.stepNumber} error: $msg")
                    app.streamCoordinator.onHostCaptureError(requestId, StreamReasonCode.ENCODER_FAILED, msg)
                    serviceScope.launch(Dispatchers.Default) {
                        teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
                    }
                }
            )

            try {
                candidate.start(cfg.bitrateKbps)
                startedEncoder = candidate
                selectedConfig = cfg
                EventLog.log("VideoEnc", "Step ${cfg.step.stepNumber} started successfully")
                if (BuildConfig.AUTOMATION) {
                    android.util.Log.e(
                        "TwinSyncLadder",
                        "HOST_STEP step=${cfg.step.stepNumber} codec=${cfg.codecSelection.name} hw=${cfg.codecSelection.isHardware} size=${cfg.width}x${cfg.height}@${cfg.fps}kbps=${cfg.bitrateKbps}"
                    )
                }
                break
            } catch (e: Exception) {
                EventLog.log("VideoEnc", "Step ${cfg.step.stepNumber} start failed: ${e.message}, advancing ladder")
                candidate.release()
            }
        }

        if (startedEncoder == null || selectedConfig == null) {
            channel.close()
            EventLog.log("VideoEnc", "All 5 video encoder steps failed")
            app.streamCoordinator.onHostCaptureError(
                requestId,
                StreamReasonCode.ENCODER_FAILED,
                "All 5 video encoder steps failed to start"
            )
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
            return
        }

        val videoEncoder = startedEncoder
        val activeConfig = selectedConfig

        // Step 4: attach encoder inputSurface to VirtualDisplay
        try {
            synchronized(stateLock) {
                val proj = checkNotNull(mediaProjection) { "MediaProjection released" }
                if (reuseExistingVirtualDisplay && virtualDisplay != null) {
                    virtualDisplay!!.resize(activeConfig.width, activeConfig.height, dpi)
                    virtualDisplay!!.surface = videoEncoder.inputSurface
                } else {
                    virtualDisplay = proj.createVirtualDisplay(
                        VIRTUAL_DISPLAY_NAME,
                        activeConfig.width,
                        activeConfig.height,
                        dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        videoEncoder.inputSurface,
                        null,
                        mainHandler
                    )
                }
                activeStreamId = streamId
                activeProfile = profile
                activeEncoderCaps = activeConfig.codecSelection
                encoder = videoEncoder
                udpChannel = channel
                val maxRate = PresetSelector.maxBitrateForPreset(profile.preset, app.streamCoordinator.currentLocalCaps())
                val effectiveMaxRate = if (activeConfig.step == com.example.twinsync.stream.EncoderStep.STEP_5_SW_AVC) {
                    minOf(maxRate, activeConfig.bitrateKbps * 2)
                } else {
                    maxRate
                }
                aimdController = AimdBitrateController(
                    initialTargetBitrateKbps = activeConfig.bitrateKbps,
                    initialTargetFps = activeConfig.fps,
                    initialMaxBitrateKbps = effectiveMaxRate
                )
                lastRealWidth = realW
                lastRealHeight = realH
                lastRotation = rot
                lastEncodedWidth = activeConfig.width
                lastEncodedHeight = activeConfig.height
            }
        } catch (e: Exception) {
            videoEncoder.release()
            channel.close()
            EventLog.log("VideoEnc", "VirtualDisplay failed: ${e.message}")
            app.streamCoordinator.onHostCaptureError(
                requestId,
                StreamReasonCode.ENCODER_FAILED,
                "VirtualDisplay failed: ${e.message ?: "error"}"
            )
            teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
            return
        }

        isStreaming.set(true)
        acquireScreenDimWakeLock()
        registerDisplayListener()
        startControlLinkWatchdog()

        if (BuildConfig.AUTOMATION && debugToneSourceActive) {
            toneSource = ToneSource(sampleRate = 48000, channelCount = 2).apply {
                startSine(frequencyHz = 440f, withClicks = true, clickIntervalMs = 500L)
            }
        }

        // Start device audio capture pipeline (Prompt 5)
        try {
            val audioCiphers = app.linkEngine.deriveStreamAudioCiphers(streamId)
            if (audioCiphers != null) {
                val proj = checkNotNull(mediaProjection)
                val pipe = AudioCapturePipeline(
                    context = this,
                    mediaProjection = proj,
                    streamId = streamId,
                    audioCipher = audioCiphers.sendCipher,
                    linkEngine = app.linkEngine,
                    udpSendAction = { packet, len ->
                        channel.sendPriorityAudioDatagram(packet, 0, len)
                    }
                )
                audioPipeline = pipe
                if (app.prefs.isDeviceAudioEnabled()) {
                    pipe.start()
                } else {
                    pipe.setMuted(true)
                }
            }
        } catch (_: Exception) {
            // Audio capture failure should never block video stream
        }

        // Fallback: if encoder delays INFO_OUTPUT_FORMAT_CHANGED on static screen, still publish config
        configFallbackJob?.cancel()
        configFallbackJob = serviceScope.launch {
            delay(1_200L)
            if (isStreaming.get() && configSent.compareAndSet(false, true)) {
                val cfg = StreamConfigMessage(
                    streamId = streamId,
                    configGeneration = gen,
                    udpPort = channel.localPort,
                    encodedWidth = activeConfig.width,
                    encodedHeight = activeConfig.height,
                    hostRealWidth = realW,
                    hostRealHeight = realH,
                    rotation = rot,
                    fps = profile.fps,
                    bitrateKbps = profile.bitrateKbps,
                    profile = videoEncoder.configuredProfile,
                    level = videoEncoder.configuredLevel,
                    spsPpsBlob = ByteArray(0)
                )
                app.streamCoordinator.onHostStreamConfigReady(cfg, profile, activeConfig.codecSelection.name)
            }
        }
        }
    }

    fun requestKeyFrame() {
        synchronized(stateLock) {
            encoder?.requestKeyFrame()
        }
    }

    fun onControllerStats(lossPercent: Float, rttMs: Int = 0) {
        audioPipeline?.checkSilenceTick()
        val adapt = synchronized(stateLock) {
            aimdController?.onStats(lossPercent, rttMs)
        } ?: return
        if (adapt.changed) {
            if (com.example.twinsync.BuildConfig.AUTOMATION) {
                android.util.Log.e("StreamTelemetry", "AIMD_CHANGE targetKbps=${adapt.bitrateKbps} fpsCap=${adapt.fpsCap} rxLoss=$lossPercent rtt=$rttMs")
            }
            synchronized(stateLock) {
                encoder?.updateBitrateKbps(adapt.bitrateKbps)
                udpChannel?.updatePacingBitrateKbps(adapt.bitrateKbps)
            }
        }
    }

    fun reconfigureQuality(newProfile: ResolvedStreamProfile) {
        if (!isStreaming.get()) return
        serviceScope.launch(Dispatchers.Default) {
            reconfigureEncoder(newProfile, forceRecreate = false)
        }
    }

    fun stopCapture(disarmIfArmed: Boolean, reason: StreamReasonCode = StreamReasonCode.NONE) {
        teardownEverything(
            notifyController = false,
            stopReason = reason,
            allowStayArmed = !disarmIfArmed
        )
    }

    fun isCurrentlyArmedIdle(): Boolean = isArmedIdle.get() && mediaProjection != null && virtualDisplay != null

    fun setAudioMuted(muted: Boolean) {
        audioPipeline?.setMuted(muted)
    }

    fun getAudioPipeline(): AudioCapturePipeline? = audioPipeline

    /**
     * Simulates system stopping the MediaProjection (used by debug stress tests).
     */
    fun simulateSystemProjectionStop() {
        projectionCallback?.onStop()
    }

    private fun scheduleDebouncedResize() {
        mainHandler.removeCallbacks(resizeDebounceRunnable)
        mainHandler.postDelayed(resizeDebounceRunnable, RESIZE_DEBOUNCE_MS)
    }

    private fun handleHostDisplayResizeIfChanged() {
        if (!isStreaming.get()) return
        val (realW, realH, _, rot) = readHostDisplayMetrics()
        val changed = synchronized(stateLock) {
            realW != lastRealWidth || realH != lastRealHeight || rot != lastRotation
        }
        if (!changed) return
        val prof = synchronized(stateLock) { activeProfile } ?: return
        reconfigureEncoder(prof, forceRecreate = true)
    }

    private fun reconfigureEncoder(profile: ResolvedStreamProfile, forceRecreate: Boolean) {
        synchronized(pipelineLock) {
        if (!isStreaming.get()) return
        val (realW, realH, dpi, rot) = readHostDisplayMetrics()
        val encCaps = synchronized(stateLock) { activeEncoderCaps } ?: return
        val encDim = EncodedSize.compute(
            hostW = realW,
            hostH = realH,
            maxLongEdge = profile.maxLongEdge,
            widthAlign = encCaps.widthAlignment,
            heightAlign = encCaps.heightAlignment,
            maxCodecWidth = encCaps.maxWidth,
            maxCodecHeight = encCaps.maxHeight
        ) { w, h -> encCaps.isSizeSupported(w, h) }

        val sameDims = synchronized(stateLock) {
            !forceRecreate &&
                encDim.width == lastEncodedWidth &&
                encDim.height == lastEncodedHeight &&
                activeProfile?.fps == profile.fps
        }

        if (sameDims) {
            synchronized(stateLock) {
                activeProfile = profile
                val maxRate = PresetSelector.maxBitrateForPreset(profile.preset, app.streamCoordinator.currentLocalCaps())
                aimdController?.setTarget(profile.bitrateKbps, profile.fps, maxRate)
                encoder?.updateBitrateKbps(profile.bitrateKbps)
                udpChannel?.updatePacingBitrateKbps(profile.bitrateKbps)
            }
            app.streamCoordinator.onHostProfileUpdated(profile)
            return
        }

        val channel = synchronized(stateLock) { udpChannel } ?: return
        val streamId = synchronized(stateLock) { activeStreamId }
        val gen = configGeneration.incrementAndGet()
        val configSent = AtomicBoolean(false)

        // Stop old encoder first and detach surface
        val oldEncoder = synchronized(stateLock) {
            try {
                virtualDisplay?.surface = null
            } catch (_: Exception) {
            }
            encoder.also { encoder = null }
        }
        oldEncoder?.release()

        val newEncoder = H264VideoEncoder(
            codecSelection = encCaps,
            width = encDim.width,
            height = encDim.height,
            fps = profile.fps,
            initialBitrateKbps = profile.bitrateKbps,
            bitrateMode = android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            onConfigReady = { spsPps, prof, lvl ->
                if (configSent.compareAndSet(false, true)) {
                    val cfg = StreamConfigMessage(
                        streamId = streamId,
                        configGeneration = gen,
                        udpPort = channel.localPort,
                        encodedWidth = encDim.width,
                        encodedHeight = encDim.height,
                        hostRealWidth = realW,
                        hostRealHeight = realH,
                        rotation = rot,
                        fps = profile.fps,
                        bitrateKbps = profile.bitrateKbps,
                        profile = prof,
                        level = lvl,
                        spsPpsBlob = spsPps
                    )
                    app.streamCoordinator.onHostStreamConfigReady(cfg, profile, encCaps.name)
                }
            },
            onEncodedFrame = { data, offset, length, ptsUs, isKey, isConfigRepeat ->
                channel.sendEncodedFrame(data, offset, length, ptsUs, isKey, isConfigRepeat)
            },
            onEncoderError = { msg ->
                app.streamCoordinator.onHostCaptureError(0L, StreamReasonCode.ENCODER_FAILED, msg)
                serviceScope.launch(Dispatchers.Default) {
                    teardownEverything(notifyController = false, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
                }
            }
        )

        try {
            newEncoder.start(profile.bitrateKbps)
            synchronized(stateLock) {
                virtualDisplay?.resize(encDim.width, encDim.height, dpi)
                virtualDisplay?.surface = newEncoder.inputSurface
                encoder = newEncoder
                activeProfile = profile
                val maxRate = PresetSelector.maxBitrateForPreset(profile.preset, app.streamCoordinator.currentLocalCaps())
                val effectiveMaxRate = if (!encCaps.isHardware || encCaps.name.contains("c2.android", ignoreCase = true)) {
                    minOf(maxRate, 2000)
                } else {
                    maxRate
                }
                aimdController?.setTarget(profile.bitrateKbps, profile.fps, effectiveMaxRate)
                channel.updatePacingBitrateKbps(profile.bitrateKbps)
                lastRealWidth = realW
                lastRealHeight = realH
                lastRotation = rot
                lastEncodedWidth = encDim.width
                lastEncodedHeight = encDim.height
            }
            newEncoder.requestKeyFrame()
        } catch (e: Exception) {
            newEncoder.release()
            teardownEverything(notifyController = true, stopReason = StreamReasonCode.ENCODER_FAILED, allowStayArmed = false)
        }
        }
    }

    private fun startControlLinkWatchdog() {
        linkWatchJob?.cancel()
        disconnectTimerJob?.cancel()
        linkWatchJob = serviceScope.launch {
            app.linkEngine.state.collect { st ->
                if (!isStreaming.get()) return@collect
                if (st is LinkState.Connected) {
                    disconnectTimerJob?.cancel()
                    disconnectTimerJob = null
                } else {
                    if (disconnectTimerJob == null) {
                        disconnectTimerJob = serviceScope.launch {
                            delay(CONTROL_LINK_DROP_STOP_MS)
                            if (isStreaming.get() && app.linkEngine.state.value !is LinkState.Connected) {
                                teardownEverything(
                                    notifyController = false,
                                    stopReason = StreamReasonCode.TIMEOUT,
                                    allowStayArmed = true
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Mandatory idempotent teardown order:
     * stop sending (UDP) -> encoder.stop()/release() -> VirtualDisplay.release()
     * -> MediaProjection.unregisterCallback + stop() (unless armed)
     * -> release wake lock -> unregister listeners -> stopForeground(true) + stopSelf().
     */
    private fun teardownEverything(
        notifyController: Boolean,
        stopReason: StreamReasonCode,
        allowStayArmed: Boolean
    ) {
        synchronized(pipelineLock) {
        val stayArmed = allowStayArmed &&
            app.streamCoordinator.isKeepArmedEnabled() &&
            mediaProjection != null &&
            virtualDisplay != null &&
            !isScreenOffOrLocked()

        val wasStreaming = isStreaming.getAndSet(false)
        mainHandler.removeCallbacks(resizeDebounceRunnable)
        mainHandler.removeCallbacks(autoDisarmRunnable)
        configFallbackJob?.cancel()
        configFallbackJob = null
        linkWatchJob?.cancel()
        linkWatchJob = null
        disconnectTimerJob?.cancel()
        disconnectTimerJob = null
        unregisterDisplayListener()

        var channelToClose: UdpMediaChannel?
        var encoderToRelease: H264VideoEncoder?
        var audioToStop: AudioCapturePipeline? = null
        var vdToRelease: VirtualDisplay? = null
        var projToStop: MediaProjection? = null
        var cbToUnregister: MediaProjection.Callback? = null

        synchronized(stateLock) {
            channelToClose = udpChannel
            udpChannel = null
            encoderToRelease = encoder
            encoder = null
            aimdController = null
            activeStreamId = 0
            audioToStop = audioPipeline
            audioPipeline = null

            if (stayArmed) {
                try {
                    virtualDisplay?.surface = null
                } catch (_: Exception) {
                }
            } else {
                vdToRelease = virtualDisplay
                virtualDisplay = null
                projToStop = mediaProjection
                mediaProjection = null
                cbToUnregister = projectionCallback
                projectionCallback = null
            }
        }

        // 1. Stop UDP sending & close socket
        try {
            channelToClose?.close()
        } catch (_: Exception) {
        }

        // 2. Stop & release encoder and audio pipeline
        try {
            audioToStop?.stop()
        } catch (_: Exception) {
        }
        if (BuildConfig.AUTOMATION) {
            try {
                toneSource?.stop()
                toneSource = null
            } catch (_: Exception) {
            }
        }
        try {
            RemoteInputService.getInstance()?.handleStuckFingerSafety("stream stopped")
        } catch (_: Exception) {
        }
        try {
            encoderToRelease?.release()
        } catch (_: Exception) {
        }

        // 3 & 4. Release VirtualDisplay and MediaProjection unless armed
        if (!stayArmed) {
            try {
                vdToRelease?.release()
            } catch (_: Exception) {
            }
            if (projToStop != null) {
                if (cbToUnregister != null) {
                    try {
                        projToStop!!.unregisterCallback(cbToUnregister!!)
                    } catch (_: Exception) {
                    }
                }
                try {
                    projToStop!!.stop()
                } catch (_: Exception) {
                }
            }
        }

        // 5. Release screen-dim wake lock (NEVER held while idle or armed)
        releaseScreenDimWakeLock()

        if (notifyController && wasStreaming) {
            val stateCode = if (stopReason == StreamReasonCode.NONE ||
                stopReason == StreamReasonCode.SCREEN_LOCKED_OR_OFF ||
                stopReason == StreamReasonCode.PROJECTION_STOPPED_BY_SYSTEM
            ) {
                StreamStateCode.STOPPED
            } else {
                StreamStateCode.ERROR
            }
            app.streamCoordinator.sendStreamState(stateCode, stopReason)
        }

        if (stayArmed) {
            isArmedIdle.set(true)
            updateNotification(buildSharingNotification(activeControllerName, armedOnly = true))
            mainHandler.postDelayed(autoDisarmRunnable, ARMED_IDLE_TIMEOUT_MS)
            app.streamCoordinator.onHostStopped(armed = true, reason = stopReason)
        } else {
            isArmedIdle.set(false)
            unregisterScreenOffReceiver()
            app.streamCoordinator.onHostStopped(armed = false, reason = stopReason)
            if (isForeground.getAndSet(false)) {
                try {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
            }
            stopSelf()
        }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireScreenDimWakeLock() {
        synchronized(stateLock) {
            if (screenDimWakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                "TwinSync:ScreenShareDim"
            )
            wl.setReferenceCounted(false)
            try {
                wl.acquire(WAKELOCK_MAX_HOLD_MS)
                screenDimWakeLock = wl
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseScreenDimWakeLock() {
        synchronized(stateLock) {
            val wl = screenDimWakeLock
            screenDimWakeLock = null
            if (wl != null && wl.isHeld) {
                try {
                    wl.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun isScreenOffOrLocked(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return true
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) return true
        return false
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        try {
            dm.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        try {
            dm.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        displayListenerRegistered = false
    }

    private fun registerScreenOffReceiver() {
        if (screenOffReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
            screenOffReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterScreenOffReceiver() {
        if (!screenOffReceiverRegistered) return
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Exception) {
        }
        screenOffReceiverRegistered = false
    }

    private fun readHostDisplayMetrics(): QuadMetrics {
        val dm = resources.displayMetrics
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val (w, h, rot) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            val r = try {
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.rotation ?: Surface.ROTATION_0
            } catch (_: Exception) {
                Surface.ROTATION_0
            }
            Triple(bounds.width(), bounds.height(), r)
        } else {
            Triple(dm.widthPixels, dm.heightPixels, Surface.ROTATION_0)
        }
        return QuadMetrics(w.coerceAtLeast(320), h.coerceAtLeast(320), dm.densityDpi.coerceAtLeast(120), rot)
    }

    private data class QuadMetrics(val w: Int, val h: Int, val dpi: Int, val rot: Int)

    private fun nextNonZeroStreamId(): Int = positiveStreamIdFromRaw(secureRandom.nextInt())

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Screen Sharing",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active local screen sharing indicator"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateNotification(notification: Notification) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            nm.notify(NOTIF_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun buildSharingNotification(controllerName: String, armedOnly: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ACTION_STOP_FROM_NOTIFICATION
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val text = if (armedOnly) {
            "Screen share armed · Capture indicator active"
        } else {
            "Sharing screen to $controllerName"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_twinsync_status)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPi)
            .addAction(0, if (armedOnly) "Disarm" else "Stop", stopPi)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (isStreaming.get() || isArmedIdle.get()) {
            teardownEverything(
                notifyController = isStreaming.get(),
                stopReason = StreamReasonCode.NONE,
                allowStayArmed = false
            )
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        teardownEverything(
            notifyController = isStreaming.get(),
            stopReason = StreamReasonCode.NONE,
            allowStayArmed = false
        )
        serviceScope.cancel()
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "screen_share"
        const val NOTIF_ID = 1002
        const val VIRTUAL_DISPLAY_NAME = "TwinSync-Mirror"

        private const val ACTION_START_WITH_CONSENT = "com.example.twinsync.action.START_SCREEN_SHARE"
        private const val ACTION_STOP_FROM_NOTIFICATION = "com.example.twinsync.action.STOP_SCREEN_SHARE"
        private const val EXTRA_REQUEST_ID = "extra_request_id"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_CONSENT_DATA = "extra_consent_data"

        private const val RESIZE_DEBOUNCE_MS = 300L
        private const val CONTROL_LINK_DROP_STOP_MS = 5_000L
        private const val ARMED_IDLE_TIMEOUT_MS = 30L * 60L * 1_000L // 30 minutes
        private const val WAKELOCK_MAX_HOLD_MS = 2L * 60L * 60L * 1_000L // 2 hours safety cap

        @Volatile
        var debugToneSourceActive: Boolean = false

        @Volatile
        var activeInstance: ScreenShareService? = null
            private set

        /** Masks sign bit so generated stream IDs are always strictly positive (1..Int.MAX_VALUE). */
        internal fun positiveStreamIdFromRaw(raw: Int): Int {
            val masked = raw and 0x7FFF_FFFF
            return if (masked == 0) 1 else masked
        }

        fun startWithConsent(
            context: Context,
            requestId: Long,
            resultCode: Int,
            consentData: Intent
        ) {
            val intent = Intent(context, ScreenShareService::class.java).apply {
                action = ACTION_START_WITH_CONSENT
                putExtra(EXTRA_REQUEST_ID, requestId)
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_CONSENT_DATA, consentData)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
            }
        }

        fun stopActive(context: Context, disarmIfArmed: Boolean = true) {
            val inst = activeInstance
            if (inst != null) {
                inst.stopCapture(disarmIfArmed = disarmIfArmed)
            } else {
                try {
                    context.stopService(Intent(context, ScreenShareService::class.java))
                } catch (_: Exception) {
                }
            }
        }
    }
}
