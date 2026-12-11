package com.example.twinsync.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HkdfTest {

    // RFC 5869 Appendix A.1 - Test Case 1 (SHA-256)
    @Test
    fun rfc5869_testCase1() {
        val ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        val expectedPrk = hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        val expectedOkm = hex(
            "3cb25f25faacd57a90434f64d0362f2a" +
                "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                "34007208d5b887185865"
        )

        val prk = Hkdf.extract(salt, ikm)
        assertArrayEquals(expectedPrk, prk)

        val okm = Hkdf.expand(prk, info, 42)
        assertArrayEquals(expectedOkm, okm)
        assertArrayEquals(expectedOkm, Hkdf.derive(ikm, salt, info, 42))
    }

    // RFC 5869 Appendix A.2 - Test Case 2 (longer inputs/outputs)
    @Test
    fun rfc5869_testCase2() {
        val ikm = hex(
            "000102030405060708090a0b0c0d0e0f" +
                "101112131415161718191a1b1c1d1e1f" +
                "202122232425262728292a2b2c2d2e2f" +
                "303132333435363738393a3b3c3d3e3f" +
                "404142434445464748494a4b4c4d4e4f"
        )
        val salt = hex(
            "606162636465666768696a6b6c6d6e6f" +
                "707172737475767778797a7b7c7d7e7f" +
                "808182838485868788898a8b8c8d8e8f" +
                "909192939495969798999a9b9c9d9e9f" +
                "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf"
        )
        val info = hex(
            "b0b1b2b3b4b5b6b7b8b9babbbcbdbebf" +
                "c0c1c2c3c4c5c6c7c8c9cacbcccdcecf" +
                "d0d1d2d3d4d5d6d7d8d9dadbdcdddedf" +
                "e0e1e2e3e4e5e6e7e8e9eaebecedeeef" +
                "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        )
        val expectedPrk = hex("06a6b88c5853361a06104c9ceb35b45cef760014904671014a193f40c15fc244")
        val expectedOkm = hex(
            "b11e398dc80327a1c8e7f78c596a4934" +
                "4f012eda2d4efad8a050cc4c19afa97c" +
                "59045a99cac7827271cb41c65e590e09" +
                "da3275600c2f09b8367793a9aca3db71" +
                "cc30c58179ec3e87c14c01d5c1f3434f" +
                "1d87"
        )

        val prk = Hkdf.extract(salt, ikm)
        assertArrayEquals(expectedPrk, prk)
        val okm = Hkdf.expand(prk, info, 82)
        assertArrayEquals(expectedOkm, okm)
    }

    // RFC 5869 Appendix A.3 - Test Case 3 (zero-length salt & info)
    @Test
    fun rfc5869_testCase3() {
        val ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val expectedPrk = hex("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04")
        val expectedOkm = hex(
            "8da4e775a563c18f715f802a063c5a31" +
                "b8a11f5c5ee1879ec3454e5f3c738d2d" +
                "9d201395faa4b61a96c8"
        )

        val prk = Hkdf.extract(ByteArray(0), ikm)
        assertArrayEquals(expectedPrk, prk)
        assertArrayEquals(expectedPrk, Hkdf.extract(null, ikm))
        assertArrayEquals(expectedOkm, Hkdf.expand(prk, ByteArray(0), 42))
    }

    @Test
    fun wipeAndConstantTimeEquals() {
        val a = byteArrayOf(1, 2, 3, 4)
        val b = byteArrayOf(1, 2, 3, 4)
        val c = byteArrayOf(1, 2, 3, 5)
        assertTrue(Hkdf.constantTimeEquals(a, b))
        assertFalse(Hkdf.constantTimeEquals(a, c))

        Hkdf.wipe(a)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), a)
    }

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
