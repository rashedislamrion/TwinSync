package com.example.twinsync.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkModeResolverTest {

    @Test
    fun testResolvesWifiClientWhenActiveWifiPresent() {
        val result = NetworkModeResolver.resolve(
            hasActiveWifiNetwork = true,
            activeWifiIpv4 = "192.168.1.150",
            interfaces = emptyList()
        )
        assertEquals(NetworkModeType.WIFI_CLIENT, result.type)
        assertEquals("192.168.1.150", result.localIpv4)
    }

    @Test
    fun testResolvesHotspotOwnerWhenApInterfacePresent() {
        val ifaces = listOf(
            InterfaceInfo(
                name = "ap0",
                isUp = true,
                isLoopback = false,
                ipv4Addresses = listOf("192.168.43.1")
            ),
            InterfaceInfo(
                name = "lo",
                isUp = true,
                isLoopback = true,
                ipv4Addresses = listOf("127.0.0.1")
            )
        )
        val result = NetworkModeResolver.resolve(
            hasActiveWifiNetwork = false,
            activeWifiIpv4 = null,
            interfaces = ifaces
        )
        assertEquals(NetworkModeType.HOTSPOT_OWNER, result.type)
        assertEquals("ap0", result.interfaceName)
        assertEquals("192.168.43.1", result.localIpv4)
    }

    @Test
    fun testResolvesHotspotOwnerForAlternativePrefixes() {
        for (name in listOf("swlan0", "softap0", "wlan1", "rndis0")) {
            val ifaces = listOf(
                InterfaceInfo(
                    name = name,
                    isUp = true,
                    isLoopback = false,
                    ipv4Addresses = listOf("10.0.0.1")
                )
            )
            val result = NetworkModeResolver.resolve(
                hasActiveWifiNetwork = false,
                activeWifiIpv4 = null,
                interfaces = ifaces
            )
            assertEquals("Failed for $name", NetworkModeType.HOTSPOT_OWNER, result.type)
            assertEquals("10.0.0.1", result.localIpv4)
        }
    }

    @Test
    fun testResolvesNoneWhenNoWifiAndNoApInterfaces() {
        val ifaces = listOf(
            InterfaceInfo(
                name = "dummy0",
                isUp = true,
                isLoopback = false,
                ipv4Addresses = listOf("169.254.1.1") // Link-local, not private
            ),
            InterfaceInfo(
                name = "ap0",
                isUp = false, // Down interface
                isLoopback = false,
                ipv4Addresses = listOf("192.168.43.1")
            )
        )
        val result = NetworkModeResolver.resolve(
            hasActiveWifiNetwork = false,
            activeWifiIpv4 = null,
            interfaces = ifaces
        )
        assertEquals(NetworkModeType.NONE, result.type)
        assertTrue(result.message.contains("Hotspot", ignoreCase = true))
    }

    @Test
    fun testIsPrivateIpv4() {
        assertTrue(NetworkModeResolver.isPrivateIpv4("10.0.0.1"))
        assertTrue(NetworkModeResolver.isPrivateIpv4("10.255.255.255"))
        assertTrue(NetworkModeResolver.isPrivateIpv4("172.16.0.1"))
        assertTrue(NetworkModeResolver.isPrivateIpv4("172.31.255.255"))
        assertTrue(NetworkModeResolver.isPrivateIpv4("192.168.0.1"))
        assertTrue(NetworkModeResolver.isPrivateIpv4("192.168.43.1"))

        assertFalse(NetworkModeResolver.isPrivateIpv4("172.15.0.1"))
        assertFalse(NetworkModeResolver.isPrivateIpv4("172.32.0.1"))
        assertFalse(NetworkModeResolver.isPrivateIpv4("8.8.8.8"))
        assertFalse(NetworkModeResolver.isPrivateIpv4("169.254.1.1"))
        assertFalse(NetworkModeResolver.isPrivateIpv4("127.0.0.1"))
        assertFalse(NetworkModeResolver.isPrivateIpv4("invalid"))
    }
}
