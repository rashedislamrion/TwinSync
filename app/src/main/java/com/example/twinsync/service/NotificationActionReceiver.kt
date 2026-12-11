package com.example.twinsync.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.example.twinsync.BuildConfig
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.notif.NotificationBridgeReceiver

/**
 * Manifest-declared BroadcastReceiver handling Controller heads-up quick actions
 * (Dismiss, Inline Reply via RemoteInput, Mute app) without launching an Activity.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val receiver = activeReceiver(context) ?: return
        val hostNotifId = intent.getIntExtra(EXTRA_HOST_NOTIF_ID, -1)

        when (intent.action) {
            ACTION_DISMISS -> {
                if (hostNotifId >= 0) {
                    receiver.dismiss(hostNotifId)
                }
            }

            ACTION_REPLY -> {
                if (hostNotifId >= 0) {
                    val replyText = RemoteInput.getResultsFromIntent(intent)
                        ?.getCharSequence(KEY_REPLY_TEXT)
                        ?.toString()
                        .orEmpty()
                    if (replyText.isNotBlank()) {
                        receiver.reply(hostNotifId, replyText)
                    }
                }
            }

            ACTION_MUTE -> {
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                if (pkg.isNotBlank()) {
                    receiver.muteApp(pkg, hostNotifId.takeIf { it >= 0 })
                }
            }
        }
    }

    private fun activeReceiver(context: Context): NotificationBridgeReceiver? {
        if (BuildConfig.AUTOMATION) {
            debugReceiverOverride?.let { return it }
        }
        return (context.applicationContext as? TwinSyncApp)?.notificationBridgeReceiver
    }

    companion object {
        const val ACTION_DISMISS = "com.example.twinsync.notif.ACTION_DISMISS"
        const val ACTION_REPLY = "com.example.twinsync.notif.ACTION_REPLY"
        const val ACTION_MUTE = "com.example.twinsync.notif.ACTION_MUTE"
        const val EXTRA_HOST_NOTIF_ID = "extra_host_notif_id"
        const val EXTRA_PKG = "extra_pkg"
        const val KEY_REPLY_TEXT = "key_reply_text"

        @Volatile
        var debugReceiverOverride: NotificationBridgeReceiver? = null
            set(value) {
                if (!BuildConfig.AUTOMATION) return
                field = value
            }
    }
}
