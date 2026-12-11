package com.example.twinsync.util

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.twinsync.service.PocketNotificationListener
import com.example.twinsync.service.RemoteInputService

enum class PermissionStatus {
    GRANTED,
    ACTION_NEEDED
}

data class PermissionAuditResult(
    val wifiNearby: PermissionStatus,
    val postNotifications: PermissionStatus,
    val notificationListener: PermissionStatus,
    val notificationListenerEnabledInSettings: Boolean,
    val accessibilityTouch: PermissionStatus,
    val accessibilityEnabledInSettings: Boolean,
    val audioCapture: PermissionStatus,
    val batteryExemption: PermissionStatus
) {
    val passedCount: Int
        get() = listOf(
            wifiNearby,
            postNotifications,
            notificationListener,
            accessibilityTouch,
            audioCapture,
            batteryExemption
        ).count { it == PermissionStatus.GRANTED }

    val totalCount: Int
        get() = 6
}

data class HeapStats(
    val usedMb: Float,
    val budgetMb: Float
) {
    val fraction: Float
        get() = (usedMb / budgetMb).coerceIn(0.05f, 1.0f)
}

object PermissionChecker {

    private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"
    private const val HEAP_BUDGET_MB = 48.0f

    fun nearbyWifiPermissionName(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    }

    fun checkAll(context: Context): PermissionAuditResult {
        val listenerEnabled = isExactNotificationListenerEnabled(context)
        val listenerActive = listenerEnabled && PocketNotificationListener.isConnected
        val a11yEnabled = isExactAccessibilityServiceEnabled(context)
        val a11yActive = a11yEnabled && RemoteInputService.isConnected
        return PermissionAuditResult(
            wifiNearby = checkWifiNearby(context),
            postNotifications = checkPostNotifications(context),
            notificationListener = if (listenerActive) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED,
            notificationListenerEnabledInSettings = listenerEnabled,
            accessibilityTouch = if (a11yActive) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED,
            accessibilityEnabledInSettings = a11yEnabled,
            audioCapture = checkAudioCapture(context),
            batteryExemption = checkBatteryExemption(context)
        )
    }

    fun checkWifiNearby(context: Context): PermissionStatus {
        val perm = nearbyWifiPermissionName()
        val granted = ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        return if (granted) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED
    }

    fun checkPostNotifications(context: Context): PermissionStatus {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return PermissionStatus.GRANTED
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        return if (granted) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED
    }

    fun isExactNotificationListenerEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            ENABLED_NOTIFICATION_LISTENERS
        ).orEmpty()
        if (flat.isBlank()) return false
        val expected = ComponentName(context, PocketNotificationListener::class.java)
        return flat.split(':').any { raw ->
            val parsed = ComponentName.unflattenFromString(raw.trim())
            parsed != null && parsed == expected
        }
    }

    fun checkNotificationListener(context: Context): PermissionStatus {
        val active = isExactNotificationListenerEnabled(context) && PocketNotificationListener.isConnected
        return if (active) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED
    }

    fun isExactAccessibilityServiceEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        if (flat.isBlank()) return false
        val expected = ComponentName(context, RemoteInputService::class.java)
        return flat.split(':').any { raw ->
            val parsed = ComponentName.unflattenFromString(raw.trim())
            parsed != null && parsed == expected
        }
    }

    fun checkAccessibilityTouch(context: Context): PermissionStatus {
        val active = isExactAccessibilityServiceEnabled(context) && RemoteInputService.isConnected
        return if (active) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED
    }

    fun checkAudioCapture(context: Context): PermissionStatus {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        return if (granted) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED
    }

    fun checkBatteryExemption(context: Context): PermissionStatus {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoring = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        return if (ignoring) PermissionStatus.GRANTED else PermissionStatus.ACTION_NEEDED
    }

    fun readHeapStats(): HeapStats {
        val runtime = Runtime.getRuntime()
        val usedBytes = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val usedMb = usedBytes / (1024f * 1024f)
        return HeapStats(usedMb = usedMb, budgetMb = HEAP_BUDGET_MB)
    }
}
