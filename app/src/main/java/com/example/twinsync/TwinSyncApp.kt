package com.example.twinsync

import android.app.Application
import com.example.twinsync.crypto.PairingKeyStore
import com.example.twinsync.link.AndroidLocalDeviceProvider
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.net.NetworkBinder
import com.example.twinsync.net.WifiDirectTransport
import com.example.twinsync.net.WifiLanTransport
import com.example.twinsync.notif.AndroidAlertPoster
import com.example.twinsync.notif.HostNotificationBridge
import com.example.twinsync.notif.NotificationBridgeReceiver
import com.example.twinsync.notif.TwinSyncPrefs
import com.example.twinsync.stream.StreamCoordinator

class TwinSyncApp : Application() {

    lateinit var prefs: TwinSyncPrefs
        private set

    lateinit var keyStore: PairingKeyStore
        private set

    lateinit var networkBinder: NetworkBinder
        private set

    lateinit var wifiLanTransport: WifiLanTransport
        private set

    private var wifiDirectTransport: WifiDirectTransport? = null

    lateinit var linkEngine: LinkEngine
        private set

    lateinit var alertPoster: AndroidAlertPoster
        private set

    lateinit var hostNotificationBridge: HostNotificationBridge
        private set

    lateinit var notificationBridgeReceiver: NotificationBridgeReceiver
        private set

    lateinit var streamCoordinator: StreamCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        com.example.twinsync.diag.CrashReporter.install(this)
        prefs = TwinSyncPrefs(this)
        keyStore = PairingKeyStore(this)
        networkBinder = NetworkBinder(this)
        wifiLanTransport = WifiLanTransport(this, networkBinder)
        linkEngine = LinkEngine(
            keyStore = keyStore,
            initialTransport = wifiLanTransport,
            localDeviceProvider = AndroidLocalDeviceProvider(this)
        )
        alertPoster = AndroidAlertPoster(
            context = this,
            hideMessageTextProvider = { prefs.isHideMessageText() }
        )
        hostNotificationBridge = HostNotificationBridge(
            linkEngine = linkEngine,
            muteStore = prefs,
            ownPackage = packageName
        )
        notificationBridgeReceiver = NotificationBridgeReceiver(
            linkEngine = linkEngine,
            muteStore = prefs,
            alertPresenter = alertPoster
        )
        streamCoordinator = StreamCoordinator(
            context = this,
            linkEngine = linkEngine,
            networkBinder = networkBinder
        )
        networkBinder.onNetworkChanged = { available ->
            linkEngine.onWifiNetworkChanged(available)
        }
        linkEngine.onBeforeRoleSwap = {
            streamCoordinator.stopActiveStreamForRoleSwap()
        }
        linkEngine.onRoleChanged = { isHost ->
            val newRole = if (isHost) {
                com.example.twinsync.ui.model.DeviceRole.HOST_STANDBY
            } else {
                com.example.twinsync.ui.model.DeviceRole.CONTROLLER
            }
            prefs.setLastRole(newRole)
        }
        networkBinder.start()
    }

    fun setWifiDirectEnabled(enabled: Boolean) {
        if (enabled) {
            val direct = wifiDirectTransport ?: WifiDirectTransport(this).also {
                wifiDirectTransport = it
            }
            linkEngine.setTransport(direct, wifiDirect = true)
        } else {
            linkEngine.setTransport(wifiLanTransport, wifiDirect = false)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val phase = streamCoordinator.phase.value
        // Only trim when no stream is active, never touch buffers of an active stream
        if (phase is com.example.twinsync.stream.StreamUiPhase.Standby) {
            com.example.twinsync.service.PocketNotificationListener.getActiveInstance()?.clearLabelCache()
        }
    }

    override fun onTerminate() {
        streamCoordinator.close()
        hostNotificationBridge.close()
        notificationBridgeReceiver.close()
        networkBinder.stop()
        linkEngine.stop()
        super.onTerminate()
    }
}
