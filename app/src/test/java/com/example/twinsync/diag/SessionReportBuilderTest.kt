package com.example.twinsync.diag

import com.example.twinsync.audio.AudioState
import com.example.twinsync.input.InputCapsMessage
import com.example.twinsync.link.LinkState
import com.example.twinsync.stream.StreamPreset
import com.example.twinsync.stream.StreamTelemetrySnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionReportBuilderTest {

    @Test
    fun `session report redacts tokens sas codes keys and message content`() {
        val report = SessionReportBuilder.formatReport(
            appVersion = "1.1.0 (5, release)",
            deviceSummary = "TECNO BE8 | Android 12 (SDK 31, armeabi-v7a, 1837MB, lowRam=true)",
            roleName = "CONTROLLER",
            linkSummary = SessionReportBuilder.summarizeLinkState(
                LinkState.Pairing(
                    sasCode = "482910",
                    peerLabel = "Galaxy S23",
                    isHost = false,
                    localConfirmed = false
                )
            ),
            networkModeName = "WIFI_CLIENT",
            localIp = "192.168.0.103",
            streamPhaseName = "Standby",
            telemetry = StreamTelemetrySnapshot(
                preset = StreamPreset.ECO,
                encodedWidth = 540,
                encodedHeight = 1170,
                hostRealWidth = 1080,
                hostRealHeight = 2340,
                targetFps = 25,
                measuredFps = 24,
                receivedKbps = 640,
                lossPercent = 0.5f,
                decoderQueueMs = 6,
                rttMs = 12,
                encoderName = "c2.qti.avc.encoder",
                decoderName = "c2.mtk.avc.decoder",
                audioCodecLabel = "OPUS",
                audioPacketsPerSec = 50
            ),
            audioState = AudioState.ACTIVE,
            inputCaps = InputCapsMessage(
                accessibilityConnected = true,
                remoteControlAllowed = true,
                canPerformGestures = true,
                textInputSupported = true
            ),
            lastCrashNote = "token=SuperSecret99 sas=482910 key=0123456789abcdef0123456789abcdef01234567",
            recentEvents = listOf(
                "12:00:01.000 [QR] Scanned twinsync://pair?v=1&ip=192.168.0.101&p=45873&n=S23&t=AbCdEf1234567890",
                "12:00:02.000 [Link] sasCode=913402 notifBody=OtpCode12345 peer=fedcba9876543210fedcba9876543210",
                "12:00:03.000 [Audio] AudioPlaybackCaptureConfiguration initialized"
            ),
            generatedAt = "2026-12-02 19:20:00"
        )

        assertTrue(report.contains("TWINSYNC SESSION REPORT 1.1.0"))
        assertTrue(report.contains("540x1170"))
        assertTrue(report.contains("c2.qti.avc.encoder"))
        assertTrue(report.contains("State=ACTIVE | Codec=OPUS | PPS=50"))
        assertFalse(report.contains("AbCdEf1234567890"))
        assertFalse(report.contains("482910"))
        assertFalse(report.contains("913402"))
        assertFalse(report.contains("SuperSecret99"))
        assertFalse(report.contains("OtpCode12345"))
        assertFalse(report.contains("0123456789abcdef0123456789abcdef01234567"))
        assertFalse(report.contains("fedcba9876543210fedcba9876543210"))
        assertTrue(report.contains("AudioPlaybackCaptureConfiguration"))
        assertTrue(report.contains("[REDACTED]"))
        assertTrue(report.contains("[REDACTED_KEY]"))
    }
}
