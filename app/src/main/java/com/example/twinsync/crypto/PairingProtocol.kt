package com.example.twinsync.crypto

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * Commit-then-reveal ECDH (secp256r1) numeric comparison pairing protocol.
 *
 * Roles:
 *  - Host (A): listener
 *  - Controller (B): initiator
 *
 * Sequence:
 *  1. B -> A: pubB (65-byte uncompressed X9.62)
 *  2. A -> B: commit = SHA256(pubA || nA)
 *  3. B -> A: nB (16 random bytes)
 *  4. A -> B: pubA || nA; B verifies SHA256(pubA || nA) == commit
 *  5. Both compute shared = ECDH(priv, peerPub) and 6-digit SAS:
 *       first 4 bytes of SHA256("twinsync/sas" || pubA || pubB || nA || nB) as uint32 mod 1,000,000
 *  6. Both users confirm SAS match; each sends key-confirmation HMAC derived from
 *       HKDF(shared, salt = nA || nB, info = "twinsync/v1/pairing")
 *  7. Only if both users confirmed AND both HMACs verify is pairingKey derived:
 *       HKDF(shared, salt = nA || nB, info = "twinsync/v1/pairing-key")
 */
object PairingProtocol {

    const val UNCOMPRESSED_PUB_LEN = 65
    const val NONCE_LEN = 16
    const val COMMIT_LEN = 32
    const val CONFIRM_HMAC_LEN = 32
    const val PAIRING_KEY_LEN = 32

    private const val CURVE_NAME = "secp256r1"
    private val SAS_DOMAIN = "twinsync/sas".toByteArray(StandardCharsets.UTF_8)
    private val INFO_PAIRING_CONFIRM = "twinsync/v1/pairing".toByteArray(StandardCharsets.UTF_8)
    private val INFO_PAIRING_KEY = "twinsync/v1/pairing-key".toByteArray(StandardCharsets.UTF_8)
    private val INFO_QR_PROOF = "twinsync/v1/qr-proof".toByteArray(StandardCharsets.UTF_8)
    private val ROLE_HOST_TAG = byteArrayOf('A'.code.toByte())
    private val ROLE_CTRL_TAG = byteArrayOf('B'.code.toByte())

    private val secureRandom = SecureRandom()

    private val p256Params: ECParameterSpec by lazy {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        (kpg.generateKeyPair().public as ECPublicKey).params
    }

    fun generateEphemeralKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        return kpg.generateKeyPair()
    }

    fun generateNonce(): ByteArray = ByteArray(NONCE_LEN).also { secureRandom.nextBytes(it) }

    fun encodeUncompressedPublicKey(pubKey: ECPublicKey): ByteArray {
        val point = pubKey.w
        val out = ByteArray(UNCOMPRESSED_PUB_LEN)
        out[0] = 0x04
        copyUnsignedFixed(point.affineX, out, 1, 32)
        copyUnsignedFixed(point.affineY, out, 33, 32)
        return out
    }

    fun decodeUncompressedPublicKey(encoded: ByteArray): ECPublicKey {
        if (encoded.size != UNCOMPRESSED_PUB_LEN || encoded[0] != 0x04.toByte()) {
            throw GeneralSecurityException("Invalid uncompressed secp256r1 public key encoding")
        }
        val x = BigInteger(1, encoded.copyOfRange(1, 33))
        val y = BigInteger(1, encoded.copyOfRange(33, 65))
        validatePointOnCurve(x, y, p256Params)

        val spec = ECPublicKeySpec(ECPoint(x, y), p256Params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    fun computeCommit(pubA: ByteArray, nonceA: ByteArray): ByteArray {
        require(pubA.size == UNCOMPRESSED_PUB_LEN) { "Invalid pubA size" }
        require(nonceA.size == NONCE_LEN) { "Invalid nonceA size" }
        return Hkdf.sha256(pubA, nonceA)
    }

    fun verifyCommit(commit: ByteArray, pubA: ByteArray, nonceA: ByteArray): Boolean {
        if (commit.size != COMMIT_LEN || pubA.size != UNCOMPRESSED_PUB_LEN || nonceA.size != NONCE_LEN) {
            return false
        }
        val expected = computeCommit(pubA, nonceA)
        return Hkdf.constantTimeEquals(commit, expected)
    }

    fun computeSharedSecret(localKeyPair: KeyPair, peerPubBytes: ByteArray): ByteArray {
        val peerKey = decodeUncompressedPublicKey(peerPubBytes)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(localKeyPair.private)
        ka.doPhase(peerKey, true)
        return ka.generateSecret()
    }

    fun computeSas(
        pubA: ByteArray,
        pubB: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray
    ): String {
        val hash = Hkdf.sha256(SAS_DOMAIN, pubA, pubB, nonceA, nonceB)
        val unsigned32 = ((hash[0].toLong() and 0xFFL) shl 24) or
            ((hash[1].toLong() and 0xFFL) shl 16) or
            ((hash[2].toLong() and 0xFFL) shl 8) or
            (hash[3].toLong() and 0xFFL)
        val code = unsigned32 % 1_000_000L
        return code.toString().padStart(6, '0')
    }

    fun computeConfirmationHmac(
        sharedSecret: ByteArray,
        isHostSide: Boolean,
        pubA: ByteArray,
        pubB: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray,
        signerDeviceId: String
    ): ByteArray {
        val salt = concat(nonceA, nonceB)
        val confirmKey = Hkdf.derive(sharedSecret, salt, INFO_PAIRING_CONFIRM, 32)
        return try {
            val tag = if (isHostSide) ROLE_HOST_TAG else ROLE_CTRL_TAG
            val idBytes = signerDeviceId.toByteArray(StandardCharsets.UTF_8)
            Hkdf.hmacSha256(confirmKey, tag, pubA, pubB, nonceA, nonceB, idBytes)
        } finally {
            Hkdf.wipe(confirmKey, salt)
        }
    }

    fun verifyConfirmationHmac(
        receivedHmac: ByteArray,
        sharedSecret: ByteArray,
        peerIsHostSide: Boolean,
        pubA: ByteArray,
        pubB: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray,
        peerDeviceId: String
    ): Boolean {
        if (receivedHmac.size != CONFIRM_HMAC_LEN) return false
        val expected = computeConfirmationHmac(
            sharedSecret = sharedSecret,
            isHostSide = peerIsHostSide,
            pubA = pubA,
            pubB = pubB,
            nonceA = nonceA,
            nonceB = nonceB,
            signerDeviceId = peerDeviceId
        )
        return try {
            Hkdf.constantTimeEquals(receivedHmac, expected)
        } finally {
            Hkdf.wipe(expected)
        }
    }

    fun derivePairingKey(
        sharedSecret: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray
    ): ByteArray {
        val salt = concat(nonceA, nonceB)
        return try {
            Hkdf.derive(sharedSecret, salt, INFO_PAIRING_KEY, PAIRING_KEY_LEN)
        } finally {
            Hkdf.wipe(salt)
        }
    }

    /**
     * Binds a 16-byte out-of-band QR token to the full ECDH transcript (pubA, pubB, nonceA, nonceB).
     */
    fun computeQrProof(
        qrToken: ByteArray,
        isControllerSigner: Boolean,
        pubA: ByteArray,
        pubB: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray
    ): ByteArray {
        val roleTag = if (isControllerSigner) ROLE_CTRL_TAG else ROLE_HOST_TAG
        return Hkdf.hmacSha256(qrToken, INFO_QR_PROOF, roleTag, pubA, pubB, nonceA, nonceB)
    }

    fun verifyQrProof(
        receivedProof: ByteArray,
        qrToken: ByteArray,
        peerIsControllerSigner: Boolean,
        pubA: ByteArray,
        pubB: ByteArray,
        nonceA: ByteArray,
        nonceB: ByteArray
    ): Boolean {
        if (receivedProof.size != CONFIRM_HMAC_LEN || qrToken.isEmpty()) return false
        val expected = computeQrProof(
            qrToken = qrToken,
            isControllerSigner = peerIsControllerSigner,
            pubA = pubA,
            pubB = pubB,
            nonceA = nonceA,
            nonceB = nonceB
        )
        return try {
            Hkdf.constantTimeEquals(receivedProof, expected)
        } finally {
            Hkdf.wipe(expected)
        }
    }

    private fun validatePointOnCurve(x: BigInteger, y: BigInteger, params: ECParameterSpec) {
        val field = params.curve.field as ECFieldFp
        val p = field.p
        if (x.signum() < 0 || x >= p || y.signum() < 0 || y >= p) {
            throw GeneralSecurityException("EC point coordinates out of prime field range")
        }
        val a = params.curve.a
        val b = params.curve.b
        val lhs = y.multiply(y).mod(p)
        val rhs = x.pow(3).add(a.multiply(x)).add(b).mod(p)
        if (lhs != rhs) {
            throw GeneralSecurityException("EC point is not on secp256r1 curve")
        }
    }

    private fun copyUnsignedFixed(value: BigInteger, dest: ByteArray, destOffset: Int, length: Int) {
        val bytes = value.toByteArray()
        val srcOffset = if (bytes.size > length) bytes.size - length else 0
        val copyLen = minOf(bytes.size, length)
        val pad = length - copyLen
        dest.fill(0, destOffset, destOffset + pad)
        System.arraycopy(bytes, srcOffset, dest, destOffset + pad, copyLen)
    }

    private fun concat(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, out, 0, a.size)
        System.arraycopy(b, 0, out, a.size, b.size)
        return out
    }
}
