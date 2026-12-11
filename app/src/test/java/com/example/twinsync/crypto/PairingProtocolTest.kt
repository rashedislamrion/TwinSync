package com.example.twinsync.crypto

import com.example.twinsync.link.PairingGuard
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.interfaces.ECPublicKey

class PairingProtocolTest {

    @Test
    fun honestPairingMatchesSasAndKeys() {
        val hostKp = PairingProtocol.generateEphemeralKeyPair()
        val ctrlKp = PairingProtocol.generateEphemeralKeyPair()
        val pubA = PairingProtocol.encodeUncompressedPublicKey(hostKp.public as ECPublicKey)
        val pubB = PairingProtocol.encodeUncompressedPublicKey(ctrlKp.public as ECPublicKey)
        val nA = PairingProtocol.generateNonce()
        val nB = PairingProtocol.generateNonce()

        val commit = PairingProtocol.computeCommit(pubA, nA)
        assertTrue(PairingProtocol.verifyCommit(commit, pubA, nA))

        val sharedA = PairingProtocol.computeSharedSecret(hostKp, pubB)
        val sharedB = PairingProtocol.computeSharedSecret(ctrlKp, pubA)
        assertArrayEquals(sharedA, sharedB)

        val sasA = PairingProtocol.computeSas(pubA, pubB, nA, nB)
        val sasB = PairingProtocol.computeSas(pubA, pubB, nA, nB)
        assertEquals(6, sasA.length)
        assertEquals(sasA, sasB)

        val hmacA = PairingProtocol.computeConfirmationHmac(sharedA, true, pubA, pubB, nA, nB, "host-1")
        val hmacB = PairingProtocol.computeConfirmationHmac(sharedB, false, pubA, pubB, nA, nB, "ctrl-1")
        assertTrue(PairingProtocol.verifyConfirmationHmac(hmacA, sharedB, true, pubA, pubB, nA, nB, "host-1"))
        assertTrue(PairingProtocol.verifyConfirmationHmac(hmacB, sharedA, false, pubA, pubB, nA, nB, "ctrl-1"))

        val keyA = PairingProtocol.derivePairingKey(sharedA, nA, nB)
        val keyB = PairingProtocol.derivePairingKey(sharedB, nA, nB)
        assertArrayEquals(keyA, keyB)
        assertEquals(32, keyA.size)
    }

    @Test
    fun mitmSubstitutionYieldsDifferentSasAndFailsConfirmation() {
        var differentSasCount = 0
        val trials = 50
        for (i in 0 until trials) {
            val hostKp = PairingProtocol.generateEphemeralKeyPair()
            val ctrlKp = PairingProtocol.generateEphemeralKeyPair()
            val mitmKp = PairingProtocol.generateEphemeralKeyPair()

            val pubA = PairingProtocol.encodeUncompressedPublicKey(hostKp.public as ECPublicKey)
            val pubB = PairingProtocol.encodeUncompressedPublicKey(ctrlKp.public as ECPublicKey)
            val pubM = PairingProtocol.encodeUncompressedPublicKey(mitmKp.public as ECPublicKey)
            val nA = PairingProtocol.generateNonce()
            val nB = PairingProtocol.generateNonce()

            // MITM substitutes pubM toward host and toward controller
            val sasSeenByHost = PairingProtocol.computeSas(pubA, pubM, nA, nB)
            val sasSeenByCtrl = PairingProtocol.computeSas(pubM, pubB, nA, nB)
            if (sasSeenByHost != sasSeenByCtrl) {
                differentSasCount++
            }

            // Even if SAS collided (1 in 10^6), shared secrets differ so direct HMAC fails
            val sharedHost = PairingProtocol.computeSharedSecret(hostKp, pubM)
            val sharedCtrl = PairingProtocol.computeSharedSecret(ctrlKp, pubM)
            val hmacA = PairingProtocol.computeConfirmationHmac(sharedHost, true, pubA, pubM, nA, nB, "host-1")
            assertFalse(
                PairingProtocol.verifyConfirmationHmac(hmacA, sharedCtrl, true, pubM, pubB, nA, nB, "host-1")
            )
        }
        assertTrue("Expected nearly all MITM trials to diverge SAS, got $differentSasCount/$trials", differentSasCount >= trials - 1)
    }

    @Test
    fun commitMismatchAborts() {
        val kp1 = PairingProtocol.generateEphemeralKeyPair()
        val kp2 = PairingProtocol.generateEphemeralKeyPair()
        val pub1 = PairingProtocol.encodeUncompressedPublicKey(kp1.public as ECPublicKey)
        val pub2 = PairingProtocol.encodeUncompressedPublicKey(kp2.public as ECPublicKey)
        val n1 = PairingProtocol.generateNonce()
        val n2 = PairingProtocol.generateNonce()

        val commit = PairingProtocol.computeCommit(pub1, n1)
        assertFalse(PairingProtocol.verifyCommit(commit, pub2, n1))
        assertFalse(PairingProtocol.verifyCommit(commit, pub1, n2))
        val badCommit = commit.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        assertFalse(PairingProtocol.verifyCommit(badCommit, pub1, n1))
    }

    @Test
    fun invalidCurvePointRejected() {
        val bogus = ByteArray(65).apply {
            this[0] = 0x04
            this[32] = 1 // x = 1, y = 0 is NOT on secp256r1
        }
        try {
            PairingProtocol.decodeUncompressedPublicKey(bogus)
            fail("Expected GeneralSecurityException for off-curve point")
        } catch (_: GeneralSecurityException) {
            // expected
        }
    }

    @Test
    fun pairingGuardEnforcesWindowSingleAttemptAndLockout() {
        var now = 1_000_000L
        val guard = PairingGuard(
            pairingWindowMs = 120_000L,
            lockoutDurationMs = 60_000L,
            maxFailuresBeforeLock = 3,
            nowMs = { now }
        )

        // Closed initially
        assertFalse(guard.tryBeginPairingAttempt())

        // Open for 120 s
        assertTrue(guard.openPairingMode())
        assertEquals(120, guard.pairingModeSecondsLeft())

        // Single attempt at a time
        assertTrue(guard.tryBeginPairingAttempt())
        assertFalse(guard.tryBeginPairingAttempt())
        guard.finishPairingFailure()

        // Failure 2
        assertTrue(guard.tryBeginPairingAttempt())
        guard.finishPairingFailure()

        // Failure 3 triggers 60 s lockout
        assertTrue(guard.tryBeginPairingAttempt())
        guard.finishPairingFailure()
        assertFalse(guard.openPairingMode())
        assertEquals(60, guard.lockoutSecondsLeft())
        assertNull(guard.pairingModeSecondsLeft())

        // Advance 61 s -> unlocked
        now += 61_000L
        assertNull(guard.lockoutSecondsLeft())
        assertTrue(guard.openPairingMode())

        // Advance 121 s -> pairing window expires
        now += 121_000L
        assertFalse(guard.tryBeginPairingAttempt())

        // Concurrent pre-auth gate
        assertTrue(guard.tryAcquirePreAuth())
        assertFalse(guard.tryAcquirePreAuth())
        guard.releasePreAuth()
        assertTrue(guard.tryAcquirePreAuth())
    }
}
