package com.example.twinsync.notif

import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import kotlinx.coroutines.flow.StateFlow

/**
 * Controller-side notification receiver & action coordinator.
 * Registers on LinkEngine.dispatcher immediately when the engine is created, so alerts
 * are received and posted even when no Activity is alive.
 */
class NotificationBridgeReceiver(
    private val linkEngine: LinkEngine,
    private val muteStore: MuteStore,
    private val alertPresenter: AlertPresenter,
    val controllerRing: NotificationRing = NotificationRing()
) {
    val alertsFlow: StateFlow<List<NotifRecord>> = controllerRing.itemsFlow

    private val replyLock = Any()
    private val pendingReplies = LinkedHashMap<Int, String>(16)

    private var unregister: (() -> Unit)? = null

    init {
        unregister = linkEngine.dispatcher.registerRange(
            NotifTypes.NOTIF_POSTED.toInt()..NotifTypes.MUTE_APP.toInt()
        ) { msg ->
            if (linkEngine.isHostMode()) return@registerRange
            when (msg.type) {
                NotifTypes.NOTIF_POSTED -> handlePosted(msg.payload)
                NotifTypes.NOTIF_REMOVED -> handleRemoved(msg.payload)
                NotifTypes.NOTIF_ACK -> handleAck(msg.payload)
                NotifTypes.MUTE_APP -> handleMuteFromPeer(msg.payload)
            }
        }
    }

    fun dismiss(hostNotifId: Int) {
        controllerRing.removeById(hostNotifId)
        synchronized(replyLock) { pendingReplies.remove(hostNotifId) }
        alertPresenter.cancel(hostNotifId)
        linkEngine.send(
            NotifTypes.NOTIF_ACTION,
            NotifActionMessage(hostNotifId, NotifTypes.ACTION_DISMISS).encode(),
            critical = false
        )
    }

    fun openNotification(hostNotifId: Int) {
        linkEngine.send(
            NotifTypes.NOTIF_ACTION,
            NotifActionMessage(hostNotifId, NotifTypes.ACTION_OPEN).encode(),
            critical = true
        )
    }

    fun reply(hostNotifId: Int, replyText: String) {
        val safeReply = Utf8Truncator.truncate(replyText, Utf8Truncator.MAX_REPLY_BYTES)
        if (safeReply.isBlank()) return

        synchronized(replyLock) {
            if (pendingReplies.size >= 15) {
                val oldest = pendingReplies.keys.first()
                pendingReplies.remove(oldest)
            }
            pendingReplies[hostNotifId] = safeReply
        }

        val sent = linkEngine.send(
            NotifTypes.NOTIF_ACTION,
            NotifActionMessage(hostNotifId, NotifTypes.ACTION_REPLY, safeReply).encode(),
            critical = true
        )
        if (!sent) {
            controllerRing.findById(hostNotifId)?.let { record ->
                alertPresenter.showReplyStatus(record, success = false, preservedReplyText = safeReply)
            }
        }
    }

    fun muteApp(pkg: String, hostNotifId: Int? = null) {
        if (pkg.isBlank()) return
        muteStore.mute(pkg)
        val removedIds = controllerRing.removeByPackage(pkg)
        for (id in removedIds) {
            alertPresenter.cancel(id)
        }
        if (hostNotifId != null) {
            alertPresenter.cancel(hostNotifId)
        }
        linkEngine.send(
            NotifTypes.MUTE_APP,
            MuteAppMessage(pkg).encode(),
            critical = false
        )
    }

    fun clearAll() {
        controllerRing.clear()
        synchronized(replyLock) { pendingReplies.clear() }
        alertPresenter.cancelAll()
    }

    fun close() {
        unregister?.invoke()
        unregister = null
    }

    private fun handlePosted(payload: ByteArray) {
        val msg = try {
            NotifPostedMessage.decode(payload)
        } catch (_: Exception) {
            return
        }
        if (muteStore.isMuted(msg.pkg)) return

        val hostName = (linkEngine.state.value as? LinkState.Connected)
            ?.peer
            ?.displayName
            ?.ifBlank { "Pocket Host" }
            ?: "Pocket Host"

        val record = NotifRecord(
            hostNotifId = msg.hostNotifId,
            pkg = msg.pkg,
            appName = msg.appName,
            title = msg.title,
            body = msg.body,
            timeMs = msg.timeMs,
            isCall = msg.isCall,
            hasReply = msg.hasReply,
            isReplay = msg.isReplay,
            hostDeviceName = hostName
        )
        controllerRing.put(record)

        // Skip heads-up notifications for replay items (UI feed only)
        if (!record.isReplay) {
            alertPresenter.postOrUpdate(record)
        }
    }

    private fun handleRemoved(payload: ByteArray) {
        val msg = try {
            NotifRemovedMessage.decode(payload)
        } catch (_: Exception) {
            return
        }
        controllerRing.removeById(msg.hostNotifId)
        synchronized(replyLock) { pendingReplies.remove(msg.hostNotifId) }
        alertPresenter.cancel(msg.hostNotifId)
    }

    private fun handleAck(payload: ByteArray) {
        val msg = try {
            NotifAckMessage.decode(payload)
        } catch (_: Exception) {
            return
        }
        val replyText = synchronized(replyLock) { pendingReplies.remove(msg.hostNotifId) }
        if (replyText != null) {
            val record = controllerRing.findById(msg.hostNotifId) ?: return
            val ok = msg.result == NotifTypes.ACK_OK
            alertPresenter.showReplyStatus(record, success = ok, preservedReplyText = replyText)
        }
    }

    private fun handleMuteFromPeer(payload: ByteArray) {
        val msg = try {
            MuteAppMessage.decode(payload)
        } catch (_: Exception) {
            return
        }
        if (msg.pkg.isBlank()) return
        muteStore.mute(msg.pkg)
        val removed = controllerRing.removeByPackage(msg.pkg)
        for (id in removed) {
            alertPresenter.cancel(id)
        }
    }
}
