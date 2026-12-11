package com.example.twinsync.crypto

import java.nio.charset.StandardCharsets

/**
 * Mutual challenge-response authentication for already-paired peers.
 * Proves possession of pairingKey over both fresh nonces and both deviceIds
 * without ever transmitting the pairingKey.
 */
object AuthProtocol {

    const val NONCE_LEN = 16
    const val PROOF_LEN = 32

    private val DOMAIN_HOST = "twinsync/v1/auth/host".toByteArray(StandardCharsets.UTF_8)
    private val DOMAIN_CTRL = "twinsync/v1/auth/ctrl".toByteArray(StandardCharsets.UTF_8)

    fun computeHostProof(
        pairingKey: ByteArray,
        hostDeviceId: String,
        ctrlDeviceId: String,
        nonceHost: ByteArray,
        nonceCtrl: ByteArray
    ): ByteArray {
        return Hkdf.hmacSha256(
            pairingKey,
            DOMAIN_HOST,
            hostDeviceId.toByteArray(StandardCharsets.UTF_8),
            ctrlDeviceId.toByteArray(StandardCharsets.UTF_8),
            nonceHost,
            nonceCtrl
        )
    }

    fun computeControllerProof(
        pairingKey: ByteArray,
        hostDeviceId: String,
        ctrlDeviceId: String,
        nonceHost: ByteArray,
        nonceCtrl: ByteArray
    ): ByteArray {
        return Hkdf.hmacSha256(
            pairingKey,
            DOMAIN_CTRL,
            hostDeviceId.toByteArray(StandardCharsets.UTF_8),
            ctrlDeviceId.toByteArray(StandardCharsets.UTF_8),
            nonceHost,
            nonceCtrl
        )
    }

    fun verifyHostProof(
        receivedProof: ByteArray,
        pairingKey: ByteArray,
        hostDeviceId: String,
        ctrlDeviceId: String,
        nonceHost: ByteArray,
        nonceCtrl: ByteArray
    ): Boolean {
        if (receivedProof.size != PROOF_LEN) return false
        val expected = computeHostProof(pairingKey, hostDeviceId, ctrlDeviceId, nonceHost, nonceCtrl)
        return try {
            Hkdf.constantTimeEquals(receivedProof, expected)
        } finally {
            Hkdf.wipe(expected)
        }
    }

    fun verifyControllerProof(
        receivedProof: ByteArray,
        pairingKey: ByteArray,
        hostDeviceId: String,
        ctrlDeviceId: String,
        nonceHost: ByteArray,
        nonceCtrl: ByteArray
    ): Boolean {
        if (receivedProof.size != PROOF_LEN) return false
        val expected = computeControllerProof(pairingKey, hostDeviceId, ctrlDeviceId, nonceHost, nonceCtrl)
        return try {
            Hkdf.constantTimeEquals(receivedProof, expected)
        } finally {
            Hkdf.wipe(expected)
        }
    }
}
