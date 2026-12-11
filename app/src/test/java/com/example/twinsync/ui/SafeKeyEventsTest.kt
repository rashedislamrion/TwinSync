package com.example.twinsync.ui

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeKeyEventsTest {

    @Test
    fun consumesUnsafeFallbackKeysWithoutCallingSuper() {
        var superCalled = false
        assertTrue(SafeKeyEvents.dispatchKeyCode(KeyEvent.KEYCODE_CALL) {
            superCalled = true
            false
        })
        assertFalse(superCalled)

        assertTrue(SafeKeyEvents.dispatchKeyCode(KeyEvent.KEYCODE_CAMERA) {
            superCalled = true
            false
        })
        assertFalse(superCalled)
    }

    @Test
    fun swallowsCloseSystemDialogsSecurityException() {
        val handled = SafeKeyEvents.dispatchKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            throw SecurityException(
                "Permission Denial: android.intent.action.CLOSE_SYSTEM_DIALOGS requires android.permission.BROADCAST_CLOSE_SYSTEM_DIALOGS"
            )
        }
        assertTrue(handled)
    }

    @Test(expected = SecurityException::class)
    fun rethrowsUnrelatedSecurityExceptions() {
        SafeKeyEvents.dispatchKeyCode(KeyEvent.KEYCODE_VOLUME_UP) {
            throw SecurityException("Unrelated permission denial")
        }
    }

    @Test
    fun passesNormalKeysToSuper() {
        var called = false
        val handled = SafeKeyEvents.dispatchKeyCode(KeyEvent.KEYCODE_ENTER) {
            called = true
            true
        }
        assertTrue(called)
        assertTrue(handled)
    }
}
