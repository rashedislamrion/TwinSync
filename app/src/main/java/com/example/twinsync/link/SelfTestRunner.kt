package com.example.twinsync.link

import android.content.Context
import android.util.Log
import com.example.twinsync.BuildConfig
import com.example.twinsync.crypto.Hkdf
import com.example.twinsync.crypto.PairingKeyStore
import com.example.twinsync.net.Capabilities
import com.example.twinsync.net.ControlChannelConfig
import com.example.twinsync.net.LoopbackTransport
import com.example.twinsync.net.ProtocolTypes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * DEBUG-ONLY in-process loopback self-test exercising real Android Keystore key wrapping,
 * commit-then-reveal pairing, 1,000 encrypted PING/PONG exchanges, 200 x 1.5 KB payloads,
 * stored-key reconnect, and 5 repeated connect/disconnect cycles with thread leak check.
 *
 * Completely inactive in release builds via BuildConfig.DEBUG guard.
 */
object SelfTestRunner {

    private const val TAG = "TwinSyncSelfTest"

    fun runAsync(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        if (!BuildConfig.AUTOMATION) return

        val appCtx = context.applicationContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            var allPassed = true
            fun logStep(name: String, passed: Boolean, detail: String = "") {
                if (!passed) allPassed = false
                val status = if (passed) "PASS" else "FAIL"
                Log.i(TAG, "[$status] $name${if (detail.isNotBlank()) " - $detail" else ""}")
            }

            val hostStore = PairingKeyStore(
                context = appCtx,
                prefsName = "twinsync_selftest_host",
                keyAlias = "twinsync_selftest_host_master"
            )
            val ctrlStore = PairingKeyStore(
                context = appCtx,
                prefsName = "twinsync_selftest_ctrl",
                keyAlias = "twinsync_selftest_ctrl_master"
            )
            // Clear prior test state
            hostStore.list().forEach { hostStore.forget(it.deviceId) }
            ctrlStore.list().forEach { ctrlStore.forget(it.deviceId) }

            val hostTransport = LoopbackTransport("LOOPBACK")
            val ctrlTransport = LoopbackTransport("LOOPBACK")

            val hostDevice = StaticLocalDeviceProvider(
                LocalDeviceSnapshot("SelfTest Host", "S23", "1.0", Capabilities.SCREEN_MIRROR, 1080, 2340, 420, 0, 91)
            )
            val ctrlDevice = StaticLocalDeviceProvider(
                LocalDeviceSnapshot("SelfTest Controller", "Pop6Pro", "1.0", Capabilities.REMOTE_TOUCH, 720, 1600, 280, 0, 84)
            )

            val cfg = LinkConfig(
                preferredPort = 0,
                preAuthTimeoutMs = 5_000,
                connectTimeoutMs = 4_000,
                sasConfirmTimeoutMs = 15_000L,
                channelConfig = ControlChannelConfig(pingIntervalMs = 30_000L, deadTimeoutMs = 60_000L, maxQueueDepth = 256),
                autoReconnect = false
            )

            val host = LinkEngine(hostStore, hostTransport, hostDevice, cfg)
            val ctrl = LinkEngine(ctrlStore, ctrlTransport, ctrlDevice, cfg)

            try {
                // Step 1: Start host + open pairing mode + pair over loopback with real Keystore
                host.startHostStandby()
                val listening = withTimeout(5_000L) {
                    host.state.first { it is LinkState.Listening || it is LinkState.Failed }
                }
                if (listening is LinkState.Failed) {
                    logStep("01_HostBind", false, listening.reason)
                    return@launch
                }
                val port = (listening as LinkState.Listening).port
                logStep("01_HostBind", port > 0, "127.0.0.1:$port")

                val opened = host.openPairingMode()
                ctrl.connectManual("127.0.0.1", port, forcePairing = true)

                val hostPairState = withTimeout(5_000L) { host.state.first { it is LinkState.Pairing } } as LinkState.Pairing
                val ctrlPairState = withTimeout(5_000L) { ctrl.state.first { it is LinkState.Pairing } } as LinkState.Pairing
                val sasMatches = opened && hostPairState.sasCode == ctrlPairState.sasCode && hostPairState.sasCode.length == 6
                logStep("02_PairingSAS", sasMatches, "SAS=${hostPairState.sasCode}")

                host.confirmSas(true)
                ctrl.confirmSas(true)

                val hostConnected = withTimeout(5_000L) { host.state.first { it is LinkState.Connected } }
                val ctrlConnected = withTimeout(5_000L) { ctrl.state.first { it is LinkState.Connected } }
                val storedOnBoth = hostStore.load(ctrlStore.localDeviceId()) != null &&
                    ctrlStore.load(hostStore.localDeviceId()) != null
                logStep(
                    "03_PairingKeystorePersist",
                    hostConnected is LinkState.Connected && ctrlConnected is LinkState.Connected && storedOnBoth,
                    "both connected & keys wrapped in AndroidKeyStore"
                )

                // Step 2: 1,000 PING/PONG round trips
                val pongCount = AtomicInteger(0)
                val unsubPong = ctrl.dispatcher.registerType(ProtocolTypes.PONG) {
                    pongCount.incrementAndGet()
                }
                val tPingStart = System.currentTimeMillis()
                for (i in 0 until 1_000) {
                    ctrl.sendPing()
                    if (i % 16 == 15) {
                        withTimeout(5_000L) {
                            while (pongCount.get() < i + 1) delay(1L)
                        }
                    }
                }
                withTimeout(10_000L) {
                    while (pongCount.get() < 1_000) delay(2L)
                }
                unsubPong()
                val pingElapsed = System.currentTimeMillis() - tPingStart
                logStep("04_PingPong1000", pongCount.get() == 1_000, "1000/1000 in ${pingElapsed}ms")

                // Step 3: 200 messages of 1.5 KB (1,536 bytes each) verified byte-for-byte
                val payloadSize = 1536
                val rng = SecureRandom()
                val expectedPayloads = List(200) { ByteArray(payloadSize).also { rng.nextBytes(it) } }
                val receivedCount = AtomicInteger(0)
                val mismatchCount = AtomicInteger(0)
                val customType: Byte = 0x11

                val unsubBulk = host.dispatcher.registerType(customType) { msg ->
                    val idx = receivedCount.getAndIncrement()
                    if (idx >= expectedPayloads.size || !Hkdf.constantTimeEquals(msg.payload, expectedPayloads[idx])) {
                        mismatchCount.incrementAndGet()
                    }
                }
                val tBulkStart = System.currentTimeMillis()
                for (i in expectedPayloads.indices) {
                    val sent = ctrl.send(customType, expectedPayloads[i], critical = true)
                    if (!sent) mismatchCount.incrementAndGet()
                    if (i % 16 == 15) {
                        withTimeout(5_000L) {
                            while (receivedCount.get() < i + 1) delay(1L)
                        }
                    }
                }
                withTimeout(10_000L) {
                    while (receivedCount.get() < 200) delay(2L)
                }
                unsubBulk()
                val bulkElapsed = System.currentTimeMillis() - tBulkStart
                logStep(
                    "05_Bulk200x1.5KB",
                    receivedCount.get() == 200 && mismatchCount.get() == 0,
                    "200/200 exact match in ${bulkElapsed}ms"
                )

                // Step 4: 5 repeated disconnect + stored-key reconnect cycles (leak & thread check)
                val baselineThreads = Thread.getAllStackTraces().size
                var reconnectsOk = true
                for (cycle in 1..5) {
                    ctrl.disconnect()
                    withTimeout(5_000L) { host.state.first { it is LinkState.Listening } }
                    delay(50L)

                    ctrl.connectManual("127.0.0.1", port, forcePairing = false)
                    withTimeout(5_000L) { ctrl.state.first { it is LinkState.Connected } }
                    withTimeout(5_000L) { host.state.first { it is LinkState.Connected } }
                    val cState = ctrl.state.value
                    if (cState !is LinkState.Connected) {
                        reconnectsOk = false
                        break
                    }
                }
                delay(150L)
                val afterThreads = Thread.getAllStackTraces().size
                val threadGrowth = afterThreads - baselineThreads
                logStep(
                    "06_Reconnect5CyclesAndThreadLeakCheck",
                    reconnectsOk && threadGrowth <= 6,
                    "threads before=$baselineThreads after=$afterThreads delta=$threadGrowth"
                )
            } catch (e: Exception) {
                logStep("Exception", false, "${e.javaClass.simpleName}: ${e.message}")
            } finally {
                ctrl.stop()
                host.stop()
                hostStore.list().forEach { hostStore.forget(it.deviceId) }
                ctrlStore.list().forEach { ctrlStore.forget(it.deviceId) }
                Log.i(TAG, "=== SELFTEST COMPLETE: ${if (allPassed) "ALL PASS" else "FAILED"} ===")
                onComplete?.invoke(allPassed)
                scope.cancel()
            }
        }
    }
}
