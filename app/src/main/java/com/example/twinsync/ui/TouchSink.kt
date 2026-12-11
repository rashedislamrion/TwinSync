package com.example.twinsync.ui

import android.util.Log
import com.example.twinsync.BuildConfig

interface TouchSink {
    fun onDown(nx: Float, ny: Float)
    fun onMove(nx: Float, ny: Float)
    fun onUp(nx: Float, ny: Float)
}

object NoOpTouchSink : TouchSink {
    override fun onDown(nx: Float, ny: Float) = Unit
    override fun onMove(nx: Float, ny: Float) = Unit
    override fun onUp(nx: Float, ny: Float) = Unit
}

class DebugTouchSink(
    private val onSample: ((action: String, nx: Float, ny: Float) -> Unit)? = null
) : TouchSink {

    override fun onDown(nx: Float, ny: Float) {
        if (BuildConfig.AUTOMATION) Log.d(TAG, "DOWN nx=%.4f ny=%.4f".format(nx, ny))
        onSample?.invoke("DOWN", nx, ny)
    }

    override fun onMove(nx: Float, ny: Float) {
        if (BuildConfig.AUTOMATION) Log.d(TAG, "MOVE nx=%.4f ny=%.4f".format(nx, ny))
        onSample?.invoke("MOVE", nx, ny)
    }

    override fun onUp(nx: Float, ny: Float) {
        if (BuildConfig.AUTOMATION) Log.d(TAG, "UP nx=%.4f ny=%.4f".format(nx, ny))
        onSample?.invoke("UP", nx, ny)
    }

    companion object {
        private const val TAG = "TwinSyncTouch"
    }
}
