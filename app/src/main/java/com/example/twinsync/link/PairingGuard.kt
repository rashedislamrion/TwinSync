package com.example.twinsync.link

import com.example.twinsync.crypto.PairingProtocol
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host-side pre-auth & pairing safety guard:
 * - Enforces max 1 concurrent pre-auth connection at a time.
 * - Accepts pairing ONLY while the user opened Pairing Mode (120 s timeout, single attempt).
 * - Manages ephemeral 16-byte CSPRNG QR pairing token (120 s TTL, 5-attempt lockout).
 * - Locks pairing for 60 s after 3 failed manual SAS or 5 failed QR attempts.
 */
class PairingGuard(
    private val pairingWindowMs: Long = DEFAULT_PAIRING_WINDOW_MS,
    private val lockoutDurationMs: Long = DEFAULT_LOCKOUT_DURATION_MS,
    private val maxFailuresBeforeLock: Int = DEFAULT_MAX_FAILURES,
    private val maxQrFailuresBeforeLock: Int = DEFAULT_MAX_QR_FAILURES,
    private val qrTokenTtlMs: Long = DEFAULT_QR_TOKEN_TTL_MS,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val preAuthBusy = AtomicBoolean(false)
    private val secureRandom = SecureRandom()

    private var pairingDeadlineMs: Long = 0L
    private var lockoutUntilMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private var pairingAttemptActive: Boolean = false

    private var qrToken: ByteArray? = null
    private var qrTokenDeadlineMs: Long = 0L
    private var qrFailures: Int = 0

    fun tryAcquirePreAuth(): Boolean = preAuthBusy.compareAndSet(false, true)

    fun releasePreAuth() {
        preAuthBusy.set(false)
    }

    @Synchronized
    fun openPairingMode(): Boolean {
        val now = nowMs()
        if (now < lockoutUntilMs) return false
        pairingDeadlineMs = now + pairingWindowMs
        generateQrTokenLocked(now)
        return true
    }

    @Synchronized
    fun closePairingMode() {
        pairingDeadlineMs = 0L
        wipeQrTokenLocked()
    }

    @Synchronized
    fun activeQrTokenCopy(): ByteArray? {
        val now = nowMs()
        val tok = qrToken ?: return null
        if (now >= pairingDeadlineMs || now >= qrTokenDeadlineMs || now < lockoutUntilMs) {
            wipeQrTokenLocked()
            return null
        }
        return tok.copyOf()
    }

    @Synchronized
    fun setDebugQrTokenForTest(token: ByteArray) {
        val now = nowMs()
        wipeQrTokenLocked()
        qrToken = token.copyOf()
        qrTokenDeadlineMs = now + qrTokenTtlMs
    }

    @Synchronized
    fun verifyQrProofAndCreateAck(
        controllerProof: ByteArray,
        pubA: ByteArray,
        pubB: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray
    ): ByteArray? {
        val now = nowMs()
        val tok = qrToken
        if (tok == null || now >= qrTokenDeadlineMs || now < lockoutUntilMs) {
            wipeQrTokenLocked()
            recordQrFailureLocked(now)
            return null
        }
        val valid = PairingProtocol.verifyQrProof(
            receivedProof = controllerProof,
            qrToken = tok,
            peerIsControllerSigner = true,
            pubA = pubA,
            pubB = pubB,
            nonceA = nonceA,
            nonceB = nonceB
        )
        if (!valid) {
            recordQrFailureLocked(now)
            return null
        }
        return PairingProtocol.computeQrProof(
            qrToken = tok,
            isControllerSigner = false,
            pubA = pubA,
            pubB = pubB,
            nonceA = nonceA,
            nonceB = nonceB
        )
    }

    private fun generateQrTokenLocked(now: Long) {
        wipeQrTokenLocked()
        val fresh = ByteArray(QrPairingUri.TOKEN_LEN)
        secureRandom.nextBytes(fresh)
        qrToken = fresh
        qrTokenDeadlineMs = now + qrTokenTtlMs
        qrFailures = 0
    }

    private fun recordQrFailureLocked(now: Long) {
        qrFailures++
        if (qrFailures >= maxQrFailuresBeforeLock) {
            lockoutUntilMs = now + lockoutDurationMs
            pairingDeadlineMs = 0L
            qrFailures = 0
            wipeQrTokenLocked()
        }
    }

    private fun wipeQrTokenLocked() {
        qrToken?.fill(0)
        qrToken = null
        qrTokenDeadlineMs = 0L
    }

    @Synchronized
    fun pairingModeSecondsLeft(): Int? {
        val rem = pairingDeadlineMs - nowMs()
        return if (rem > 0L) ((rem + 999L) / 1000L).toInt() else null
    }

    @Synchronized
    fun lockoutSecondsLeft(): Int? {
        val rem = lockoutUntilMs - nowMs()
        return if (rem > 0L) ((rem + 999L) / 1000L).toInt() else null
    }

    @Synchronized
    fun isPairingModeOpen(): Boolean {
        val now = nowMs()
        return now < pairingDeadlineMs && now >= lockoutUntilMs
    }

    @Synchronized
    fun tryBeginPairingAttempt(): Boolean {
        val now = nowMs()
        if (now < lockoutUntilMs) return false
        if (now >= pairingDeadlineMs) return false
        if (pairingAttemptActive) return false
        pairingAttemptActive = true
        return true
    }

    @Synchronized
    fun finishPairingSuccess() {
        pairingAttemptActive = false
        consecutiveFailures = 0
        qrFailures = 0
        pairingDeadlineMs = 0L
        wipeQrTokenLocked()
    }

    @Synchronized
    fun finishQrAttemptRejected() {
        pairingAttemptActive = false
    }

    @Synchronized
    fun finishPairingFailure() {
        pairingAttemptActive = false
        consecutiveFailures++
        if (consecutiveFailures >= maxFailuresBeforeLock) {
            lockoutUntilMs = nowMs() + lockoutDurationMs
            pairingDeadlineMs = 0L
            consecutiveFailures = 0
            wipeQrTokenLocked()
        }
    }

    @Synchronized
    fun reset() {
        pairingAttemptActive = false
        pairingDeadlineMs = 0L
        lockoutUntilMs = 0L
        consecutiveFailures = 0
        qrFailures = 0
        wipeQrTokenLocked()
        preAuthBusy.set(false)
    }

    companion object {
        const val DEFAULT_PAIRING_WINDOW_MS = 120_000L
        const val DEFAULT_LOCKOUT_DURATION_MS = 60_000L
        const val DEFAULT_MAX_FAILURES = 3
        const val DEFAULT_MAX_QR_FAILURES = 5
        const val DEFAULT_QR_TOKEN_TTL_MS = 120_000L
    }
}
