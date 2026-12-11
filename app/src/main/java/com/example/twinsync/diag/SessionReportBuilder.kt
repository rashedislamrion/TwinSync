package com.example.twinsync.diag

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import com.example.twinsync.BuildConfig
import com.example.twinsync.R
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.audio.AudioState
import com.example.twinsync.input.InputCapsMessage
import com.example.twinsync.link.LinkState
import com.example.twinsync.stream.StreamTelemetrySnapshot
import com.example.twinsync.stream.StreamUiPhase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Formats a sanitized, single-tap shareable diagnostic & live-session summary.
 * Strictly strips tokens, SAS codes, cryptographic keys, and message text.
 */
object SessionReportBuilder {

    private val URI_TOKEN_REGEX = Regex("([?&]t=)([^&\\s]+)", RegexOption.IGNORE_CASE)
    private val SAS_REGEX = Regex("(\\bsas(?:Code)?\\s*[=:]\\s*)\\d{4,8}\\b", RegexOption.IGNORE_CASE)
    private val LABELED_SECRET_REGEX = Regex(
        "((?:token|secret|key|pairingToken|notifBody|notifTitle|messageText|password|passphrase)\\s*[=:]\\s*)([^\\s,;\\]\\}]+)",
        RegexOption.IGNORE_CASE
    )
    private val LONG_BLOB_REGEX = Regex("\\b(?=[A-Za-z0-9+/_-]*\\d)[A-Za-z0-9+/_-]{32,}={0,2}\\b")

    fun build(context: Context): String {
        val app = context.applicationContext as TwinSyncApp
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val totalMb = (mi.totalMem / (1024L * 1024L)).toInt()
        val lowRam = am?.isLowRamDevice ?: false
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        val deviceSummary = String.format(
            Locale.US,
            "%s %s | Android %s (SDK %d, %s, %dMB, lowRam=%b)",
            Build.MANUFACTURER,
            Build.MODEL,
            Build.VERSION.RELEASE,
            Build.VERSION.SDK_INT,
            abi,
            totalMb,
            lowRam
        )

        val roleName = app.prefs.getLastRole().name
        val linkState = app.linkEngine.state.value
        val netResolved = app.networkBinder.resolveCurrentMode()
        val netMode = netResolved.type.name
        val localIp = netResolved.localIpv4
        val streamPhase = app.streamCoordinator.phase.value
        val telemetry = app.streamCoordinator.telemetry.value
        val audioState = app.streamCoordinator.audioState.value
        val inputCaps = app.streamCoordinator.inputCaps.value
        val crashNote = CrashReporter.readCrashNote(context)
        val recentEvents = EventLog.getEntries().takeLast(40).map { it.format() }

        return formatReport(
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})",
            deviceSummary = deviceSummary,
            roleName = roleName,
            linkSummary = summarizeLinkState(linkState),
            networkModeName = netMode,
            localIp = localIp,
            streamPhaseName = summarizeStreamPhase(streamPhase),
            telemetry = telemetry,
            audioState = audioState,
            inputCaps = inputCaps,
            lastCrashNote = crashNote,
            recentEvents = recentEvents,
            generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        )
    }

    /** Builds a redacted report, copies it to the system clipboard, and shows confirmation Toast. */
    fun copyToClipboard(context: Context, sourceLabel: String): String {
        val reportText = build(context)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("TwinSync Session Report", reportText))
        Toast.makeText(context, context.getString(R.string.toast_session_report_copied), Toast.LENGTH_SHORT).show()
        EventLog.log("SessionReport", "Copied from $sourceLabel")
        return reportText
    }

    fun formatReport(
        appVersion: String,
        deviceSummary: String,
        roleName: String,
        linkSummary: String,
        networkModeName: String,
        localIp: String?,
        streamPhaseName: String,
        telemetry: StreamTelemetrySnapshot,
        audioState: AudioState,
        inputCaps: InputCapsMessage,
        lastCrashNote: String?,
        recentEvents: List<String>,
        generatedAt: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("TWINSYNC SESSION REPORT ").append(redactSensitive(appVersion))
        if (generatedAt.isNotBlank()) {
            sb.append(" @ ").append(generatedAt)
        }
        sb.append('\n')
        sb.append("Device: ").append(redactSensitive(deviceSummary)).append('\n')
        sb.append("Role: ").append(redactSensitive(roleName))
            .append(" | Link: ").append(redactSensitive(linkSummary)).append('\n')
        sb.append("Network: Mode=").append(redactSensitive(networkModeName))
            .append(" LocalIP=").append(redactSensitive(localIp ?: "none")).append('\n')
        sb.append("Stream: Phase=").append(redactSensitive(streamPhaseName))
            .append(" Preset=").append(telemetry.preset.name)
            .append(" SharpAllowed=").append(telemetry.sharpAllowed).append('\n')
        sb.append(
            String.format(
                Locale.US,
                "Video: %dx%d (host %dx%d) | %d/%d fps | %d kbps | loss=%.1f%% | queue=%dms | rtt=%dms | weak=%b reconn=%b\n",
                telemetry.encodedWidth,
                telemetry.encodedHeight,
                telemetry.hostRealWidth,
                telemetry.hostRealHeight,
                telemetry.measuredFps,
                telemetry.targetFps,
                telemetry.receivedKbps,
                telemetry.lossPercent,
                telemetry.decoderQueueMs,
                telemetry.rttMs,
                telemetry.weakSignal,
                telemetry.reconnecting
            )
        )
        sb.append("Codecs: Enc=").append(telemetry.encoderName.ifBlank { "idle" })
            .append(" | Dec=").append(telemetry.decoderName.ifBlank { "idle" }).append('\n')
        sb.append("Audio: State=").append(audioState.name)
            .append(" | Codec=").append(telemetry.audioCodecLabel.ifBlank { "idle" })
            .append(" | PPS=").append(telemetry.audioPacketsPerSec).append('\n')
        sb.append("Touch/Input: A11y=").append(inputCaps.accessibilityConnected)
            .append(" RemoteCtrl=").append(inputCaps.remoteControlAllowed)
            .append(" Text=").append(inputCaps.textInputSupported).append('\n')
        sb.append("Last Crash: ").append(
            lastCrashNote?.let { redactSensitive(it.replace('\n', ' ').take(240)) } ?: "None"
        ).append('\n')
        sb.append("EventLog (last ").append(recentEvents.size).append("):\n")
        if (recentEvents.isEmpty()) {
            sb.append("  (none)\n")
        } else {
            for (line in recentEvents) {
                sb.append("  ").append(redactSensitive(line)).append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    fun summarizeLinkState(state: LinkState): String = when (state) {
        is LinkState.Idle -> "Idle"
        is LinkState.Listening -> "Listening(ip=${state.localIp ?: "none"}:${state.port}, pairSec=${state.pairingModeSecondsLeft})"
        is LinkState.Discovering -> "Discovering(peers=${state.discoveredPeers.size}, subnet=${state.subnetScanning})"
        is LinkState.Connecting -> "Connecting(${state.targetLabel})"
        is LinkState.Pairing -> "Pairing(isHost=${state.isHost}, confirmed=${state.localConfirmed})"
        is LinkState.Authenticating -> "Authenticating(${state.peerLabel})"
        is LinkState.Connected -> "Connected(peer=${state.peer.displayName}, rtt=${state.rttMs}ms)"
        is LinkState.Reconnecting -> "Reconnecting(attempt=${state.attempt}, waitWifi=${state.waitingForWifi})"
        is LinkState.Failed -> "Failed(${state.reason})"
    }

    fun summarizeStreamPhase(phase: StreamUiPhase): String = when (phase) {
        is StreamUiPhase.Standby -> "Standby"
        is StreamUiPhase.Requesting -> "Requesting"
        is StreamUiPhase.Live -> "Live(stream=${phase.config.streamId}, reconn=${phase.reconnecting})"
        is StreamUiPhase.HostWaitingConsent -> "HostWaitingConsent"
        is StreamUiPhase.HostSharing -> "HostSharing(${phase.profile.preset.name} edge=${phase.profile.maxLongEdge}@${phase.profile.fps})"
        is StreamUiPhase.HostArmed -> "HostArmed"
        is StreamUiPhase.Error -> "Error(${phase.reason.name})"
    }

    fun redactSensitive(text: String): String {
        var out = URI_TOKEN_REGEX.replace(text, "$1[REDACTED]")
        out = SAS_REGEX.replace(out, "$1[REDACTED]")
        out = LABELED_SECRET_REGEX.replace(out, "$1[REDACTED]")
        out = LONG_BLOB_REGEX.replace(out, "[REDACTED_KEY]")
        return out
    }
}
