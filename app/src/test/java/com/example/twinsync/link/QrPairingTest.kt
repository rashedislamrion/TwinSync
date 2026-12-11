package com.example.twinsync.link

import com.example.twinsync.crypto.InMemoryPeerKeyStore
import com.example.twinsync.crypto.PairingProtocol
import com.example.twinsync.net.Capabilities
import com.example.twinsync.net.ControlChannelConfig
import com.example.twinsync.net.LoopbackTransport
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QrPairingTest {

    private fun hostSnapshot() = LocalDeviceSnapshot(
        displayName = "S23 Host",
        model = "SM-S911B",
        appVersion = "1.1.0",
        capabilities = Capabilities.SCREEN_MIRROR or Capabilities.NOTIFICATIONS,
        screenWidthPx = 1080,
        screenHeightPx = 2340,
        densityDpi = 420,
        rotation = 0,
        batteryPercent = 90
    )

    private fun ctrlSnapshot() = LocalDeviceSnapshot(
        displayName = "Tecno Ctrl",
        model = "BE8",
        appVersion = "1.1.0",
        capabilities = Capabilities.REMOTE_TOUCH,
        screenWidthPx = 720,
        screenHeightPx = 1600,
        densityDpi = 280,
        rotation = 0,
        batteryPercent = 85
    )

    private fun testConfig() = LinkConfig(
        preferredPort = 0,
        preAuthTimeoutMs = 5_000,
        connectTimeoutMs = 3_000,
        sasConfirmTimeoutMs = 10_000L,
        channelConfig = ControlChannelConfig(pingIntervalMs = 10_000L, deadTimeoutMs = 25_000L),
        autoReconnect = false
    )

    @Test
    fun qrUriRoundTripAndZxingEncodeDecode() {
        val token = ByteArray(QrPairingUri.TOKEN_LEN) { (it + 7).toByte() }
        val uri = QrPairingUri.buildUri("192.168.0.101", 45873, "Galaxy S23\n\t ", token)
        assertTrue(uri.startsWith("twinsync://p1?h=192.168.0.101&p=45873&n="))

        // Full ZXing QR matrix encode -> pixel array -> RGBLuminanceSource -> QRCodeReader decode
        val matrix = QRCodeWriter().encode(uri, BarcodeFormat.QR_CODE, 256, 256)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        val decoded = QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, pixels)))
        ).text
        val parsed = QrPairingUri.parse(decoded)
        assertNotNull(parsed)
        assertEquals("192.168.0.101", parsed!!.host)
        assertEquals(45873, parsed.port)
        assertEquals("Galaxy S23", parsed.deviceName)
        assertArrayEquals(token, parsed.token)
    }

    @Test
    fun qrUriFuzzerRejectsPublicIpsMalformedAndInvalidTokens() {
        val badSamples = listOf(
            null,
            "",
            "https://192.168.0.1:45873",
            "twinsync://p2?h=192.168.0.1&p=45873&t=AAAAAAAAAAAAAAAAAAAAAA",
            "twinsync://p1?h=8.8.8.8&p=45873&t=AAAAAAAAAAAAAAAAAAAAAA",
            "twinsync://p1?h=google.com&p=45873&t=AAAAAAAAAAAAAAAAAAAAAA",
            "twinsync://p1?h=192.168.0.1&p=0&t=AAAAAAAAAAAAAAAAAAAAAA",
            "twinsync://p1?h=192.168.0.1&p=70000&t=AAAAAAAAAAAAAAAAAAAAAA",
            "twinsync://p1?h=192.168.0.1&p=45873&t=short",
            "twinsync://p1?h=192.168.0.1&p=45873&t=AAAAAAAAAAAAAAAAAAAA+/",
            "twinsync://p1?h=192.168.0.1&p=45873&n=${"A".repeat(600)}&t=AAAAAAAAAAAAAAAAAAAAAA"
        )
        for (sample in badSamples) {
            assertNull("Expected rejection for: $sample", QrPairingUri.parse(sample))
        }

        val rnd = Random(9911)
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789:/?=&_-+%!@#\$^*"
        for (i in 0 until 1000) {
            val len = rnd.nextInt(1, 200)
            val s = buildString {
                repeat(len) { append(chars[rnd.nextInt(chars.length)]) }
            }
            assertNull(QrPairingUri.parse(s))
        }
    }

    @Test
    fun qrToken120sExpiryAnd5AttemptLockoutAndMitmProofTamper() {
        var fakeNow = 1_000_000L
        val guard = PairingGuard(
            pairingWindowMs = 120_000L,
            lockoutDurationMs = 60_000L,
            maxFailuresBeforeLock = 3,
            maxQrFailuresBeforeLock = 5,
            qrTokenTtlMs = 120_000L,
            nowMs = { fakeNow }
        )

        assertTrue(guard.openPairingMode())
        val token = guard.activeQrTokenCopy()
        assertNotNull(token)

        val pubA = ByteArray(65) { 0x04 }
        val pubB = ByteArray(65) { 0x04 }
        val nonceA = ByteArray(16) { 0x11 }
        val nonceB = ByteArray(16) { 0x22 }

        // Valid transcript verifies; tampered pubB fails (MITM test)
        val validProof = PairingProtocol.computeQrProof(token!!, true, pubA, pubB, nonceA, nonceB)
        val tamperedPubB = pubB.copyOf().apply { this[10] = (this[10].toInt() xor 1).toByte() }
        assertNull(guard.verifyQrProofAndCreateAck(validProof, pubA, tamperedPubB, nonceA, nonceB))

        // 4 more bad token attempts -> 5th triggers 60s lockout & closes pairing mode
        val wrongToken = ByteArray(16) { 0x55 }
        val badProof = PairingProtocol.computeQrProof(wrongToken, true, pubA, pubB, nonceA, nonceB)
        repeat(4) {
            assertNull(guard.verifyQrProofAndCreateAck(badProof, pubA, pubB, nonceA, nonceB))
        }
        assertEquals(60, guard.lockoutSecondsLeft())
        assertFalse(guard.isPairingModeOpen())
        assertFalse(guard.openPairingMode())
        assertNull(guard.activeQrTokenCopy())

        // After lockout expires, verify 120s TTL expiry
        fakeNow += 61_000L
        assertTrue(guard.openPairingMode())
        assertNotNull(guard.activeQrTokenCopy())
        fakeNow += 120_001L
        assertNull(guard.activeQrTokenCopy())
        assertNull(guard.verifyQrProofAndCreateAck(badProof, pubA, pubB, nonceA, nonceB))
    }

    @Test
    fun qrAutoConfirmEndToEndAndWrongTokenRejectAndManualFallback(): Unit = runBlocking {
        val hostStore = InMemoryPeerKeyStore("host-dev")
        val ctrlStore = InMemoryPeerKeyStore("ctrl-dev")
        val hostEngine = LinkEngine(hostStore, LoopbackTransport(), StaticLocalDeviceProvider(hostSnapshot()), testConfig())
        val ctrlEngine = LinkEngine(ctrlStore, LoopbackTransport(), StaticLocalDeviceProvider(ctrlSnapshot()), testConfig())

        try {
            hostEngine.startHostStandby()
            val listening = withTimeout(5_000L) { hostEngine.state.first { it is LinkState.Listening } } as LinkState.Listening
            assertTrue(hostEngine.openPairingMode())
            val uri = withTimeout(5_000L) { hostEngine.currentQrUri.first { it != null } }
            assertNotNull(uri)
            val payload = QrPairingUri.parse(uri)!!

            // 1. Wrong token fails cleanly and does NOT auto-confirm or save keys
            val wrongPayload = payload.copy(token = ByteArray(16) { 0x7A })
            ctrlEngine.connectWithQrPayload(wrongPayload)
            withTimeout(5_000L) { ctrlEngine.state.first { it is LinkState.Failed } }
            assertTrue(hostStore.list().isEmpty())
            assertTrue(ctrlStore.list().isEmpty())

            // 2. Correct token auto-confirms BOTH Host and Controller without manual SAS
            ctrlEngine.connectWithQrPayload(payload)
            withTimeout(5_000L) { hostEngine.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { ctrlEngine.state.first { it is LinkState.Connected } }
            assertEquals(1, hostStore.list().size)
            assertEquals(1, ctrlStore.list().size)

            // 3. Manual fallback without QR still enters 6-digit SAS Pairing state and connects after confirmSas
            hostEngine.openPairingMode()
            ctrlEngine.connectManual("127.0.0.1", listening.port, forcePairing = true)
            withTimeout(5_000L) { hostEngine.state.first { it is LinkState.Pairing } }
            withTimeout(5_000L) { ctrlEngine.state.first { it is LinkState.Pairing } }
            hostEngine.confirmSas(true)
            ctrlEngine.confirmSas(true)
            withTimeout(5_000L) { hostEngine.state.first { it is LinkState.Connected } }
            withTimeout(5_000L) { ctrlEngine.state.first { it is LinkState.Connected } }
        } finally {
            ctrlEngine.stop()
            hostEngine.stop()
        }
    }
}
