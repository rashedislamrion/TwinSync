package com.example.twinsync.ui.model

/**
 * Static preview state used during UI foundation milestone.
 * Replaced by live Wi-Fi P2P / NotificationListener telemetry in later milestones.
 */
object PreviewState {

    val ecoProfile = StreamProfile(
        fpsLabel = "25 FPS",
        detailLabel = "540p Eco (2GB RAM)",
        hudBadge = "540P 25FPS"
    )

    val balancedProfile = StreamProfile(
        fpsLabel = "30 FPS",
        detailLabel = "720p Balanced",
        hudBadge = "720P 30FPS"
    )

    fun initial(): DashboardUiState = DashboardUiState(
        role = DeviceRole.CONTROLLER,
        linkedDeviceName = "Tecno Pop 6 Pro",
        linkedHostTag = "TECNO-POP6P-HOST",
        batteryPercent = 88,
        linkProtocolLabel = "WI-FI P2P • AES-256",
        streamState = StreamState.STANDBY,
        audioEnabled = true,
        profile = ecoProfile,
        alerts = listOf(
            PocketAlert(
                id = 1,
                title = "WhatsApp • Incoming Call",
                body = "Dad is calling on pocket SIM",
                timeLabel = "JUST NOW",
                isRecent = true,
                category = AlertCategory.CALL
            ),
            PocketAlert(
                id = 2,
                title = "Messages • OTP Code",
                body = "2FA code: 849-201 for banking portal",
                timeLabel = "2M AGO",
                isRecent = false,
                category = AlertCategory.MESSAGE
            ),
            PocketAlert(
                id = 3,
                title = "Android System • Power",
                body = "Host battery reached 88% on standby",
                timeLabel = "11M AGO",
                isRecent = false,
                category = AlertCategory.POWER
            )
        ),
        latencyMs = 14,
        cipherLabel = "AES-GCM-256",
        ramLabel = "RAM: 38/2048 MB",
        clockLabel = "10:42 AM"
    )
}
