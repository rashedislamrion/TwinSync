package com.example.twinsync.crypto

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 5869 HKDF-SHA256 implementation plus constant-time primitives and secure array wiping.
 */
object Hkdf {

    const val HASH_LEN = 32
    private const val HMAC_ALG = "HmacSHA256"
    private const val MAX_OUTPUT_LEN = 255 * HASH_LEN

    fun extract(salt: ByteArray?, ikm: ByteArray): ByteArray {
        val effectiveSalt = if (salt == null || salt.isEmpty()) ByteArray(HASH_LEN) else salt
        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(effectiveSalt, HMAC_ALG))
        return mac.doFinal(ikm)
    }

    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(prk.size >= HASH_LEN) { "PRK must be at least $HASH_LEN bytes" }
        require(length in 0..MAX_OUTPUT_LEN) { "HKDF length out of range: $length" }
        if (length == 0) return ByteArray(0)

        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(prk, HMAC_ALG))

        val n = (length + HASH_LEN - 1) / HASH_LEN
        val okm = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0

        try {
            for (i in 1..n) {
                mac.reset()
                if (t.isNotEmpty()) {
                    mac.update(t)
                }
                if (info.isNotEmpty()) {
                    mac.update(info)
                }
                mac.update(i.toByte())
                val nextT = mac.doFinal()
                wipe(t)
                t = nextT

                val toCopy = minOf(HASH_LEN, length - offset)
                System.arraycopy(t, 0, okm, offset, toCopy)
                offset += toCopy
            }
        } finally {
            wipe(t)
        }
        return okm
    }

    fun derive(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
        val prk = extract(salt, ikm)
        return try {
            expand(prk, info, length)
        } finally {
            wipe(prk)
        }
    }

    fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(key, HMAC_ALG))
        for (part in parts) {
            if (part.isNotEmpty()) {
                mac.update(part)
            }
        }
        return mac.doFinal()
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            if (part.isNotEmpty()) {
                digest.update(part)
            }
        }
        return digest.digest()
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun wipe(vararg arrays: ByteArray?) {
        for (array in arrays) {
            array?.fill(0)
        }
    }
}
