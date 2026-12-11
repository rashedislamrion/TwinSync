package com.example.twinsync.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.example.twinsync.R
import com.example.twinsync.databinding.DialogDeviceCheckBinding
import com.example.twinsync.diag.CrashReporter
import com.example.twinsync.diag.DeviceCheckEngine
import com.example.twinsync.diag.DeviceCheckReportFormatter
import com.example.twinsync.diag.EventLog
import com.example.twinsync.diag.FullDeviceCheckReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DeviceCheckDialog(
    private val hostActivity: AppCompatActivity
) : AppCompatDialog(hostActivity, R.style.Theme_TwinSync_SheetDialog) {

    private lateinit var binding: DialogDeviceCheckBinding
    private var checkJob: Job? = null
    private var currentFormattedReport: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogDeviceCheckBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.let { win ->
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(win, false)
            WindowInsetsControllerCompat(win, win.decorView).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
        val basePad = (16 * hostActivity.resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(basePad + bars.left, basePad + bars.top, basePad + bars.right, basePad + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)

        binding.btnDeviceCheckBack.setOnClickListener {
            dismiss()
        }

        binding.btnCopyReport.setOnClickListener {
            val reportText = currentFormattedReport
            if (!reportText.isNullOrBlank()) {
                val cm = hostActivity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = ClipData.newPlainText("TwinSync Device Check", reportText)
                cm?.setPrimaryClip(clip)
                Toast.makeText(hostActivity, "Device Check report copied to clipboard", Toast.LENGTH_SHORT).show()
                EventLog.log("DeviceCheck", "Report copied to clipboard")
            }
        }

        binding.btnClearCrashNote.setOnClickListener {
            CrashReporter.clearCrashNote(hostActivity)
            binding.btnClearCrashNote.isVisible = false
            Toast.makeText(hostActivity, "Crash note cleared", Toast.LENGTH_SHORT).show()
            EventLog.log("DeviceCheck", "Crash note cleared")
            runDiagnostic()
        }

        runDiagnostic()
    }

    fun runDiagnostic() {
        checkJob?.cancel()
        binding.pbCheckProgress.isVisible = true
        binding.tvCheckProgress.isVisible = true
        binding.btnCopyReport.isEnabled = false
        binding.btnCopyReport.alpha = 0.5f

        val engine = DeviceCheckEngine(hostActivity)

        checkJob = hostActivity.lifecycleScope.launch {
            try {
                val report: FullDeviceCheckReport = engine.runCheck { progress ->
                    binding.tvCheckProgress.text = progress
                }

                val formatted = DeviceCheckReportFormatter.format(report)
                currentFormattedReport = formatted
                android.util.Log.e("TwinSyncDeviceCheck", "\n=== TWINSYNC DEVICE CHECK REPORT BEGIN ===\n$formatted\n=== TWINSYNC DEVICE CHECK REPORT END ===")

                withContext(Dispatchers.Main) {
                    binding.pbCheckProgress.isVisible = false
                    binding.tvCheckProgress.text = "Completed · ${report.passCount} PASS, ${report.warnCount} WARN, ${report.failCount} FAIL"
                    binding.tvReportContent.text = formatted
                    binding.badgeCheckSummary.text = "${report.passCount} PASS"

                    if (report.warnCount > 0 || report.failCount > 0) {
                        binding.badgeCheckSummary.setBackgroundResource(R.drawable.bg_badge_action)
                        binding.badgeCheckSummary.setTextColor(hostActivity.getColor(R.color.white))
                    } else {
                        binding.badgeCheckSummary.setBackgroundResource(R.drawable.bg_badge_secure)
                        binding.badgeCheckSummary.setTextColor(hostActivity.getColor(R.color.status_secure))
                    }

                    binding.btnClearCrashNote.isVisible = CrashReporter.hasCrashNote(hostActivity)
                    binding.btnCopyReport.isEnabled = true
                    binding.btnCopyReport.alpha = 1.0f
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding.pbCheckProgress.isVisible = false
                    binding.tvCheckProgress.text = "Check error: ${e.message ?: "unknown"}"
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        SafeKeyEvents.dispatchSafe(event) { super.dispatchKeyEvent(event) }

    override fun onStop() {
        checkJob?.cancel()
        checkJob = null
        super.onStop()
    }
}
