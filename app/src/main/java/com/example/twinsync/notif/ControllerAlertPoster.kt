package com.example.twinsync.notif

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.example.twinsync.R
import com.example.twinsync.service.NotificationActionReceiver
import com.example.twinsync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

interface TimeProvider {
    fun currentTimeMillis(): Long
    fun elapsedRealtime(): Long
}

object SystemTimeProvider : TimeProvider {
    override fun currentTimeMillis(): Long = System.currentTimeMillis()
    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()
}

interface AlertPresenter {
    fun postOrUpdate(record: NotifRecord)
    fun showReplyStatus(record: NotifRecord, success: Boolean, preservedReplyText: String)
    fun cancel(hostNotifId: Int)
    fun cancelAll()
}

/**
 * Posts native Android heads-up alerts on the Controller phone.
 *
 * Production hardening:
 * - Coalesces repeated updates for the same [hostNotifId] in-place.
 * - Enforces rate limit: max 4 system notifications posted per second (>= 250 ms interval).
 * - Bounded queue of max 16 items; drops oldest non-call alerts if flooded.
 * - High-priority calls and alarms bypass queue pacing up to active visible cap (8).
 * - Batched cancellations of evicted notifications.
 * - Zero background overhead when idle (drainer terminates when queue empties).
 */
class AndroidAlertPoster(
    context: Context,
    private val timeProvider: TimeProvider = SystemTimeProvider,
    private val coroutineScope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
    private val hideMessageTextProvider: () -> Boolean
) : AlertPresenter {

    private val appContext = context.applicationContext
    private val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    val limiter = NotificationRateLimiter<Notification>(
        timeProvider = timeProvider,
        maxQueueCapacity = MAX_QUEUE_SIZE,
        minPostIntervalMs = MIN_POST_INTERVAL_MS,
        maxVisibleAlerts = MAX_VISIBLE_ALERTS
    )

    private val drainLock = Any()
    private var drainJob: Job? = null

    var systemPostEnabled: Boolean = true

    val queueSize: Int
        get() = limiter.queueSize

    val activeCount: Int
        get() = limiter.activeCount

    init {
        try {
            ensureChannels(appContext)
        } catch (_: Exception) {
            // Channel creation can fail in non-Android unit test environments
        }
    }

    override fun postOrUpdate(record: NotifRecord) {
        val notifId = toNotificationId(record.hostNotifId)
        val isCallOrAlarm = record.isCall
        val notification = buildAlertNotification(record, statusOverride = null)

        val action = limiter.postOrEnqueue(
            hostNotifId = record.hostNotifId,
            notifId = notifId,
            payload = notification,
            isCallOrAlarm = isCallOrAlarm
        )

        when (action) {
            is NotificationRateLimiter.PostAction.PostNow -> {
                if (systemPostEnabled) {
                    for (oldId in action.cancelsToFlush) {
                        try {
                            nm.cancel(oldId)
                        } catch (_: Exception) {
                        }
                    }
                    try {
                        nm.notify(action.entry.notifId, action.entry.payload)
                    } catch (_: SecurityException) {
                    }
                }
            }
            is NotificationRateLimiter.PostAction.Enqueued -> {
                scheduleDrain()
            }
        }
    }

    override fun showReplyStatus(record: NotifRecord, success: Boolean, preservedReplyText: String) {
        val notifId = toNotificationId(record.hostNotifId)
        val statusText = if (success) {
            "Reply sent"
        } else {
            "Reply failed (not lost): $preservedReplyText"
        }
        val notification = buildAlertNotification(
            record = record,
            statusOverride = statusText,
            forceSilent = true,
            shortTimeout = success
        )

        // Status update posts immediately like a call/alarm
        val action = limiter.postOrEnqueue(
            hostNotifId = record.hostNotifId,
            notifId = notifId,
            payload = notification,
            isCallOrAlarm = true
        )

        if (action is NotificationRateLimiter.PostAction.PostNow && systemPostEnabled) {
            for (oldId in action.cancelsToFlush) {
                try {
                    nm.cancel(oldId)
                } catch (_: Exception) {
                }
            }
            try {
                nm.notify(action.entry.notifId, action.entry.payload)
            } catch (_: SecurityException) {
            }
        }
    }

    override fun cancel(hostNotifId: Int) {
        val notifId = toNotificationId(hostNotifId)
        val wasActive = limiter.cancel(hostNotifId, notifId)
        if (wasActive && systemPostEnabled) {
            try {
                nm.cancel(notifId)
            } catch (_: SecurityException) {
            }
        }
    }

    override fun cancelAll() {
        synchronized(drainLock) {
            drainJob?.cancel()
            drainJob = null
        }
        val toCancel = LinkedHashSet<Int>()
        toCancel.addAll(limiter.cancelAll())

        if (systemPostEnabled) {
            try {
                for (sbn in nm.activeNotifications) {
                    if (sbn.id >= ALERT_ID_BASE) {
                        toCancel.add(sbn.id)
                    }
                }
            } catch (_: Exception) {
            }
            for (id in toCancel) {
                try {
                    nm.cancel(id)
                } catch (_: SecurityException) {
                }
            }
        }
    }

    private fun scheduleDrain() {
        synchronized(drainLock) {
            if (drainJob?.isActive == true) return
            drainJob = coroutineScope.launch {
                drainLoop()
            }
        }
    }

    private suspend fun drainLoop() {
        while (true) {
            val action = limiter.pollNextDrainAction()
            when (action) {
                is NotificationRateLimiter.DrainAction.Empty -> {
                    synchronized(drainLock) { drainJob = null }
                    return
                }
                is NotificationRateLimiter.DrainAction.Wait -> {
                    delay(action.waitMs)
                }
                is NotificationRateLimiter.DrainAction.Post -> {
                    if (systemPostEnabled) {
                        for (oldId in action.cancelsToFlush) {
                            try {
                                nm.cancel(oldId)
                            } catch (_: Exception) {
                            }
                        }
                        try {
                            nm.notify(action.entry.notifId, action.entry.payload)
                        } catch (_: SecurityException) {
                        }
                    }
                }
            }
        }
    }

    fun processNextSynchronously(): Boolean {
        val action = limiter.pollNextDrainAction()
        return when (action) {
            is NotificationRateLimiter.DrainAction.Post -> {
                if (systemPostEnabled) {
                    for (oldId in action.cancelsToFlush) {
                        try {
                            nm.cancel(oldId)
                        } catch (_: Exception) {
                        }
                    }
                    try {
                        nm.notify(action.entry.notifId, action.entry.payload)
                    } catch (_: SecurityException) {
                    }
                }
                true
            }
            else -> false
        }
    }

    private fun buildAlertNotification(
        record: NotifRecord,
        statusOverride: String?,
        forceSilent: Boolean = false,
        shortTimeout: Boolean = false
    ): Notification {
        val channelId = if (record.isCall) CHANNEL_POCKET_CALLS else CHANNEL_POCKET_ALERTS
        val hostName = record.hostDeviceName.ifBlank { "Pocket Host" }
        val formattedTitle = "$hostName . ${record.appName}"

        val hideText = hideMessageTextProvider()
        val displayBody = when {
            statusOverride != null -> statusOverride
            hideText -> "New message"
            record.title.isNotBlank() && record.body.isNotBlank() -> "${record.title}\n${record.body}"
            record.title.isNotBlank() -> record.title
            else -> record.body
        }

        val tapIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPi = PendingIntent.getActivity(
            appContext,
            toNotificationId(record.hostNotifId),
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val publicNotification = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(R.drawable.ic_twinsync_status)
            .setContentTitle(appContext.getString(R.string.app_name))
            .setContentText("New pocket alert")
            .build()

        val builder = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(R.drawable.ic_twinsync_status)
            .setContentTitle(formattedTitle)
            .setContentText(displayBody)
            .setWhen(record.timeMs)
            .setShowWhen(true)
            .setContentIntent(tapPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(forceSilent)
            .setCategory(if (record.isCall) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setGroup("twinsync_app_${record.pkg}")

        if (displayBody.length > 48 || displayBody.contains('\n')) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(displayBody))
        }

        if (shortTimeout) {
            builder.setTimeoutAfter(2_500L)
        } else if (!record.isCall) {
            builder.setTimeoutAfter(NORMAL_ALERT_TIMEOUT_MS)
        }

        // Action 1: Dismiss (FLAG_IMMUTABLE)
        val dismissIntent = Intent(appContext, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_DISMISS
            putExtra(NotificationActionReceiver.EXTRA_HOST_NOTIF_ID, record.hostNotifId)
        }
        val dismissPi = PendingIntent.getBroadcast(
            appContext,
            requestCode(record.hostNotifId, 1),
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, "Dismiss", dismissPi)

        // Action 2: Inline Reply (ONLY if host notification has RemoteInput; requires FLAG_MUTABLE)
        if (record.hasReply) {
            val remoteInput = RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY_TEXT)
                .setLabel("Reply")
                .build()
            val replyIntent = Intent(appContext, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_REPLY
                putExtra(NotificationActionReceiver.EXTRA_HOST_NOTIF_ID, record.hostNotifId)
            }
            val replyFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val replyPi = PendingIntent.getBroadcast(
                appContext,
                requestCode(record.hostNotifId, 2),
                replyIntent,
                replyFlags
            )
            val replyAction = NotificationCompat.Action.Builder(0, "Reply", replyPi)
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false)
                .build()
            builder.addAction(replyAction)
        }

        // Action 3: Mute app (FLAG_IMMUTABLE)
        val muteIntent = Intent(appContext, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_MUTE
            putExtra(NotificationActionReceiver.EXTRA_HOST_NOTIF_ID, record.hostNotifId)
            putExtra(NotificationActionReceiver.EXTRA_PKG, record.pkg)
        }
        val mutePi = PendingIntent.getBroadcast(
            appContext,
            requestCode(record.hostNotifId, 3),
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, "Mute app", mutePi)

        return builder.build()
    }

    private fun toNotificationId(hostNotifId: Int): Int = ALERT_ID_BASE + (hostNotifId and 0x7FFF)

    private fun requestCode(hostNotifId: Int, slot: Int): Int =
        ((hostNotifId and 0x3FFF) shl 2) or (slot and 0x3)

    companion object {
        const val CHANNEL_LINK_STATUS = "link_status"
        const val CHANNEL_POCKET_ALERTS = "pocket_alerts"
        const val CHANNEL_POCKET_CALLS = "pocket_calls"
        const val MAX_VISIBLE_ALERTS = 8
        const val MAX_QUEUE_SIZE = 16
        const val MIN_POST_INTERVAL_MS = 250L // 4 posts/sec max
        const val NORMAL_ALERT_TIMEOUT_MS = 12_000L
        const val ALERT_ID_BASE = 20_000

        fun ensureChannels(context: Context) {
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val linkChannel = NotificationChannel(
                CHANNEL_LINK_STATUS,
                "TwinSync Link Status",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status of local encrypted device link"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }

            val alertsChannel = NotificationChannel(
                CHANNEL_POCKET_ALERTS,
                "Pocket Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Forwarded notifications from your pocket device"
                setShowBadge(true)
            }

            val callsChannel = NotificationChannel(
                CHANNEL_POCKET_CALLS,
                "Pocket Calls & Alarms",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority ringtone-less alerts for incoming calls and alarms"
                setShowBadge(true)
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 250, 150, 250)
            }

            nm.createNotificationChannel(linkChannel)
            nm.createNotificationChannel(alertsChannel)
            nm.createNotificationChannel(callsChannel)
        }
    }
}
