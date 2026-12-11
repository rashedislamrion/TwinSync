package com.example.twinsync.diag

import com.example.twinsync.net.NetworkModeType
import java.util.Locale

data class DeviceInfoResult(
    val manufacturer: String,
    val model: String,
    val marketName: String,
    val release: String,
    val sdkInt: Int,
    val abi: String,
    val is64Bit: Boolean,
    val totalRamMb: Long,
    val memoryClassMb: Int,
    val isLowRamDevice: Boolean,
    val displayWidth: Int,
    val displayHeight: Int,
    val densityDpi: Int,
    val refreshRateHz: Float
)

data class PermissionsResult(
    val notificationListener: Boolean,
    val accessibilityService: Boolean,
    val recordAudio: Boolean,
    val postNotifications: Boolean,
    val batteryUnrestricted: Boolean
)

data class NetworkDiagResult(
    val mode: NetworkModeType,
    val localIp: String?,
    val gatewayIp: String?,
    val nsdWorking: Boolean
)

data class CryptoBenchmarkResult(
    val iterations: Int,
    val frameSizeBytes: Int,
    val totalMs: Long,
    val speedMBps: Double,
    val isWarning: Boolean
)

data class LoopbackPingResult(
    val roundTrips: Int,
    val minMs: Double,
    val avgMs: Double,
    val maxMs: Double,
    val isWarning: Boolean
)

data class VideoDiagResult(
    val encoderStep: Int,
    val encoderName: String,
    val isSoftwareEncoder: Boolean,
    val firstFrameLatencyMs: Long,
    val measuredFps: Float,
    val decoderName: String,
    val isSoftwareDecoder: Boolean,
    val decoderConfigured: Boolean,
    val isWarning: Boolean
)

data class AudioDiagResult(
    val hasOpusEncoder: Boolean,
    val hasAacEncoder: Boolean,
    val hasOpusDecoder: Boolean,
    val hasAacDecoder: Boolean,
    val loopbackSuccess: Boolean,
    val halLatencyMs: Int,
    val isWarning: Boolean
)

data class SystemBridgeResult(
    val mediaProjectionReady: Boolean,
    val touchInjectionReady: Boolean
)

data class FullDeviceCheckReport(
    val appVersion: String,
    val device: DeviceInfoResult,
    val permissions: PermissionsResult,
    val network: NetworkDiagResult,
    val crypto: CryptoBenchmarkResult,
    val link: LoopbackPingResult,
    val video: VideoDiagResult,
    val audio: AudioDiagResult,
    val bridge: SystemBridgeResult,
    val passCount: Int,
    val warnCount: Int,
    val failCount: Int,
    val recentEvents: List<String>,
    val lastCrashNote: String?
)

object DeviceCheckReportFormatter {

    fun format(report: FullDeviceCheckReport): String {
        val d = report.device
        val p = report.permissions
        val n = report.network
        val c = report.crypto
        val l = report.link
        val v = report.video
        val a = report.audio
        val b = report.bridge

        val sb = StringBuilder()
        sb.append("TWINSYNC DEVICE CHECK ").append(report.appVersion).append("\n")

        // 1. Device
        val bitness = if (d.is64Bit) "64-bit" else "32-bit"
        val marketStr = if (d.marketName.isNotBlank() && !d.model.contains(d.marketName, ignoreCase = true)) {
            " (${d.marketName})"
        } else ""
        sb.append(
            String.format(
                Locale.US,
                "Device: %s %s%s | Android %s (SDK %d, %s %s) | RAM %dMB/%dMB (lowRam=%b) | Display %dx%d@%ddpi %.0fHz\n",
                d.manufacturer,
                d.model,
                marketStr,
                d.release,
                d.sdkInt,
                bitness,
                d.abi,
                d.totalRamMb,
                d.memoryClassMb,
                d.isLowRamDevice,
                d.displayWidth,
                d.displayHeight,
                d.densityDpi,
                d.refreshRateHz
            )
        )

        // 2. Permissions
        sb.append(
            String.format(
                Locale.US,
                "Permissions: NotifListener=%s AccService=%s AudioRecord=%s PostNotif=%s BatteryUnrestricted=%s\n",
                passFail(p.notificationListener),
                passFail(p.accessibilityService),
                passFail(p.recordAudio),
                passFail(p.postNotifications),
                passFail(p.batteryUnrestricted)
            )
        )

        // 3. Network
        val nsdStr = passFail(n.nsdWorking)
        sb.append(
            String.format(
                Locale.US,
                "Network: Mode=%s LocalIP=%s Gateway=%s NSD=%s\n",
                n.mode.name,
                n.localIp ?: "none",
                n.gatewayIp ?: "none",
                nsdStr
            )
        )

        // 4. Crypto
        val cryptoStatus = if (c.isWarning) "WARN" else "PASS"
        sb.append(
            String.format(
                Locale.US,
                "Crypto: AES-256-GCM %dx%dKB in %dms (%.1f MB/s) [%s]\n",
                c.iterations,
                c.frameSizeBytes / 1024,
                c.totalMs,
                c.speedMBps,
                cryptoStatus
            )
        )

        // 5. Link
        val linkStatus = if (l.isWarning) "WARN" else "PASS"
        sb.append(
            String.format(
                Locale.US,
                "Link: TCP Loopback %d RTT min/avg/max = %.1f/%.1f/%.1f ms [%s]\n",
                l.roundTrips,
                l.minMs,
                l.avgMs,
                l.maxMs,
                linkStatus
            )
        )

        // 6. Video
        val encHwSw = if (v.isSoftwareEncoder) "SW" else "HW"
        val decHwSw = if (v.isSoftwareDecoder) "SW" else "HW"
        val videoStatus = if (v.isWarning) "WARN" else "PASS"
        sb.append(
            String.format(
                Locale.US,
                "Video: Encoder=Step %d %s (%s) Latency=%dms FPS=%.1f Decoder=%s (%s) [%s]\n",
                v.encoderStep,
                v.encoderName,
                encHwSw,
                v.firstFrameLatencyMs,
                v.measuredFps,
                v.decoderName,
                decHwSw,
                videoStatus
            )
        )

        // 7. Audio
        val audioStatus = if (a.isWarning) "WARN" else "PASS"
        sb.append(
            String.format(
                Locale.US,
                "Audio: OpusEnc=%s AacEnc=%s Loopback=%s [%s]\n",
                yesNo(a.hasOpusEncoder),
                yesNo(a.hasAacEncoder),
                passFail(a.loopbackSuccess),
                audioStatus
            )
        )

        // 8. Projection / Accessibility
        sb.append(
            String.format(
                Locale.US,
                "Projection/A11y: MediaProjection=%s TouchInjection=%s\n",
                if (b.mediaProjectionReady) "READY" else "NEEDS_CONSENT",
                if (b.touchInjectionReady) "READY" else "DISABLED"
            )
        )

        // 9. Summary
        sb.append(
            String.format(
                Locale.US,
                "Summary: %d PASS, %d WARN, %d FAIL\n",
                report.passCount,
                report.warnCount,
                report.failCount
            )
        )

        // 10. EventLog
        sb.append("EventLog (last ").append(report.recentEvents.size).append("):\n")
        if (report.recentEvents.isEmpty()) {
            sb.append("  (none)\n")
        } else {
            for (event in report.recentEvents) {
                sb.append("  ").append(event).append("\n")
            }
        }

        // 11. Last Crash
        sb.append("Last Crash: ").append(report.lastCrashNote ?: "None").append("\n")

        return sb.toString().trimEnd()
    }

    private fun passFail(b: Boolean): String = if (b) "PASS" else "FAIL"
    private fun yesNo(b: Boolean): String = if (b) "YES" else "NO"
}
