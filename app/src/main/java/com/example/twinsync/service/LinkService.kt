package com.example.twinsync.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.twinsync.R
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import com.example.twinsync.notif.AndroidAlertPoster
import com.example.twinsync.ui.MainActivity
import com.example.twinsync.ui.model.DeviceRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * ForegroundService (connectedDevice) owning the active lifecycle of LinkEngine.
 *
 * - START_STICKY: restores the last persisted role if restarted by Android.
 * - Updates its low-importance silent notification strictly on LinkState transitions.
 * - Holds NO CPU wakelock; holds a low-latency WifiLock ONLY while LinkState is Connected
 *   and releases it immediately on disconnect or service stop.
 * - Does not stop when the user swipes the task away (onTaskRemoved).
 */
class LinkService : Service() {

    private lateinit var app: TwinSyncApp
    private lateinit var linkEngine: LinkEngine
    private lateinit var nm: NotificationManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastStatusLine: String? = null
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        app = application as TwinSyncApp
        linkEngine = app.linkEngine
        nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        AndroidAlertPoster.ensureChannels(this)

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiLock = createWifiLock(wm)

        serviceScope.launch {
            linkEngine.state.collect { state ->
                syncWifiLock(connected = state is LinkState.Connected)
                updateForegroundNotification(state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val targetRole = when (action) {
            ACTION_START_HOST -> DeviceRole.HOST_STANDBY
            ACTION_START_CONTROLLER -> DeviceRole.CONTROLLER
            else -> app.prefs.getLastRole()
        }

        // Android 8+ requires startForeground() to be called promptly for every startForegroundService(),
        // even if the service is about to stop immediately (prevents ForegroundServiceDidNotStartInTimeException).
        if (!foregroundStarted) {
            if (!ensureForeground(linkEngine.state.value, targetRole)) {
                stopAndCleanup()
                return START_NOT_STICKY
            }
        }

        if (action == ACTION_STOP) {
            stopAndCleanup()
            return START_NOT_STICKY
        }

        app.prefs.setLastRole(targetRole)

        when (targetRole) {
            DeviceRole.HOST_STANDBY -> {
                if (!linkEngine.isHostStartingOrActive()) {
                    linkEngine.startHostStandby()
                }
            }
            DeviceRole.CONTROLLER -> {
                if (!linkEngine.isControllerStartingOrActive()) {
                    linkEngine.startController()
                }
            }
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep LinkService & notification bridge alive; cleanly end any active controller stream
        val phase = app.streamCoordinator.phase.value
        if (linkEngine.isControllerMode() && (phase is com.example.twinsync.stream.StreamUiPhase.Live || phase is com.example.twinsync.stream.StreamUiPhase.Requesting)) {
            app.streamCoordinator.stopStreamFromController(sendStopControl = true)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _isRunning.value = false
        foregroundStarted = false
        releaseWifiLock()
        serviceScope.cancel()
        linkEngine.stopSession()
        try {
            nm.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun stopAndCleanup() {
        foregroundStarted = false
        serviceScope.cancel()
        releaseWifiLock()
        linkEngine.stopSession()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        try {
            nm.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun ensureForeground(state: LinkState, fallbackRole: DeviceRole): Boolean {
        val line = formatStatusLine(state, fallbackRole)
        lastStatusLine = line
        val notification = buildStatusNotification(line)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
            _isRunning.value = true
            true
        } catch (_: SecurityException) {
            false
        } catch (e: RuntimeException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                false
            } else {
                throw e
            }
        }
    }

    private fun updateForegroundNotification(state: LinkState) {
        if (!foregroundStarted) return
        val line = formatStatusLine(state, app.prefs.getLastRole())
        if (line == lastStatusLine) return
        lastStatusLine = line
        try {
            nm.notify(NOTIFICATION_ID, buildStatusNotification(line))
        } catch (_: SecurityException) {
        }
    }

    private fun buildStatusNotification(statusLine: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            1001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, LinkService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1002,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, AndroidAlertPoster.CHANNEL_LINK_STATUS)
            .setSmallIcon(R.drawable.ic_twinsync_status)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusLine)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun formatStatusLine(state: LinkState, roleHint: DeviceRole): String {
        val isHost = when {
            linkEngine.isHostMode() -> true
            linkEngine.isControllerMode() -> false
            else -> roleHint == DeviceRole.HOST_STANDBY
        }
        val prefix = if (isHost) "Pocket host" else "Controller"

        return when (state) {
            is LinkState.Connected -> "$prefix . Connected to ${state.peer.displayName}"
            is LinkState.Listening -> {
                val pairSec = state.pairingModeSecondsLeft
                if (pairSec != null) {
                    "$prefix . Pairing mode (${pairSec}s)"
                } else {
                    "$prefix . Standby"
                }
            }
            is LinkState.Discovering -> "$prefix . Searching"
            is LinkState.Connecting -> "$prefix . Connecting"
            is LinkState.Pairing -> "$prefix . Verifying pairing"
            is LinkState.Authenticating -> "$prefix . Authenticating"
            is LinkState.Reconnecting -> {
                if (state.waitingForWifi) "$prefix . Waiting for Wi-Fi"
                else "$prefix . Reconnecting"
            }
            is LinkState.Failed -> "$prefix . Disconnected"
            LinkState.Idle -> "$prefix . Idle"
        }
    }

    @Suppress("DEPRECATION")
    private fun createWifiLock(wm: WifiManager?): WifiManager.WifiLock? {
        if (wm == null) return null
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        return try {
            wm.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                setReferenceCounted(false)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun syncWifiLock(connected: Boolean) {
        val lock = wifiLock ?: return
        try {
            if (connected) {
                if (!lock.isHeld) lock.acquire()
            } else {
                if (lock.isHeld) lock.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        val lock = wifiLock ?: return
        try {
            if (lock.isHeld) lock.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val NOTIFICATION_ID = 10_001
        const val ACTION_START_HOST = "com.example.twinsync.action.START_HOST"
        const val ACTION_START_CONTROLLER = "com.example.twinsync.action.START_CONTROLLER"
        const val ACTION_STOP = "com.example.twinsync.action.STOP_LINK_SERVICE"
        private const val WIFI_LOCK_TAG = "TwinSync:LinkWifiLock"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun startForRole(context: Context, role: DeviceRole): Boolean {
            val intent = Intent(context, LinkService::class.java).apply {
                action = if (role == DeviceRole.HOST_STANDBY) {
                    ACTION_START_HOST
                } else {
                    ACTION_START_CONTROLLER
                }
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (_: SecurityException) {
                false
            } catch (e: RuntimeException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    false
                } else {
                    throw e
                }
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, LinkService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
