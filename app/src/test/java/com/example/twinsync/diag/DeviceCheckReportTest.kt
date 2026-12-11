package com.example.twinsync.diag

import com.example.twinsync.net.NetworkModeType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCheckReportTest {

    @Test
    fun testReportFormattingTemplateAndNoForbiddenFields() {
        val sampleReport = FullDeviceCheckReport(
            appVersion = "1.0.0-rc2",
            device = DeviceInfoResult(
                manufacturer = "Samsung",
                model = "SM-S911B",
                marketName = "Galaxy S23",
                release = "14",
                sdkInt = 34,
                abi = "arm64-v8a",
                is64Bit = true,
                totalRamMb = 8192,
                memoryClassMb = 256,
                isLowRamDevice = false,
                displayWidth = 1080,
                displayHeight = 2340,
                densityDpi = 420,
                refreshRateHz = 120f
            ),
            permissions = PermissionsResult(
                notificationListener = true,
                accessibilityService = true,
                recordAudio = true,
                postNotifications = true,
                batteryUnrestricted = true
            ),
            network = NetworkDiagResult(
                mode = NetworkModeType.WIFI_CLIENT,
                localIp = "192.168.1.150",
                gatewayIp = "192.168.1.1",
                nsdWorking = true
            ),
            crypto = CryptoBenchmarkResult(
                iterations = 100,
                frameSizeBytes = 65536,
                totalMs = 18,
                speedMBps = 355.6,
                isWarning = false
            ),
            link = LoopbackPingResult(
                roundTrips = 10,
                minMs = 0.4,
                avgMs = 0.9,
                maxMs = 1.8,
                isWarning = false
            ),
            video = VideoDiagResult(
                encoderStep = 1,
                encoderName = "c2.qcom.avc.encoder",
                isSoftwareEncoder = false,
                firstFrameLatencyMs = 38,
                measuredFps = 29.8f,
                decoderName = "c2.qcom.avc.decoder",
                isSoftwareDecoder = false,
                decoderConfigured = true,
                isWarning = false
            ),
            audio = AudioDiagResult(
                hasOpusEncoder = true,
                hasAacEncoder = true,
                hasOpusDecoder = true,
                hasAacDecoder = true,
                loopbackSuccess = true,
                halLatencyMs = 12,
                isWarning = false
            ),
            bridge = SystemBridgeResult(
                mediaProjectionReady = true,
                touchInjectionReady = true
            ),
            passCount = 8,
            warnCount = 0,
            failCount = 0,
            recentEvents = listOf(
                "20:15:20.123 [LinkService] START_STICKY",
                "20:15:21.456 [LinkEngine] Connected"
            ),
            lastCrashNote = null
        )

        val text = DeviceCheckReportFormatter.format(sampleReport)

        // Template assertions
        assertTrue(text.startsWith("TWINSYNC DEVICE CHECK 1.0.0-rc2"))
        assertTrue(text.contains("Device: Samsung SM-S911B (Galaxy S23) | Android 14 (SDK 34, 64-bit arm64-v8a)"))
        assertTrue(text.contains("Permissions: NotifListener=PASS AccService=PASS AudioRecord=PASS PostNotif=PASS BatteryUnrestricted=PASS"))
        assertTrue(text.contains("Network: Mode=WIFI_CLIENT LocalIP=192.168.1.150 Gateway=192.168.1.1 NSD=PASS"))
        assertTrue(text.contains("Crypto: AES-256-GCM 100x64KB in 18ms (355.6 MB/s) [PASS]"))
        assertTrue(text.contains("Link: TCP Loopback 10 RTT min/avg/max = 0.4/0.9/1.8 ms [PASS]"))
        assertTrue(text.contains("Video: Encoder=Step 1 c2.qcom.avc.encoder (HW) Latency=38ms FPS=29.8 Decoder=c2.qcom.avc.decoder (HW) [PASS]"))
        assertTrue(text.contains("Audio: OpusEnc=YES AacEnc=YES Loopback=PASS [PASS]"))
        assertTrue(text.contains("Projection/A11y: MediaProjection=READY TouchInjection=READY"))
        assertTrue(text.contains("Summary: 8 PASS, 0 WARN, 0 FAIL"))
        assertTrue(text.contains("Last Crash: None"))

        // Strictly NO forbidden fields (PII, credentials, plaintext notification messages)
        assertFalse(text.contains("password", ignoreCase = true))
        assertFalse(text.contains("secret", ignoreCase = true))
        assertFalse(text.contains("token", ignoreCase = true))
        assertFalse(text.contains("messageText", ignoreCase = true))
        assertFalse(text.contains("notificationBody", ignoreCase = true))
    }
}
