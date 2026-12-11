package com.example.twinsync.notif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuteStoreTest {

    @Test
    fun enforces50PackageLimitAndSupportsUnmuteClear() {
        val store = InMemoryMuteStore()
        for (i in 1..65) {
            store.mute("com.pkg.$i")
        }
        assertEquals(MuteStore.MAX_MUTED_PACKAGES, store.list().size)
        assertFalse(store.isMuted("com.pkg.1"))
        assertFalse(store.isMuted("com.pkg.15"))
        assertTrue(store.isMuted("com.pkg.16"))
        assertTrue(store.isMuted("com.pkg.65"))

        store.unmute("com.pkg.65")
        assertFalse(store.isMuted("com.pkg.65"))
        assertEquals(49, store.list().size)

        store.clear()
        assertTrue(store.list().isEmpty())
    }
}
