package com.example.twinsync.diag

import android.content.Context
import android.os.Build
import com.example.twinsync.BuildConfig
import com.example.twinsync.TwinSyncApp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Captures uncaught exceptions and writes ONE tiny file (<= 8 KB, overwrite) in noBackupFilesDir.
 * Strictly writes NO exception message text (only exception class name and stack trace frames).
 * Includes app version, device model, role, link state, and stream state.
 * Chains to the previous default UncaughtExceptionHandler.
 */
object CrashReporter {
    const val FILE_NAME = "last_crash.txt"
    const val MAX_BYTES = 8192

    fun install(app: TwinSyncApp) {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                recordCrash(app, thread, throwable)
            } catch (_: Exception) {
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    fun recordCrash(app: TwinSyncApp, thread: Thread, throwable: Throwable) {
        val file = File(app.noBackupFilesDir, FILE_NAME)
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder()
        sb.append("TIME: ").append(sdf.format(Date())).append("\n")
        sb.append("THREAD: ").append(thread.name).append("\n")
        sb.append("APP_VERSION: ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        sb.append("DEVICE: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("ROLE: ").append(app.prefs.getLastRole().name).append("\n")
        sb.append("LINK_STATE: ").append(app.linkEngine.state.value::class.java.simpleName).append("\n")
        sb.append("STREAM_STATE: ").append(app.streamCoordinator.phase.value::class.java.simpleName).append("\n")
        sb.append("EXCEPTION_CLASS: ").append(throwable.javaClass.name).append("\n")
        sb.append("STACK_TRACE:\n")

        val frames = throwable.stackTrace
        for (i in 0 until minOf(frames.size, 30)) {
            val f = frames[i]
            sb.append("  at ").append(f.className).append(".").append(f.methodName)
                .append("(").append(f.fileName ?: "Unknown").append(":").append(f.lineNumber).append(")\n")
        }

        val text = sb.toString().take(MAX_BYTES)
        file.writeText(text)
    }

    fun hasCrashNote(context: Context): Boolean {
        val file = File(context.noBackupFilesDir, FILE_NAME)
        return file.exists() && file.length() > 0
    }

    fun readCrashNote(context: Context): String? {
        val file = File(context.noBackupFilesDir, FILE_NAME)
        return if (file.exists()) file.readText().take(MAX_BYTES) else null
    }

    fun clearCrashNote(context: Context): Boolean {
        val file = File(context.noBackupFilesDir, FILE_NAME)
        return if (file.exists()) file.delete() else false
    }
}
