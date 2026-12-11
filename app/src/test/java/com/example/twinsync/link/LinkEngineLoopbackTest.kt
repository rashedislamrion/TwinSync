package com.example.twinsync.link

import com.example.twinsync.crypto.InMemoryPeerKeyStore
import com.example.twinsync.crypto.PairedPeer
import com.example.twinsync.net.Capabilities
import com.example.twinsync.net.ControlChannelConfig
import com.example.twinsync.net.LoopbackTransport
import com.example.twinsync.net.ProtocolTypes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LinkEngineLoopbackTest {

    private fun hostSnapshot() = LocalDeviceSnapshot(
        displayName = "Galaxy S23 Host",
        model = "SM-S911B",
        appVersion = "1.0",
        capabilities = Capabilities.SCREEN_MIRROR or Capabilities.NOTIFICATIONS,
        screenWidthPx = 1080,
        screenHeightPx = 2340,
        densityDpi = 420,
        rotation = 0,
        batteryPercent = 92
    )

    private fun ctrlSnapshot() = LocalDeviceSnapshot(
        displayName = "Tecno Pop 6 Pro",
        model = "BE8",
        appVersion = "1.0",
        capabilities = Capabilities.REMOTE_TOUCH,
        screenWidthPx = 720,
        screenHeightPx = 1600,
        densityDpi = 280,
        rotation = 0,
        batteryPercent = 76
    )

    private fun defaultTestConfig(
        preAuthTimeoutMs: Int = 5_000,
        pingIntervalMs: Long = 10_000L,
        deadTimeoutMs: Long = 25_000L
    ) = LinkConfig(
        preferredPort = 0,
        preAuthTimeoutMs = preAuthTimeoutMs,
        connectTimeoutMs = 3_000,
        sasConfirmTimeoutMs = 10_000L,
        channelConfig = ControlChannelConfig(
            pingIntervalMs = pingIntervalMs,
            deadTimeoutMs = deadTimeoutMs
        ),
        autoReconnect = false
    )

    @Test
    fun fullPairingReconnectAndCleanBye(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-dev-01")
        val ctrlStore = InMemoryPeerKeyStore("ctrl-dev-02")
        val host = LinkEngine(hostStore, LoopbackTransport(), StaticLocalDeviceProvider(hostSnapshot()), defaultTestConfig())
        val ctrl = LinkEngine(ctrlStore, LoopbackTransport(), StaticLocalDeviceProvider(ctrlSnapshot()), defaultTestConfig())

        try {
            host.startHostStandby()
            val listening = withTimeout(5_000L) { host.state.first { it is LinkState.Listening } } as LinkState.Listening
            val port = listening.port

            assertTrue(host.openPairingMode())
            ctrl.connectManual("127.0.0.1", port, forcePairing = true)

            val hostSas = withTimeout(5_000L) { host.state.first { it is LinkState.Pairing } } as LinkState.Pairing
            val ctrlSas = withTimeout(5_000L) { ctrl.state.first { it is LinkState.Pairing } } as LinkState.Pairing
            assertEquals(hostSas.sasCode, ctrlSas.sasCode)

            host.confirmSas(true)
            ctrl.confirmSas(true)

            val hostConn = withTimeout(5_000L) {
                host.state.first { it is LinkState.Connected && it.peer.screenWidthPx == 720 }
            } as LinkState.Connected
            val ctrlConn = withTimeout(5_000L) {
                ctrl.state.first { it is LinkState.Connected && it.peer.screenWidthPx == 1080 }
            } as LinkState.Connected

            assertEquals(92, ctrlConn.peer.batteryPercent)
            assertEquals(76, hostConn.peer.batteryPercent)

            // Verify encrypted message transfer
            val latch = CountDownLatch(1)
            var received: ByteArray? = null
            host.dispatcher.registerType(0x12) { msg ->
                received = msg.payload
                latch.countDown()
            }
            val secretPayload = "sensitive-notification-payload".toByteArray()
            assertTrue(ctrl.send(0x12, secretPayload, critical = true))
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertArrayEquals(secretPayload, received)

            // Clean BYE on disconnect
            ctrl.disconnect()
            withTimeout(5_000L) { ctrl.state.first { it is LinkState.Idle } }
            withTimeout(5_000L) { host.state.first { it is LinkState.Listening } }

            // Reconnect with stored pairing key (no Pairing state / no UI needed)
            ctrl.connectManual("127.0.0.1", port, forcePairing = false)
            withTimeout(5_000L) { ctrl.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { host.state.first { it is LinkState.Connected } }
        } finally {
            ctrl.stop()
            host.stop()
        }
    }

    @Test
    fun wrongPairingKeyRejected(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-dev-01")
        val ctrlStore = InMemoryPeerKeyStore("ctrl-dev-02")

        // Mismatched keys stored on the two sides
        hostStore.save(PairedPeer("ctrl-dev-02", "Controller"), ByteArray(32) { 0x11 })
        ctrlStore.save(PairedPeer("host-dev-01", "Host"), ByteArray(32) { 0x22 })

        val host = LinkEngine(hostStore, LoopbackTransport(), StaticLocalDeviceProvider(hostSnapshot()), defaultTestConfig())
        val ctrl = LinkEngine(ctrlStore, LoopbackTransport(), StaticLocalDeviceProvider(ctrlSnapshot()), defaultTestConfig())

        try {
            host.startHostStandby()
            val port = (withTimeout(5_000L) { host.state.first { it is LinkState.Listening } } as LinkState.Listening).port

            ctrl.connectManual("127.0.0.1", port, forcePairing = false)
            val failed = withTimeout(5_000L) { ctrl.state.first { it is LinkState.Failed } } as LinkState.Failed
            assertTrue(failed.reason.contains("auth", ignoreCase = true) || failed.reason.contains("reject", ignoreCase = true))
            withTimeout(5_000L) { host.state.first { it is LinkState.Listening } }
        } finally {
            ctrl.stop()
            host.stop()
        }
    }

    @Test
    fun heartbeatTimeoutDetectsDeadPeer(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-hb")
        val ctrlStore = InMemoryPeerKeyStore("ctrl-hb")
        val sharedKey = ByteArray(32) { 0x5A }
        hostStore.save(PairedPeer("ctrl-hb", "Controller"), sharedKey)
        ctrlStore.save(PairedPeer("host-hb", "Host"), sharedKey)

        // Short deadTimeout on controller; host has long ping interval and we kill host socket abruptly
        val host = LinkEngine(
            hostStore,
            LoopbackTransport(),
            StaticLocalDeviceProvider(hostSnapshot()),
            defaultTestConfig(pingIntervalMs = 60_000L, deadTimeoutMs = 60_000L)
        )
        val ctrl = LinkEngine(
            ctrlStore,
            LoopbackTransport(),
            StaticLocalDeviceProvider(ctrlSnapshot()),
            defaultTestConfig(pingIntervalMs = 200L, deadTimeoutMs = 700L)
        )

        try {
            host.startHostStandby()
            val port = (withTimeout(5_000L) { host.state.first { it is LinkState.Listening } } as LinkState.Listening).port

            ctrl.connectManual("127.0.0.1", port, forcePairing = false)
            withTimeout(5_000L) { ctrl.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { host.state.first { it is LinkState.Connected } }

            // Verify heartbeat PING/PONG keeps connection healthy and computes RTT
            delay(450L)
            assertTrue(ctrl.state.value is LinkState.Connected)

            // Abruptly stop host without BYE -> controller detects dead link
            host.stop()
            val finalState = withTimeout(5_000L) { ctrl.state.first { it is LinkState.Failed } }
            assertTrue(finalState is LinkState.Failed)
        } finally {
            ctrl.stop()
            host.stop()
        }
    }

    @Test
    fun silentHalfOpenSocketTriggersControlChannelHeartbeatTimeout(): Unit = runBlocking {
        // Bind a raw ServerSocket that accepts a socket and stays completely silent (simulating dead peer)
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val clientSocket = Socket("127.0.0.1", server.localPort)
        val accepted = server.accept()

        val key = ByteArray(32) { 0x33 }
        val nA = ByteArray(16) { 1 }
        val nB = ByteArray(16) { 2 }
        val keys = com.example.twinsync.crypto.SessionKeys.derive(key, nA, nB, isHost = false)

        val closedLatch = CountDownLatch(1)
        var closeReason = ""
        val channel = com.example.twinsync.net.ControlChannel(
            socket = clientSocket,
            sessionKeys = keys,
            scope = this,
            config = ControlChannelConfig(pingIntervalMs = 150L, deadTimeoutMs = 550L),
            onMessage = {},
            onClosed = { reason, _ ->
                closeReason = reason
                closedLatch.countDown()
            }
        )
        try {
            val start = System.currentTimeMillis()
            channel.start()
            assertTrue("Expected heartbeat timeout on silent socket", closedLatch.await(3, TimeUnit.SECONDS))
            val elapsed = System.currentTimeMillis() - start
            assertTrue("Closed too early: ${elapsed}ms", elapsed >= 450L)
            assertTrue("Expected timeout reason, got: $closeReason", closeReason.contains("timeout", ignoreCase = true))
        } finally {
            channel.closeImmediately()
            accepted.close()
            server.close()
        }
    }

    @Test
    fun preAuthTimeoutDefaultIs5SecondsAndConcurrentDropWorks(): Unit = runBlocking {
        assertEquals(5_000, LinkConfig().preAuthTimeoutMs)
        val hostStore = InMemoryPeerKeyStore("host-preauth")
        val host = LinkEngine(
            hostStore,
            LoopbackTransport(),
            StaticLocalDeviceProvider(hostSnapshot()),
            defaultTestConfig(preAuthTimeoutMs = 600)
        )

        try {
            host.startHostStandby()
            val port = (withTimeout(5_000L) { host.state.first { it is LinkState.Listening } } as LinkState.Listening).port

            // Socket 1 connects and stalls without sending any pre-auth bytes
            val slowSocket = Socket()
            slowSocket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            slowSocket.soTimeout = 2_000
            delay(80L)

            // Socket 2 connects concurrently while Socket 1 holds the single pre-auth slot -> MUST be dropped immediately
            val secondSocket = Socket()
            secondSocket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            secondSocket.soTimeout = 1_500
            val secondRead = try {
                secondSocket.getInputStream().read()
            } catch (_: Exception) {
                -1
            }
            assertEquals("Second concurrent pre-auth connection must be dropped immediately", -1, secondRead)
            secondSocket.close()

            // Socket 1 must be closed by host after preAuthTimeoutMs (600ms)
            val start = System.currentTimeMillis()
            val firstRead = try {
                slowSocket.getInputStream().read()
            } catch (_: Exception) {
                -1
            }
            val elapsed = System.currentTimeMillis() - start
            assertEquals("Stalled pre-auth socket must be closed by timeout", -1, firstRead)
            assertTrue("Expected timeout around 600ms, got ${elapsed}ms", elapsed >= 350L)
            slowSocket.close()
        } finally {
            host.stop()
        }
    }

    @Test
    fun staleActiveSessionReplacedImmediatelyOnPeerReconnect(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-h1")
        val ctrlStore = InMemoryPeerKeyStore("ctrl-h1")
        val longDeadCfg = defaultTestConfig(pingIntervalMs = 20_000L, deadTimeoutMs = 25_000L)
        val host = LinkEngine(hostStore, LoopbackTransport(), StaticLocalDeviceProvider(hostSnapshot()), longDeadCfg)
        val ctrl1 = LinkEngine(ctrlStore, LoopbackTransport(), StaticLocalDeviceProvider(ctrlSnapshot()), longDeadCfg)
        val ctrl2 = LinkEngine(ctrlStore, LoopbackTransport(), StaticLocalDeviceProvider(ctrlSnapshot()), longDeadCfg)

        try {
            host.startHostStandby()
            val port = (withTimeout(5_000L) { host.state.first { it is LinkState.Listening } } as LinkState.Listening).port
            assertTrue(host.openPairingMode())
            ctrl1.connectManual("127.0.0.1", port, forcePairing = true)
            withTimeout(5_000L) { host.state.first { it is LinkState.Pairing } }
            withTimeout(5_000L) { ctrl1.state.first { it is LinkState.Pairing } }
            host.confirmSas(true)
            ctrl1.confirmSas(true)
            withTimeout(5_000L) { host.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { ctrl1.state.first { it is LinkState.Connected } }

            // Reconnect immediately from ctrl2 using same keystore without waiting 25s for host heartbeat timeout
            ctrl2.connectManual("127.0.0.1", port, forcePairing = false)
            val reconnected = withTimeout(5_000L) { ctrl2.state.first { it is LinkState.Connected } }
            assertTrue(reconnected is LinkState.Connected)
            delay(150L)
            assertTrue("Host must keep new session active", host.state.value is LinkState.Connected)
        } finally {
            ctrl2.stop()
            ctrl1.stop()
            host.stop()
        }
    }

    @Test
    fun swapRolesExchangesHostAndControllerWithoutRePairing(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-swap")
        val ctrlStore = InMemoryPeerKeyStore("ctrl-swap")
        val sharedKey = ByteArray(32) { 0x5A }
        val cfg = LinkConfig(
            preferredPort = 45991,
            preAuthTimeoutMs = 5_000,
            connectTimeoutMs = 1_500,
            initialBackoffMs = 500L,
            maxBackoffMs = 8_000L,
            autoReconnect = true
        )
        hostStore.save(PairedPeer("ctrl-swap", "Ctrl", "127.0.0.1", 45991, 1000L), sharedKey)
        ctrlStore.save(PairedPeer("host-swap", "Host", "127.0.0.1", 45991, 1000L), sharedKey)

        val peerA = LinkEngine(hostStore, LoopbackTransport(), StaticLocalDeviceProvider(hostSnapshot()), cfg)
        val peerB = LinkEngine(ctrlStore, LoopbackTransport(), StaticLocalDeviceProvider(ctrlSnapshot()), cfg)
        try {
            peerA.startHostStandby()
            withTimeout(5_000L) { peerA.state.first { it is LinkState.Listening } }
            peerB.connectManual("127.0.0.1", 45991, forcePairing = false)
            withTimeout(5_000L) { peerA.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { peerB.state.first { it is LinkState.Connected } }

            assertTrue(peerB.requestSwapRoles())
            withTimeout(6_000L) {
                peerA.state.first { it is LinkState.Connected && !peerA.isHostMode() }
            }
            withTimeout(6_000L) {
                peerB.state.first { it is LinkState.Connected && peerB.isHostMode() }
            }
            assertTrue("Role conflict must be null after swap", peerA.roleConflict.value == null)
        } finally {
            peerB.stop()
            peerA.stop()
        }
    }

    @Test
    fun defaultBackoffScheduleAndRoleConflictDetection(): Unit = runBlocking {
        val defaults = LinkConfig()
        assertEquals(2_000, defaults.connectTimeoutMs)
        assertEquals(5_000, defaults.manualConnectTimeoutMs)
        assertEquals(500L, defaults.initialBackoffMs)
        assertEquals(8_000L, defaults.maxBackoffMs)
        assertEquals(20_000L, com.example.twinsync.stream.UdpMediaChannel.HOST_SILENCE_STOP_MS)
        assertEquals(12_000L, com.example.twinsync.stream.UdpMediaChannel.CONTROLLER_HELLO_TIMEOUT_MS)

        // Role conflict message round-trip
        val swap = com.example.twinsync.net.SwapRolesMessage.decode(
            com.example.twinsync.net.SwapRolesMessage(com.example.twinsync.net.SwapRolesMessage.OP_REQUEST, 45873).encode()
        )
        assertEquals(com.example.twinsync.net.SwapRolesMessage.OP_REQUEST, swap.op)
        assertEquals(45873, swap.hostListenPort)
    }

    @Test
    fun startHostStandbyAndOpenPairingModePreservesPairingWindowAndActiveFlag(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-race")
        val host = LinkEngine(
            hostStore,
            LoopbackTransport(),
            StaticLocalDeviceProvider(hostSnapshot()),
            LinkConfig(preferredPort = 45992, autoReconnect = false)
        )
        try {
            host.startHostStandby()
            assertTrue(host.isHostStartingOrActive())
            assertTrue(host.state.value is LinkState.Listening)
            assertTrue(host.openPairingMode())

            val listening = withTimeout(3_000L) {
                host.state.first { it is LinkState.Listening && it.pairingModeSecondsLeft != null }
            } as LinkState.Listening
            assertTrue((listening.pairingModeSecondsLeft ?: 0) > 0)
            assertTrue(host.isHostStartingOrActive())
        } finally {
            host.stop()
        }
    }

    @Test
    fun manualConnectSurfacesReadableErrorsOnClosedPairingAndRefusedPort(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-err")
        val ctrlStore = InMemoryPeerKeyStore("ctrl-err")
        val cfg = LinkConfig(preferredPort = 45993, connectTimeoutMs = 1_000, manualConnectTimeoutMs = 1_500, autoReconnect = false)
        val host = LinkEngine(hostStore, LoopbackTransport(), StaticLocalDeviceProvider(hostSnapshot()), cfg)
        val ctrl = LinkEngine(ctrlStore, LoopbackTransport(), StaticLocalDeviceProvider(ctrlSnapshot()), cfg)
        try {
            // 1. Host not listening -> Connection refused / unreachable message
            ctrl.connectManual("127.0.0.1", 45993, forcePairing = true)
            assertTrue(ctrl.isControllerStartingOrActive())
            val refused = withTimeout(5_000L) {
                ctrl.state.first { it is LinkState.Failed }
            } as LinkState.Failed
            assertTrue("Expected readable failure reason, got: ${refused.reason}", refused.reason.contains("127.0.0.1:45993"))

            // 2. Host listening with pairing mode CLOSED -> Host is not in Pairing Mode
            host.startHostStandby()
            withTimeout(3_000L) { host.state.first { it is LinkState.Listening } }
            ctrl.connectManual("127.0.0.1", 45993, forcePairing = true)
            val closed = withTimeout(5_000L) {
                ctrl.state.first { it is LinkState.Failed }
            } as LinkState.Failed
            assertTrue("Expected Pairing Mode message, got: ${closed.reason}", closed.reason.contains("Pairing Mode"))
        } finally {
            ctrl.stop()
            host.stop()
        }
    }
}
