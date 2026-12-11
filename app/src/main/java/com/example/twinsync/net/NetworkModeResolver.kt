package com.example.twinsync.net

enum class NetworkModeType {
    WIFI_CLIENT,
    HOTSPOT_OWNER,
    NONE
}

data class InterfaceInfo(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val ipv4Addresses: List<String>
)

data class ResolvedNetworkMode(
    val type: NetworkModeType,
    val interfaceName: String? = null,
    val localIpv4: String? = null,
    val message: String
)

/**
 * Pure function resolving the active local network configuration:
 * 1. WIFI_CLIENT: Active Wi-Fi Network available, Network.bindSocket() used.
 * 2. HOTSPOT_OWNER: No active Wi-Fi, private IPv4 found on AP/tether interface (ap0, wlan1, swlan0, softap0, rndis0).
 * 3. NONE: Neither is available; prompts user to connect Wi-Fi or turn on Mobile Hotspot.
 */
object NetworkModeResolver {

    private val AP_PREFIXES = listOf("ap", "wlan1", "swlan", "softap", "rndis")

    fun resolve(
        hasActiveWifiNetwork: Boolean,
        activeWifiIpv4: String? = null,
        interfaces: List<InterfaceInfo>
    ): ResolvedNetworkMode {
        if (hasActiveWifiNetwork) {
            return ResolvedNetworkMode(
                type = NetworkModeType.WIFI_CLIENT,
                interfaceName = "wlan0",
                localIpv4 = activeWifiIpv4,
                message = "Connected to Wi-Fi network"
            )
        }

        // Look for AP/hotspot/tethering interfaces
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val lower = iface.name.lowercase()
            val isApCandidate = AP_PREFIXES.any { lower.startsWith(it) } ||
                    (lower.startsWith("wlan") && lower != "wlan0")

            if (isApCandidate) {
                val privateIp = iface.ipv4Addresses.firstOrNull { isPrivateIpv4(it) }
                if (privateIp != null) {
                    return ResolvedNetworkMode(
                        type = NetworkModeType.HOTSPOT_OWNER,
                        interfaceName = iface.name,
                        localIpv4 = privateIp,
                        message = "Hotspot active on ${iface.name}"
                    )
                }
            }
        }

        // Fallback check for any interface containing "ap" or "softap"
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val lower = iface.name.lowercase()
            if (lower.contains("ap")) {
                val privateIp = iface.ipv4Addresses.firstOrNull { isPrivateIpv4(it) }
                if (privateIp != null) {
                    return ResolvedNetworkMode(
                        type = NetworkModeType.HOTSPOT_OWNER,
                        interfaceName = iface.name,
                        localIpv4 = privateIp,
                        message = "Hotspot active on ${iface.name}"
                    )
                }
            }
        }

        return ResolvedNetworkMode(
            type = NetworkModeType.NONE,
            interfaceName = null,
            localIpv4 = null,
            message = "Make sure both phones are on the same Wi-Fi or one is running a Hotspot."
        )
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val b0 = parts[0].toIntOrNull() ?: return false
        val b1 = parts[1].toIntOrNull() ?: return false
        val b2 = parts[2].toIntOrNull() ?: return false
        val b3 = parts[3].toIntOrNull() ?: return false
        if (b0 !in 0..255 || b1 !in 0..255 || b2 !in 0..255 || b3 !in 0..255) return false

        // 10.0.0.0/8
        if (b0 == 10) return true
        // 172.16.0.0/12
        if (b0 == 172 && b1 in 16..31) return true
        // 192.168.0.0/16
        if (b0 == 192 && b1 == 168) return true
        return false
    }
}
