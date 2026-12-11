package com.example.twinsync.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.twinsync.BuildConfig
import com.example.twinsync.R
import com.example.twinsync.databinding.ActivityQrScanBinding
import com.example.twinsync.link.QrPairingUri
import com.google.zxing.qrcode.QRCodeReader
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ephemeral Camera2 QR scanner throttled to <= 8 fps with zero per-frame bitmap allocations.
 * Uses SurfaceView (zero GL/SurfaceTexture overhead in app heap) and releases every handle cleanly.
 */
class QrScanActivity : AppCompatActivity() {

    private var _binding: ActivityQrScanBinding? = null
    private val binding get() = _binding!!
    private val qrReader = QRCodeReader()
    private val finishedScan = AtomicBoolean(false)
    private val cameraLock = Any()

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var holderSurfaceReady = false
    private var callbackRegistered = false

    private var yScratch = ByteArray(CAPTURE_W * CAPTURE_H)
    private var lastDecodeMs = 0L
    private var decodeCountInWindow = 0
    private var decodeWindowStartMs = 0L

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            holder.setFixedSize(CAPTURE_W, CAPTURE_H)
            holderSurfaceReady = true
            openCameraIfReady()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            holderSurfaceReady = false
            closeCamera()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        _binding = ActivityQrScanBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnCloseQr.setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }

        if (BuildConfig.AUTOMATION) {
            val testPngPath = intent.getStringExtra(EXTRA_TEST_QR_PNG_PATH)
            if (!testPngPath.isNullOrBlank()) {
                handleTestPngScan(testPngPath)
                return
            }
        }
    }

    private fun handleTestPngScan(path: String) {
        val file = File(path)
        val bmp = if (file.exists()) BitmapFactory.decodeFile(file.absolutePath) else null
        val decoded = if (bmp != null) {
            try {
                QrBitmapHelper.decodeFromBitmap(bmp, qrReader)
            } finally {
                bmp.recycle()
            }
        } else null

        val parsed = QrPairingUri.parse(decoded)
        if (parsed != null && decoded != null) {
            parsed.wipe()
            deliverQrResult(decoded)
        } else {
            Toast.makeText(this, R.string.toast_qr_invalid, Toast.LENGTH_SHORT).show()
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (finishedScan.get()) return
        if (BuildConfig.AUTOMATION && !intent.getStringExtra(EXTRA_TEST_QR_PNG_PATH).isNullOrBlank()) {
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.toast_camera_permission_needed, Toast.LENGTH_SHORT).show()
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        startBackgroundThread()
        val holder = binding.tvCameraPreview.holder
        if (!callbackRegistered) {
            holder.addCallback(surfaceCallback)
            callbackRegistered = true
        }
        if (holder.surface?.isValid == true) {
            holder.setFixedSize(CAPTURE_W, CAPTURE_H)
            holderSurfaceReady = true
            openCameraIfReady()
        }
    }

    override fun onPause() {
        if (callbackRegistered) {
            _binding?.tvCameraPreview?.holder?.removeCallback(surfaceCallback)
            callbackRegistered = false
        }
        holderSurfaceReady = false
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    override fun onDestroy() {
        if (callbackRegistered) {
            _binding?.tvCameraPreview?.holder?.removeCallback(surfaceCallback)
            callbackRegistered = false
        }
        closeCamera()
        stopBackgroundThread()
        qrReader.reset()
        yScratch = ByteArray(0)
        _binding = null
        super.onDestroy()
    }

    private fun startBackgroundThread() {
        if (bgThread != null) return
        val thread = HandlerThread("TwinSync-QrCam").apply { start() }
        bgThread = thread
        bgHandler = Handler(thread.looper)
    }

    private fun stopBackgroundThread() {
        val thread = bgThread ?: return
        bgThread = null
        bgHandler = null
        thread.quitSafely()
        try {
            thread.join(400)
        } catch (_: InterruptedException) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraIfReady() {
        if (!holderSurfaceReady || finishedScan.get() || isFinishing || isDestroyed) return
        val handler = bgHandler ?: return
        synchronized(cameraLock) {
            if (cameraDevice != null || imageReader != null) return
            val mgr = getSystemService(CAMERA_SERVICE) as? CameraManager ?: return
            try {
                val camId = chooseBackCameraId(mgr) ?: run {
                    finish()
                    return
                }
                val reader = ImageReader.newInstance(CAPTURE_W, CAPTURE_H, ImageFormat.YUV_420_888, 2)
                reader.setOnImageAvailableListener({ ir ->
                    val img = try {
                        ir.acquireLatestImage()
                    } catch (_: Exception) {
                        null
                    } ?: return@setOnImageAvailableListener
                    try {
                        processYuvImageThrottled(img.width, img.height, img.planes[0].buffer, img.planes[0].rowStride)
                    } finally {
                        img.close()
                    }
                }, handler)
                imageReader = reader

                mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (isFinishing || isDestroyed || finishedScan.get() || !holderSurfaceReady) {
                            camera.close()
                            return
                        }
                        synchronized(cameraLock) {
                            cameraDevice = camera
                        }
                        createPreviewAndAnalysisSession(camera, reader)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        synchronized(cameraLock) {
                            if (cameraDevice === camera) cameraDevice = null
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        synchronized(cameraLock) {
                            if (cameraDevice === camera) cameraDevice = null
                        }
                    }
                }, handler)
            } catch (_: Exception) {
                finish()
            }
        }
    }

    private fun chooseBackCameraId(mgr: CameraManager): String? {
        val ids = mgr.cameraIdList
        return ids.firstOrNull { id ->
            val chars = mgr.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }

    private fun createPreviewAndAnalysisSession(camera: CameraDevice, reader: ImageReader) {
        val handler = bgHandler ?: return
        val previewSurface: Surface = _binding?.tvCameraPreview?.holder?.surface ?: return
        if (!previewSurface.isValid) return
        val targets = listOf(previewSurface, reader.surface)
        try {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            @Suppress("DEPRECATION")
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null || isFinishing || !holderSurfaceReady) {
                        session.close()
                        return
                    }
                    synchronized(cameraLock) {
                        captureSession = session
                    }
                    try {
                        session.setRepeatingRequest(reqBuilder.build(), null, handler)
                    } catch (_: Exception) {
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                }
            }, handler)
        } catch (_: Exception) {
        }
    }

    private fun processYuvImageThrottled(
        width: Int,
        height: Int,
        yPlaneBuf: java.nio.ByteBuffer,
        rowStride: Int
    ) {
        if (finishedScan.get()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastDecodeMs < MIN_DECODE_INTERVAL_MS) return
        lastDecodeMs = now

        if (BuildConfig.AUTOMATION) {
            if (decodeWindowStartMs == 0L) decodeWindowStartMs = now
            if (now - decodeWindowStartMs >= 1_000L) {
                android.util.Log.e("TwinSyncQrCam", "QR_CAM_DECODE_FPS=$decodeCountInWindow")
                decodeCountInWindow = 0
                decodeWindowStartMs = now
            }
            decodeCountInWindow++
        }

        val needed = width * height
        if (needed <= 0) return
        if (yScratch.size < needed) {
            yScratch = ByteArray(needed)
        }
        yPlaneBuf.rewind()
        if (rowStride == width) {
            yPlaneBuf.get(yScratch, 0, needed)
        } else {
            val remaining = yPlaneBuf.remaining()
            for (row in 0 until height) {
                val srcPos = row * rowStride
                if (srcPos + width > remaining) break
                yPlaneBuf.position(srcPos)
                yPlaneBuf.get(yScratch, row * width, width)
            }
        }

        val text = QrBitmapHelper.decodeFromYPlane(yScratch, width, height, qrReader) ?: return
        val parsed = QrPairingUri.parse(text)
        if (parsed != null) {
            parsed.wipe()
            runOnUiThread {
                deliverQrResult(text)
            }
        }
    }

    private fun deliverQrResult(rawUri: String) {
        if (!finishedScan.compareAndSet(false, true)) return
        setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_URI, rawUri))
        finish()
    }

    private fun closeCamera() {
        synchronized(cameraLock) {
            try {
                captureSession?.stopRepeating()
            } catch (_: Exception) {
            }
            try {
                captureSession?.abortCaptures()
            } catch (_: Exception) {
            }
            try {
                captureSession?.close()
            } catch (_: Exception) {
            }
            captureSession = null
            try {
                cameraDevice?.close()
            } catch (_: Exception) {
            }
            cameraDevice = null
            try {
                imageReader?.setOnImageAvailableListener(null, null)
            } catch (_: Exception) {
            }
            try {
                imageReader?.close()
            } catch (_: Exception) {
            }
            imageReader = null
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        SafeKeyEvents.dispatchSafe(event) { super.dispatchKeyEvent(event) }

    companion object {
        const val EXTRA_QR_URI = "extra_qr_uri"
        const val EXTRA_TEST_QR_PNG_PATH = "extra_test_qr_png_path"
        private const val CAPTURE_W = 640
        private const val CAPTURE_H = 480
        // >= 140 ms interval guarantees <= 7.1 decode frames/sec (strictly <= 8 fps)
        private const val MIN_DECODE_INTERVAL_MS = 140L
    }
}
