package com.example.twinsync.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test

class LocalAddressGuardTest {

    @Test
    fun allowsPrivateLinkLocalAndLoopbackNumericAddresses() {
        val allowed = listOf(
            "127.0.0.1",
            "10.0.0.1",
            "10.255.255.254",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.43.1",
            "192.168.49.1",
            "169.254.12.34",
            "::1",
            "fe80::1",
            "fd12:3456:789a::1"
        )
        for (addr in allowed) {
            assertNotNull("Expected $addr to be allowed", LocalAddressGuard.requireLocalNumericAddress(addr))
        }
    }

    @Test
    fun rejectsPublicIpsMulticastAndHostnamesWithoutDns() {
        val rejected = listOf(
            "8.8.8.8",
            "1.1.1.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.169.1.1",
            "0.0.0.0",
            "224.0.0.251",
            "2001:4860:4860::8888",
            "example.com",
            "localhost",
            "google.com"
        )
        for (host in rejected) {
            try {
                LocalAddressGuard.requireLocalNumericAddress(host)
                fail("Expected SecurityException for $host")
            } catch (_: SecurityException) {
                // expected
            }
        }
    }

    @Test
    fun sanitizeManualAddressHandlesPortsWhitespaceBanglaDigitsAndRejectsPublicIps() {
        assertEquals("192.168.0.5" to 45873, com.example.twinsync.ui.PairingDialog.sanitizeManualAddress(" 192.168.0.5 "))
        assertEquals("192.168.0.5" to 45874, com.example.twinsync.ui.PairingDialog.sanitizeManualAddress("http://192.168.0.5:45874/"))
        assertEquals("192.168.0.101" to 45873, com.example.twinsync.ui.PairingDialog.sanitizeManualAddress("১৯২.১৬৮.০.১০১"))
        assertEquals(null, com.example.twinsync.ui.PairingDialog.sanitizeManualAddress("192.168.0.5:99999"))
        assertEquals(null, com.example.twinsync.ui.PairingDialog.sanitizeManualAddress("   "))

        val (ip, _) = com.example.twinsync.ui.PairingDialog.sanitizeManualAddress("8.8.8.8:45873")!!
        try {
            LocalAddressGuard.requireLocalNumericAddress(ip)
            fail("Expected SecurityException for 8.8.8.8")
        } catch (_: SecurityException) {
            // expected
        }
    }
}
