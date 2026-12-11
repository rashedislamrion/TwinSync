package com.example.twinsync.stream

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import androidx.core.app.NotificationCompat
import com.example.twinsync.BuildConfig
import com.example.twinsync.R
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.audio.AudioCommand
import com.example.twinsync.audio.AudioConfigMessage
import com.example.twinsync.audio.AudioControlMessage
import com.example.twinsync.audio.AudioMessageTypes
import com.example.twinsync.audio.AudioPlayer
import com.example.twinsync.audio.AudioState
import com.example.twinsync.audio.AudioStateMessage
import com.example.twinsync.audio.AudioStatsMessage
import com.example.twinsync.input.InputCapsMessage
import com.example.twinsync.input.InputMessageTypes
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import com.example.twinsync.net.IncomingMessage
import com.example.twinsync.net.ProtocolTypes
import com.example.twinsync.service.RemoteInputService
import com.example.twinsync.service.ScreenShareService
import com.example.twinsync.ui.ConsentActivity
import com.example.twinsync.util.PermissionChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed interface StreamUiPhase {
    data object Standby : StreamUiPhase
    data class Requesting(val message: String = "Waiting for host approval...") : StreamUiPhase
    data class Live(val config: StreamConfigMessage, val reconnecting: Boolean = false) : StreamUiPhase
    data class HostWaitingConsent(val controllerName: String) : StreamUiPhase
    data class HostSharing(val controllerName: String, val profile: ResolvedStreamProfile) : StreamUiPhase
    data class HostArmed(val message: String = "Armed · Capture indicator active") : StreamUiPhase
    data class Error(val reason: StreamReasonCode, val message: String) : StreamUiPhase
}

data class StreamTelemetrySnapshot(
    val preset: StreamPreset = StreamPreset.ECO,
    val sharpAllowed: Boolean = true,
    val encodedWidth: Int = 0,
    val encodedHeight: Int = 0,
    val hostRealWidth: Int = 0,
    val hostRealHeight: Int = 0,
    val targetFps: Int = 25,
    val measuredFps: Int = 0,
    val receivedKbps: Int = 0,
    val lossPercent: Float = 0f,
    val decoderQueueMs: Int = 0,
    val rttMs: Int = 0,
    val encoderName: String = "",
    val decoderName: String = "",
    val reconnecting: Boolean = false,
    val weakSignal: Boolean = false,
    val audioPacketsPerSec: Int = 0,
    val audioCodecLabel: String = ""
)

data class PendingHostStreamRequest(
    val requestId: Long,
    val profile: ResolvedStreamProfile,
    val controllerName: String
)

/**
 * Activity-independent coordinator for on-demand screen mirroring across Host and Controller roles.
 *
 * When idle (Standby), allocates ZERO encoders, decoders, UDP sockets, VirtualDisplays, or worker threads.
 */
class StreamCoordinator(
    private val context: Context,
    private val linkEngine: LinkEngine,
    private val networkBinder: com.example.twinsync.net.NetworkBinder
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requestSeq = AtomicLong(1L)

    @Volatile
    var isAppForeground: Boolean = false

    private val _phase = MutableStateFlow<StreamUiPhase>(StreamUiPhase.Standby)
    val phase: StateFlow<StreamUiPhase> = _phase.asStateFlow()

    private val _telemetry = MutableStateFlow(StreamTelemetrySnapshot())
    val telemetry: StateFlow<StreamTelemetrySnapshot> = _telemetry.asStateFlow()

    private val _inputCaps = MutableStateFlow(
        InputCapsMessage(
            accessibilityConnected = false,
            remoteControlAllowed = true,
            canPerformGestures = false,
            maxPointers = 2,
            textInputSupported = true
        )
    )
    val inputCaps: StateFlow<InputCapsMessage> = _inputCaps.asStateFlow()

    private val _audioState = MutableStateFlow(AudioState.ACTIVE)
    val audioState: StateFlow<AudioState> = _audioState.asStateFlow()

    private val _audioStats = MutableStateFlow(AudioStatsMessage(0, 0, 0))
    val audioStats: StateFlow<AudioStatsMessage> = _audioStats.asStateFlow()

    private val _keepArmed = MutableStateFlow(false)
    val keepArmed: StateFlow<Boolean> = _keepArmed.asStateFlow()

    private val _selectedPreset = MutableStateFlow(StreamPreset.AUTO)
    val selectedPreset: StateFlow<StreamPreset> = _selectedPreset.asStateFlow()

    fun currentLocalCaps(): StreamCapsMessage = localCaps

    private val _openMirrorEvents = MutableSharedFlow<StreamConfigMessage>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val openMirrorEvents: SharedFlow<StreamConfigMessage> = _openMirrorEvents.asSharedFlow()

    @Volatile
    private var localCaps: StreamCapsMessage = CodecCapabilitiesProbe.probeLocalCaps(appContext)
    @Volatile
    private var peerCaps: StreamCapsMessage? = null
    @Volatile
    private var userPickedPreset: StreamPreset? = null
    @Volatile
    private var lastAutoKeyframeMs: Long = 0L

    private val pendingHostLock = Any()
    private var pendingHostRequest: PendingHostStreamRequest? = null
    private var hostConsentTimeoutJob: Job? = null

    private var controllerTimeoutJob: Job? = null
    private var controllerDisconnectJob: Job? = null
    @Volatile
    private var lastCtrlMediaActivityMs: Long = 0L
    private var controllerUdp: UdpMediaChannel? = null
    private var controllerDecoder: H264VideoDecoder? = null
    private var controllerAudioPlayer: AudioPlayer? = null
    private var pendingAudioConfig: AudioConfigMessage? = null
    private var controllerStreamId: Int = 0
    private var controllerConfig: StreamConfigMessage? = null
    private var attachedSurface: Surface? = null
    private val controllerLock = Any()
    private val closed = AtomicBoolean(false)

    private var unregisterDispatcher: (() -> Unit)? = null
    private var unregisterInputDispatcher: (() -> Unit)? = null
    private var linkObserverJob: Job? = null
    private var wasConnected = false

    init {
        refreshPresetDefaults()
        unregisterDispatcher = linkEngine.dispatcher.registerRange(ProtocolTypes.RANGE_STREAM_CONTROL) { msg ->
            handleIncomingControlMessage(msg)
        }
        unregisterInputDispatcher = linkEngine.dispatcher.registerRange(ProtocolTypes.RANGE_REMOTE_INPUT) { msg ->
            handleIncomingInputMessage(msg)
        }
        linkObserverJob = scope.launch {
            linkEngine.state.collect { state ->
                handleLinkStateChange(state)
            }
        }
        registerAccessibilityObserver()
    }

    private fun registerAccessibilityObserver() {
        try {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    val enabled = PermissionChecker.isExactAccessibilityServiceEnabled(appContext)
                    if (!enabled) {
                        RemoteInputService.markDisabledFromSettings()
                    }
                    if (linkEngine.isHostMode() && linkEngine.state.value is LinkState.Connected) {
                        publishHostInputCaps()
                    }
                }
            }
            appContext.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer
            )
            appContext.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false,
                observer
            )
        } catch (_: Exception) {
        }
    }

    fun publishHostInputCaps() {
        val enabled = PermissionChecker.isExactAccessibilityServiceEnabled(appContext) && RemoteInputService.isConnected
        val allowed = (appContext as? TwinSyncApp)?.prefs?.isRemoteControlAllowed() ?: true
        val caps = InputCapsMessage(
            accessibilityConnected = enabled,
            remoteControlAllowed = allowed,
            canPerformGestures = enabled,
            maxPointers = 2,
            textInputSupported = true
        )
        linkEngine.send(InputMessageTypes.INPUT_CAPS, caps.encode(), critical = true)
    }

    fun localCapabilities(): StreamCapsMessage = localCaps
    fun peerCapabilities(): StreamCapsMessage? = peerCaps
    fun isKeepArmedEnabled(): Boolean = _keepArmed.value

    fun setKeepArmed(enabled: Boolean) {
        _keepArmed.value = enabled
        if (!enabled) {
            val svc = ScreenShareService.activeInstance
            if (svc != null && svc.isCurrentlyArmedIdle()) {
                svc.stopCapture(disarmIfArmed = true)
            }
        }
    }

    fun isSharpAllowed(): Boolean {
        val (hostC, ctrlC) = roleOrderedCaps()
        return PresetSelector.isSharpAllowed(hostC, ctrlC)
    }

    fun resolvedCurrentProfile(): ResolvedStreamProfile {
        val (hostC, ctrlC) = roleOrderedCaps()
        return PresetSelector.resolve(userPickedPreset, hostC, ctrlC)
    }

    fun cyclePreset(): ResolvedStreamProfile {
        val (hostC, ctrlC) = roleOrderedCaps()
        val allowed = PresetSelector.allowedPresets(hostC, ctrlC)
        val current = _selectedPreset.value
        val nextIdx = (allowed.indexOf(current) + 1) % allowed.size
        val next = allowed[nextIdx]
        return selectPreset(next)
    }

    fun selectPreset(preset: StreamPreset): ResolvedStreamProfile {
        val (hostC, ctrlC) = roleOrderedCaps()
        val resolved = PresetSelector.resolve(preset, hostC, ctrlC)
        userPickedPreset = resolved.preset
        _selectedPreset.value = resolved.preset
        _telemetry.value = _telemetry.value.copy(
            preset = resolved.preset,
            sharpAllowed = resolved.sharpAllowed,
            targetFps = resolved.fps
        )
        // If actively streaming as controller, push live QUALITY_CHANGE to host
        if (linkEngine.isControllerMode() && _phase.value is StreamUiPhase.Live) {
            val msg = QualityChangeMessage(
                preset = resolved.preset,
                maxLongEdge = resolved.maxLongEdge,
                fps = resolved.fps,
                bitrateKbps = resolved.bitrateKbps
            )
            linkEngine.send(StreamMessageTypes.QUALITY_CHANGE, msg.encode(), critical = true)
        }
        return resolved
    }

    // ==================== CONTROLLER ACTIONS ====================

    fun requestStream(viewportWidth: Int, viewportHeight: Int) {
        if (!linkEngine.isControllerMode()) return
        val connected = linkEngine.state.value as? LinkState.Connected
        if (connected == null) {
            _phase.value = StreamUiPhase.Error(StreamReasonCode.TIMEOUT, "Not connected to Pocket Host")
            return
        }
        val current = _phase.value
        if (current is StreamUiPhase.Requesting || current is StreamUiPhase.Live) return

        val resolved = resolvedCurrentProfile()
        _selectedPreset.value = resolved.preset
        _phase.value = StreamUiPhase.Requesting("Waiting for host approval...")

        val req = StreamRequestMessage(
            preset = resolved.preset,
            maxLongEdge = resolved.maxLongEdge,
            fps = resolved.fps,
            bitrateKbps = resolved.bitrateKbps,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight
        )
        val sent = linkEngine.send(StreamMessageTypes.STREAM_REQUEST, req.encode(), critical = true)
        if (!sent) {
            _phase.value = StreamUiPhase.Error(StreamReasonCode.TIMEOUT, "Failed to send stream request")
            return
        }

        controllerTimeoutJob?.cancel()
        controllerTimeoutJob = scope.launch {
            delay(CONSENT_TIMEOUT_MS)
            if (_phase.value is StreamUiPhase.Requesting) {
                _phase.value = StreamUiPhase.Error(
                    StreamReasonCode.TIMEOUT,
                    "Host did not approve in 60s. Unlock host phone and tap Allow."
                )
            }
        }
    }

    fun attachMirrorSurface(surface: Surface) {
        synchronized(controllerLock) {
            attachedSurface = surface
            controllerDecoder?.attachSurface(surface)
        }
    }

    fun detachMirrorSurface() {
        synchronized(controllerLock) {
            attachedSurface = null
            controllerDecoder?.detachSurface()
        }
    }

    fun stopActiveStreamForRoleSwap() {
        val current = _phase.value
        if (current is StreamUiPhase.Live || current is StreamUiPhase.Requesting) {
            stopStreamFromController(sendStopControl = true)
        } else if (current is StreamUiPhase.HostSharing || current is StreamUiPhase.HostWaitingConsent || current is StreamUiPhase.HostArmed) {
            stopStreamFromHost(disarmIfArmed = true)
        }
        _telemetry.value = _telemetry.value.copy(reconnecting = false, weakSignal = false)
    }

    fun stopStreamFromController(sendStopControl: Boolean = true) {
        controllerTimeoutJob?.cancel()
        controllerTimeoutJob = null
        controllerDisconnectJob?.cancel()
        controllerDisconnectJob = null

        val streamIdToStop = synchronized(controllerLock) { controllerStreamId }
        if (sendStopControl && linkEngine.state.value is LinkState.Connected) {
            linkEngine.send(
                StreamMessageTypes.STREAM_STOP,
                StreamStopMessage(streamIdToStop, StreamReasonCode.NONE).encode(),
                critical = true
            )
        }
        teardownControllerPipeline()
        _phase.value = StreamUiPhase.Standby
    }

    fun stopStreamFromHost(disarmIfArmed: Boolean = true) {
        cancelHostConsentTimeout()
        cancelConsentNotification()
        synchronized(pendingHostLock) {
            pendingHostRequest = null
        }
        val svc = ScreenShareService.activeInstance
        if (svc != null) {
            svc.stopCapture(disarmIfArmed = disarmIfArmed)
        } else {
            ScreenShareService.stopActive(appContext, disarmIfArmed = disarmIfArmed)
            _phase.value = StreamUiPhase.Standby
        }
    }

    fun clearErrorToStandby() {
        if (_phase.value is StreamUiPhase.Error) {
            _phase.value = StreamUiPhase.Standby
        }
    }

    // ==================== HOST CALLBACKS (FROM ConsentActivity / ScreenShareService) ====================

    fun consumePendingHostRequest(requestId: Long): PendingHostStreamRequest? {
        cancelHostConsentTimeout()
        synchronized(pendingHostLock) {
            val p = pendingHostRequest
            if (p != null && p.requestId == requestId) {
                pendingHostRequest = null
                return p
            }
            return null
        }
    }

    fun onHostConsentDenied(requestId: Long) {
        cancelConsentNotification()
        val matched = consumePendingHostRequest(requestId) != null
        if (matched) {
            sendStreamState(StreamStateCode.DENIED, StreamReasonCode.CONSENT_DENIED)
            _phase.value = StreamUiPhase.Standby
        }
    }

    fun onHostConsentError(requestId: Long, message: String) {
        cancelConsentNotification()
        consumePendingHostRequest(requestId)
        sendStreamState(StreamStateCode.ERROR, StreamReasonCode.ENCODER_FAILED)
        _phase.value = StreamUiPhase.Error(StreamReasonCode.ENCODER_FAILED, message)
    }

    fun onHostCaptureError(requestId: Long, reason: StreamReasonCode, message: String) {
        cancelHostConsentTimeout()
        cancelConsentNotification()
        synchronized(pendingHostLock) {
            if (pendingHostRequest?.requestId == requestId) pendingHostRequest = null
        }
        sendStreamState(StreamStateCode.ERROR, reason)
        _phase.value = StreamUiPhase.Error(reason, message)
    }

    fun onHostStreamConfigReady(
        config: StreamConfigMessage,
        profile: ResolvedStreamProfile,
        encoderName: String
    ) {
        val peerName = (linkEngine.state.value as? LinkState.Connected)?.peer?.displayName ?: "Controller"
        linkEngine.send(StreamMessageTypes.STREAM_CONFIG, config.encode(), critical = true)
        sendStreamState(StreamStateCode.STARTED, StreamReasonCode.NONE)
        _phase.value = StreamUiPhase.HostSharing(peerName, profile)
        RemoteInputService.getInstance()?.broadcastInputCaps()
        _telemetry.value = _telemetry.value.copy(
            preset = profile.preset,
            encodedWidth = config.encodedWidth,
            encodedHeight = config.encodedHeight,
            hostRealWidth = config.hostRealWidth,
            hostRealHeight = config.hostRealHeight,
            targetFps = config.fps,
            encoderName = encoderName
        )
    }

    fun onHostProfileUpdated(profile: ResolvedStreamProfile) {
        val current = _phase.value
        if (current is StreamUiPhase.HostSharing) {
            _phase.value = current.copy(profile = profile)
        }
        _telemetry.value = _telemetry.value.copy(
            preset = profile.preset,
            targetFps = profile.fps
        )
    }

    fun onHostStopped(armed: Boolean, reason: StreamReasonCode) {
        cancelHostConsentTimeout()
        cancelConsentNotification()
        synchronized(pendingHostLock) { pendingHostRequest = null }
        _phase.value = if (armed) {
            StreamUiPhase.HostArmed()
        } else {
            StreamUiPhase.Standby
        }
    }

    fun sendStreamState(state: StreamStateCode, reason: StreamReasonCode) {
        if (linkEngine.state.value is LinkState.Connected) {
            linkEngine.send(
                StreamMessageTypes.STREAM_STATE,
                StreamStateMessage(state, reason).encode(),
                critical = true
            )
        }
    }

    // ==================== CONTROL MESSAGE DISPATCH ====================

    private fun handleLinkStateChange(state: LinkState) {
        when (state) {
            is LinkState.Connected -> {
                controllerDisconnectJob?.cancel()
                controllerDisconnectJob = null
                _telemetry.value = _telemetry.value.copy(rttMs = state.rttMs, reconnecting = false)
                if (!wasConnected) {
                    wasConnected = true
                    localCaps = CodecCapabilitiesProbe.probeLocalCaps(appContext)
                    linkEngine.send(StreamMessageTypes.STREAM_CAPS, localCaps.encode(), critical = true)
                    if (linkEngine.isHostMode()) {
                        publishHostInputCaps()
                    }
                    refreshPresetDefaults()
                }
            }

            else -> {
                if (wasConnected) {
                    wasConnected = false
                    peerCaps = null
                }
                val currentPhase = _phase.value
                if (currentPhase is StreamUiPhase.Live) {
                    _phase.value = currentPhase.copy(reconnecting = true)
                    _telemetry.value = _telemetry.value.copy(reconnecting = true)
                    if (controllerDisconnectJob == null) {
                        controllerDisconnectJob = scope.launch {
                            delay(CONTROLLER_DISCONNECT_TEARDOWN_MS)
                            if (linkEngine.state.value !is LinkState.Connected && _phase.value is StreamUiPhase.Live) {
                                teardownControllerPipeline()
                                _phase.value = StreamUiPhase.Error(
                                    StreamReasonCode.TIMEOUT,
                                    "Wi-Fi link lost. Start share again after reconnect."
                                )
                            }
                        }
                    }
                } else if (currentPhase is StreamUiPhase.Requesting) {
                    controllerTimeoutJob?.cancel()
                    _phase.value = StreamUiPhase.Error(StreamReasonCode.TIMEOUT, "Link disconnected")
                }
            }
        }
    }

    private fun handleIncomingControlMessage(msg: IncomingMessage) {
        try {
            when (msg.type) {
                StreamMessageTypes.STREAM_CAPS -> {
                    peerCaps = StreamCapsMessage.decode(msg.payload)
                    refreshPresetDefaults()
                }

                StreamMessageTypes.STREAM_REQUEST -> {
                    handleHostIncomingStreamRequest(StreamRequestMessage.decode(msg.payload))
                }

                StreamMessageTypes.STREAM_STATE -> {
                    handleControllerIncomingStreamState(StreamStateMessage.decode(msg.payload))
                }

                StreamMessageTypes.STREAM_CONFIG -> {
                    handleControllerIncomingStreamConfig(StreamConfigMessage.decode(msg.payload))
                }

                StreamMessageTypes.KEYFRAME_REQUEST -> {
                    if (linkEngine.isHostMode()) {
                        ScreenShareService.activeInstance?.requestKeyFrame()
                    }
                }

                StreamMessageTypes.STREAM_STATS -> {
                    if (linkEngine.isHostMode()) {
                        val stats = StreamStatsMessage.decode(msg.payload)
                        ScreenShareService.activeInstance?.onControllerStats(stats.lossPercent, stats.rttMs)
                    }
                }

                StreamMessageTypes.QUALITY_CHANGE -> {
                    if (linkEngine.isHostMode()) {
                        val qc = QualityChangeMessage.decode(msg.payload)
                        val resolved = PresetSelector.resolve(qc.preset, localCaps, peerCaps)
                        ScreenShareService.activeInstance?.reconfigureQuality(resolved)
                    }
                }

                StreamMessageTypes.STREAM_STOP -> {
                    val stop = StreamStopMessage.decode(msg.payload)
                    if (linkEngine.isHostMode()) {
                        stopStreamFromHost(disarmIfArmed = false)
                    } else if (linkEngine.isControllerMode()) {
                        controllerTimeoutJob?.cancel()
                        teardownControllerPipeline()
                        _phase.value = StreamUiPhase.Standby
                    }
                }

                AudioMessageTypes.AUDIO_CONFIG -> {
                    val cfg = AudioConfigMessage.decode(msg.payload)
                    pendingAudioConfig = cfg
                    controllerAudioPlayer?.configure(cfg)
                    controllerAudioPlayer?.start()
                }

                AudioMessageTypes.AUDIO_CONTROL -> {
                    val ctrl = AudioControlMessage.decode(msg.payload)
                    if (linkEngine.isHostMode()) {
                        val muted = ctrl.command == AudioCommand.DISABLE
                        ScreenShareService.activeInstance?.setAudioMuted(muted)
                    }
                }

                AudioMessageTypes.AUDIO_STATE -> {
                    val stateMsg = AudioStateMessage.decode(msg.payload)
                    _audioState.value = stateMsg.state
                }

                AudioMessageTypes.AUDIO_STATS -> {
                    val statsMsg = AudioStatsMessage.decode(msg.payload)
                    _audioStats.value = statsMsg
                }
            }
        } catch (_: Exception) {
            // Malformed stream control frame ignored safely
        }
    }

    private fun handleIncomingInputMessage(msg: IncomingMessage) {
        val hostMode = linkEngine.isHostMode()
        if (hostMode) {
            val svc = RemoteInputService.getInstance()
            if (BuildConfig.AUTOMATION) {
                android.util.Log.e("StreamCoordinator", "RX input type=0x${Integer.toHexString(msg.type.toInt() and 0xFF)} hostMode=$hostMode svcNull=${svc == null}")
            }
            svc?.handleInboundMessage(msg.type, msg.payload)
        } else if (linkEngine.isControllerMode()) {
            when (msg.type) {
                InputMessageTypes.INPUT_CAPS -> {
                    _inputCaps.value = InputCapsMessage.decode(msg.payload)
                }
                InputMessageTypes.INPUT_ACK -> {
                    // Ack received from host
                }
            }
        }
    }

    private fun handleHostIncomingStreamRequest(req: StreamRequestMessage) {
        // Security: strictly ignore STREAM_REQUEST when not in Host role or not connected
        if (!linkEngine.isHostMode()) return
        val connected = linkEngine.state.value as? LinkState.Connected ?: return

        val alreadyBusy = synchronized(pendingHostLock) {
            pendingHostRequest != null || _phase.value is StreamUiPhase.HostSharing
        }
        if (alreadyBusy) {
            sendStreamState(StreamStateCode.ERROR, StreamReasonCode.BUSY)
            return
        }

        // Verify encoder availability before prompting user
        if (CodecCapabilitiesProbe.findEncoder() == null) {
            sendStreamState(StreamStateCode.ERROR, StreamReasonCode.NO_HW_ENCODER)
            _phase.value = StreamUiPhase.Error(
                StreamReasonCode.NO_HW_ENCODER,
                "No hardware H.264 encoder available on this phone"
            )
            return
        }

        val resolved = PresetSelector.resolve(req.preset, localCaps, peerCaps)
        val reqId = requestSeq.getAndIncrement()

        // Fast path: if Host is already explicitly armed, start immediately without re-prompting
        val svc = ScreenShareService.activeInstance
        if (svc != null && svc.isCurrentlyArmedIdle()) {
            if (svc.startFromArmed(reqId, resolved)) {
                return
            }
        }

        synchronized(pendingHostLock) {
            pendingHostRequest = PendingHostStreamRequest(
                requestId = reqId,
                profile = resolved,
                controllerName = connected.peer.displayName
            )
        }
        _phase.value = StreamUiPhase.HostWaitingConsent(connected.peer.displayName)
        sendStreamState(StreamStateCode.WAITING_CONSENT, StreamReasonCode.NONE)

        hostConsentTimeoutJob?.cancel()
        hostConsentTimeoutJob = scope.launch {
            delay(CONSENT_TIMEOUT_MS)
            val expired = consumePendingHostRequest(reqId) != null
            if (expired) {
                cancelConsentNotification()
                sendStreamState(StreamStateCode.ERROR, StreamReasonCode.TIMEOUT)
                _phase.value = StreamUiPhase.Standby
            }
        }

        val consentIntent = ConsentActivity.createIntent(appContext, reqId)
        if (isAppForeground) {
            try {
                appContext.startActivity(consentIntent)
            } catch (_: Exception) {
                postConsentNotification(reqId, connected.peer.displayName)
            }
        } else {
            // Android 10+ blocks background activity launches -> rely on high-importance notification tap
            postConsentNotification(reqId, connected.peer.displayName)
        }
    }

    private fun handleControllerIncomingStreamState(msg: StreamStateMessage) {
        if (!linkEngine.isControllerMode()) return
        when (msg.state) {
            StreamStateCode.WAITING_CONSENT -> {
                _phase.value = StreamUiPhase.Requesting("Waiting for host approval...")
            }

            StreamStateCode.ACCEPTED -> {
                _phase.value = StreamUiPhase.Requesting("Starting video encoder...")
            }

            StreamStateCode.DENIED -> {
                controllerTimeoutJob?.cancel()
                teardownControllerPipeline()
                _phase.value = StreamUiPhase.Error(
                    msg.reason,
                    "Host declined screen share. Unlock host phone and tap Allow."
                )
            }

            StreamStateCode.STARTED -> {
                controllerTimeoutJob?.cancel()
            }

            StreamStateCode.STOPPED -> {
                controllerTimeoutJob?.cancel()
                teardownControllerPipeline()
                _phase.value = when (msg.reason) {
                    StreamReasonCode.SCREEN_LOCKED_OR_OFF -> StreamUiPhase.Error(
                        msg.reason,
                        "Screen share stopped: host screen turned off or locked."
                    )
                    StreamReasonCode.PROJECTION_STOPPED_BY_SYSTEM -> StreamUiPhase.Error(
                        msg.reason,
                        "Screen share stopped by host system."
                    )
                    else -> StreamUiPhase.Standby
                }
            }

            StreamStateCode.ERROR -> {
                controllerTimeoutJob?.cancel()
                teardownControllerPipeline()
                _phase.value = StreamUiPhase.Error(msg.reason, readableErrorMessage(msg.reason))
            }
        }
    }

    private fun handleControllerIncomingStreamConfig(config: StreamConfigMessage) {
        if (!linkEngine.isControllerMode()) return
        val connected = linkEngine.state.value as? LinkState.Connected ?: return
        controllerTimeoutJob?.cancel()

        val hwDec = CodecCapabilitiesProbe.findHardwareDecoder()
        val swDec = CodecCapabilitiesProbe.findSoftwareDecoder()
        val decCaps = hwDec ?: swDec
        if (decCaps == null) {
            stopStreamFromController(sendStopControl = true)
            com.example.twinsync.diag.EventLog.log("VideoDec", "No H.264 decoder available")
            _phase.value = StreamUiPhase.Error(
                StreamReasonCode.ENCODER_FAILED,
                "No hardware or software H.264 decoder available"
            )
            return
        }
        com.example.twinsync.diag.EventLog.log("VideoDec", "Selected decoder ${decCaps.name} (hw=${decCaps.isHardware})")
        if (BuildConfig.AUTOMATION) {
            android.util.Log.e(
                "TwinSyncLadder",
                "CTRL_DECODER codec=${decCaps.name} hw=${decCaps.isHardware} hostEnc=${peerCaps?.encoderName ?: "unknown"}"
            )
        }

        var openedNewStream = false
        synchronized(controllerLock) {
            if (controllerStreamId == config.streamId && controllerUdp != null && controllerDecoder != null) {
                // Mid-stream rotation or quality reconfiguration (same UDP session)
                controllerConfig = config
                controllerDecoder?.configure(config)
            } else {
                // Fresh stream session
                teardownControllerPipelineLocked()
                val ciphers = linkEngine.deriveStreamMediaCiphers(config.streamId)
                if (ciphers == null) {
                    _phase.value = StreamUiPhase.Error(StreamReasonCode.TIMEOUT, "Session keys unavailable")
                    return
                }
                val effectivePeerHost = if (BuildConfig.AUTOMATION) (debugUdpPeerHost ?: connected.peer.hostAddress) else connected.peer.hostAddress
                val effectivePeerPort = if (BuildConfig.AUTOMATION) (debugUdpPeerPort ?: config.udpPort) else config.udpPort
                val transport = try {
                    RealDatagramTransport(
                        networkBinder = networkBinder,
                        targetPeerHost = effectivePeerHost,
                        localBindPort = if (BuildConfig.AUTOMATION) (debugUdpLocalPort ?: 0) else 0
                    )
                } catch (e: Exception) {
                    ciphers.destroy()
                    _phase.value = StreamUiPhase.Error(StreamReasonCode.ENCODER_FAILED, "UDP socket failed")
                    return
                }

                val decoder = H264VideoDecoder(
                    codecSelection = decCaps,
                    onNeedKeyframe = { sendKeyframeRequest(config.streamId, KeyframeRequestMessage.REASON_SURFACE_REATTACH) },
                    onDecoderError = { errMsg ->
                        teardownControllerPipeline()
                        _phase.value = StreamUiPhase.Error(StreamReasonCode.ENCODER_FAILED, errMsg)
                    }
                )
                decoder.configure(config)
                attachedSurface?.takeIf { it.isValid }?.let { decoder.attachSurface(it) }

                val udp = UdpMediaChannel(
                    streamId = config.streamId,
                    isHost = false,
                    ciphers = ciphers,
                    transport = transport,
                    initialBitrateKbps = config.bitrateKbps,
                    peerHostIp = effectivePeerHost,
                    peerUdpPort = effectivePeerPort,
                    onFrameCompleted = { frame -> decoder.enqueueFrame(frame) },
                    onKeyframeNeeded = { sendKeyframeRequest(config.streamId, KeyframeRequestMessage.REASON_LOSS) },
                    onHandshakeTimeout = {
                        stopStreamFromController(sendStopControl = true)
                        _phase.value = StreamUiPhase.Error(
                            StreamReasonCode.TIMEOUT,
                            "UDP video timed out (5s). Check Wi-Fi / hotspot client isolation."
                        )
                    },
                    onStatsTick = { reasmStats, kbps ->
                        val (decoded, decDropped, queueMs) = decoder.consumeDecodedStats()
                        val nowTick = System.currentTimeMillis()
                        if (kbps > 0 || decoded > 0) {
                            lastCtrlMediaActivityMs = nowTick
                        }
                        val mediaStalled = (kbps == 0 && decoded == 0) && (nowTick - lastCtrlMediaActivityMs) >= 1_500L
                        val linkLost = linkEngine.state.value !is LinkState.Connected
                        if (mediaStalled && !linkLost && keyframeLimiterAllowsAuto()) {
                            sendKeyframeRequest(config.streamId, KeyframeRequestMessage.REASON_LOSS)
                        }
                        val rtt = (linkEngine.state.value as? LinkState.Connected)?.rttMs ?: 0
                        val totalDropped = reasmStats.framesDropped + decDropped
                        val totalEver = decoder.totalFramesDecoded()
                        val freezeMs = decoder.consumeFreezeMs()
                        if (BuildConfig.AUTOMATION) {
                            android.util.Log.e(
                                "StreamTelemetry",
                                "STATS_TICK: kbps=$kbps, fps=$decoded, lossPct=${reasmStats.lossPercent}, dropped=$totalDropped, queueMs=$queueMs, freezeMs=$freezeMs, rtt=$rtt, totalDecoded=$totalEver"
                            )
                        }
                        val statsMsg = StreamStatsMessage(
                            streamId = config.streamId,
                            receivedKbps = kbps,
                            lossPercent = reasmStats.lossPercent,
                            framesDecoded = decoded,
                            framesDropped = totalDropped,
                            decoderQueueMs = queueMs,
                            rttMs = rtt
                        )
                        linkEngine.send(StreamMessageTypes.STREAM_STATS, statsMsg.encode(), critical = false)
                        _telemetry.value = _telemetry.value.copy(
                            measuredFps = decoded,
                            receivedKbps = kbps,
                            lossPercent = reasmStats.lossPercent,
                            decoderQueueMs = queueMs,
                            rttMs = rtt,
                            reconnecting = linkLost,
                            weakSignal = !linkLost && mediaStalled
                        )
                    }
                )
                lastCtrlMediaActivityMs = System.currentTimeMillis()
                udp.start()

                // Initialize audio player on controller (Prompt 5)
                val audioCiphers = linkEngine.deriveStreamAudioCiphers(config.streamId)
                if (audioCiphers != null) {
                    val player = AudioPlayer(
                        linkEngine = linkEngine,
                        audioCipher = audioCiphers.recvCipher,
                        onAudioRateTick = { pktsPerSec, codecLabel ->
                            _telemetry.value = _telemetry.value.copy(
                                audioPacketsPerSec = pktsPerSec,
                                audioCodecLabel = codecLabel
                            )
                        }
                    )
                    controllerAudioPlayer = player
                    udp.onAudioDatagramReceived = { packet, len ->
                        player.onIncomingDatagram(packet, 0, len)
                    }
                    pendingAudioConfig?.let {
                        player.configure(it)
                        player.start()
                    }
                }

                controllerStreamId = config.streamId
                controllerConfig = config
                controllerDecoder = decoder
                controllerUdp = udp
                openedNewStream = true
            }
        }

        _telemetry.value = _telemetry.value.copy(
            encodedWidth = config.encodedWidth,
            encodedHeight = config.encodedHeight,
            hostRealWidth = config.hostRealWidth,
            hostRealHeight = config.hostRealHeight,
            targetFps = config.fps,
            encoderName = peerCaps?.encoderName ?: "",
            decoderName = decCaps.name,
            reconnecting = false
        )
        _phase.value = StreamUiPhase.Live(config, reconnecting = false)

        if (openedNewStream) {
            _openMirrorEvents.tryEmit(config)
        }
    }

    private fun keyframeLimiterAllowsAuto(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAutoKeyframeMs < 1_500L) return false
        lastAutoKeyframeMs = now
        return true
    }

    private fun sendKeyframeRequest(streamId: Int, reason: Byte) {
        if (linkEngine.state.value is LinkState.Connected) {
            if (BuildConfig.AUTOMATION) {
                android.util.Log.e("StreamTelemetry", "KF_REQ streamId=$streamId reason=$reason")
            }
            linkEngine.send(
                StreamMessageTypes.KEYFRAME_REQUEST,
                KeyframeRequestMessage(streamId, reason).encode(),
                critical = true
            )
        }
    }

    private fun teardownControllerPipeline() {
        synchronized(controllerLock) {
            teardownControllerPipelineLocked()
        }
    }

    private fun teardownControllerPipelineLocked() {
        val udp = controllerUdp
        val dec = controllerDecoder
        val aud = controllerAudioPlayer
        controllerUdp = null
        controllerDecoder = null
        controllerAudioPlayer = null
        controllerStreamId = 0
        controllerConfig = null
        try {
            udp?.close()
        } catch (_: Exception) {
        }
        try {
            dec?.release()
        } catch (_: Exception) {
        }
        try {
            aud?.stop()
        } catch (_: Exception) {
        }
        _telemetry.value = _telemetry.value.copy(audioPacketsPerSec = 0, audioCodecLabel = "")
        if (_audioState.value != AudioState.UNAVAILABLE_PERMISSION) {
            _audioState.value = AudioState.ACTIVE
        }
    }

    @Volatile
    var debugHostStreamOverride: Pair<Int, Int>? = null
    @Volatile
    var debugUdpLocalPort: Int? = null
    @Volatile
    var debugUdpPeerHost: String? = null
    @Volatile
    var debugUdpPeerPort: Int? = null

    fun configureUdpBridge(localPort: Int?, peerHost: String?, peerPort: Int?) {
        if (!BuildConfig.AUTOMATION) return
        debugUdpLocalPort = localPort
        debugUdpPeerHost = peerHost
        debugUdpPeerPort = peerPort
    }

    fun setDebugPhase(debugPhase: StreamUiPhase) {
        _phase.value = debugPhase
    }

    fun getActiveHostStreamInfo(): Pair<Int, Int> {
        val override = debugHostStreamOverride
        if (override != null) return override
        val svc = ScreenShareService.activeInstance
        return if (svc != null) {
            svc.currentStreamId to svc.currentConfigGeneration
        } else {
            0 to 0
        }
    }

    fun getActiveControllerStreamInfo(): Pair<Int, Int>? {
        val cfg = synchronized(controllerLock) { controllerConfig } ?: return null
        return cfg.streamId to cfg.configGeneration
    }

    fun setAudioMutedFromController(muted: Boolean) {
        val cmd = if (muted) AudioCommand.DISABLE else AudioCommand.ENABLE
        linkEngine.send(
            AudioMessageTypes.AUDIO_CONTROL,
            AudioControlMessage(cmd).encode(),
            critical = true
        )
    }

    private fun postConsentNotification(requestId: Long, controllerName: String) {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CONSENT_CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CONSENT_CHANNEL_ID,
                "Screen Share Requests",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Tap to allow incoming screen share requests"
            }
            nm.createNotificationChannel(ch)
        }

        val pi = PendingIntent.getActivity(
            appContext,
            CONSENT_NOTIF_ID,
            ConsentActivity.createIntent(appContext, requestId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(appContext, CONSENT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_twinsync_status)
            .setContentTitle("Screen share requested by $controllerName")
            .setContentText("Tap to allow")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setContentIntent(pi)

        // Only attach full-screen intent if already permitted; NEVER add USE_FULL_SCREEN_INTENT permission
        val canFsi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm.canUseFullScreenIntent()
        } else {
            false
        }
        if (canFsi) {
            builder.setFullScreenIntent(pi, true)
        }

        try {
            nm.notify(CONSENT_NOTIF_ID, builder.build())
        } catch (_: Exception) {
        }
    }

    fun cancelConsentNotification() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            nm.cancel(CONSENT_NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    private fun cancelHostConsentTimeout() {
        hostConsentTimeoutJob?.cancel()
        hostConsentTimeoutJob = null
    }

    private fun roleOrderedCaps(): Pair<StreamCapsMessage?, StreamCapsMessage?> {
        return if (linkEngine.isHostMode()) {
            localCaps to peerCaps
        } else {
            peerCaps to localCaps
        }
    }

    private fun refreshPresetDefaults() {
        val (hostC, ctrlC) = roleOrderedCaps()
        val resolved = PresetSelector.resolve(userPickedPreset, hostC, ctrlC)
        _selectedPreset.value = resolved.preset
        _telemetry.value = _telemetry.value.copy(
            preset = resolved.preset,
            sharpAllowed = resolved.sharpAllowed,
            targetFps = resolved.fps,
            encoderName = hostC?.encoderName ?: localCaps.encoderName,
            decoderName = ctrlC?.decoderName ?: localCaps.decoderName
        )
    }

    private fun readableErrorMessage(reason: StreamReasonCode): String = when (reason) {
        StreamReasonCode.CONSENT_DENIED -> "Host declined screen share. Unlock host phone and tap Allow."
        StreamReasonCode.PROJECTION_STOPPED_BY_SYSTEM -> "Screen share stopped by host system."
        StreamReasonCode.SCREEN_LOCKED_OR_OFF -> "Host screen is off or locked. Unlock host and retry."
        StreamReasonCode.ENCODER_FAILED -> "Host video encoder failed to start."
        StreamReasonCode.NO_HW_ENCODER -> "Host has no hardware H.264 encoder available."
        StreamReasonCode.TIMEOUT -> "Screen share timed out. Ensure host is unlocked on local Wi-Fi."
        StreamReasonCode.BUSY -> "Host is already sharing or awaiting approval."
        StreamReasonCode.NONE -> "Screen share ended."
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        unregisterDispatcher?.invoke()
        unregisterDispatcher = null
        linkObserverJob?.cancel()
        controllerTimeoutJob?.cancel()
        controllerDisconnectJob?.cancel()
        hostConsentTimeoutJob?.cancel()
        cancelConsentNotification()
        teardownControllerPipeline()
        scope.cancel()
    }

    companion object {
        const val CONSENT_CHANNEL_ID = "screen_share_consent"
        const val CONSENT_NOTIF_ID = 1003
        const val CONSENT_TIMEOUT_MS = 60_000L
        const val CONTROLLER_DISCONNECT_TEARDOWN_MS = 12_000L
    }
}
