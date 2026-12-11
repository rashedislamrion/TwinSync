package com.example.twinsync.link

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.view.Surface
import android.view.WindowManager
import com.example.twinsync.BuildConfig
import com.example.twinsync.net.Capabilities
import com.example.twinsync.net.DiscoveredPeer

data class ConnectedPeerInfo(
    val deviceId: String,
    val displayName: String,
    val model: String,
    val appVersion: String,
    val role: Byte,
    val capabilities: Int,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val densityDpi: Int,
    val rotation: Int,
    val batteryPercent: Int,
    val screenOn: Boolean,
    val hostAddress: String,
    val port: Int,
    val transportLabel: String
)

sealed interface LinkState {
    data object Idle : LinkState

    data class Listening(
        val localIp: String?,
        val port: Int,
        val pairingModeSecondsLeft: Int? = null,
        val pairingLockedSecondsLeft: Int? = null
    ) : LinkState

    data class Discovering(
        val discoveredPeers: List<DiscoveredPeer> = emptyList(),
        val showTroubleshootHint: Boolean = false,
        val lastFailureReason: String? = null,
        val subnetScanning: Boolean = false
    ) : LinkState

    data class Connecting(
        val targetLabel: String
    ) : LinkState

    data class Pairing(
        val sasCode: String,
        val peerLabel: String,
        val isHost: Boolean,
        val localConfirmed: Boolean
    ) : LinkState

    data class Authenticating(
        val peerLabel: String
    ) : LinkState

    data class Connected(
        val peer: ConnectedPeerInfo,
        val rttMs: Int
    ) : LinkState

    data class Reconnecting(
        val attempt: Int,
        val nextRetrySeconds: Int,
        val waitingForWifi: Boolean,
        val lastFailureReason: String? = null
    ) : LinkState

    data class Failed(
        val reason: String
    ) : LinkState
}

data class RoleConflictInfo(
    val peerName: String,
    val sharedRole: Byte
)

data class LocalDeviceSnapshot(
    val displayName: String,
    val model: String,
    val appVersion: String,
    val capabilities: Int,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val densityDpi: Int,
    val rotation: Int,
    val batteryPercent: Int
)

interface LocalDeviceProvider {
    fun snapshot(): LocalDeviceSnapshot
}

class AndroidLocalDeviceProvider(
    context: Context
) : LocalDeviceProvider {

    private val appContext = context.applicationContext

    override fun snapshot(): LocalDeviceSnapshot {
        val dm = appContext.resources.displayMetrics
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val (w, h, rot) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            val displayRot = try {
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.rotation ?: Surface.ROTATION_0
            } catch (_: Exception) {
                Surface.ROTATION_0
            }
            Triple(bounds.width(), bounds.height(), displayRot)
        } else {
            Triple(dm.widthPixels, dm.heightPixels, Surface.ROTATION_0)
        }

        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 } ?: -1

        val model = Build.MODEL.orEmpty().ifBlank { "Android Device" }
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val displayName = if (manufacturer.isNotBlank() &&
            !model.startsWith(manufacturer, ignoreCase = true)
        ) {
            "${manufacturer.replaceFirstChar { it.uppercase() }} $model"
        } else {
            model
        }

        return LocalDeviceSnapshot(
            displayName = displayName.take(48),
            model = model.take(48),
            appVersion = BuildConfig.VERSION_NAME,
            capabilities = Capabilities.NOTIFICATIONS or
                Capabilities.SCREEN_MIRROR or
                Capabilities.AUDIO_CAPTURE or
                Capabilities.REMOTE_TOUCH,
            screenWidthPx = w,
            screenHeightPx = h,
            densityDpi = dm.densityDpi,
            rotation = rot,
            batteryPercent = battery
        )
    }
}

class StaticLocalDeviceProvider(
    private val snapshotValue: LocalDeviceSnapshot
) : LocalDeviceProvider {
    override fun snapshot(): LocalDeviceSnapshot = snapshotValue
}
