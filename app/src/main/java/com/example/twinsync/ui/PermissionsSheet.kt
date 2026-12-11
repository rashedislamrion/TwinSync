package com.example.twinsync.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.example.twinsync.R
import com.example.twinsync.databinding.BottomSheetPermissionsBinding
import com.example.twinsync.util.PermissionChecker
import com.example.twinsync.util.PermissionStatus
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Custom AppCompat full-height modal sheet for TwinSync Diagnostics & Permissions.
 * Built without Material Components to keep APK and RAM footprint minimal.
 */
class PermissionsSheet(
    private val hostActivity: AppCompatActivity,
    private val onRequestWifiPermission: () -> Unit,
    private val onRequestPostNotifications: () -> Unit,
    private val onRequestAudioCapture: () -> Unit = {},
    private val isHideMessageText: () -> Boolean,
    private val onToggleHideMessageText: (Boolean) -> Unit,
    private val isTouchSafeMode: () -> Boolean = { false },
    private val onToggleTouchSafeMode: (Boolean) -> Unit = {},
    private val isWifiDirectActive: () -> Boolean,
    private val onToggleWifiDirect: (Boolean) -> Unit
) : AppCompatDialog(hostActivity, R.style.Theme_TwinSync_SheetDialog) {

    private lateinit var binding: BottomSheetPermissionsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = BottomSheetPermissionsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.let { win ->
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(win, false)
            WindowInsetsControllerCompat(win, win.decorView).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.diagScrollRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setupListeners()
        refresh()
    }

    private fun setupListeners() {
        binding.btnDiagBack.setOnClickListener { dismiss() }
        binding.btnReturnDashboard.setOnClickListener { dismiss() }
        binding.btnRunDeviceCheck.setOnClickListener {
            dismiss()
            DeviceCheckDialog(hostActivity).show()
        }
        binding.btnCopySessionReport.setOnClickListener {
            com.example.twinsync.diag.SessionReportBuilder.copyToClipboard(hostActivity, "Diagnostics sheet")
        }

        binding.btnWifiAction.setOnClickListener {
            onRequestWifiPermission()
        }

        binding.btnPostNotifAction.setOnClickListener {
            onRequestPostNotifications()
        }

        binding.btnNotifAction.setOnClickListener {
            openSettingsOrFallback(
                action = Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                helpContainer = binding.helpNotifRestricted
            )
        }

        binding.btnA11yAction.setOnClickListener {
            openSettingsOrFallback(
                action = Settings.ACTION_ACCESSIBILITY_SETTINGS,
                helpContainer = binding.helpA11yRestricted
            )
        }

        binding.btnBatteryAction.setOnClickListener {
            openBatteryExemptionSettings()
        }

        binding.btnAudioCaptureAction.setOnClickListener {
            onRequestAudioCapture()
        }

        binding.btnTouchModeToggle.setOnClickListener {
            onToggleTouchSafeMode(!isTouchSafeMode())
            renderTouchModeCard()
        }

        binding.btnNotifAppInfo.setOnClickListener { openAppInfo() }
        binding.btnA11yAppInfo.setOnClickListener { openAppInfo() }

        binding.tvNotifAdbCmd.setOnClickListener {
            copyAdbCommand(binding.tvNotifAdbCmd.text.toString())
        }
        binding.tvA11yAdbCmd.setOnClickListener {
            copyAdbCommand(binding.tvA11yAdbCmd.text.toString())
        }

        binding.btnHideTextToggle.setOnClickListener {
            onToggleHideMessageText(!isHideMessageText())
            renderHideMessageTextCard()
        }

        binding.btnAdvP2pToggle.setOnClickListener {
            onToggleWifiDirect(!isWifiDirectActive())
            renderWifiDirectCard()
        }
    }

    fun refresh() {
        if (!::binding.isInitialized) return

        val audit = PermissionChecker.checkAll(hostActivity)
        val passed = audit.passedCount
        val total = audit.totalCount

        binding.tvPassSummary.text = String.format(Locale.US, "%d / %d PASS", passed, total)
        binding.dotPassSummary.setBackgroundResource(
            if (passed == total) R.drawable.bg_dot_green else R.drawable.bg_dot_orange
        )

        val heap = PermissionChecker.readHeapStats()
        binding.tvHeapValue.text = String.format(
            Locale.US,
            "%.1f / %.0f MB",
            heap.usedMb,
            heap.budgetMb
        )
        val trackWidthPx = (84f * hostActivity.resources.displayMetrics.density).roundToInt()
        val fillParams = binding.heapProgressFill.layoutParams
        fillParams.width = (trackWidthPx * heap.fraction).roundToInt().coerceAtLeast(8)
        binding.heapProgressFill.layoutParams = fillParams

        bindPermissionCard(
            status = audit.wifiNearby,
            card = binding.cardWifi,
            icon = binding.ivWifiIcon,
            subLabel = binding.tvWifiSub,
            badge = binding.badgeWifi,
            desc = binding.tvWifiDesc,
            divider = binding.dividerWifi,
            footerLeft = binding.tvWifiFooterLeft,
            footerRight = binding.tvWifiFooterRight,
            actionButton = binding.btnWifiAction,
            restrictedHelp = null,
            grantedSubText = null,
            neededSubText = null
        )

        bindPermissionCard(
            status = audit.postNotifications,
            card = binding.cardPostNotif,
            icon = binding.ivPostNotifIcon,
            subLabel = binding.tvPostNotifSub,
            badge = binding.badgePostNotif,
            desc = binding.tvPostNotifDesc,
            divider = binding.dividerPostNotif,
            footerLeft = binding.tvPostNotifFooterLeft,
            footerRight = binding.tvPostNotifFooterRight,
            actionButton = binding.btnPostNotifAction,
            restrictedHelp = null,
            grantedSubText = null,
            neededSubText = null
        )

        bindPermissionCard(
            status = audit.notificationListener,
            card = binding.cardNotif,
            icon = binding.ivNotifIcon,
            subLabel = binding.tvNotifSub,
            badge = binding.badgeNotif,
            desc = binding.tvNotifDesc,
            divider = binding.dividerNotif,
            footerLeft = binding.tvNotifFooterLeft,
            footerRight = binding.tvNotifFooterRight,
            actionButton = binding.btnNotifAction,
            restrictedHelp = binding.helpNotifRestricted,
            grantedSubText = "LISTENER BOUND",
            neededSubText = if (audit.notificationListenerEnabledInSettings) "REBINDING LISTENER" else "SYSTEM INTERCEPT"
        )

        bindPermissionCard(
            status = audit.accessibilityTouch,
            card = binding.cardA11y,
            icon = binding.ivA11yIcon,
            subLabel = binding.tvA11ySub,
            badge = binding.badgeA11y,
            desc = binding.tvA11yDesc,
            divider = binding.dividerA11y,
            footerLeft = binding.tvA11yFooterLeft,
            footerRight = binding.tvA11yFooterRight,
            actionButton = binding.btnA11yAction,
            restrictedHelp = binding.helpA11yRestricted,
            grantedSubText = hostActivity.getString(R.string.perm_a11y_sub_ok),
            neededSubText = hostActivity.getString(R.string.perm_a11y_sub_needed)
        )

        bindPermissionCard(
            status = audit.batteryExemption,
            card = binding.cardBattery,
            icon = binding.ivBatteryIcon,
            subLabel = binding.tvBatterySub,
            badge = binding.badgeBatteryPerm,
            desc = binding.tvBatteryDesc,
            divider = binding.dividerBattery,
            footerLeft = binding.tvBatteryFooterLeft,
            footerRight = binding.tvBatteryFooterRight,
            actionButton = binding.btnBatteryAction,
            restrictedHelp = null,
            grantedSubText = null,
            neededSubText = null
        )

        bindPermissionCard(
            status = audit.audioCapture,
            card = binding.cardAudioCapture,
            icon = binding.ivAudioCaptureIcon,
            subLabel = binding.tvAudioCaptureSub,
            badge = binding.badgeAudioCapture,
            desc = binding.tvAudioCaptureDesc,
            divider = binding.dividerAudioCapture,
            footerLeft = binding.tvAudioCaptureFooterLeft,
            footerRight = binding.tvAudioCaptureFooterRight,
            actionButton = binding.btnAudioCaptureAction,
            restrictedHelp = null,
            grantedSubText = "PLAYBACK CAPTURE READY",
            neededSubText = "RECORD_AUDIO NEEDED"
        )

        renderHideMessageTextCard()
        renderTouchModeCard()
        renderWifiDirectCard()
    }

    private fun renderTouchModeCard() {
        val safe = isTouchSafeMode()
        val accent = ContextCompat.getColor(hostActivity, R.color.accent_signal)
        val primary = ContextCompat.getColor(hostActivity, R.color.text_primary)
        val secondary = ContextCompat.getColor(hostActivity, R.color.text_secondary)
        val white = ContextCompat.getColor(hostActivity, R.color.white)

        binding.badgeTouchMode.setText(if (safe) R.string.touch_mode_safe else R.string.touch_mode_live)
        binding.badgeTouchMode.setBackgroundResource(
            if (safe) R.drawable.bg_badge_mono else R.drawable.bg_badge_action
        )
        binding.badgeTouchMode.setTextColor(if (safe) secondary else white)
        binding.ivTouchModeIcon.setColorFilter(if (safe) secondary else accent)
        binding.btnTouchModeToggle.text = if (safe) "Switch to Live Mode" else "Switch to Safe Mode"
    }

    private fun renderHideMessageTextCard() {
        val hidden = isHideMessageText()
        val accent = ContextCompat.getColor(hostActivity, R.color.accent_signal)
        val primary = ContextCompat.getColor(hostActivity, R.color.text_primary)
        val secondary = ContextCompat.getColor(hostActivity, R.color.text_secondary)
        val white = ContextCompat.getColor(hostActivity, R.color.white)

        binding.badgeHideText.setText(if (hidden) R.string.adv_p2p_badge_on else R.string.adv_p2p_badge_off)
        binding.badgeHideText.setBackgroundResource(
            if (hidden) R.drawable.bg_badge_action else R.drawable.bg_badge_mono
        )
        binding.badgeHideText.setTextColor(if (hidden) white else secondary)
        binding.ivHideTextIcon.setColorFilter(if (hidden) accent else primary)
        binding.btnHideTextToggle.setText(
            if (hidden) R.string.privacy_hide_btn_on else R.string.privacy_hide_btn_off
        )
    }

    private fun renderWifiDirectCard() {
        val active = isWifiDirectActive()
        val accent = ContextCompat.getColor(hostActivity, R.color.accent_signal)
        val primary = ContextCompat.getColor(hostActivity, R.color.text_primary)
        val secondary = ContextCompat.getColor(hostActivity, R.color.text_secondary)
        val white = ContextCompat.getColor(hostActivity, R.color.white)

        binding.badgeAdvP2p.setText(if (active) R.string.adv_p2p_badge_on else R.string.adv_p2p_badge_off)
        binding.badgeAdvP2p.setBackgroundResource(
            if (active) R.drawable.bg_badge_action else R.drawable.bg_badge_mono
        )
        binding.badgeAdvP2p.setTextColor(if (active) white else secondary)
        binding.ivAdvP2pIcon.setColorFilter(if (active) accent else primary)
        binding.btnAdvP2pToggle.setText(
            if (active) R.string.adv_p2p_btn_disable else R.string.adv_p2p_btn_enable
        )
    }

    private fun bindPermissionCard(
        status: PermissionStatus,
        card: View,
        icon: ImageView,
        subLabel: TextView,
        badge: TextView,
        desc: TextView,
        divider: View,
        footerLeft: View,
        footerRight: View,
        actionButton: View,
        restrictedHelp: View?,
        grantedSubText: String?,
        neededSubText: String?
    ) {
        val isGranted = status == PermissionStatus.GRANTED
        val textPrimary = ContextCompat.getColor(hostActivity, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(hostActivity, R.color.text_secondary)
        val accentSignal = ContextCompat.getColor(hostActivity, R.color.accent_signal)
        val statusSecure = ContextCompat.getColor(hostActivity, R.color.status_secure)
        val white = ContextCompat.getColor(hostActivity, R.color.white)

        card.setBackgroundResource(
            if (isGranted) R.drawable.bg_bento_card else R.drawable.bg_card_action_needed
        )
        icon.setBackgroundResource(
            if (isGranted) R.drawable.bg_circle_segmented else R.drawable.bg_circle_orange_tint
        )
        icon.setColorFilter(if (isGranted) textPrimary else accentSignal)

        if (grantedSubText != null && neededSubText != null) {
            subLabel.text = if (isGranted) grantedSubText else neededSubText
        }
        subLabel.setTextColor(if (isGranted) textSecondary else accentSignal)

        badge.setBackgroundResource(
            if (isGranted) R.drawable.bg_badge_secure else R.drawable.bg_badge_action
        )
        badge.setTextColor(if (isGranted) statusSecure else white)
        badge.setText(if (isGranted) R.string.badge_granted else R.string.badge_action_needed)

        desc.setTextColor(if (isGranted) textSecondary else textPrimary)

        divider.isVisible = isGranted
        footerLeft.isVisible = isGranted
        footerRight.isVisible = isGranted
        actionButton.isVisible = !isGranted
        restrictedHelp?.isVisible = !isGranted
    }

    private fun openSettingsOrFallback(action: String, helpContainer: View) {
        try {
            val intent = Intent(action)
            hostActivity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            helpContainer.isVisible = true
            Toast.makeText(
                hostActivity,
                R.string.restricted_help_text,
                Toast.LENGTH_LONG
            ).show()
            openAppInfo()
        }
    }

    private fun openBatteryExemptionSettings() {
        val pkgUri = Uri.parse("package:${hostActivity.packageName}")
        try {
            val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
            hostActivity.startActivity(direct)
        } catch (_: ActivityNotFoundException) {
            try {
                hostActivity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                openAppInfo()
            }
        }
    }

    private fun openAppInfo() {
        try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${hostActivity.packageName}")
            )
            hostActivity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(hostActivity, R.string.restricted_help_text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyAdbCommand(command: String) {
        val clipboard = hostActivity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("TwinSync ADB", command))
        Toast.makeText(hostActivity, R.string.toast_adb_copied, Toast.LENGTH_SHORT).show()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        SafeKeyEvents.dispatchSafe(event) { super.dispatchKeyEvent(event) }
}
