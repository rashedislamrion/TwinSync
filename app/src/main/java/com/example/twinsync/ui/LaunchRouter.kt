package com.example.twinsync.ui

import android.content.Intent
import com.example.twinsync.BuildConfig
import com.example.twinsync.ui.model.DeviceRole

interface LaunchIntentSource {
    fun getBoolean(key: String, default: Boolean = false): Boolean
    fun getString(key: String): String?
    fun getInt(key: String, default: Int = 0): Int
    fun getLong(key: String, default: Long = 0L): Long
    fun hasExtra(key: String): Boolean
}

class AndroidIntentSource(private val intent: Intent) : LaunchIntentSource {
    override fun getBoolean(key: String, default: Boolean): Boolean = intent.getBooleanExtra(key, default)
    override fun getString(key: String): String? = intent.getStringExtra(key)
    override fun getInt(key: String, default: Int): Int = intent.getIntExtra(key, default)
    override fun getLong(key: String, default: Long): Long = intent.getLongExtra(key, default)
    override fun hasExtra(key: String): Boolean = intent.hasExtra(key)
}

sealed interface LaunchDecision {
    data class RunSelfTest1(val dummy: Unit = Unit) : LaunchDecision
    data class RunSelfTest2(val keepAliveMs: Long) : LaunchDecision
    data class RunSelfTest3(
        val mode: String,
        val width: Int,
        val height: Int,
        val durationMs: Long
    ) : LaunchDecision
    data class RunSelfTest4(val mode: String) : LaunchDecision
    data class SetRole(val role: DeviceRole) : LaunchDecision
    data object OpenPairingMode : LaunchDecision
    data class ConnectHost(
        val host: String,
        val port: Int,
        val forcePairing: Boolean
    ) : LaunchDecision
    data class ConfirmSas(val match: Boolean) : LaunchDecision
    data object Disconnect : LaunchDecision
    data object ShowDeviceCheck : LaunchDecision
    data object ShowDiagnostics : LaunchDecision
    data object ShowPairingDialog : LaunchDecision
    data class OpenMirror(val width: Int, val height: Int) : LaunchDecision
    data class ConfigureUdpBridge(
        val localPort: Int?,
        val peerHost: String?,
        val peerPort: Int?
    ) : LaunchDecision
    data class EnableToneSource(val enable: Boolean) : LaunchDecision
    data class ForceAac(val force: Boolean) : LaunchDecision
    data object SwapRoles : LaunchDecision
    data object SubnetScan : LaunchDecision
    data class ScanQrPng(val path: String) : LaunchDecision
    data class DebugQrAdvertiseHost(val host: String) : LaunchDecision
    data class DebugNetworkMode(
        val mode: String,
        val hotspotIp: String?,
        val gatewayIp: String?
    ) : LaunchDecision
}

class LaunchRouter(
    val automationEnabled: Boolean = BuildConfig.AUTOMATION
) {
    fun route(launchIntent: Intent?): List<LaunchDecision> {
        if (!BuildConfig.AUTOMATION || !automationEnabled || launchIntent == null) {
            return emptyList()
        }
        return route(AndroidIntentSource(launchIntent))
    }

    fun route(source: LaunchIntentSource?): List<LaunchDecision> {
        if (!BuildConfig.AUTOMATION || !automationEnabled || source == null) {
            return emptyList()
        }
        val decisions = mutableListOf<LaunchDecision>()

        if (source.getBoolean(EXTRA_SELF_TEST, false)) {
            decisions.add(LaunchDecision.RunSelfTest1())
        }
        if (source.getBoolean(EXTRA_SELF_TEST_2, false)) {
            val keepAliveMs = source.getLong(EXTRA_SELF_TEST_2_KEEPALIVE_MS, 0L)
            decisions.add(LaunchDecision.RunSelfTest2(keepAliveMs))
        }
        if (source.getBoolean(EXTRA_SELF_TEST_3, false)) {
            val mode = source.getString(EXTRA_SELF_TEST_3_MODE) ?: "full"
            val w = source.getInt(EXTRA_SELF_TEST_3_W, 1080)
            val h = source.getInt(EXTRA_SELF_TEST_3_H, 2340)
            val durationMs = source.getLong(EXTRA_SELF_TEST_3_DURATION_MS, 4_000L)
            decisions.add(LaunchDecision.RunSelfTest3(mode, w, h, durationMs))
        }
        if (source.getBoolean(EXTRA_SELF_TEST_4, false)) {
            val mode = source.getString(EXTRA_SELF_TEST_4_MODE) ?: "all"
            decisions.add(LaunchDecision.RunSelfTest4(mode))
        }

        val roleExtra = source.getString(EXTRA_ROLE)
        if (roleExtra != null) {
            val role = if (roleExtra.equals("host", ignoreCase = true)) {
                DeviceRole.HOST_STANDBY
            } else {
                DeviceRole.CONTROLLER
            }
            decisions.add(LaunchDecision.SetRole(role))
        }

        if (source.getBoolean(EXTRA_OPEN_PAIRING_MODE, false)) {
            decisions.add(LaunchDecision.OpenPairingMode)
        }

        val connectTarget = source.getString(EXTRA_CONNECT_HOST)
        if (!connectTarget.isNullOrBlank()) {
            val host = connectTarget.substringBefore(':')
            val port = connectTarget.substringAfter(':', "45873").toIntOrNull() ?: 45873
            val force = source.getBoolean(EXTRA_FORCE_PAIRING, true)
            decisions.add(LaunchDecision.ConnectHost(host, port, force))
        }

        if (source.hasExtra(EXTRA_CONFIRM_SAS)) {
            val match = source.getBoolean(EXTRA_CONFIRM_SAS, true)
            decisions.add(LaunchDecision.ConfirmSas(match))
        }

        if (source.getBoolean(EXTRA_DISCONNECT, false)) {
            decisions.add(LaunchDecision.Disconnect)
        }

        if (source.getBoolean(EXTRA_DEVICE_CHECK, false)) {
            decisions.add(LaunchDecision.ShowDeviceCheck)
        }
        if (source.getBoolean(EXTRA_OPEN_DIAGNOSTICS, false)) {
            decisions.add(LaunchDecision.ShowDiagnostics)
        }
        if (source.getBoolean(EXTRA_OPEN_PAIRING, false)) {
            decisions.add(LaunchDecision.ShowPairingDialog)
        }
        if (source.getBoolean(EXTRA_OPEN_MIRROR, false)) {
            val w = source.getInt(
                MirrorActivity.EXTRA_CONTENT_WIDTH,
                AspectFitFrame.DEFAULT_CONTENT_WIDTH
            )
            val h = source.getInt(
                MirrorActivity.EXTRA_CONTENT_HEIGHT,
                AspectFitFrame.DEFAULT_CONTENT_HEIGHT
            )
            decisions.add(LaunchDecision.OpenMirror(w, h))
        }

        val localPort = if (source.hasExtra(EXTRA_UDP_LOCAL_PORT)) {
            source.getInt(EXTRA_UDP_LOCAL_PORT, 0)
        } else null
        val peerOverride = source.getString(EXTRA_UDP_PEER_OVERRIDE)
        if (localPort != null || !peerOverride.isNullOrBlank()) {
            val peerHost = peerOverride?.substringBefore(':')
            val peerPort = peerOverride?.substringAfter(':', "")?.toIntOrNull()
            decisions.add(LaunchDecision.ConfigureUdpBridge(localPort, peerHost, peerPort))
        }

        if (source.getBoolean(EXTRA_TONE_SOURCE, false)) {
            decisions.add(LaunchDecision.EnableToneSource(true))
        }
        if (source.getBoolean(EXTRA_FORCE_AAC, false)) {
            decisions.add(LaunchDecision.ForceAac(true))
        }
        if (source.getBoolean(EXTRA_SWAP_ROLES, false)) {
            decisions.add(LaunchDecision.SwapRoles)
        }
        if (source.getBoolean(EXTRA_SUBNET_SCAN, false)) {
            decisions.add(LaunchDecision.SubnetScan)
        }
        val scanQrPng = source.getString(EXTRA_SCAN_QR_PNG)
        if (!scanQrPng.isNullOrBlank()) {
            decisions.add(LaunchDecision.ScanQrPng(scanQrPng))
        }
        val qrHost = source.getString(EXTRA_DEBUG_QR_ADVERTISE_HOST)
        if (!qrHost.isNullOrBlank()) {
            decisions.add(LaunchDecision.DebugQrAdvertiseHost(qrHost))
        }
        val dbgNet = source.getString(EXTRA_DEBUG_NETWORK_MODE)
        if (!dbgNet.isNullOrBlank()) {
            decisions.add(
                LaunchDecision.DebugNetworkMode(
                    mode = dbgNet,
                    hotspotIp = source.getString(EXTRA_DEBUG_HOTSPOT_IP),
                    gatewayIp = source.getString(EXTRA_DEBUG_GATEWAY_IP)
                )
            )
        }

        return decisions
    }

    companion object {
        const val EXTRA_DEVICE_CHECK = "device_check"
        const val EXTRA_OPEN_DIAGNOSTICS = "open_diagnostics"
        const val EXTRA_OPEN_PAIRING = "open_pairing"
        const val EXTRA_OPEN_MIRROR = "open_mirror"
        const val EXTRA_SELF_TEST = "selftest"
        const val EXTRA_SELF_TEST_2 = "selftest2"
        const val EXTRA_SELF_TEST_2_KEEPALIVE_MS = "selftest2_keepalive_ms"
        const val EXTRA_SELF_TEST_3 = "selftest3"
        const val EXTRA_SELF_TEST_3_MODE = "selftest3_mode"
        const val EXTRA_SELF_TEST_3_W = "selftest3_w"
        const val EXTRA_SELF_TEST_3_H = "selftest3_h"
        const val EXTRA_SELF_TEST_3_DURATION_MS = "selftest3_duration_ms"
        const val EXTRA_SELF_TEST_4 = "selftest4"
        const val EXTRA_SELF_TEST_4_MODE = "selftest4_mode"
        const val EXTRA_ROLE = "role"
        const val EXTRA_OPEN_PAIRING_MODE = "open_pairing_mode"
        const val EXTRA_CONNECT_HOST = "connect_host"
        const val EXTRA_FORCE_PAIRING = "force_pairing"
        const val EXTRA_CONFIRM_SAS = "confirm_sas"
        const val EXTRA_DISCONNECT = "disconnect"
        const val EXTRA_UDP_LOCAL_PORT = "udp_local_port"
        const val EXTRA_UDP_PEER_OVERRIDE = "udp_peer_override"
        const val EXTRA_TONE_SOURCE = "tone_source"
        const val EXTRA_FORCE_AAC = "force_aac"
        const val EXTRA_SWAP_ROLES = "swap_roles"
        const val EXTRA_SUBNET_SCAN = "subnet_scan"
        const val EXTRA_SCAN_QR_PNG = "scan_qr_png"
        const val EXTRA_DEBUG_QR_ADVERTISE_HOST = "debug_qr_advertise_host"
        const val EXTRA_DEBUG_NETWORK_MODE = "debug_network_mode"
        const val EXTRA_DEBUG_HOTSPOT_IP = "debug_hotspot_ip"
        const val EXTRA_DEBUG_GATEWAY_IP = "debug_gateway_ip"
    }
}
