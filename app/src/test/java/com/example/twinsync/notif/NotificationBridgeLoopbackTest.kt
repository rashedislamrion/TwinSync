package com.example.twinsync.notif

import com.example.twinsync.crypto.InMemoryPeerKeyStore
import com.example.twinsync.crypto.PairedPeer
import com.example.twinsync.link.LinkConfig
import com.example.twinsync.link.LinkEngine
import com.example.twinsync.link.LinkState
import com.example.twinsync.link.LocalDeviceSnapshot
import com.example.twinsync.link.StaticLocalDeviceProvider
import com.example.twinsync.net.Capabilities
import com.example.twinsync.net.ControlChannelConfig
import com.example.twinsync.net.LoopbackTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class NotificationBridgeLoopbackTest {

    private class FakeAlertPresenter : AlertPresenter {
        val posted = CopyOnWriteArrayList<NotifRecord>()
        val cancelled = CopyOnWriteArrayList<Int>()
        val replyStatuses = CopyOnWriteArrayList<Triple<Int, Boolean, String>>()

        override fun postOrUpdate(record: NotifRecord) {
            posted.add(record)
        }

        override fun showReplyStatus(record: NotifRecord, success: Boolean, preservedReplyText: String) {
            replyStatuses.add(Triple(record.hostNotifId, success, preservedReplyText))
        }

        override fun cancel(hostNotifId: Int) {
            cancelled.add(hostNotifId)
        }

        override fun cancelAll() {
            posted.clear()
        }
    }

    private fun testConfig() = LinkConfig(
        preferredPort = 0,
        preAuthTimeoutMs = 5_000,
        connectTimeoutMs = 3_000,
        channelConfig = ControlChannelConfig(pingIntervalMs = 30_000L, deadTimeoutMs = 60_000L),
        autoReconnect = false
    )

    @Test
    fun fullBridgeFlowDismissReplyMuteReplayAndGating(): Unit = runBlocking {
        val sharedKey = ByteArray(32) { 0x42 }
        val hostStore = InMemoryPeerKeyStore("host-n1").apply {
            save(PairedPeer("ctrl-n2", "Controller"), sharedKey)
        }
        val ctrlStore = InMemoryPeerKeyStore("ctrl-n2").apply {
            save(PairedPeer("host-n1", "Galaxy S23"), sharedKey)
        }

        val host = LinkEngine(
            hostStore,
            LoopbackTransport(),
            StaticLocalDeviceProvider(LocalDeviceSnapshot("Galaxy S23", "SM-S911B", "1.0", Capabilities.NOTIFICATIONS, 1080, 2340, 420, 0, 90)),
            testConfig()
        )
        val ctrl = LinkEngine(
            ctrlStore,
            LoopbackTransport(),
            StaticLocalDeviceProvider(LocalDeviceSnapshot("Tecno Pop 6", "BE8", "1.0", Capabilities.NOTIFICATIONS, 720, 1600, 280, 0, 80)),
            testConfig()
        )

        val hostMute = InMemoryMuteStore()
        val ctrlMute = InMemoryMuteStore()
        val hostBridge = HostNotificationBridge(host, hostMute, "com.example.twinsync", coalesceWindowMs = 0L)
        val presenter = FakeAlertPresenter()
        val ctrlReceiver = NotificationBridgeReceiver(ctrl, ctrlMute, presenter)

        val dismissedKeys = CopyOnWriteArrayList<String>()
        val replies = CopyOnWriteArrayList<Pair<String, String>>()
        hostBridge.actionExecutor = object : HostActionExecutor {
            override fun cancelNotificationByKey(sbnKey: String): Boolean {
                dismissedKeys.add(sbnKey)
                return true
            }

            override fun sendInlineReply(sbnKey: String, replyText: String): Boolean {
                replies.add(sbnKey to replyText)
                return true
            }
        }

        try {
            // 1. Disconnected host drops notifications (nothing forwarded or queued)
            assertNull(
                hostBridge.onNotificationPosted(
                    NotificationCandidate("k-disc", "com.chat", "T", "B", "msg", false, false, false, false),
                    "Chat",
                    System.currentTimeMillis(),
                    false
                )
            )
            assertEquals(0, hostBridge.hostRing.size())

            // Connect host & controller
            host.startHostStandby()
            val port = (withTimeout(5_000L) { host.state.first { it is LinkState.Listening } } as LinkState.Listening).port
            ctrl.connectManual("127.0.0.1", port, forcePairing = false)
            withTimeout(5_000L) { host.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { ctrl.state.first { it is LinkState.Connected } }

            // 2. Host posts 6 notifications -> controller receives & posts heads-up
            val now = System.currentTimeMillis()
            val ids = ArrayList<Int>()
            for (i in 1..6) {
                val id = hostBridge.onNotificationPosted(
                    NotificationCandidate("key-$i", "com.whatsapp", "User $i", "Hello $i", "msg", false, false, false, false),
                    "WhatsApp",
                    now + i * 1000L,
                    hasReply = (i == 6),
                    nowMs = now + i * 1000L
                )!!
                ids.add(id)
            }
            withTimeout(5_000L) { ctrlReceiver.alertsFlow.first { it.size == 6 } }
            assertEquals(6, presenter.posted.size)

            // 3. Controller sends REPLY with Bangla text on #6 -> arrives at host executor + ACK_OK returned
            val bangla = "আসছি এখনই 👋"
            ctrlReceiver.reply(ids.last(), bangla)
            withTimeout(5_000L) {
                while (presenter.replyStatuses.isEmpty()) delay(20L)
            }
            assertEquals("key-6" to bangla, replies.first())
            assertEquals(Triple(ids.last(), true, bangla), presenter.replyStatuses.first())

            // 4. Controller sends DISMISS on #1 -> host cancels key-1
            ctrlReceiver.dismiss(ids.first())
            withTimeout(5_000L) {
                while (dismissedKeys.isEmpty()) delay(20L)
            }
            assertEquals("key-1", dismissedKeys.first())

            // 5. Host removes #2 -> controller removes #2 and cancels alert
            hostBridge.onNotificationRemoved("key-2")
            withTimeout(5_000L) {
                ctrlReceiver.alertsFlow.first { list -> list.none { it.hostNotifId == ids[1] } }
            }
            assertTrue(presenter.cancelled.contains(ids[1]))

            // 6. Controller mutes com.noisy -> muted on BOTH sides & subsequent posts dropped
            ctrlReceiver.muteApp("com.noisy")
            withTimeout(5_000L) {
                while (!hostMute.isMuted("com.noisy")) delay(20L)
            }
            assertTrue(ctrlMute.isMuted("com.noisy"))
            assertNull(
                hostBridge.onNotificationPosted(
                    NotificationCandidate("k-noisy", "com.noisy", "Ad", "Promo", "msg", false, false, false, false),
                    "Noisy",
                    System.currentTimeMillis(),
                    false
                )
            )

            // 7. Reconnect replay: disconnect controller, clear controller ring & presenter, reconnect ->
            // host replays remaining entries (ids 3,4,5,6 -> up to 5) with isReplay=true, oldest first, NO heads-up!
            ctrl.disconnect()
            withTimeout(5_000L) { host.state.first { it is LinkState.Listening } }
            ctrlReceiver.clearAll()
            presenter.posted.clear()

            ctrl.connectManual("127.0.0.1", port, forcePairing = false)
            withTimeout(5_000L) { ctrl.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { ctrlReceiver.alertsFlow.first { it.size == 4 } }

            // Replayed items MUST NOT trigger heads-up alerts
            assertTrue("Replayed alerts must not pop heads-up", presenter.posted.isEmpty())
            assertTrue(ctrlReceiver.controllerRing.snapshotNewestFirst().all { it.isReplay })

            // 8. Controller role bridge never forwards outbound
            val ctrlAsHostBridge = HostNotificationBridge(ctrl, InMemoryMuteStore(), "com.example.twinsync")
            assertFalse(ctrlAsHostBridge.isForwardingActive())
            assertNull(
                ctrlAsHostBridge.onNotificationPosted(
                    NotificationCandidate("k-ctrl", "com.sms", "A", "B", "msg", false, false, false, false),
                    "SMS",
                    System.currentTimeMillis(),
                    false
                )
            )
            ctrlAsHostBridge.close()
        } finally {
            ctrlReceiver.close()
            hostBridge.close()
            ctrl.stop()
            host.stop()
        }
    }
}
