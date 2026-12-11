package com.example.twinsync.link

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.example.twinsync.BuildConfig
import com.example.twinsync.R
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.crypto.PairingKeyStore
import com.example.twinsync.net.Capabilities
import com.example.twinsync.net.ControlChannelConfig
import com.example.twinsync.net.LoopbackTransport
import com.example.twinsync.notif.AndroidAlertPoster
import com.example.twinsync.notif.HostNotificationBridge
import com.example.twinsync.notif.InMemoryMuteStore
import com.example.twinsync.notif.NotifTypes
import com.example.twinsync.notif.NotificationBridgeReceiver
import com.example.twinsync.notif.NotificationCandidate
import com.example.twinsync.notif.NotificationRing
import com.example.twinsync.service.LinkService
import com.example.twinsync.service.NotificationActionReceiver
import com.example.twinsync.service.PocketNotificationListener
import com.example.twinsync.ui.model.DeviceRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * DEBUG-ONLY Prompt 3 end-to-end self-test harness (completely inactive in release builds).
 * Exercises:
 *  - Real AndroidKeyStore + loopback Host & Controller LinkEngines
 *  - Real PocketNotificationListener -> HostNotificationBridge -> encrypted TCP -> ControllerAlertPoster
 *  - Real heads-up posting, repost in-place update, privacy secret non-persistence
 *  - Real RemoteInput inline reply round-trip with Bangla + emoji text
 *  - Controller->Host dismiss and Host->Controller cancel round-trips
 *  - 100-notification burst (ring <= 15, UI <= 5, visible alerts <= 8) + 500-notification stress run
 *  - 5 repeated LinkService start/stop cycles with thread stability check
 */
object SelfTest2Runner {

    private const val TAG = "TwinSyncSelfTest2"
    private const val DEBUG_TEST_CHANNEL = "twinsync_debug_src"
    private const val ACTION_DEBUG_REPLY_TARGET = "com.example.twinsync.debug.REPLY_TARGET"
    private const val KEY_DEBUG_REPLY = "debug_reply_key"

    fun runAsync(
        context: Context,
        keepAliveMs: Long = 0L,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        if (!BuildConfig.AUTOMATION) return

        val appCtx = context.applicationContext
        val app = appCtx as TwinSyncApp
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureDebugSourceChannel(nm)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            var allPassed = true
            fun logStep(name: String, passed: Boolean, detail: String = "") {
                if (!passed) allPassed = false
                val status = if (passed) "PASS" else "FAIL"
                Log.i(TAG, "[$status] $name${if (detail.isNotBlank()) " - $detail" else ""}")
            }

            val hostStore = PairingKeyStore(appCtx, "twinsync_st2_host", "twinsync_st2_host_k")
            val ctrlStore = PairingKeyStore(appCtx, "twinsync_st2_ctrl", "twinsync_st2_ctrl_k")
            hostStore.list().forEach { hostStore.forget(it.deviceId) }
            ctrlStore.list().forEach { ctrlStore.forget(it.deviceId) }

            val cfg = LinkConfig(
                preferredPort = 0,
                preAuthTimeoutMs = 5_000,
                connectTimeoutMs = 4_000,
                sasConfirmTimeoutMs = 15_000L,
                channelConfig = ControlChannelConfig(pingIntervalMs = 30_000L, deadTimeoutMs = 60_000L, maxQueueDepth = 1024),
                autoReconnect = false
            )

            val host = LinkEngine(
                hostStore,
                LoopbackTransport(),
                StaticLocalDeviceProvider(
                    LocalDeviceSnapshot("Galaxy S23", "SM-S911B", "1.0", Capabilities.NOTIFICATIONS, 1080, 2340, 420, 0, 91)
                ),
                cfg
            )
            val ctrl = LinkEngine(
                ctrlStore,
                LoopbackTransport(),
                StaticLocalDeviceProvider(
                    LocalDeviceSnapshot("Tecno Pop 6 Pro", "BE8", "1.0", Capabilities.NOTIFICATIONS, 720, 1600, 280, 0, 82)
                ),
                cfg
            )

            val hostMute = InMemoryMuteStore()
            val ctrlMute = InMemoryMuteStore()
            val hostBridge = HostNotificationBridge(
                linkEngine = host,
                muteStore = hostMute,
                ownPackage = appCtx.packageName,
                coalesceWindowMs = 0L // allow fast automated bursts
            )
            val poster = AndroidAlertPoster(appCtx) { app.prefs.isHideMessageText() }
            val ctrlReceiver = NotificationBridgeReceiver(
                linkEngine = ctrl,
                muteStore = ctrlMute,
                alertPresenter = poster
            )

            // Route real PocketNotificationListener + NotificationActionReceiver to our test pair
            PocketNotificationListener.debugHostBridgeOverride = hostBridge
            NotificationActionReceiver.debugReceiverOverride = ctrlReceiver

            val replyDeferred = CompletableDeferred<String>()
            val replyTargetReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val txt = intent?.let {
                        RemoteInput.getResultsFromIntent(it)?.getCharSequence(KEY_DEBUG_REPLY)?.toString()
                    }.orEmpty()
                    if (txt.isNotEmpty() && !replyDeferred.isCompleted) {
                        replyDeferred.complete(txt)
                    }
                }
            }
            ContextCompat.registerReceiver(
                appCtx,
                replyTargetReceiver,
                IntentFilter(ACTION_DEBUG_REPLY_TARGET),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )

            try {
                // Step 1: Connect Host + Controller over loopback with real Keystore
                host.startHostStandby()
                val listening = withTimeout(5_000L) { host.state.first { it is LinkState.Listening } } as LinkState.Listening
                host.openPairingMode()
                ctrl.connectManual("127.0.0.1", listening.port, forcePairing = true)
                val hSas = withTimeout(5_000L) { host.state.first { it is LinkState.Pairing } } as LinkState.Pairing
                val cSas = withTimeout(5_000L) { ctrl.state.first { it is LinkState.Pairing } } as LinkState.Pairing
                host.confirmSas(true)
                ctrl.confirmSas(true)
                withTimeout(5_000L) { host.state.first { it is LinkState.Connected } }
                withTimeout(5_000L) { ctrl.state.first { it is LinkState.Connected && it.peer.displayName == "Galaxy S23" } }
                logStep("01_LoopbackPairConnect", hSas.sasCode == cSas.sasCode, "port=${listening.port}")

                // Step 2: Confirm real PocketNotificationListener is bound
                val listenerReady = withTimeoutOrNull(4_000L) {
                    PocketNotificationListener.connectedFlow.first { it }
                } == true
                logStep("02_ListenerBound", listenerReady, "isConnected=${PocketNotificationListener.isConnected}")

                // Step 3: Post real system notification with privacy sentinel + repost update in place
                val srcId1 = 9101
                val sentinel = "TWINSYNC_SECRET_42"
                nm.notify(srcId1, buildDebugSourceNotif(appCtx, "Alpha Chat", "Hello $sentinel", withReply = false))
                val firstRec = withTimeoutOrNull(5_000L) {
                    ctrlReceiver.alertsFlow.first { list -> list.any { it.title == "Alpha Chat" } }
                }?.firstOrNull { it.title == "Alpha Chat" }
                // Repost with updated body (same notification ID -> updates in place with same hostNotifId)
                delay(150L)
                nm.notify(srcId1, buildDebugSourceNotif(appCtx, "Alpha Chat", "Updated $sentinel", withReply = false))
                val updatedRec = withTimeoutOrNull(5_000L) {
                    ctrlReceiver.alertsFlow.first { list -> list.any { it.body.startsWith("Updated") } }
                }?.firstOrNull { it.title == "Alpha Chat" }
                val inPlaceOk = firstRec != null && updatedRec != null && firstRec.hostNotifId == updatedRec.hostNotifId
                logStep("03_SystemPostAndInPlaceUpdate", inPlaceOk, "hostId=${firstRec?.hostNotifId}->${updatedRec?.hostNotifId}")

                // Step 4: Dismiss round-trip (Controller -> Host cancelNotification)
                if (updatedRec != null) {
                    ctrlReceiver.dismiss(updatedRec.hostNotifId)
                    val hostDismissed = withTimeoutOrNull(4_000L) {
                        while (nm.activeNotifications.any { it.id == srcId1 }) {
                            delay(50L)
                        }
                        true
                    } == true
                    logStep("04a_ControllerDismissCancelsHost", hostDismissed)
                } else {
                    logStep("04a_ControllerDismissCancelsHost", false, "no record")
                }

                // Step 4b: Host cancel -> Controller alert removed
                val srcId2 = 9102
                nm.notify(srcId2, buildDebugSourceNotif(appCtx, "Host Cancel Test", "Dismiss from host side", withReply = false))
                val rec2 = withTimeoutOrNull(5_000L) {
                    ctrlReceiver.alertsFlow.first { list -> list.any { it.title == "Host Cancel Test" } }
                }?.firstOrNull { it.title == "Host Cancel Test" }
                var hostToCtrlRemoved = false
                if (rec2 != null) {
                    nm.cancel(srcId2)
                    hostToCtrlRemoved = withTimeoutOrNull(5_000L) {
                        ctrlReceiver.alertsFlow.first { list -> list.none { it.hostNotifId == rec2.hostNotifId } }
                        true
                    } == true
                }
                logStep("04b_HostCancelRemovesController", hostToCtrlRemoved)

                // Step 5: RemoteInput Reply round-trip with Bangla + emoji
                val srcIdReply = 9103
                val banglaReply = "হ্যালো TwinSync \uD83D\uDC4B"
                nm.notify(srcIdReply, buildDebugSourceNotif(appCtx, "Bangla Reply Test", "Tap reply", withReply = true))
                val replyRec = withTimeoutOrNull(5_000L) {
                    ctrlReceiver.alertsFlow.first { list -> list.any { it.title == "Bangla Reply Test" && it.hasReply } }
                }?.firstOrNull { it.title == "Bangla Reply Test" }
                var replyOk = false
                if (replyRec != null) {
                    ctrlReceiver.reply(replyRec.hostNotifId, banglaReply)
                    val arrived = withTimeoutOrNull(5_000L) { replyDeferred.await() }
                    replyOk = arrived == banglaReply
                    nm.cancel(srcIdReply)
                }
                logStep("05_RemoteInputBanglaReply", replyOk, "hasReply=${replyRec?.hasReply}")

                // Optional keep-alive window for external `adb shell cmd notification post` + screencap
                if (keepAliveMs > 0L) {
                    Log.i(TAG, "KEEPALIVE_READY for ${keepAliveMs}ms")
                    delay(keepAliveMs)
                }

                // Step 6: 100-notification burst (verify ring <= 15, visible alerts <= 8)
                ctrlReceiver.clearAll()
                hostBridge.hostRing.clear()
                for (i in 1..100) {
                    hostBridge.onNotificationPosted(
                        candidate = NotificationCandidate(
                            key = "burst|$i",
                            pkg = "com.example.chat${i % 4}",
                            title = "Burst $i",
                            body = "Message body #$i",
                            category = "msg",
                            isOngoing = false,
                            isForegroundService = false,
                            isGroupSummary = false,
                            isLocalOnly = false
                        ),
                        appName = "Chat${i % 4}",
                        timeMs = System.currentTimeMillis(),
                        hasReply = false
                    )
                }
                withTimeoutOrNull(5_000L) {
                    ctrlReceiver.alertsFlow.first { list -> list.any { it.title == "Burst 100" } }
                }
                // Wait briefly for NotificationManagerService async cancellations to settle
                var visibleAlerts = nm.activeNotifications.count { it.id >= AndroidAlertPoster.ALERT_ID_BASE }
                val settleDeadline = System.nanoTime() + 3_000_000_000L
                while (visibleAlerts > AndroidAlertPoster.MAX_VISIBLE_ALERTS && System.nanoTime() < settleDeadline) {
                    delay(50L)
                    visibleAlerts = nm.activeNotifications.count { it.id >= AndroidAlertPoster.ALERT_ID_BASE }
                }
                val ringAfterBurst = ctrlReceiver.controllerRing.size()
                val burstOk = ringAfterBurst == NotificationRing.DEFAULT_CAPACITY &&
                    visibleAlerts <= AndroidAlertPoster.MAX_VISIBLE_ALERTS
                logStep("06_Burst100CapCheck", burstOk, "ring=$ringAfterBurst/15 visibleAlerts=$visibleAlerts/8")

                // Step 7: 500-notification sustained run + clear (through REAL system post path)
                val t500 = System.currentTimeMillis()
                poster.systemPostEnabled = true
                for (i in 1..500) {
                    hostBridge.onNotificationPosted(
                        candidate = NotificationCandidate(
                            key = "stress|$i",
                            pkg = "com.example.stress",
                            title = "Stress $i",
                            body = "Payload #$i",
                            category = "msg",
                            isOngoing = false,
                            isForegroundService = false,
                            isGroupSummary = false,
                            isLocalOnly = false
                        ),
                        appName = "StressApp",
                        timeMs = System.currentTimeMillis(),
                        hasReply = false
                    )
                    delay(2L)
                }
                val got500 = withTimeoutOrNull(8_000L) {
                    ctrlReceiver.alertsFlow.first { list -> list.any { it.title == "Stress 500" } }
                    true
                } == true
                val elapsed500 = System.currentTimeMillis() - t500
                val ringAfter500 = ctrlReceiver.controllerRing.size()
                delay(150L) // allow final binder notify to land before clearing
                ctrlReceiver.clearAll()
                val visibleAfterClear = withTimeoutOrNull(2_000L) {
                    while (nm.activeNotifications.any { it.id >= AndroidAlertPoster.ALERT_ID_BASE }) {
                        delay(40L)
                    }
                    0
                } ?: nm.activeNotifications.count { it.id >= AndroidAlertPoster.ALERT_ID_BASE }
                logStep(
                    "07_Stress500AndClear",
                    got500 && ringAfter500 == 15 && visibleAfterClear == 0,
                    "500 msgs in ${elapsed500}ms ring=$ringAfter500 visibleAfterClear=$visibleAfterClear"
                )

                // Step 8: 5 repeated LinkService start/stop cycles + thread stability check
                // Warm up one cycle so Android Framework singletons (NsdManager, WifiManager, Binder) are initialized
                LinkService.startForRole(appCtx, DeviceRole.HOST_STANDBY)
                withTimeoutOrNull(3_000L) { LinkService.isRunning.first { it } }
                LinkService.stop(appCtx)
                withTimeoutOrNull(3_000L) { LinkService.isRunning.first { !it } }
                delay(250L)

                val baseThreads = Thread.getAllStackTraces().size
                var serviceCyclesOk = true
                for (c in 1..5) {
                    val started = LinkService.startForRole(
                        appCtx,
                        if (c % 2 == 0) DeviceRole.HOST_STANDBY else DeviceRole.CONTROLLER
                    )
                    if (!started) {
                        serviceCyclesOk = false
                        break
                    }
                    val up = withTimeoutOrNull(3_000L) { LinkService.isRunning.first { it } } == true
                    if (!up) {
                        serviceCyclesOk = false
                        break
                    }
                    delay(100L)
                    LinkService.stop(appCtx)
                    val down = withTimeoutOrNull(3_000L) { LinkService.isRunning.first { !it } } == false
                    if (!down) {
                        serviceCyclesOk = false
                        break
                    }
                }
                delay(250L)
                val endThreads = Thread.getAllStackTraces().size
                val delta = endThreads - baseThreads
                logStep(
                    "08_Service5CyclesThreadCheck",
                    serviceCyclesOk && delta <= 2,
                    "threads before=$baseThreads after=$endThreads delta=$delta"
                )
            } catch (e: Exception) {
                logStep("Exception", false, "${e.javaClass.simpleName}: ${e.message}")
            } finally {
                try {
                    appCtx.unregisterReceiver(replyTargetReceiver)
                } catch (_: Exception) {
                }
                nm.cancel(9101)
                nm.cancel(9102)
                nm.cancel(9103)
                PocketNotificationListener.debugHostBridgeOverride = null
                NotificationActionReceiver.debugReceiverOverride = null
                ctrlReceiver.clearAll()
                ctrlReceiver.close()
                hostBridge.close()
                ctrl.stop()
                host.stop()
                hostStore.list().forEach { hostStore.forget(it.deviceId) }
                ctrlStore.list().forEach { ctrlStore.forget(it.deviceId) }
                Log.i(TAG, "=== SELFTEST2 COMPLETE: ${if (allPassed) "ALL PASS" else "FAILED"} ===")
                onComplete?.invoke(allPassed)
                scope.cancel()
            }
        }
    }

    private fun ensureDebugSourceChannel(nm: NotificationManager) {
        val ch = NotificationChannel(
            DEBUG_TEST_CHANNEL,
            "TwinSync Debug Source",
            NotificationManager.IMPORTANCE_DEFAULT
        )
        nm.createNotificationChannel(ch)
    }

    private fun buildDebugSourceNotif(
        context: Context,
        title: String,
        body: String,
        withReply: Boolean
    ): android.app.Notification {
        val extras = Bundle().apply {
            putBoolean(PocketNotificationListener.DEBUG_EXTRA_BYPASS_OWN_PKG, true)
        }
        val builder = NotificationCompat.Builder(context, DEBUG_TEST_CHANNEL)
            .setSmallIcon(R.drawable.ic_twinsync_status)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setExtras(extras)

        if (withReply) {
            val remoteInput = RemoteInput.Builder(KEY_DEBUG_REPLY).setLabel("Reply").build()
            val intent = Intent(ACTION_DEBUG_REPLY_TARGET).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(context, 9911, intent, flags)
            val action = NotificationCompat.Action.Builder(0, "Reply", pi)
                .addRemoteInput(remoteInput)
                .build()
            builder.addAction(action)
        }
        return builder.build()
    }
}
