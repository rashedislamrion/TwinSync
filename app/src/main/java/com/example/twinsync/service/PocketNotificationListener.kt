package com.example.twinsync.service

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.example.twinsync.BuildConfig
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.notif.HostActionExecutor
import com.example.twinsync.notif.HostNotificationBridge
import com.example.twinsync.notif.NotifTypes
import com.example.twinsync.notif.NotificationCandidate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thin NotificationListenerService on the Host (pocket) phone.
 *
 * - May be bound by Android even when LinkService is stopped; delegates strictly to
 *   HostNotificationBridge, which forwards ONLY when connected and in Host role.
 * - Never persists notification content to disk or logs.
 * - Handles onListenerDisconnected -> requestRebind() for Android Go / OEM resilience.
 */
class PocketNotificationListener : NotificationListenerService(), HostActionExecutor {

    private data class ReplyActionHandle(
        val pendingIntent: PendingIntent,
        val remoteInput: RemoteInput
    )

    // Bounded 32-entry LRU cache of package -> app display label
    private val appLabelCache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_APP_LABEL_CACHE
        }
    }

    fun clearLabelCache() {
        synchronized(appLabelCache) {
            appLabelCache.clear()
        }
    }

    // Bounded 15-entry map of sbnKey -> RemoteInput reply action (in-memory only)
    private val replyActions = object : LinkedHashMap<String, ReplyActionHandle>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReplyActionHandle>?): Boolean {
            return size > MAX_REPLY_CACHE
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        isConnected = true
        _connectedFlow.value = true
        attachToActiveBridge()
    }

    override fun onListenerDisconnected() {
        isConnected = false
        _connectedFlow.value = false
        synchronized(replyActions) { replyActions.clear() }
        detachFromActiveBridge()
        if (instance === this) {
            instance = null
        }
        try {
            requestRebind(ComponentName(this, PocketNotificationListener::class.java))
        } catch (_: Exception) {
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val bridge = activeBridge() ?: return
        if (bridge.actionExecutor !== this) {
            bridge.actionExecutor = this
        }
        if (!bridge.isForwardingActive()) return

        val notif = sbn.notification ?: return
        val extras = notif.extras ?: Bundle.EMPTY

        val debugBypassOwn = BuildConfig.AUTOMATION &&
            extras.getBoolean(DEBUG_EXTRA_BYPASS_OWN_PKG, false)

        val title = extractTitle(extras)
        val body = extractBody(notif, extras)
        val flags = notif.flags

        val candidate = NotificationCandidate(
            key = sbn.key,
            pkg = sbn.packageName.orEmpty(),
            title = title,
            body = body,
            category = notif.category,
            isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0,
            isForegroundService = (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            isGroupSummary = (flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            isLocalOnly = (flags and Notification.FLAG_LOCAL_ONLY) != 0,
            debugBypassOwnPackage = debugBypassOwn
        )

        val replyHandle = extractReplyAction(notif)
        val appName = resolveAppLabel(candidate.pkg)
        val postTime = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()

        val forwardedId = bridge.onNotificationPosted(
            candidate = candidate,
            appName = appName,
            timeMs = postTime,
            hasReply = replyHandle != null
        )

        if (forwardedId != null) {
            synchronized(replyActions) {
                if (replyHandle != null) {
                    replyActions[sbn.key] = replyHandle
                } else {
                    replyActions.remove(sbn.key)
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        synchronized(replyActions) { replyActions.remove(sbn.key) }
        activeBridge()?.onNotificationRemoved(sbn.key)
    }

    override fun cancelNotificationByKey(sbnKey: String): Boolean {
        return try {
            cancelNotification(sbnKey)
            synchronized(replyActions) { replyActions.remove(sbnKey) }
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun sendInlineReply(sbnKey: String, replyText: String): Boolean {
        val handle = synchronized(replyActions) { replyActions[sbnKey] } ?: return false
        return try {
            val fillIn = Intent()
            val results = Bundle().apply {
                putCharSequence(handle.remoteInput.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(arrayOf(handle.remoteInput), fillIn, results)
            handle.pendingIntent.send(this, 0, fillIn)
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    override fun openOnHostMirrorHook(hostNotifId: Int): Byte {
        // Screen mirroring opens in Prompt 4; report not available cleanly for now.
        return NotifTypes.ACK_NOT_AVAILABLE
    }

    private fun activeBridge(): HostNotificationBridge? {
        if (BuildConfig.AUTOMATION) {
            debugHostBridgeOverride?.let { return it }
        }
        return (application as? TwinSyncApp)?.hostNotificationBridge
    }

    private fun attachToActiveBridge() {
        activeBridge()?.actionExecutor = this
    }

    private fun detachFromActiveBridge() {
        val bridge = activeBridge()
        if (bridge?.actionExecutor === this) {
            bridge.actionExecutor = null
        }
    }

    private fun extractTitle(extras: Bundle): String {
        val primary = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        if (!primary.isNullOrEmpty()) return primary
        return extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim().orEmpty()
    }

    private fun extractBody(notif: Notification, extras: Bundle): String {
        // For MessagingStyle notifications, extract the latest message text
        try {
            val messaging = NotificationCompat.MessagingStyle
                .extractMessagingStyleFromNotification(notif)
            val lastMsg = messaging?.messages?.lastOrNull()?.text?.toString()?.trim()
            if (!lastMsg.isNullOrEmpty()) return lastMsg
        } catch (_: Exception) {
        }

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        if (!bigText.isNullOrEmpty()) return bigText
        return extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
    }

    private fun extractReplyAction(notif: Notification): ReplyActionHandle? {
        val actions = notif.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs ?: continue
            val firstInput = inputs.firstOrNull() ?: continue
            val pi = action.actionIntent ?: continue
            return ReplyActionHandle(pi, firstInput)
        }
        return null
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank()) return "App"
        synchronized(appLabelCache) {
            appLabelCache[pkg]?.let { return it }
        }
        val resolved = try {
            val appInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(appInfo).toString().trim().ifBlank { pkg }
        } catch (_: Exception) {
            pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }.ifBlank { "App" }
        }
        synchronized(appLabelCache) {
            appLabelCache[pkg] = resolved
        }
        return resolved
    }

    companion object {
        private const val MAX_APP_LABEL_CACHE = 32
        private const val MAX_REPLY_CACHE = 15
        const val DEBUG_EXTRA_BYPASS_OWN_PKG = "twinsync_debug_test_notif"

        @Volatile
        var isConnected: Boolean = false
            private set

        private val _connectedFlow = MutableStateFlow(false)
        val connectedFlow: StateFlow<Boolean> = _connectedFlow.asStateFlow()

        @Volatile
        private var instance: PocketNotificationListener? = null

        fun getActiveInstance(): PocketNotificationListener? = instance

        @Volatile
        var debugHostBridgeOverride: HostNotificationBridge? = null
            set(value) {
                if (!BuildConfig.AUTOMATION) return
                field = value
                val inst = instance
                if (inst != null) {
                    if (value != null) {
                        value.actionExecutor = inst
                    } else {
                        (inst.application as? TwinSyncApp)?.hostNotificationBridge?.actionExecutor = inst
                    }
                }
            }
    }
}
