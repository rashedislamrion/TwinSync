package com.example.twinsync.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.example.twinsync.R
import com.example.twinsync.databinding.DialogPairingBinding
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import com.example.twinsync.net.NetworkBinder
import com.example.twinsync.net.NetworkModeType
import com.example.twinsync.net.WifiLanTransport
import com.example.twinsync.notif.TwinSyncPrefs
import com.example.twinsync.service.LinkService
import com.example.twinsync.ui.model.DeviceRole

/**
 * Flat bento AppCompatDialog for Host Pairing Mode (120 s countdown + QR + IP:port),
 * Controller QR scan / manual IP:port / recent hosts / discovered peer connection,
 * guided Hotspot setup ("No Wi-Fi?"), and 6-digit SAS verification.
 */
class PairingDialog(
    private val hostActivity: AppCompatActivity,
    private val linkEngine: LinkEngine,
    private val prefsStore: TwinSyncPrefs,
    private val networkBinder: NetworkBinder,
    private var currentRole: DeviceRole,
    private val onScanQrClick: () -> Unit,
    private val onRoleSwitched: (DeviceRole) -> Unit = {}
) : AppCompatDialog(hostActivity) {

    private lateinit var binding: DialogPairingBinding
    private var cachedQrUri: String? = null
    private var cachedQrBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogPairingBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.let { win ->
            win.setBackgroundDrawableResource(android.R.color.transparent)
            val width = (hostActivity.resources.displayMetrics.widthPixels * 0.92f).toInt()
            win.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        setupListeners()
        render(linkEngine.state.value, currentRole)
    }

    private fun setupListeners() {
        binding.btnDialogClose.setOnClickListener {
            if (linkEngine.state.value is LinkState.Pairing) {
                linkEngine.confirmSas(false)
            }
            dismiss()
        }

        binding.btnModeShowQr.setOnClickListener {
            switchToShowQrMode()
        }

        binding.btnModeScanIp.setOnClickListener {
            switchToScanIpMode()
        }

        binding.btnSasMatch.setOnClickListener {
            linkEngine.confirmSas(true)
        }

        binding.btnSasDecline.setOnClickListener {
            linkEngine.confirmSas(false)
            dismiss()
        }

        binding.tvHostEndpoint.setOnClickListener {
            val text = binding.tvHostEndpoint.text.toString()
            if (text.contains(':')) {
                val cm = hostActivity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("TwinSync Host", text))
                Toast.makeText(hostActivity, R.string.toast_endpoint_copied, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnHostTogglePairing.setOnClickListener {
            val state = linkEngine.state.value
            if (state is LinkState.Listening && state.pairingModeSecondsLeft != null) {
                linkEngine.closePairingMode()
            } else {
                val ok = linkEngine.openPairingMode()
                if (!ok) {
                    Toast.makeText(hostActivity, R.string.toast_pairing_locked, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnScanQr.setOnClickListener {
            onScanQrClick()
        }

        binding.btnPasteAddress.setOnClickListener {
            val cm = hostActivity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val pasted = cm?.primaryClip?.getItemAt(0)?.coerceToText(hostActivity)?.toString()?.trim()
            if (!pasted.isNullOrEmpty()) {
                binding.etManualAddress.setText(pasted)
                binding.etManualAddress.setSelection(pasted.length)
            }
        }

        binding.btnManualConnect.setOnClickListener {
            parseAndConnect(forcePair = false)
        }

        binding.btnManualForcePair.setOnClickListener {
            parseAndConnect(forcePair = true)
        }

        binding.btnScanSubnet.setOnClickListener {
            if (!LinkService.isRunning.value) {
                LinkService.startForRole(hostActivity, DeviceRole.CONTROLLER)
            }
            if (!linkEngine.isControllerMode()) {
                linkEngine.startController()
            }
            linkEngine.startSubnetScan()
        }

        binding.btnHostNoWifi.setOnClickListener {
            binding.panelHostHotspot.isVisible = !binding.panelHostHotspot.isVisible
            render(linkEngine.state.value, currentRole)
        }

        binding.btnCtrlNoWifi.setOnClickListener {
            binding.panelCtrlHotspot.isVisible = !binding.panelCtrlHotspot.isVisible
            render(linkEngine.state.value, currentRole)
        }

        binding.btnOpenHostHotspotSettings.setOnClickListener {
            val candidates = listOf(
                Intent(Settings.ACTION_WIRELESS_SETTINGS),
                Intent("android.settings.TETHER_SETTINGS"),
                Intent(Settings.ACTION_WIFI_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
            for (intent in candidates) {
                try {
                    hostActivity.startActivity(intent)
                    break
                } catch (_: Exception) {
                }
            }
        }

        binding.btnOpenCtrlWifiSettings.setOnClickListener {
            try {
                hostActivity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (_: Exception) {
                try {
                    hostActivity.startActivity(Intent(Settings.ACTION_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }

        binding.btnConnectHotspotGateway.setOnClickListener {
            val gw = networkBinder.wifiGatewayIpv4()?.trim()
            if (!gw.isNullOrEmpty()) {
                binding.etManualAddress.setText("$gw:${WifiLanTransport.DEFAULT_PORT}")
                connectControllerPeer(
                    gw,
                    WifiLanTransport.DEFAULT_PORT,
                    forcePairing = linkEngine.pairedPeers.value.isEmpty()
                )
            }
        }

        setOnDismissListener {
            linkEngine.stopSubnetScan()
            clearQrBitmap()
        }
    }

    private fun clearQrBitmap() {
        if (::binding.isInitialized) {
            binding.ivHostQr.setImageDrawable(null)
            binding.qrContainer.isVisible = false
        }
        cachedQrUri = null
        cachedQrBitmap?.recycle()
        cachedQrBitmap = null
    }

    private fun parseAndConnect(forcePair: Boolean) {
        val raw = binding.etManualAddress.text?.toString().orEmpty()
        val parsed = sanitizeManualAddress(raw, WifiLanTransport.DEFAULT_PORT)
        if (parsed == null) {
            Toast.makeText(hostActivity, R.string.toast_invalid_address, Toast.LENGTH_SHORT).show()
            return
        }
        connectControllerPeer(parsed.first, parsed.second, forcePairing = forcePair)
    }

    private fun switchToShowQrMode() {
        prefsStore.setLastRole(DeviceRole.HOST_STANDBY)
        LinkService.startForRole(hostActivity, DeviceRole.HOST_STANDBY)
        if (!linkEngine.isHostMode() || linkEngine.state.value is LinkState.Idle) {
            linkEngine.startHostStandby()
        }
        val st = linkEngine.state.value
        val alreadyOpen = st is LinkState.Listening && st.pairingModeSecondsLeft != null
        val locked = st is LinkState.Listening && st.pairingLockedSecondsLeft != null
        if (!alreadyOpen && !locked) {
            val ok = linkEngine.openPairingMode()
            if (!ok) {
                Toast.makeText(hostActivity, R.string.toast_pairing_locked, Toast.LENGTH_SHORT).show()
            }
        }
        onRoleSwitched(DeviceRole.HOST_STANDBY)
        render(linkEngine.state.value, DeviceRole.HOST_STANDBY)
    }

    private fun switchToScanIpMode() {
        val st = linkEngine.state.value
        if (st is LinkState.Listening && st.pairingModeSecondsLeft != null) {
            linkEngine.closePairingMode()
        }
        prefsStore.setLastRole(DeviceRole.CONTROLLER)
        LinkService.startForRole(hostActivity, DeviceRole.CONTROLLER)
        if (!linkEngine.isControllerMode()) {
            linkEngine.startController()
        }
        onRoleSwitched(DeviceRole.CONTROLLER)
        render(linkEngine.state.value, DeviceRole.CONTROLLER)
    }

    private fun connectControllerPeer(host: String, port: Int, forcePairing: Boolean) {
        linkEngine.connectManual(host, port, forcePairing = forcePairing)
        if (!LinkService.isRunning.value) {
            LinkService.startForRole(hostActivity, DeviceRole.CONTROLLER)
        }
    }

    fun render(state: LinkState, role: DeviceRole) {
        currentRole = role
        if (!::binding.isInitialized) return

        when (state) {
            is LinkState.Pairing -> {
                setCancelable(false)
                binding.modeToggleContainer.isVisible = false
                binding.tvDialogEyebrow.setText(R.string.pair_eyebrow_sas)
                binding.tvDialogTitle.setText(R.string.pair_title_sas)
                binding.sectionSas.isVisible = true
                binding.sectionHost.isVisible = false
                binding.sectionController.isVisible = false

                val formatted = if (state.sasCode.length == 6) {
                    "${state.sasCode.substring(0, 3)} ${state.sasCode.substring(3, 6)}"
                } else {
                    state.sasCode
                }
                binding.tvSasCode.text = formatted
                binding.tvSasWaiting.isVisible = state.localConfirmed
                binding.btnSasMatch.isEnabled = !state.localConfirmed
                binding.btnSasMatch.alpha = if (state.localConfirmed) 0.5f else 1.0f
            }

            is LinkState.Connected -> {
                if (isShowing) dismiss()
            }

            else -> {
                setCancelable(true)
                binding.modeToggleContainer.isVisible = true
                binding.sectionSas.isVisible = false
                val showHost = role == DeviceRole.HOST_STANDBY || state is LinkState.Listening
                updateModeTabs(showHost)
                if (showHost) {
                    renderHostSection(state)
                } else {
                    renderControllerSection(state)
                }
            }
        }
    }

    private fun updateModeTabs(showHostQr: Boolean) {
        val white = ContextCompat.getColor(hostActivity, R.color.white)
        val secondary = ContextCompat.getColor(hostActivity, R.color.text_secondary)
        if (showHostQr) {
            binding.btnModeShowQr.setBackgroundResource(R.drawable.bg_pill_dark)
            binding.btnModeShowQr.setTextColor(white)
            binding.btnModeScanIp.background = null
            binding.btnModeScanIp.setTextColor(secondary)
        } else {
            binding.btnModeScanIp.setBackgroundResource(R.drawable.bg_pill_dark)
            binding.btnModeScanIp.setTextColor(white)
            binding.btnModeShowQr.background = null
            binding.btnModeShowQr.setTextColor(secondary)
        }
    }

    private fun renderHostSection(state: LinkState) {
        binding.tvDialogEyebrow.setText(R.string.pair_eyebrow_host)
        binding.tvDialogTitle.setText(R.string.pair_title_host)
        binding.sectionHost.isVisible = true
        binding.sectionController.isVisible = false

        val listening = state as? LinkState.Listening
        val resolvedNet = networkBinder.resolveCurrentMode()
        val ipText = listening?.localIp ?: resolvedNet.localIpv4 ?: "WAITING FOR WI-FI OR HOTSPOT"
        val portText = listening?.port?.takeIf { it > 0 } ?: WifiLanTransport.DEFAULT_PORT
        binding.tvHostEndpoint.text = if (listening?.localIp != null || resolvedNet.localIpv4 != null) {
            "$ipText:$portText"
        } else {
            "NO WI-FI / HOTSPOT IP (PORT $portText)"
        }
        binding.tvHostHotspotStatus.text = when (resolvedNet.type) {
            NetworkModeType.HOTSPOT_OWNER ->
                "HOTSPOT ACTIVE (${resolvedNet.interfaceName ?: "ap"}) • ${resolvedNet.localIpv4}:$portText"
            NetworkModeType.WIFI_CLIENT ->
                "WI-FI ACTIVE • ${resolvedNet.localIpv4 ?: ipText}:$portText"
            NetworkModeType.NONE ->
                "HOTSPOT OFF — TURN ON MOBILE HOTSPOT IN SETTINGS"
        }

        val accent = ContextCompat.getColor(hostActivity, R.color.accent_signal)
        val primary = ContextCompat.getColor(hostActivity, R.color.text_primary)
        val secondary = ContextCompat.getColor(hostActivity, R.color.text_secondary)
        val white = ContextCompat.getColor(hostActivity, R.color.white)

        when {
            listening?.pairingLockedSecondsLeft != null -> {
                binding.tvHostPairingStatus.text = "LOCKED • ${listening.pairingLockedSecondsLeft}S REMAINING"
                binding.tvHostPairingStatus.setTextColor(accent)
                binding.btnHostTogglePairing.setText(R.string.pair_btn_locked)
                binding.btnHostTogglePairing.setBackgroundResource(R.drawable.bg_pill_outline_disabled)
                binding.btnHostTogglePairing.setTextColor(secondary)
                binding.btnHostTogglePairing.isEnabled = false
            }

            listening?.pairingModeSecondsLeft != null -> {
                binding.tvHostPairingStatus.text = "PAIRING MODE OPEN • ${listening.pairingModeSecondsLeft}S"
                binding.tvHostPairingStatus.setTextColor(accent)
                binding.btnHostTogglePairing.setText(R.string.pair_btn_close_mode)
                binding.btnHostTogglePairing.setBackgroundResource(R.drawable.bg_pill_outline)
                binding.btnHostTogglePairing.setTextColor(primary)
                binding.btnHostTogglePairing.isEnabled = true

                val qrUri = linkEngine.currentQrUri.value
                if (!qrUri.isNullOrEmpty()) {
                    if (qrUri != cachedQrUri || cachedQrBitmap == null) {
                        val sizePx = (176 * hostActivity.resources.displayMetrics.density).toInt().coerceAtLeast(256)
                        val newBmp = try {
                            QrBitmapHelper.encodeQrBitmap(qrUri, sizePx)
                        } catch (_: Exception) {
                            null
                        }
                        if (newBmp != null) {
                            binding.ivHostQr.setImageBitmap(newBmp)
                            cachedQrBitmap?.recycle()
                            cachedQrBitmap = newBmp
                            cachedQrUri = qrUri
                        }
                    }
                    binding.qrContainer.isVisible = cachedQrBitmap != null
                } else {
                    clearQrBitmap()
                }
            }

            else -> {
                clearQrBitmap()
                binding.tvHostPairingStatus.setText(R.string.pair_host_closed)
                binding.tvHostPairingStatus.setTextColor(secondary)
                binding.btnHostTogglePairing.setText(R.string.pair_btn_open_mode)
                binding.btnHostTogglePairing.setBackgroundResource(R.drawable.bg_pill_dark)
                binding.btnHostTogglePairing.setTextColor(white)
                binding.btnHostTogglePairing.isEnabled = true
            }
        }
    }

    private fun renderControllerSection(state: LinkState) {
        clearQrBitmap()
        binding.tvDialogEyebrow.setText(R.string.pair_eyebrow_connect)
        binding.tvDialogTitle.setText(R.string.pair_title_connect)
        binding.sectionHost.isVisible = false
        binding.sectionController.isVisible = true

        val myIp = networkBinder.localWifiIpv4()?.takeIf { it.isNotBlank() }
        binding.tvCtrlLocalIp.text = if (myIp != null) "THIS PHONE: $myIp" else "THIS PHONE: NO WI-FI IP"

        val accentColor = ContextCompat.getColor(hostActivity, R.color.accent_signal)
        when (state) {
            is LinkState.Connecting -> {
                binding.tvManualConnectStatus.isVisible = true
                binding.tvManualConnectStatus.setTextColor(accentColor)
                binding.tvManualConnectStatus.text = "Connecting to ${state.targetLabel}..."
                binding.btnManualConnect.isEnabled = false
                binding.btnManualConnect.alpha = 0.55f
            }
            is LinkState.Authenticating -> {
                binding.tvManualConnectStatus.isVisible = true
                binding.tvManualConnectStatus.setTextColor(accentColor)
                binding.tvManualConnectStatus.text = "Authenticating with ${state.peerLabel}..."
                binding.btnManualConnect.isEnabled = false
                binding.btnManualConnect.alpha = 0.55f
            }
            is LinkState.Failed -> {
                binding.tvManualConnectStatus.isVisible = true
                binding.tvManualConnectStatus.setTextColor(accentColor)
                binding.tvManualConnectStatus.text = state.reason
                binding.btnManualConnect.isEnabled = true
                binding.btnManualConnect.alpha = 1.0f
            }
            is LinkState.Discovering -> {
                val err = state.lastFailureReason?.takeIf { it.isNotBlank() }
                binding.tvManualConnectStatus.isVisible = err != null
                if (err != null) {
                    binding.tvManualConnectStatus.setTextColor(accentColor)
                    binding.tvManualConnectStatus.text = err
                }
                binding.btnManualConnect.isEnabled = true
                binding.btnManualConnect.alpha = 1.0f
            }
            else -> {
                binding.tvManualConnectStatus.isVisible = false
                binding.btnManualConnect.isEnabled = true
                binding.btnManualConnect.alpha = 1.0f
            }
        }

        val recents = prefsStore.getRecentHosts()
        binding.labelRecentHosts.isVisible = recents.isNotEmpty()
        binding.recentHostsContainer.removeAllViews()
        for (recent in recents) {
            val row = TextView(hostActivity).apply {
                text = "${recent.name}  •  ${recent.host}:${recent.port}"
                setBackgroundResource(R.drawable.bg_code_box)
                setTextColor(ContextCompat.getColor(hostActivity, R.color.text_primary))
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                val pad = (10 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (6 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener {
                    binding.etManualAddress.setText("${recent.host}:${recent.port}")
                    connectControllerPeer(
                        recent.host,
                        recent.port,
                        forcePairing = linkEngine.pairedPeers.value.isEmpty()
                    )
                }
            }
            binding.recentHostsContainer.addView(row)
        }

        val discovering = state as? LinkState.Discovering
        val discovered = discovering?.discoveredPeers.orEmpty()
        binding.tvSubnetScanStatus.isVisible = discovering?.subnetScanning == true
        binding.btnScanSubnet.isEnabled = discovering?.subnetScanning != true
        binding.btnScanSubnet.alpha = if (discovering?.subnetScanning == true) 0.55f else 1.0f
        binding.labelDiscoveredPeers.isVisible = discovered.isNotEmpty()
        binding.discoveredPeersContainer.removeAllViews()
        for (peer in discovered.take(4)) {
            val row = TextView(hostActivity).apply {
                text = "${peer.displayName}  •  ${peer.host}:${peer.port}"
                setBackgroundResource(R.drawable.bg_code_box)
                setTextColor(ContextCompat.getColor(hostActivity, R.color.text_primary))
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                val pad = (10 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (6 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener {
                    binding.etManualAddress.setText("${peer.host}:${peer.port}")
                    connectControllerPeer(peer.host, peer.port, forcePairing = linkEngine.pairedPeers.value.isEmpty())
                }
            }
            binding.discoveredPeersContainer.addView(row)
        }

        val hasPaired = linkEngine.pairedPeers.value.isNotEmpty()
        binding.btnManualForcePair.isVisible = hasPaired
        binding.btnManualConnect.setText(
            if (hasPaired) R.string.pair_btn_connect else R.string.pair_btn_pair_new
        )

        val gw = networkBinder.wifiGatewayIpv4()?.takeIf { it.isNotBlank() }
        if (gw != null) {
            binding.tvCtrlHotspotGatewayStatus.text = "HOTSPOT GATEWAY DETECTED: $gw:${WifiLanTransport.DEFAULT_PORT}"
            binding.btnConnectHotspotGateway.text = "CONNECT TO GATEWAY ($gw:${WifiLanTransport.DEFAULT_PORT})"
            binding.btnConnectHotspotGateway.isVisible = true
        } else {
            binding.tvCtrlHotspotGatewayStatus.text = "CONNECT TO HOST HOTSPOT WI-FI FIRST"
            binding.btnConnectHotspotGateway.isVisible = false
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        SafeKeyEvents.dispatchSafe(event) { super.dispatchKeyEvent(event) }

    companion object {
        fun sanitizeManualAddress(
            raw: String,
            defaultPort: Int = WifiLanTransport.DEFAULT_PORT
        ): Pair<String, Int>? {
            val normalizedDigits = buildString(raw.length) {
                for (ch in raw.trim()) {
                    when (ch) {
                        in '\u09E6'..'\u09EF' -> append(('0'.code + (ch.code - '\u09E6'.code)).toChar())
                        in '\uFF10'..'\uFF19' -> append(('0'.code + (ch.code - '\uFF10'.code)).toChar())
                        else -> append(ch)
                    }
                }
            }.trim()
            if (normalizedDigits.isBlank()) return null
            val withoutScheme = normalizedDigits
                .replace(Regex("^(?i)https?://"), "")
                .substringBefore('/')
                .trim()
            if (withoutScheme.isBlank()) return null
            val parts = withoutScheme.split(':')
            if (parts.size > 2) return null
            val ip = parts[0].trim()
            val portStr = parts.getOrNull(1)?.trim()
            val port = if (portStr.isNullOrEmpty()) {
                defaultPort
            } else {
                portStr.toIntOrNull() ?: return null
            }
            if (ip.isBlank() || port !in 1..65535) return null
            return ip to port
        }
    }
}
