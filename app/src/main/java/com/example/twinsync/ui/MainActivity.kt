package com.example.twinsync.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.example.twinsync.BuildConfig
import com.example.twinsync.R
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.audio.AudioCapturePipeline
import com.example.twinsync.audio.AudioState
import com.example.twinsync.crypto.PairedPeer
import com.example.twinsync.databinding.ActivityMainBinding
import com.example.twinsync.databinding.ItemNotificationBinding
import com.example.twinsync.input.SelfTest4Runner
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import com.example.twinsync.link.RoleConflictInfo
import com.example.twinsync.link.SelfTest2Runner
import com.example.twinsync.link.SelfTestRunner
import com.example.twinsync.net.HelloMessage
import com.example.twinsync.notif.NotifRecord
import com.example.twinsync.notif.NotificationRing
import com.example.twinsync.service.LinkService
import com.example.twinsync.service.PocketNotificationListener
import com.example.twinsync.service.RemoteInputService
import com.example.twinsync.service.ScreenShareService
import com.example.twinsync.stream.SelfTest3Runner
import com.example.twinsync.stream.StreamPreset
import com.example.twinsync.stream.StreamTelemetrySnapshot
import com.example.twinsync.stream.StreamUiPhase
import com.example.twinsync.ui.model.DashboardUiState
import com.example.twinsync.ui.model.DeviceRole
import com.example.twinsync.ui.model.StreamState
import com.example.twinsync.util.PermissionChecker
import com.example.twinsync.util.PermissionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: TwinSyncApp
    private lateinit var linkEngine: LinkEngine

    private var uiState: DashboardUiState = DashboardUiState.initialStandby()
    private var linkState: LinkState = LinkState.Idle
    private var roleConflict: RoleConflictInfo? = null
    private var lastFailureReason: String? = null
    private var pairedPeers: List<PairedPeer> = emptyList()
    private var controllerAlerts: List<NotifRecord> = emptyList()
    private var hostAlerts: List<NotifRecord> = emptyList()
    private var streamPhase: StreamUiPhase = StreamUiPhase.Standby
    private var streamTelemetry: StreamTelemetrySnapshot = StreamTelemetrySnapshot()
    private var keepArmedEnabled: Boolean = false
    private var selectedPreset: StreamPreset = StreamPreset.ECO
    private var pendingRoleStart: DeviceRole? = null

    private var uiScope: CoroutineScope? = null
    private var liveDotAnimator: ObjectAnimator? = null
    private var permissionsSheet: PermissionsSheet? = null
    private var pairingDialog: PairingDialog? = null

    private val requestWifiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionsSheet?.refresh()
        if (!granted) {
            val perm = PermissionChecker.nearbyWifiPermissionName()
            if (!ActivityCompat.shouldShowRequestPermissionRationale(this, perm)) {
                openAppInfoSettings()
            }
        }
    }

    private val requestPostNotifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        permissionsSheet?.refresh()
        pendingRoleStart?.let { role ->
            pendingRoleStart = null
            startRoleViaService(role)
        }
    }

    private val requestAudioCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        permissionsSheet?.refresh()
        render()
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val rawUri = result.data?.getStringExtra(QrScanActivity.EXTRA_QR_URI)
            val parsed = com.example.twinsync.link.QrPairingUri.parse(rawUri)
            if (parsed != null) {
                try {
                    app.prefs.addRecentHost(parsed.host, parsed.port, parsed.deviceName)
                    app.prefs.setLastRole(DeviceRole.CONTROLLER)
                    uiState = uiState.copy(role = DeviceRole.CONTROLLER)
                    LinkService.startForRole(this, DeviceRole.CONTROLLER)
                    linkEngine.connectWithQrPayload(parsed)
                    pairingDialog?.dismiss()
                    render()
                } finally {
                    parsed.wipe()
                }
            } else {
                android.widget.Toast.makeText(this, R.string.toast_qr_invalid, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val requestCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
        } else {
            android.widget.Toast.makeText(
                this,
                R.string.toast_camera_permission_needed,
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)

        app = application as TwinSyncApp
        linkEngine = app.linkEngine
        uiState = uiState.copy(role = app.prefs.getLastRole())

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configureEdgeToEdge()
        setupListeners()
        syncRoleFromEngine()
        render()

        handleLaunchRoute(intent)

        val hasAutomationRoute = intent.hasExtra("role") ||
            intent.hasExtra("open_pairing_mode") ||
            intent.hasExtra("connect_host") ||
            intent.hasExtra("scan_qr_png")
        if (!BuildConfig.AUTOMATION || !hasAutomationRoute) {
            try {
                LinkService.startForRole(this, uiState.role)
            } catch (_: Exception) {
                if (uiState.role == DeviceRole.HOST_STANDBY && !linkEngine.isHostStartingOrActive()) {
                    linkEngine.startHostStandby()
                } else if (uiState.role == DeviceRole.CONTROLLER && !linkEngine.isControllerStartingOrActive()) {
                    linkEngine.startController()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchRoute(intent)

        val hasAutomationRoute = intent.hasExtra("role") ||
            intent.hasExtra("open_pairing_mode") ||
            intent.hasExtra("connect_host") ||
            intent.hasExtra("scan_qr_png")
        if (!BuildConfig.AUTOMATION || !hasAutomationRoute) {
            try {
                LinkService.startForRole(this, uiState.role)
            } catch (_: Exception) {
                if (uiState.role == DeviceRole.HOST_STANDBY && !linkEngine.isHostStartingOrActive()) {
                    linkEngine.startHostStandby()
                } else if (uiState.role == DeviceRole.CONTROLLER && !linkEngine.isControllerStartingOrActive()) {
                    linkEngine.startController()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        uiScope = scope
        scope.launch {
            combine(
                linkEngine.state,
                linkEngine.pairedPeers,
                app.notificationBridgeReceiver.alertsFlow,
                app.hostNotificationBridge.hostRing.itemsFlow,
                PocketNotificationListener.connectedFlow
            ) { st, peers, ctrlRing, hostRing, _ ->
                QuadState(st, peers, ctrlRing, hostRing)
            }.collect { (st, peers, ctrlRing, hostRing) ->
                if (BuildConfig.AUTOMATION) {
                    android.util.Log.e("TwinSyncUI", "LinkState: $st")
                }
                linkState = st
                pairedPeers = peers
                controllerAlerts = ctrlRing
                hostAlerts = hostRing
                syncRoleFromEngine()
                if (st is LinkState.Connected && linkEngine.isControllerMode() &&
                    st.peer.hostAddress.isNotBlank() && st.peer.hostAddress != "127.0.0.1"
                ) {
                    app.prefs.addRecentHost(st.peer.hostAddress, st.peer.port, st.peer.displayName)
                }
                ensureLinkServiceIfActive(st)
                render()
                updatePairingDialogForState(st)
                permissionsSheet?.takeIf { it.isShowing }?.refresh()
            }
        }
        scope.launch {
            linkEngine.currentQrUri.collect {
                pairingDialog?.takeIf { it.isShowing }?.render(linkEngine.state.value, uiState.role)
            }
        }
        scope.launch {
            linkEngine.roleConflict.collect { conflict ->
                roleConflict = conflict
                render()
            }
        }
        scope.launch {
            linkEngine.lastFailureReason.collect { reason ->
                lastFailureReason = reason
                render()
            }
        }
        scope.launch {
            combine(
                app.streamCoordinator.phase,
                app.streamCoordinator.telemetry,
                app.streamCoordinator.keepArmed,
                app.streamCoordinator.selectedPreset
            ) { phase, tel, armed, preset ->
                StreamBundle(phase, tel, armed, preset)
            }.collect { (phase, tel, armed, preset) ->
                streamPhase = phase
                streamTelemetry = tel
                keepArmedEnabled = armed
                selectedPreset = preset
                render()
            }
        }
        scope.launch {
            app.streamCoordinator.openMirrorEvents.collect { cfg ->
                openMirrorActivity(
                    contentWidth = cfg.encodedWidth,
                    contentHeight = cfg.encodedHeight,
                    liveStream = true
                )
            }
        }
        // Single shared relative-timestamp refresh timer active ONLY while Activity is started
        scope.launch {
            while (isActive) {
                delay(30_000L)
                renderAlertsSection()
            }
        }
        syncLivePulseAnimation(isStreamIndicatorPulsing())
    }

    override fun onResume() {
        super.onResume()
        app.streamCoordinator.isAppForeground = true
        linkEngine.onAppForeground()
        permissionsSheet?.takeIf { it.isShowing }?.refresh()
    }

    override fun onPause() {
        super.onPause()
        app.streamCoordinator.isAppForeground = false
    }

    override fun onStop() {
        super.onStop()
        uiScope?.cancel()
        uiScope = null
        cancelLivePulseAnimation()
    }

    override fun onDestroy() {
        cancelLivePulseAnimation()
        permissionsSheet?.dismiss()
        permissionsSheet = null
        pairingDialog?.dismiss()
        pairingDialog = null
        super.onDestroy()
    }

    private data class QuadState(
        val link: LinkState,
        val peers: List<PairedPeer>,
        val ctrlAlerts: List<NotifRecord>,
        val hostAlerts: List<NotifRecord>
    )

    private data class StreamBundle(
        val phase: StreamUiPhase,
        val telemetry: StreamTelemetrySnapshot,
        val keepArmed: Boolean,
        val preset: StreamPreset
    )

    private fun configureEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.scrollRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun setupListeners() {
        binding.btnQr.setOnClickListener {
            showPairingDialog()
        }

        binding.btnDiagnostics.setOnClickListener {
            showPermissionsSheet()
        }

        binding.tabController.setOnClickListener {
            uiState = uiState.copy(role = DeviceRole.CONTROLLER)
            app.prefs.setLastRole(DeviceRole.CONTROLLER)
            requestPostNotifThenStartRole(DeviceRole.CONTROLLER)
            render()
        }

        binding.tabHost.setOnClickListener {
            uiState = uiState.copy(role = DeviceRole.HOST_STANDBY)
            app.prefs.setLastRole(DeviceRole.HOST_STANDBY)
            requestPostNotifThenStartRole(DeviceRole.HOST_STANDBY)
            render()
        }

        binding.cardLinkedDevice.setOnClickListener {
            showPairingDialog()
        }

        binding.cardLinkedDevice.setOnLongClickListener {
            promptForgetCurrentPeer()
            true
        }

        binding.btnForgetDevice.setOnClickListener {
            promptForgetCurrentPeer()
        }

        binding.btnSwapRoles.setOnClickListener {
            linkEngine.requestSwapRoles()
        }

        binding.btnRoleConflictSwitch.setOnClickListener {
            linkEngine.resolveRoleConflictAndRetry()
        }

        binding.btnHostFix.setOnClickListener {
            triggerHostSetupFix()
        }

        binding.btnStartShare.setOnClickListener {
            if (uiState.role == DeviceRole.HOST_STANDBY) return@setOnClickListener
            when (val phase = streamPhase) {
                is StreamUiPhase.Live -> {
                    openMirrorActivity(
                        contentWidth = phase.config.encodedWidth,
                        contentHeight = phase.config.encodedHeight,
                        liveStream = true
                    )
                }
                is StreamUiPhase.Requesting -> Unit
                else -> {
                    app.streamCoordinator.clearErrorToStandby()
                    val dm = resources.displayMetrics
                    app.streamCoordinator.requestStream(dm.widthPixels, dm.heightPixels)
                }
            }
        }

        binding.btnCloseShare.setOnClickListener {
            if (uiState.role == DeviceRole.HOST_STANDBY) {
                when (streamPhase) {
                    is StreamUiPhase.HostSharing -> app.streamCoordinator.stopStreamFromHost(disarmIfArmed = false)
                    is StreamUiPhase.HostArmed -> app.streamCoordinator.stopStreamFromHost(disarmIfArmed = true)
                    is StreamUiPhase.HostWaitingConsent -> app.streamCoordinator.stopStreamFromHost(disarmIfArmed = true)
                    else -> Unit
                }
            } else {
                when (streamPhase) {
                    is StreamUiPhase.Live, is StreamUiPhase.Requesting -> {
                        app.streamCoordinator.stopStreamFromController(sendStopControl = true)
                    }
                    is StreamUiPhase.Error -> app.streamCoordinator.clearErrorToStandby()
                    else -> Unit
                }
            }
        }

        binding.rowKeepArmed.setOnClickListener {
            app.streamCoordinator.setKeepArmed(!keepArmedEnabled)
        }

        binding.rowRemoteControl.setOnClickListener {
            val next = !app.prefs.isRemoteControlAllowed()
            app.prefs.setRemoteControlAllowed(next)
            RemoteInputService.getInstance()?.broadcastInputCaps()
            render()
        }

        binding.tileAudio.setOnClickListener {
            if (uiState.role == DeviceRole.HOST_STANDBY) {
                val next = !app.prefs.isDeviceAudioEnabled()
                app.prefs.setDeviceAudioEnabled(next)
                ScreenShareService.activeInstance?.setAudioMuted(!next)
                if (next && PermissionChecker.checkAudioCapture(this) != PermissionStatus.GRANTED) {
                    app.prefs.setHostAudioPrompted(true)
                    requestAudioCaptureLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            } else {
                val isMuted = app.streamCoordinator.audioState.value == AudioState.MUTED
                app.streamCoordinator.setAudioMutedFromController(!isMuted)
            }
            render()
        }

        binding.tileProfile.setOnClickListener {
            app.streamCoordinator.cyclePreset()
        }

        binding.btnClearAlerts.setOnClickListener {
            if (uiState.role == DeviceRole.CONTROLLER) {
                app.notificationBridgeReceiver.clearAll()
            } else {
                app.hostNotificationBridge.hostRing.clear()
            }
        }
    }

    private fun requestPostNotifThenStartRole(role: DeviceRole) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            PermissionChecker.checkPostNotifications(this) != PermissionStatus.GRANTED
        ) {
            if (ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS)) {
                val dlg = AlertDialog.Builder(this)
                    .setTitle(R.string.notif_rationale_title)
                    .setMessage(R.string.notif_rationale_msg)
                    .setPositiveButton(R.string.notif_rationale_allow) { _, _ ->
                        pendingRoleStart = role
                        requestPostNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    .setNegativeButton(R.string.notif_rationale_skip) { _, _ ->
                        startRoleViaService(role)
                    }
                    .create()
                SafeKeyEvents.attachToDialog(dlg)
                dlg.show()
                return
            }
            pendingRoleStart = role
            requestPostNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        startRoleViaService(role)
    }

    private fun startRoleViaService(role: DeviceRole) {
        if (role == DeviceRole.HOST_STANDBY &&
            app.prefs.isDeviceAudioEnabled() &&
            !app.prefs.wasHostAudioPrompted() &&
            PermissionChecker.checkAudioCapture(this) != PermissionStatus.GRANTED &&
            !BuildConfig.AUTOMATION
        ) {
            app.prefs.setHostAudioPrompted(true)
            requestAudioCaptureLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        val started = LinkService.startForRole(this, role)
        if (!started) {
            // Graceful fallback if OS restricts FGS start: still start engine in-process without crashing
            if (role == DeviceRole.HOST_STANDBY) {
                linkEngine.startHostStandby()
            } else {
                linkEngine.startController()
            }
        }
    }

    private fun syncRoleFromEngine() {
        when (val st = linkState) {
            is LinkState.Listening -> uiState = uiState.copy(role = DeviceRole.HOST_STANDBY)
            is LinkState.Discovering, is LinkState.Reconnecting -> {
                uiState = uiState.copy(role = DeviceRole.CONTROLLER)
            }
            is LinkState.Pairing -> {
                uiState = uiState.copy(
                    role = if (st.isHost) DeviceRole.HOST_STANDBY else DeviceRole.CONTROLLER
                )
            }
            is LinkState.Connected -> {
                uiState = uiState.copy(
                    role = if (linkEngine.isHostMode()) DeviceRole.HOST_STANDBY else DeviceRole.CONTROLLER
                )
            }
            else -> Unit
        }
    }

    private fun ensureLinkServiceIfActive(state: LinkState) {
        if (LinkService.isRunning.value) return
        val role = when (state) {
            is LinkState.Listening -> DeviceRole.HOST_STANDBY
            is LinkState.Discovering, is LinkState.Reconnecting -> DeviceRole.CONTROLLER
            is LinkState.Pairing -> if (state.isHost) DeviceRole.HOST_STANDBY else DeviceRole.CONTROLLER
            is LinkState.Connecting, is LinkState.Authenticating, is LinkState.Connected -> {
                if (linkEngine.isHostMode()) DeviceRole.HOST_STANDBY else DeviceRole.CONTROLLER
            }
            is LinkState.Failed, LinkState.Idle -> return
        }
        LinkService.startForRole(this, role)
    }

    private fun render() {
        val state = uiState
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val textDisabled = ContextCompat.getColor(this, R.color.text_disabled)
        val accentSignal = ContextCompat.getColor(this, R.color.accent_signal)
        val white = ContextCompat.getColor(this, R.color.white)

        // 1. Top mono telemetry row
        val heap = PermissionChecker.readHeapStats()
        val timeNow = SimpleDateFormat("h:mm a", Locale.US).format(Date()).uppercase(Locale.US)
        binding.tvTopTelemetry.text = String.format(
            Locale.US,
            "HEAP: %.0f/%.0f MB  •  %s",
            heap.usedMb,
            heap.budgetMb,
            timeNow
        )

        // 2. Segmented role switcher
        val isController = state.role == DeviceRole.CONTROLLER
        if (isController) {
            binding.tabController.setBackgroundResource(R.drawable.bg_segment_active)
            binding.tabController.setTextColor(white)
            binding.tabHost.background = null
            binding.tabHost.setTextColor(textSecondary)
        } else {
            binding.tabController.background = null
            binding.tabController.setTextColor(textSecondary)
            binding.tabHost.setBackgroundResource(R.drawable.bg_segment_active)
            binding.tabHost.setTextColor(white)
        }

        // 3. Role conflict banner (if both sides have the same role) + Linked device card
        val conflict = roleConflict
        binding.cardRoleConflict.isVisible = conflict != null
        if (conflict != null) {
            val bothController = conflict.sharedRole == HelloMessage.ROLE_CONTROLLER
            binding.tvRoleConflictMsg.setText(
                if (bothController) R.string.role_conflict_both_controller else R.string.role_conflict_both_host
            )
            binding.btnRoleConflictSwitch.setText(
                if (bothController) R.string.role_conflict_btn_switch_host else R.string.role_conflict_btn_switch_ctrl
            )
        }
        renderLinkedDeviceCard()

        // 4. Screen Mirroring hero card (real StreamCoordinator states for Host & Controller)
        renderStreamHeroCard(
            isController = isController,
            textPrimary = textPrimary,
            textSecondary = textSecondary,
            textDisabled = textDisabled,
            white = white
        )

        // 5. Two mini tiles
        val isHost = !isController
        binding.tileAudio.alpha = 1.0f
        if (isHost) {
            val audioEnabled = app.prefs.isDeviceAudioEnabled()
            val hasMic = PermissionChecker.checkAudioCapture(this) == PermissionStatus.GRANTED
            when {
                !audioEnabled -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume_off)
                    binding.ivAudioIcon.setColorFilter(textSecondary)
                    binding.tvAudioValue.text = "MUTED"
                    binding.tvAudioValue.setTextColor(textSecondary)
                    binding.tvAudioSubtitle.text = "Internal device audio"
                }
                !hasMic -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume_off)
                    binding.ivAudioIcon.setColorFilter(accentSignal)
                    binding.tvAudioValue.text = "NEEDS MIC PERM"
                    binding.tvAudioValue.setTextColor(accentSignal)
                    binding.tvAudioSubtitle.text = "Tap to allow mic capture"
                }
                else -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume)
                    binding.ivAudioIcon.setColorFilter(accentSignal)
                    binding.tvAudioValue.text = "STREAMING"
                    binding.tvAudioValue.setTextColor(accentSignal)
                    binding.tvAudioSubtitle.text = "Internal device audio"
                }
            }
        } else {
            val aState = app.streamCoordinator.audioState.value
            val pps = streamTelemetry.audioPacketsPerSec
            val codecLabel = streamTelemetry.audioCodecLabel.ifEmpty { "48 kHz Opus / AAC" }
            when (aState) {
                AudioState.ACTIVE -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume)
                    binding.ivAudioIcon.setColorFilter(accentSignal)
                    binding.tvAudioValue.text = if (pps > 0) "LIVE · ${pps}/s" else "LIVE"
                    binding.tvAudioValue.setTextColor(accentSignal)
                    binding.tvAudioSubtitle.text = codecLabel
                }
                AudioState.SILENT -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume)
                    binding.ivAudioIcon.setColorFilter(textSecondary)
                    binding.tvAudioValue.text = "SILENT (5s)"
                    binding.tvAudioValue.setTextColor(textSecondary)
                    binding.tvAudioSubtitle.text = "Host audio idle"
                }
                AudioState.MUTED -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume_off)
                    binding.ivAudioIcon.setColorFilter(textSecondary)
                    binding.tvAudioValue.text = "MUTED"
                    binding.tvAudioValue.setTextColor(textSecondary)
                    binding.tvAudioSubtitle.text = codecLabel
                }
                AudioState.UNAVAILABLE_PERMISSION -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume_off)
                    binding.ivAudioIcon.setColorFilter(accentSignal)
                    binding.tvAudioValue.text = "NO MIC PERM"
                    binding.tvAudioValue.setTextColor(accentSignal)
                    binding.tvAudioSubtitle.text = "Host needs Mic permission"
                }
                AudioState.UNAVAILABLE_CODEC -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume_off)
                    binding.ivAudioIcon.setColorFilter(textSecondary)
                    binding.tvAudioValue.text = "NO CODEC"
                    binding.tvAudioValue.setTextColor(textSecondary)
                    binding.tvAudioSubtitle.text = "Host has no audio codec"
                }
                AudioState.UNAVAILABLE_BLOCKED -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume_off)
                    binding.ivAudioIcon.setColorFilter(textSecondary)
                    binding.tvAudioValue.text = "BLOCKED"
                    binding.tvAudioValue.setTextColor(textSecondary)
                    binding.tvAudioSubtitle.text = "App blocked audio capture"
                }
                AudioState.ERROR -> {
                    binding.ivAudioIcon.setImageResource(R.drawable.ic_volume_off)
                    binding.ivAudioIcon.setColorFilter(textSecondary)
                    binding.tvAudioValue.text = "ERROR"
                    binding.tvAudioValue.setTextColor(textSecondary)
                    binding.tvAudioSubtitle.text = "Audio stream error"
                }
            }
        }

        val resolved = app.streamCoordinator.resolvedCurrentProfile()
        val isSwEncoder = app.streamCoordinator.telemetry.value.encoderName.contains("c2.android", ignoreCase = true) ||
            app.streamCoordinator.telemetry.value.encoderName.contains("omx.google", ignoreCase = true) ||
            com.example.twinsync.stream.CodecCapabilitiesProbe.findHardwareEncoder() == null
        binding.tvProfileFps.text = "${resolved.preset.displayName} · ${resolved.fps} FPS"
        val swNote = if (isSwEncoder) " · SW" else ""
        val sharpNote = if (!resolved.sharpAllowed) " (SHARP off)" else ""
        binding.tvProfileDetail.text = String.format(
            Locale.US,
            "%dpx · %.1f Mbps%s%s",
            resolved.maxLongEdge,
            resolved.bitrateKbps / 1000f,
            swNote,
            sharpNote
        )
        binding.tvProfileDetail.setTextColor(if (resolved.sharpAllowed) textSecondary else textDisabled)

        // First Run & OEM Tips
        val isFirstRun = pairedPeers.isEmpty()
        binding.cardFirstRunGuide.isVisible = isFirstRun
        if (isFirstRun) {
            val mfr = Build.MANUFACTURER.lowercase()
            if (mfr.contains("samsung")) {
                binding.tvOemTip.isVisible = true
                binding.tvOemTip.text = "Samsung One UI Tip: Turn off Auto Blocker while installing (Settings > Security and privacy > Auto Blocker: OFF). Set battery to Unrestricted."
            } else if (mfr.contains("tecno") || mfr.contains("infinix") || mfr.contains("itel") || mfr.contains("transsion")) {
                binding.tvOemTip.isVisible = true
                binding.tvOemTip.text = "Tecno HiOS Tip: Prevent background kills by locking TwinSync in Recent Apps, enabling Autostart, and turning off Battery Optimization."
            } else {
                binding.tvOemTip.isVisible = false
            }
        }

        // 6. Real Recent Pocket Alerts ring (max 5 visible rows, no RecyclerView)
        renderAlertsSection()
    }

    private fun isStreamIndicatorPulsing(): Boolean = when (streamPhase) {
        is StreamUiPhase.Live,
        is StreamUiPhase.Requesting,
        is StreamUiPhase.HostSharing,
        is StreamUiPhase.HostWaitingConsent -> true
        else -> false
    }

    private fun renderStreamHeroCard(
        isController: Boolean,
        textPrimary: Int,
        textSecondary: Int,
        textDisabled: Int,
        white: Int
    ) {
        val accentSignal = ContextCompat.getColor(this, R.color.accent_signal)
        val connected = linkState is LinkState.Connected

        binding.rowKeepArmed.isVisible = !isController
        binding.rowRemoteControl.isVisible = !isController
        if (!isController) {
            binding.tvKeepArmedBadge.setText(if (keepArmedEnabled) R.string.toggle_on else R.string.toggle_off)
            binding.tvKeepArmedBadge.setTextColor(if (keepArmedEnabled) accentSignal else textSecondary)

            val allowed = app.prefs.isRemoteControlAllowed()
            binding.tvRemoteControlBadge.setText(if (allowed) R.string.remote_control_on else R.string.remote_control_view_only)
            binding.tvRemoteControlBadge.setBackgroundResource(if (allowed) R.drawable.bg_badge_action else R.drawable.bg_badge_mono)
            binding.tvRemoteControlBadge.setTextColor(if (allowed) white else textSecondary)
        }

        if (!isController) {
            // Host role dashboard hero card
            binding.btnStartShare.isVisible = false
            val batteryMissing = PermissionChecker.checkBatteryExemption(this) != PermissionStatus.GRANTED
            val postNotifMissing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                PermissionChecker.checkPostNotifications(this) != PermissionStatus.GRANTED
            if (batteryMissing || postNotifMissing) {
                binding.hostSetupFixRow.isVisible = true
                binding.tvHostFixMsg.setText(
                    if (batteryMissing) R.string.host_fix_battery_msg else R.string.host_fix_notif_msg
                )
            } else {
                binding.hostSetupFixRow.isVisible = false
            }
            when (val phase = streamPhase) {
                is StreamUiPhase.HostSharing -> {
                    binding.dotStreamLive.isVisible = true
                    binding.tvStreamStateBadge.setText(R.string.state_sharing)
                    binding.tvStreamStateBadge.setTextColor(textPrimary)
                    binding.tvMirrorDesc.text =
                        "Sharing screen to ${phase.controllerName} · ${phase.profile.preset.displayName} (${phase.profile.fps} FPS)"
                    setCloseButtonActive(true, R.string.btn_stop_sharing, white, textDisabled)
                }
                is StreamUiPhase.HostWaitingConsent -> {
                    binding.dotStreamLive.isVisible = true
                    binding.tvStreamStateBadge.setText(R.string.state_requesting)
                    binding.tvStreamStateBadge.setTextColor(textPrimary)
                    binding.tvMirrorDesc.text = "Screen share requested by ${phase.controllerName}. Tap Allow."
                    setCloseButtonActive(true, R.string.btn_cancel_request, white, textDisabled)
                }
                is StreamUiPhase.HostArmed -> {
                    binding.dotStreamLive.isVisible = false
                    binding.tvStreamStateBadge.setText(R.string.state_armed)
                    binding.tvStreamStateBadge.setTextColor(accentSignal)
                    binding.tvMirrorDesc.text = phase.message
                    setCloseButtonActive(true, R.string.btn_disarm, white, textDisabled)
                }
                is StreamUiPhase.Error -> {
                    binding.dotStreamLive.isVisible = false
                    binding.tvStreamStateBadge.setText(R.string.state_error)
                    binding.tvStreamStateBadge.setTextColor(accentSignal)
                    binding.tvMirrorDesc.text = phase.message
                    setCloseButtonActive(false, R.string.btn_stop_sharing, white, textDisabled)
                }
                else -> {
                    binding.dotStreamLive.isVisible = false
                    binding.tvStreamStateBadge.setText(R.string.state_standby)
                    binding.tvStreamStateBadge.setTextColor(textSecondary)
                    val audit = PermissionChecker.checkAll(this)
                    if (audit.passedCount < audit.totalCount) {
                        binding.tvMirrorDesc.text =
                            "${audit.passedCount}/${audit.totalCount} permissions ready · Open Diagnostics (shield icon) to finish Pocket Host setup."
                    } else {
                        binding.tvMirrorDesc.setText(R.string.desc_stream_host_standby)
                    }
                    setCloseButtonActive(false, R.string.btn_stop_sharing, white, textDisabled)
                }
            }
            syncLivePulseAnimation(isStreamIndicatorPulsing())
            return
        }

        // Controller role dashboard hero card
        binding.hostSetupFixRow.isVisible = false
        binding.btnStartShare.isVisible = true
        when (val phase = streamPhase) {
            is StreamUiPhase.Live -> {
                binding.dotStreamLive.isVisible = true
                binding.tvStreamStateBadge.setText(R.string.state_live)
                binding.tvStreamStateBadge.setTextColor(textPrimary)
                val desc = if (phase.reconnecting) {
                    "Wi-Fi link interrupted · Reconnecting..."
                } else {
                    "Live ${phase.config.encodedWidth}x${phase.config.encodedHeight} · ${streamTelemetry.measuredFps.takeIf { it > 0 } ?: phase.config.fps} FPS · ${streamTelemetry.receivedKbps} kbps"
                }
                binding.tvMirrorDesc.text = desc
                binding.btnStartShare.isEnabled = true
                binding.btnStartShare.alpha = 1.0f
                binding.tvStartShareLabel.setText(R.string.btn_open_mirror)
                setCloseButtonActive(true, R.string.btn_close_share, white, textDisabled)
            }
            is StreamUiPhase.Requesting -> {
                binding.dotStreamLive.isVisible = true
                binding.tvStreamStateBadge.setText(R.string.state_requesting)
                binding.tvStreamStateBadge.setTextColor(textPrimary)
                binding.tvMirrorDesc.text = phase.message
                binding.btnStartShare.isEnabled = false
                binding.btnStartShare.alpha = 0.5f
                binding.tvStartShareLabel.setText(R.string.btn_waiting_host)
                setCloseButtonActive(true, R.string.btn_cancel_request, white, textDisabled)
            }
            is StreamUiPhase.Error -> {
                binding.dotStreamLive.isVisible = false
                binding.tvStreamStateBadge.setText(R.string.state_error)
                binding.tvStreamStateBadge.setTextColor(accentSignal)
                binding.tvMirrorDesc.text = phase.message
                binding.btnStartShare.isEnabled = connected
                binding.btnStartShare.alpha = if (connected) 1.0f else 0.45f
                binding.tvStartShareLabel.setText(R.string.btn_start_share)
                setCloseButtonActive(false, R.string.btn_close_share, white, textDisabled)
            }
            else -> {
                binding.dotStreamLive.isVisible = false
                binding.tvStreamStateBadge.setText(R.string.state_standby)
                binding.tvStreamStateBadge.setTextColor(textSecondary)
                binding.tvMirrorDesc.setText(R.string.desc_stream_standby)
                binding.btnStartShare.isEnabled = connected
                binding.btnStartShare.alpha = if (connected) 1.0f else 0.45f
                binding.tvStartShareLabel.setText(R.string.btn_start_share)
                setCloseButtonActive(false, R.string.btn_close_share, white, textDisabled)
            }
        }
        syncLivePulseAnimation(isStreamIndicatorPulsing())
    }

    private fun setCloseButtonActive(active: Boolean, labelRes: Int, white: Int, textDisabled: Int) {
        binding.btnCloseShare.isEnabled = active
        binding.btnCloseShare.setBackgroundResource(
            if (active) R.drawable.bg_pill_orange else R.drawable.bg_pill_outline_disabled
        )
        binding.ivCloseShareIcon.setColorFilter(if (active) white else textDisabled)
        binding.tvCloseShareLabel.setText(labelRes)
        binding.tvCloseShareLabel.setTextColor(if (active) white else textDisabled)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun renderAlertsSection() {
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val accentSignal = ContextCompat.getColor(this, R.color.accent_signal)
        val statusSecure = ContextCompat.getColor(this, R.color.status_secure)

        val isHost = uiState.role == DeviceRole.HOST_STANDBY
        val ringItems = if (isHost) hostAlerts else controllerAlerts
        val visibleItems = ringItems.take(5)

        binding.tvRingBadge.text = "RING: ${ringItems.size}/${NotificationRing.DEFAULT_CAPACITY}"

        if (isHost) {
            val forwarding = app.hostNotificationBridge.isForwardingActive()
            binding.btnClearAlerts.isVisible = true
            binding.btnClearAlerts.setText(
                if (forwarding) R.string.host_alerts_forwarding else R.string.host_alerts_paused
            )
            binding.btnClearAlerts.setTextColor(if (forwarding) statusSecure else textSecondary)
            binding.btnClearAlerts.isClickable = false
        } else {
            binding.btnClearAlerts.setText(R.string.action_clear)
            binding.btnClearAlerts.setTextColor(textSecondary)
            binding.btnClearAlerts.isClickable = true
            binding.btnClearAlerts.isVisible = ringItems.isNotEmpty()
        }

        binding.alertsEmptyView.isVisible = visibleItems.isEmpty()
        binding.alertsContainer.removeAllViews()

        val nowMs = System.currentTimeMillis()
        val swipeThresholdPx = 48f * resources.displayMetrics.density

        for (item in visibleItems) {
            val rowBinding = ItemNotificationBinding.inflate(
                layoutInflater,
                binding.alertsContainer,
                false
            )
            val initial = item.appName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            rowBinding.tvAlertBadge.text = initial
            rowBinding.tvAlertBadge.setTextColor(if (item.isCall) accentSignal else textPrimary)

            val headline = if (item.title.isNotBlank()) {
                "${item.appName} . ${item.title}"
            } else {
                item.appName
            }
            rowBinding.tvAlertTitle.text = headline
            rowBinding.tvAlertBody.text = item.body.ifBlank { item.title }

            val (relLabel, isJustNow) = formatRelativeTime(item.timeMs, nowMs)
            rowBinding.tvAlertTime.text = relLabel
            rowBinding.tvAlertTime.setTextColor(
                if (isJustNow || item.isCall) accentSignal else textSecondary
            )

            if (!isHost) {
                var downX = 0f
                rowBinding.root.setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = ev.rawX
                            false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = ev.rawX - downX
                            if (abs(dx) > swipeThresholdPx * 0.4f) {
                                v.translationX = dx
                            }
                            false
                        }
                        MotionEvent.ACTION_UP -> {
                            val dx = ev.rawX - downX
                            if (abs(dx) >= swipeThresholdPx) {
                                app.notificationBridgeReceiver.dismiss(item.hostNotifId)
                                true
                            } else {
                                v.translationX = 0f
                                false
                            }
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            v.translationX = 0f
                            false
                        }
                        else -> false
                    }
                }
                rowBinding.root.setOnClickListener {
                    app.notificationBridgeReceiver.dismiss(item.hostNotifId)
                }
            }

            binding.alertsContainer.addView(rowBinding.root)
        }
    }

    private fun formatRelativeTime(timeMs: Long, nowMs: Long): Pair<String, Boolean> {
        val diffSec = ((nowMs - timeMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "JUST NOW" to true
            diffSec < 3600L -> "${diffSec / 60L}M AGO" to false
            diffSec < 86400L -> "${diffSec / 3600L}H AGO" to false
            else -> "${diffSec / 86400L}D AGO" to false
        }
    }

    private fun renderLinkedDeviceCard() {
        val currentLink = linkState
        val lastPaired = pairedPeers.lastOrNull()
        val hasForgettablePeer = currentLink is LinkState.Connected || lastPaired != null
        binding.btnForgetDevice.isVisible = hasForgettablePeer
        binding.btnSwapRoles.isVisible = currentLink is LinkState.Connected

        when (currentLink) {
            is LinkState.Connected -> {
                val peer = currentLink.peer
                binding.tvLinkedDeviceName.text = peer.displayName
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_orange)
                binding.badgeBattery.isVisible = peer.batteryPercent in 0..100
                binding.tvBatteryPercent.text = "${peer.batteryPercent}%"
                binding.tvLinkProtocol.text = "Connected • ${peer.transportLabel} • AES-256"
                binding.badgeEncrypted.isVisible = true

                binding.tvFooterHost.text = peer.model.ifBlank { peer.displayName }.uppercase(Locale.US)
                binding.tvFooterLatency.text = "•  ${currentLink.rttMs}MS LATENCY  •"
                binding.tvFooterCipher.text = "AES-GCM-256"
            }

            is LinkState.Listening -> {
                binding.tvLinkedDeviceName.text = lastPaired?.displayName
                    ?: getString(R.string.device_host_standby)
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false

                val addr = currentLink.localIp?.let { "$it:${currentLink.port}" }
                    ?: "PORT ${currentLink.port}"
                binding.tvLinkProtocol.text = when {
                    currentLink.pairingLockedSecondsLeft != null ->
                        "Pairing locked (${currentLink.pairingLockedSecondsLeft}s)"
                    currentLink.pairingModeSecondsLeft != null ->
                        "Pairing open (${currentLink.pairingModeSecondsLeft}s) • $addr"
                    else -> "Listening for Controller • $addr"
                }

                binding.tvFooterHost.text = "HOST STANDBY"
                binding.tvFooterLatency.text = "•  $addr  •"
                binding.tvFooterCipher.text = linkEngine.currentTransportLabel()
            }

            is LinkState.Discovering -> {
                binding.tvLinkedDeviceName.text = lastPaired?.displayName
                    ?: getString(R.string.device_none_linked)
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false
                val found = currentLink.discoveredPeers.size
                val reason = currentLink.lastFailureReason ?: lastFailureReason
                binding.tvLinkProtocol.text = when {
                    found > 0 -> {
                        val firstName = currentLink.discoveredPeers.first().displayName
                        if (found == 1) "Found $firstName • Tap to connect"
                        else "Found $found hosts ($firstName…) • Tap to connect"
                    }
                    currentLink.subnetScanning -> "Scanning local network (/24)..."
                    !reason.isNullOrBlank() -> "Searching... ($reason)"
                    else -> "Searching..."
                }

                binding.tvFooterHost.text = "CONTROLLER"
                binding.tvFooterLatency.text = "•  SEARCHING  •"
                binding.tvFooterCipher.text = linkEngine.currentTransportLabel()
            }

            is LinkState.Connecting -> {
                binding.tvLinkedDeviceName.text = lastPaired?.displayName ?: currentLink.targetLabel
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false
                binding.tvLinkProtocol.text = "Connecting to ${currentLink.targetLabel}..."

                binding.tvFooterHost.text = "CONTROLLER"
                binding.tvFooterLatency.text = "•  CONNECTING  •"
                binding.tvFooterCipher.text = linkEngine.currentTransportLabel()
            }

            is LinkState.Pairing -> {
                binding.tvLinkedDeviceName.text = currentLink.peerLabel
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false
                binding.tvLinkProtocol.text = "Verifying 6-digit code (${currentLink.sasCode})..."

                binding.tvFooterHost.text = "ECDH P-256"
                binding.tvFooterLatency.text = "•  VERIFY SAS  •"
                binding.tvFooterCipher.text = "UNVERIFIED"
            }

            is LinkState.Authenticating -> {
                binding.tvLinkedDeviceName.text = lastPaired?.displayName ?: currentLink.peerLabel
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false
                binding.tvLinkProtocol.text = "Verifying device..."

                binding.tvFooterHost.text = "HANDSHAKE"
                binding.tvFooterLatency.text = "•  AUTH  •"
                binding.tvFooterCipher.text = "HMAC-SHA256"
            }

            is LinkState.Reconnecting -> {
                binding.tvLinkedDeviceName.text = lastPaired?.displayName
                    ?: getString(R.string.device_none_linked)
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false
                val reason = currentLink.lastFailureReason ?: lastFailureReason
                val suffix = if (!reason.isNullOrBlank()) " — $reason" else ""
                binding.tvLinkProtocol.text = if (currentLink.waitingForWifi) {
                    "Waiting for Wi-Fi / hotspot$suffix"
                } else {
                    "Reconnecting (#${currentLink.attempt} in ${currentLink.nextRetrySeconds}s)$suffix"
                }

                binding.tvFooterHost.text = "RECONNECTING"
                binding.tvFooterLatency.text = "•  OFFLINE  •"
                binding.tvFooterCipher.text = linkEngine.currentTransportLabel()
            }

            is LinkState.Failed -> {
                binding.tvLinkedDeviceName.text = lastPaired?.displayName
                    ?: getString(R.string.device_none_linked)
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false
                binding.tvLinkProtocol.text = "Connection failed: ${currentLink.reason}"

                binding.tvFooterHost.text = "DISCONNECTED"
                binding.tvFooterLatency.text = "•  OFFLINE  •"
                binding.tvFooterCipher.text = linkEngine.currentTransportLabel()
            }

            LinkState.Idle -> {
                binding.tvLinkedDeviceName.text = lastPaired?.displayName
                    ?: getString(R.string.device_none_linked)
                binding.dotLinkedSignal.setBackgroundResource(R.drawable.bg_dot_grey)
                binding.badgeBattery.isVisible = false
                binding.badgeEncrypted.isVisible = false
                binding.tvLinkProtocol.text = getString(R.string.status_idle)

                binding.tvFooterHost.text = "STANDBY"
                binding.tvFooterLatency.text = "•  IDLE  •"
                binding.tvFooterCipher.text = linkEngine.currentTransportLabel()
            }
        }
    }

    private fun updatePairingDialogForState(state: LinkState) {
        if (state is LinkState.Pairing) {
            showPairingDialog()
        }
        pairingDialog?.takeIf { it.isShowing }?.render(state, uiState.role)
    }

    private fun showPairingDialog() {
        if (uiState.role == DeviceRole.HOST_STANDBY) {
            val st = linkEngine.state.value
            val canAutoOpen = (st is LinkState.Listening && st.pairingModeSecondsLeft == null && st.pairingLockedSecondsLeft == null) ||
                st is LinkState.Idle
            if (canAutoOpen) {
                linkEngine.openPairingMode()
            }
        }
        val dlg = pairingDialog ?: PairingDialog(
            hostActivity = this,
            linkEngine = linkEngine,
            prefsStore = app.prefs,
            networkBinder = app.networkBinder,
            currentRole = uiState.role,
            onScanQrClick = { launchQrScanner() },
            onRoleSwitched = { newRole ->
                uiState = uiState.copy(role = newRole)
                render()
            }
        ).also {
            pairingDialog = it
        }
        if (!dlg.isShowing) {
            dlg.show()
        }
        dlg.render(linkState, uiState.role)
    }

    private fun launchQrScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
        } else {
            requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun promptForgetCurrentPeer() {
        val connectedPeer = (linkState as? LinkState.Connected)?.peer
        val targetId = connectedPeer?.deviceId ?: pairedPeers.lastOrNull()?.deviceId ?: return
        val targetName = connectedPeer?.displayName ?: pairedPeers.lastOrNull()?.displayName ?: "Paired Device"

        val dlg = AlertDialog.Builder(this)
            .setTitle(R.string.forget_dialog_title)
            .setMessage(getString(R.string.forget_dialog_msg, targetName))
            .setPositiveButton(R.string.forget_confirm) { _, _ ->
                linkEngine.forget(targetId)
            }
            .setNegativeButton(R.string.forget_cancel, null)
            .create()
        SafeKeyEvents.attachToDialog(dlg)
        dlg.show()
    }

    private fun syncLivePulseAnimation(isLive: Boolean) {
        if (isLive) {
            if (liveDotAnimator == null) {
                liveDotAnimator = ObjectAnimator.ofFloat(
                    binding.dotStreamLive,
                    View.ALPHA,
                    1.0f,
                    0.3f
                ).apply {
                    duration = 800L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    start()
                }
            }
        } else {
            cancelLivePulseAnimation()
        }
    }

    private fun cancelLivePulseAnimation() {
        liveDotAnimator?.cancel()
        liveDotAnimator = null
        binding.dotStreamLive.alpha = 1.0f
    }

    private fun showPermissionsSheet() {
        val sheet = permissionsSheet ?: PermissionsSheet(
            hostActivity = this,
            onRequestWifiPermission = {
                requestWifiPermissionLauncher.launch(PermissionChecker.nearbyWifiPermissionName())
            },
            onRequestPostNotifications = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    requestPostNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
            onRequestAudioCapture = {
                requestAudioCaptureLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
            isHideMessageText = { app.prefs.isHideMessageText() },
            onToggleHideMessageText = { hide -> app.prefs.setHideMessageText(hide) },
            isTouchSafeMode = { app.prefs.isTouchSafeMode() },
            onToggleTouchSafeMode = { safe -> app.prefs.setTouchSafeMode(safe) },
            isWifiDirectActive = { linkEngine.isUsingWifiDirect() },
            onToggleWifiDirect = { enabled ->
                app.setWifiDirectEnabled(enabled)
            }
        ).also { permissionsSheet = it }
        if (!sheet.isShowing) {
            sheet.show()
        }
        sheet.refresh()
    }

    private fun openMirrorActivity(
        contentWidth: Int = (linkState as? LinkState.Connected)?.peer?.screenWidthPx?.takeIf { it > 0 }
            ?: AspectFitFrame.DEFAULT_CONTENT_WIDTH,
        contentHeight: Int = (linkState as? LinkState.Connected)?.peer?.screenHeightPx?.takeIf { it > 0 }
            ?: AspectFitFrame.DEFAULT_CONTENT_HEIGHT,
        liveStream: Boolean = false
    ) {
        val connected = linkState as? LinkState.Connected
        val resolved = app.streamCoordinator.resolvedCurrentProfile()
        val mirrorIntent = MirrorActivity.createIntent(
            context = this,
            deviceName = connected?.peer?.displayName ?: "Pocket Host",
            profileBadge = "${resolved.preset.displayName} ${resolved.fps}FPS",
            audioEnabled = false,
            latencyMs = connected?.rttMs ?: 0,
            contentWidth = contentWidth,
            contentHeight = contentHeight,
            liveStream = liveStream
        )
        startActivity(mirrorIntent)
    }

    private fun openAppInfoSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private val launchRouter = LaunchRouter()

    private fun handleLaunchRoute(launchIntent: Intent?): Boolean {
        if (!BuildConfig.AUTOMATION) return false
        val decisions = launchRouter.route(launchIntent)
        if (decisions.isEmpty()) return false

        var handled = false
        for (decision in decisions) {
            when (decision) {
                is LaunchDecision.RunSelfTest1 -> {
                    SelfTestRunner.runAsync(this) { passed ->
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                if (passed) "TwinSync SelfTest: ALL PASS" else "TwinSync SelfTest: FAILED",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    handled = true
                }
                is LaunchDecision.RunSelfTest2 -> {
                    SelfTest2Runner.runAsync(this, keepAliveMs = decision.keepAliveMs) { passed ->
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                if (passed) "TwinSync SelfTest2: ALL PASS" else "TwinSync SelfTest2: FAILED",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    handled = true
                }
                is LaunchDecision.RunSelfTest3 -> {
                    SelfTest3Runner.runAsync(
                        activity = this,
                        mode = decision.mode,
                        customWidth = decision.width,
                        customHeight = decision.height,
                        durationMs = decision.durationMs
                    ) { passed ->
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                if (passed) "TwinSync SelfTest3 (${decision.mode}): ALL PASS" else "TwinSync SelfTest3 (${decision.mode}): FAILED",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    handled = true
                }
                is LaunchDecision.RunSelfTest4 -> {
                    SelfTest4Runner.runAsync(this, decision.mode) { passed ->
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                if (passed) "TwinSync SelfTest4 (${decision.mode}): ALL PASS" else "TwinSync SelfTest4 (${decision.mode}): FAILED",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    handled = true
                }
                is LaunchDecision.SetRole -> {
                    startRoleViaService(decision.role)
                    handled = true
                }
                is LaunchDecision.OpenPairingMode -> {
                    linkEngine.openPairingMode()
                    handled = true
                }
                is LaunchDecision.ConnectHost -> {
                    linkEngine.connectManual(decision.host, decision.port, forcePairing = decision.forcePairing)
                    if (!LinkService.isRunning.value) {
                        LinkService.startForRole(this, DeviceRole.CONTROLLER)
                    }
                    handled = true
                }
                is LaunchDecision.ConfirmSas -> {
                    linkEngine.confirmSas(decision.match)
                    handled = true
                }
                is LaunchDecision.Disconnect -> {
                    linkEngine.disconnect()
                    handled = true
                }
                is LaunchDecision.ShowDeviceCheck -> {
                    DeviceCheckDialog(this).show()
                    handled = true
                }
                is LaunchDecision.ShowDiagnostics -> {
                    showPermissionsSheet()
                    handled = true
                }
                is LaunchDecision.ShowPairingDialog -> {
                    showPairingDialog()
                    handled = true
                }
                is LaunchDecision.OpenMirror -> {
                    openMirrorActivity(contentWidth = decision.width, contentHeight = decision.height)
                    handled = true
                }
                is LaunchDecision.ConfigureUdpBridge -> {
                    app.streamCoordinator.configureUdpBridge(
                        decision.localPort,
                        decision.peerHost,
                        decision.peerPort
                    )
                    handled = true
                }
                is LaunchDecision.EnableToneSource -> {
                    ScreenShareService.debugToneSourceActive = decision.enable
                    handled = true
                }
                is LaunchDecision.ForceAac -> {
                    AudioCapturePipeline.forceAacFallback = decision.force
                    handled = true
                }
                is LaunchDecision.SwapRoles -> {
                    linkEngine.requestSwapRoles()
                    handled = true
                }
                is LaunchDecision.SubnetScan -> {
                    linkEngine.startSubnetScan()
                    handled = true
                }
                is LaunchDecision.ScanQrPng -> {
                    qrScanLauncher.launch(
                        Intent(this, QrScanActivity::class.java)
                            .putExtra(QrScanActivity.EXTRA_TEST_QR_PNG_PATH, decision.path)
                    )
                    handled = true
                }
                is LaunchDecision.DebugQrAdvertiseHost -> {
                    linkEngine.debugQrAdvertiseHost = decision.host
                    handled = true
                }
                is LaunchDecision.DebugNetworkMode -> {
                    val m = when (decision.mode.lowercase()) {
                        "hotspot_owner", "hotspot" -> com.example.twinsync.net.NetworkModeType.HOTSPOT_OWNER
                        "wifi_client", "wifi" -> com.example.twinsync.net.NetworkModeType.WIFI_CLIENT
                        "none" -> com.example.twinsync.net.NetworkModeType.NONE
                        else -> null
                    }
                    app.networkBinder.setDebugNetworkOverride(m, decision.hotspotIp, decision.gatewayIp)
                    handled = true
                }
            }
        }
        return handled
    }

    private fun triggerHostSetupFix() {
        if (PermissionChecker.checkBatteryExemption(this) != PermissionStatus.GRANTED) {
            val pkgUri = Uri.parse("package:$packageName")
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    openAppInfoSettings()
                }
            }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            PermissionChecker.checkPostNotifications(this) != PermissionStatus.GRANTED
        ) {
            pendingRoleStart = uiState.role
            requestPostNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        SafeKeyEvents.dispatchSafe(event) { super.dispatchKeyEvent(event) }

    companion object {
        const val EXTRA_DEVICE_CHECK = LaunchRouter.EXTRA_DEVICE_CHECK
        const val EXTRA_OPEN_DIAGNOSTICS = LaunchRouter.EXTRA_OPEN_DIAGNOSTICS
        const val EXTRA_OPEN_PAIRING = LaunchRouter.EXTRA_OPEN_PAIRING
        const val EXTRA_OPEN_MIRROR = LaunchRouter.EXTRA_OPEN_MIRROR
        const val EXTRA_SELF_TEST = LaunchRouter.EXTRA_SELF_TEST
        const val EXTRA_SELF_TEST_2 = LaunchRouter.EXTRA_SELF_TEST_2
        const val EXTRA_SELF_TEST_2_KEEPALIVE_MS = LaunchRouter.EXTRA_SELF_TEST_2_KEEPALIVE_MS
        const val EXTRA_SELF_TEST_3 = LaunchRouter.EXTRA_SELF_TEST_3
        const val EXTRA_SELF_TEST_3_MODE = LaunchRouter.EXTRA_SELF_TEST_3_MODE
        const val EXTRA_SELF_TEST_3_W = LaunchRouter.EXTRA_SELF_TEST_3_W
        const val EXTRA_SELF_TEST_3_H = LaunchRouter.EXTRA_SELF_TEST_3_H
        const val EXTRA_SELF_TEST_3_DURATION_MS = LaunchRouter.EXTRA_SELF_TEST_3_DURATION_MS
        const val EXTRA_SELF_TEST_4 = LaunchRouter.EXTRA_SELF_TEST_4
        const val EXTRA_ROLE = LaunchRouter.EXTRA_ROLE
        const val EXTRA_OPEN_PAIRING_MODE = LaunchRouter.EXTRA_OPEN_PAIRING_MODE
        const val EXTRA_CONNECT_HOST = LaunchRouter.EXTRA_CONNECT_HOST
        const val EXTRA_FORCE_PAIRING = LaunchRouter.EXTRA_FORCE_PAIRING
        const val EXTRA_CONFIRM_SAS = LaunchRouter.EXTRA_CONFIRM_SAS
        const val EXTRA_DISCONNECT = LaunchRouter.EXTRA_DISCONNECT
    }
}
