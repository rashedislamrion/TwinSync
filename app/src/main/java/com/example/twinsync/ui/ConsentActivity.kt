package com.example.twinsync.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.twinsync.BuildConfig
import com.example.twinsync.TwinSyncApp
import com.example.twinsync.service.ScreenShareService

/**
 * Translucent single-shot helper Activity that displays the system MediaProjection consent dialog.
 * On Android 14+ (API 34+), forces entire-screen capture via
 * [MediaProjectionConfig.createConfigForDefaultDisplay] so single-app capture is never offered.
 *
 * The resulting consent Intent is single-use and forwarded immediately to [ScreenShareService]
 * before this Activity finishes.
 */
class ConsentActivity : AppCompatActivity() {

    private var requestId: Long = 0L
    private var resultDelivered = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        resultDelivered = true
        val app = application as TwinSyncApp
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenShareService.startWithConsent(
                context = this,
                requestId = requestId,
                resultCode = result.resultCode,
                consentData = result.data!!
            )
        } else {
            app.streamCoordinator.onHostConsentDenied(requestId)
        }
        finish()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Never block video mirroring if user denies internal audio permission
        launchMediaProjectionConsent()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getLongExtra(EXTRA_REQUEST_ID, 0L)
        if (requestId == 0L) {
            finish()
            return
        }

        val app = application as TwinSyncApp
        app.streamCoordinator.cancelConsentNotification()

        val forcePrompt = BuildConfig.AUTOMATION && debugForceAudioPrompt
        val shouldPromptAudio = app.prefs.isDeviceAudioEnabled() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED &&
            (!app.prefs.wasHostAudioPrompted() || forcePrompt) &&
            (!BuildConfig.AUTOMATION || forcePrompt)

        if (shouldPromptAudio) {
            app.prefs.setHostAudioPrompted(true)
            try {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            } catch (_: Exception) {
            }
        }
        launchMediaProjectionConsent()
    }

    private fun launchMediaProjectionConsent() {
        val app = application as TwinSyncApp
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            app.streamCoordinator.onHostConsentError(requestId, "MediaProjectionManager unavailable")
            finish()
            return
        }

        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }

        try {
            projectionLauncher.launch(captureIntent)
        } catch (e: Exception) {
            app.streamCoordinator.onHostConsentError(requestId, e.message ?: "Consent launch failed")
            finish()
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        SafeKeyEvents.dispatchSafe(event) { super.dispatchKeyEvent(event) }

    override fun onDestroy() {
        if (!resultDelivered && requestId != 0L && isFinishing) {
            val app = application as TwinSyncApp
            app.streamCoordinator.onHostConsentDenied(requestId)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_REQUEST_ID = "extra_request_id"
        @Volatile
        var debugForceAudioPrompt: Boolean = false

        fun createIntent(context: Context, requestId: Long): Intent =
            Intent(context, ConsentActivity::class.java).apply {
                putExtra(EXTRA_REQUEST_ID, requestId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
    }
}
