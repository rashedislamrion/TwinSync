package com.example.twinsync.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.twinsync.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks the active TRANSPORT_WIFI Network and binds link sockets to it via Network.bindSocket().
 * Never calls bindProcessToNetwork and never alters the system default network, so normal apps
 * retain internet access over Wi-Fi or mobile data while TwinSync traffic stays strictly local.
 */
class NetworkBinder(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val activeWifiNetwork = AtomicReference<Network?>(null)
    private val activeLinkProperties = AtomicReference<LinkProperties?>(null)
    private val registered = AtomicBoolean(false)

    private val _wifiAvailable = MutableStateFlow(false)
    val wifiAvailable: StateFlow<Boolean> = _wifiAvailable.asStateFlow()

    @Volatile
    var onNetworkChanged: ((available: Boolean) -> Unit)? = null

    @Volatile
    var debugOverrideMode: NetworkModeType? = null
    @Volatile
    var debugOverrideHotspotIp: String? = null
    @Volatile
    var debugOverrideGatewayIp: String? = null

    fun setDebugNetworkOverride(mode: NetworkModeType?, hotspotIp: String?, gatewayIp: String?) {
        if (!BuildConfig.AUTOMATION) return
        debugOverrideMode = mode
        debugOverrideHotspotIp = hotspotIp?.takeIf { it.isNotBlank() }
        debugOverrideGatewayIp = gatewayIp?.takeIf { it.isNotBlank() }
        if (mode != null) {
            _wifiAvailable.value = mode != NetworkModeType.NONE
        } else {
            _wifiAvailable.value = hasLocalLinkPath()
        }
        onNetworkChanged?.invoke(_wifiAvailable.value)
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val prev = activeWifiNetwork.getAndSet(network)
            activeLinkProperties.set(connectivityManager.getLinkProperties(network))
            val wasAvailable = _wifiAvailable.value
            _wifiAvailable.value = true
            if (prev != network || !wasAvailable) {
                onNetworkChanged?.invoke(true)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (activeWifiNetwork.get() == network || activeWifiNetwork.get() == null) {
                activeWifiNetwork.set(network)
                activeLinkProperties.set(linkProperties)
                _wifiAvailable.value = true
            }
        }

        override fun onLost(network: Network) {
            if (activeWifiNetwork.compareAndSet(network, null)) {
                activeLinkProperties.set(null)
                val fallback = findCurrentWifiNetwork()
                if (fallback != null) {
                    activeWifiNetwork.set(fallback)
                    activeLinkProperties.set(connectivityManager.getLinkProperties(fallback))
                    _wifiAvailable.value = true
                } else {
                    _wifiAvailable.value = hasLocalApOrWifiInterface()
                }
                onNetworkChanged?.invoke(_wifiAvailable.value)
            }
        }
    }

    fun start() {
        if (!registered.compareAndSet(false, true)) return
        val existing = findCurrentWifiNetwork()
        if (existing != null) {
            activeWifiNetwork.set(existing)
            activeLinkProperties.set(connectivityManager.getLinkProperties(existing))
            _wifiAvailable.value = true
        } else {
            _wifiAvailable.value = hasLocalApOrWifiInterface()
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        try {
            connectivityManager.registerNetworkCallback(request, networkCallback)
        } catch (_: SecurityException) {
            registered.set(false)
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: IllegalArgumentException) {
        }
        activeWifiNetwork.set(null)
        activeLinkProperties.set(null)
    }

    fun bindSocket(socket: Socket, targetHost: String) {
        if (isLoopback(targetHost)) return
        val wifiNet = activeWifiNetwork.get() ?: findCurrentWifiNetwork() ?: return
        if (!shouldBindToWifiNetwork(wifiNet, targetHost)) return
        try {
            wifiNet.bindSocket(socket)
        } catch (_: Exception) {
            // If phone is acting as a hotspot AP, kernel routes subnet directly without TRANSPORT_WIFI
        }
    }

    fun bindDatagramSocket(socket: java.net.DatagramSocket, targetHost: String? = null) {
        if (targetHost != null && isLoopback(targetHost)) return
        val wifiNet = activeWifiNetwork.get() ?: findCurrentWifiNetwork() ?: return
        if (targetHost != null && !shouldBindToWifiNetwork(wifiNet, targetHost)) return
        try {
            wifiNet.bindSocket(socket)
        } catch (_: Exception) {
        }
    }

    private fun shouldBindToWifiNetwork(wifiNet: Network, targetHost: String): Boolean {
        val props = activeLinkProperties.get() ?: connectivityManager.getLinkProperties(wifiNet) ?: return true
        val wifiAddrs = props.linkAddresses
        val targetAddr = try {
            InetAddress.getByName(targetHost) as? Inet4Address
        } catch (_: Exception) {
            null
        } ?: return true
        // If target is inside an active Wi-Fi client subnet, bind directly to wifiNet.
        for (la in wifiAddrs) {
            val netIp = la.address as? Inet4Address ?: continue
            if (samePrefix(netIp.address, targetAddr.address, la.prefixLength)) {
                return true
            }
        }
        // If phone also has an AP/tether interface up (concurrent STA+AP), don't force client traffic onto wlan0.
        val resolved = resolveCurrentMode()
        return resolved.type == NetworkModeType.WIFI_CLIENT && findApInterfaceIpv4() == null
    }

    private fun samePrefix(a: ByteArray, b: ByteArray, prefixLen: Int): Boolean {
        if (a.size != 4 || b.size != 4 || prefixLen <= 0) return false
        val fullBytes = prefixLen / 8
        for (i in 0 until fullBytes.coerceAtMost(4)) {
            if (a[i] != b[i]) return false
        }
        val remBits = prefixLen % 8
        if (remBits > 0 && fullBytes < 4) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            if ((a[fullBytes].toInt() and mask) != (b[fullBytes].toInt() and mask)) return false
        }
        return true
    }

    fun localWifiIpv4(): String? {
        if (BuildConfig.AUTOMATION) {
            when (debugOverrideMode) {
                NetworkModeType.HOTSPOT_OWNER -> return debugOverrideHotspotIp ?: "192.168.43.1"
                NetworkModeType.NONE -> return null
                NetworkModeType.WIFI_CLIENT -> debugOverrideHotspotIp?.let { return it }
                null -> Unit
            }
        }
        val props = activeLinkProperties.get()
            ?: activeWifiNetwork.get()?.let { connectivityManager.getLinkProperties(it) }
        props?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
            ?.let { return it }

        return findLocalInterfaceIpv4()
    }

    /**
     * Returns the Wi-Fi default IPv4 gateway address (useful when the host phone runs a hotspot
     * and blocks mDNS multicast across clients).
     */
    fun wifiGatewayIpv4(): String? {
        if (BuildConfig.AUTOMATION && debugOverrideMode != null) {
            debugOverrideGatewayIp?.let { return it }
            if (debugOverrideMode == NetworkModeType.NONE) return null
        }
        val props = activeLinkProperties.get()
            ?: activeWifiNetwork.get()?.let { connectivityManager.getLinkProperties(it) }
            ?: return null
        return props.routes
            .asSequence()
            .mapNotNull { it.gateway }
            .firstOrNull { it is Inet4Address && !it.isAnyLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress
    }

    fun resolveCurrentMode(): ResolvedNetworkMode {
        if (BuildConfig.AUTOMATION) {
            when (debugOverrideMode) {
                NetworkModeType.HOTSPOT_OWNER -> {
                    val ip = debugOverrideHotspotIp ?: "192.168.43.1"
                    return ResolvedNetworkMode(
                        type = NetworkModeType.HOTSPOT_OWNER,
                        interfaceName = "ap0",
                        localIpv4 = ip,
                        message = "Hotspot active on ap0"
                    )
                }
                NetworkModeType.WIFI_CLIENT -> {
                    val ip = debugOverrideHotspotIp ?: localWifiIpv4()
                    return ResolvedNetworkMode(
                        type = NetworkModeType.WIFI_CLIENT,
                        interfaceName = "wlan0",
                        localIpv4 = ip,
                        message = "Connected to Wi-Fi network"
                    )
                }
                NetworkModeType.NONE -> {
                    return ResolvedNetworkMode(
                        type = NetworkModeType.NONE,
                        interfaceName = null,
                        localIpv4 = null,
                        message = "Make sure both phones are on the same Wi-Fi or one is running a Hotspot."
                    )
                }
                null -> Unit
            }
        }
        val hasWifi = activeWifiNetwork.get() != null || findCurrentWifiNetwork() != null
        val wifiIp = localWifiIpv4()
        val interfaces = try {
            val netIfs = NetworkInterface.getNetworkInterfaces() ?: return NetworkModeResolver.resolve(hasWifi, wifiIp, emptyList())
            val list = mutableListOf<InterfaceInfo>()
            while (netIfs.hasMoreElements()) {
                val iface = netIfs.nextElement()
                val ips = mutableListOf<String>()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        ips.add(a.hostAddress ?: "")
                    }
                }
                list.add(
                    InterfaceInfo(
                        name = iface.name,
                        isUp = iface.isUp,
                        isLoopback = iface.isLoopback,
                        ipv4Addresses = ips
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList<InterfaceInfo>()
        }
        return NetworkModeResolver.resolve(hasWifi, wifiIp, interfaces)
    }

    fun hasLocalLinkPath(): Boolean {
        return activeWifiNetwork.get() != null || findCurrentWifiNetwork() != null || hasLocalApOrWifiInterface()
    }

    private fun findCurrentWifiNetwork(): Network? {
        return try {
            @Suppress("DEPRECATION")
            connectivityManager.allNetworks.firstOrNull { net ->
                val caps = connectivityManager.getNetworkCapabilities(net)
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasLocalApOrWifiInterface(): Boolean = findLocalInterfaceIpv4() != null

    private fun findApInterfaceIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val isAp = name.startsWith("ap") || name.startsWith("swlan") ||
                    name.startsWith("softap") || name.startsWith("rndis") ||
                    (name.startsWith("wlan") && name != "wlan0")
                if (!isAp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress && addr.isSiteLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findLocalInterfaceIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallbackPrivate: String? = null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val isWifiLike = name.startsWith("wlan") || name.startsWith("ap") ||
                    name.startsWith("swlan") || name.startsWith("softap") ||
                    name.startsWith("rndis") || name.startsWith("p2p")
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        if (isWifiLike) return addr.hostAddress
                        if (fallbackPrivate == null && addr.isSiteLocalAddress) {
                            fallbackPrivate = addr.hostAddress
                        }
                    }
                }
            }
            fallbackPrivate
        } catch (_: Exception) {
            null
        }
    }

    private fun isLoopback(host: String): Boolean {
        if (host == "127.0.0.1" || host == "::1" || host.equals("localhost", ignoreCase = true)) {
            return true
        }
        return try {
            InetAddress.getByName(host).isLoopbackAddress
        } catch (_: Exception) {
            false
        }
    }
}
