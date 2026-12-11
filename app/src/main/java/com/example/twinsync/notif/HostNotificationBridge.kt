package com.example.twinsync.notif

import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

interface HostActionExecutor {
    fun cancelNotificationByKey(sbnKey: String): Boolean
    fun sendInlineReply(sbnKey: String, replyText: String): Boolean
    fun openOnHostMirrorHook(hostNotifId: Int): Byte = NotifTypes.ACK_NOT_AVAILABLE
}

/**
 * Host-side notification bridge linking PocketNotificationListener with LinkEngine.
 *
 * Strictly forwards ONLY when (a) LinkEngine is CONNECTED and (b) local role is Host.
 * Otherwise drops immediately without modifying the ring or queueing to disk.
 * On reconnect/connect as Host, replays up to 5 ring entries newer than 30 minutes
 * oldest-first with isReplay=true.
 */
class HostNotificationBridge(
    private val linkEngine: LinkEngine,
    private val muteStore: MuteStore,
    ownPackage: String,
    val hostRing: NotificationRing = NotificationRing(),
    coalesceWindowMs: Long = NotificationFilter.DEFAULT_COALESCE_WINDOW_MS
) {
    val filter = NotificationFilter(
        ownPackage = ownPackage,
        isMuted = { pkg -> muteStore.isMuted(pkg) },
        coalesceWindowMs = coalesceWindowMs
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val nextId = AtomicInteger(1)
    private val wasConnectedAsHost = AtomicBoolean(false)

    @Volatile
    var actionExecutor: HostActionExecutor? = null

    private var unregisterActions: (() -> Unit)? = null

    init {
        unregisterActions = linkEngine.dispatcher.registerRange(
            NotifTypes.NOTIF_ACTION.toInt()..NotifTypes.MUTE_APP.toInt()
        ) { msg ->
            if (!linkEngine.isHostMode()) return@registerRange
            when (msg.type) {
                NotifTypes.NOTIF_ACTION -> handleControllerAction(msg.payload)
                NotifTypes.MUTE_APP -> handleMuteApp(msg.payload)
            }
        }

        scope.launch {
            linkEngine.state.collect { state ->
                val nowConnectedAsHost = state is LinkState.Connected && linkEngine.isHostMode()
                val prev = wasConnectedAsHost.getAndSet(nowConnectedAsHost)
                if (nowConnectedAsHost && !prev) {
                    replayRecentToController()
                }
            }
        }
    }

    /**
     * Evaluates and forwards a posted notification from the host's status bar.
     * Returns the assigned hostNotifId if forwarded, or null if dropped.
     */
    fun onNotificationPosted(
        candidate: NotificationCandidate,
        appName: String,
        timeMs: Long,
        hasReply: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Int? {
        if (!isForwardingActive()) return null

        val decision = filter.evaluate(candidate, nowMs)
        if (!decision.allow) return null

        val hostNotifId = hostRing.findIdByKey(candidate.key) ?: nextId.getAndIncrement()
        val safePkg = Utf8Truncator.truncate(candidate.pkg, Utf8Truncator.MAX_PKG_BYTES)
        val safeApp = Utf8Truncator.truncate(appName.ifBlank { safePkg }, Utf8Truncator.MAX_APP_NAME_BYTES)
        val safeTitle = Utf8Truncator.truncate(candidate.title, Utf8Truncator.MAX_TITLE_BYTES)
        val safeBody = Utf8Truncator.truncate(candidate.body, Utf8Truncator.MAX_BODY_BYTES)

        val record = NotifRecord(
            hostNotifId = hostNotifId,
            pkg = safePkg,
            appName = safeApp,
            title = safeTitle,
            body = safeBody,
            timeMs = timeMs,
            isCall = decision.isCall,
            hasReply = hasReply,
            isReplay = false
        )
        hostRing.put(record, sbnKey = candidate.key)

        var flags = 0
        if (decision.isCall) flags = flags or NotifTypes.FLAG_IS_CALL
        if (hasReply) flags = flags or NotifTypes.FLAG_HAS_REPLY

        val wire = NotifPostedMessage(
            hostNotifId = hostNotifId,
            pkg = safePkg,
            appName = safeApp,
            title = safeTitle,
            body = safeBody,
            timeMs = timeMs,
            flags = flags
        ).encode()
        linkEngine.send(NotifTypes.NOTIF_POSTED, wire, critical = decision.isCall)
        return hostNotifId
    }

    fun onNotificationRemoved(sbnKey: String) {
        filter.onRemoved(sbnKey)
        val removedId = hostRing.removeByKey(sbnKey) ?: return
        if (isForwardingActive()) {
            linkEngine.send(
                NotifTypes.NOTIF_REMOVED,
                NotifRemovedMessage(removedId).encode(),
                critical = false
            )
        }
    }

    fun replayRecentToController(nowMs: Long = System.currentTimeMillis()) {
        if (!isForwardingActive()) return
        val recent = hostRing.recentForReplay(maxCount = 5, maxAgeMs = REPLAY_MAX_AGE_MS, nowMs = nowMs)
        for (item in recent) {
            var flags = NotifTypes.FLAG_IS_REPLAY
            if (item.isCall) flags = flags or NotifTypes.FLAG_IS_CALL
            if (item.hasReply) flags = flags or NotifTypes.FLAG_HAS_REPLY

            val wire = NotifPostedMessage(
                hostNotifId = item.hostNotifId,
                pkg = item.pkg,
                appName = item.appName,
                title = item.title,
                body = item.body,
                timeMs = item.timeMs,
                flags = flags
            ).encode()
            linkEngine.send(NotifTypes.NOTIF_POSTED, wire, critical = false)
        }
    }

    fun isForwardingActive(): Boolean {
        return linkEngine.isHostMode() && linkEngine.state.value is LinkState.Connected
    }

    fun close() {
        unregisterActions?.invoke()
        unregisterActions = null
        scope.cancel()
    }

    private fun handleControllerAction(payload: ByteArray) {
        val actionMsg = try {
            NotifActionMessage.decode(payload)
        } catch (_: Exception) {
            return
        }

        val executor = actionExecutor
        val sbnKey = hostRing.findKey(actionMsg.hostNotifId)

        val ackResult: Byte = when (actionMsg.action) {
            NotifTypes.ACTION_DISMISS -> {
                if (sbnKey == null || executor == null) {
                    hostRing.removeById(actionMsg.hostNotifId)
                    NotifTypes.ACK_NOT_FOUND
                } else {
                    val ok = executor.cancelNotificationByKey(sbnKey)
                    hostRing.removeById(actionMsg.hostNotifId)
                    filter.onRemoved(sbnKey)
                    if (ok) NotifTypes.ACK_OK else NotifTypes.ACK_NOT_FOUND
                }
            }

            NotifTypes.ACTION_REPLY -> {
                if (sbnKey == null || executor == null || actionMsg.replyText.isBlank()) {
                    NotifTypes.ACK_REPLY_FAILED
                } else {
                    val ok = executor.sendInlineReply(sbnKey, actionMsg.replyText)
                    if (ok) NotifTypes.ACK_OK else NotifTypes.ACK_REPLY_FAILED
                }
            }

            NotifTypes.ACTION_OPEN -> {
                val record = hostRing.findById(actionMsg.hostNotifId)
                val pkg = record?.pkg
                if (pkg != null) {
                    val a11y = com.example.twinsync.service.RemoteInputService.getInstance()
                    val launched = a11y?.launchAppFromNotification(pkg) == true
                    if (launched) {
                        NotifTypes.ACK_OK
                    } else {
                        executor?.openOnHostMirrorHook(actionMsg.hostNotifId) ?: NotifTypes.ACK_NOT_AVAILABLE
                    }
                } else {
                    executor?.openOnHostMirrorHook(actionMsg.hostNotifId) ?: NotifTypes.ACK_NOT_AVAILABLE
                }
            }

            else -> NotifTypes.ACK_NOT_AVAILABLE
        }

        linkEngine.send(
            NotifTypes.NOTIF_ACK,
            NotifAckMessage(actionMsg.hostNotifId, ackResult).encode(),
            critical = false
        )
    }

    private fun handleMuteApp(payload: ByteArray) {
        val muteMsg = try {
            MuteAppMessage.decode(payload)
        } catch (_: Exception) {
            return
        }
        if (muteMsg.pkg.isBlank()) return
        muteStore.mute(muteMsg.pkg)
        hostRing.removeByPackage(muteMsg.pkg)
    }

    companion object {
        const val REPLAY_MAX_AGE_MS = 30 * 60_000L
    }
}
