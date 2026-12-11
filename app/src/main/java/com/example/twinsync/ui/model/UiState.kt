package com.example.twinsync.ui.model

enum class DeviceRole {
    CONTROLLER,
    HOST_STANDBY
}

enum class StreamState {
    STANDBY,
    LIVE
}

enum class AlertCategory {
    CALL,
    MESSAGE,
    POWER,
    SYSTEM
}

data class PocketAlert(
    val id: Int,
    val title: String,
    val body: String,
    val timeLabel: String,
    val isRecent: Boolean,
    val category: AlertCategory
)

data class StreamProfile(
    val fpsLabel: String,
    val detailLabel: String,
    val hudBadge: String
)

data class DashboardUiState(
    val role: DeviceRole,
    val linkedDeviceName: String,
    val linkedHostTag: String,
    val batteryPercent: Int,
    val linkProtocolLabel: String,
    val streamState: StreamState,
    val audioEnabled: Boolean,
    val profile: StreamProfile,
    val alerts: List<PocketAlert>,
    val latencyMs: Int,
    val cipherLabel: String,
    val ramLabel: String,
    val clockLabel: String
) {
    init {
        require(alerts.size <= MAX_ALERTS) { "Alert ring buffer cannot exceed $MAX_ALERTS items" }
    }

    companion object {
        const val MAX_ALERTS = 5

        fun initialStandby(): DashboardUiState = DashboardUiState(
            role = DeviceRole.CONTROLLER,
            linkedDeviceName = "",
            linkedHostTag = "",
            batteryPercent = 0,
            linkProtocolLabel = "",
            streamState = StreamState.STANDBY,
            audioEnabled = true,
            profile = StreamProfile(
                fpsLabel = "25 FPS",
                detailLabel = "1200px · 1.5 Mbps",
                hudBadge = "1200P 25FPS"
            ),
            alerts = emptyList(),
            latencyMs = 0,
            cipherLabel = "AES-GCM-256",
            ramLabel = "",
            clockLabel = ""
        )
    }
}
