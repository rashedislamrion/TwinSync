package com.example.twinsync.ui

import android.app.Dialog
import android.view.KeyEvent

/**
 * Guards Activities and Dialogs against Android 12+ (`targetSdk >= 31`) AOSP
 * `PhoneFallbackEventHandler` crashes (`SecurityException` on `CLOSE_SYSTEM_DIALOGS`)
 * when unhandled hardware keys such as `KEYCODE_CALL` or `KEYCODE_CAMERA` reach
 * system fallback handling.
 */
object SafeKeyEvents {

    fun isUnsafeFallbackKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_CALL || keyCode == KeyEvent.KEYCODE_CAMERA

    fun dispatchSafe(event: KeyEvent, dispatchSuper: () -> Boolean): Boolean =
        dispatchKeyCode(event.keyCode, dispatchSuper)

    fun dispatchKeyCode(keyCode: Int, dispatchSuper: () -> Boolean): Boolean {
        if (isUnsafeFallbackKey(keyCode)) {
            return true
        }
        return try {
            dispatchSuper()
        } catch (se: SecurityException) {
            if (se.message?.contains("CLOSE_SYSTEM_DIALOGS") == true) {
                true
            } else {
                throw se
            }
        }
    }

    fun attachToDialog(dialog: Dialog): Dialog = dialog.apply {
        setOnKeyListener { _, keyCode, _ -> isUnsafeFallbackKey(keyCode) }
    }
}
