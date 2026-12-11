package com.example.twinsync.net

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

data class DiscoveredPeer(
    val serviceName: String,
    val shortDeviceId: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val protocolVersion: Int = 1
)

data class HostEndpoint(
    val serverSocket: ServerSocket,
    val localIp: String?,
    val port: Int
)

/**
 * Pluggable local transport abstraction shared by Wi-Fi LAN (default),
 * Wi-Fi Direct (optional advanced fallback), and Loopback (tests).
 */
interface Transport {
    val label: String

    fun startHost(preferredPort: Int, deviceId: String, displayName: String): HostEndpoint
    fun stopHost()

    fun startDiscovery(onPeerFound: (DiscoveredPeer) -> Unit)
    fun stopDiscovery()

    fun connect(host: String, port: Int, timeoutMs: Int): Socket

    fun hasNetworkPath(): Boolean
    fun defaultGatewayHost(): String? = null
    fun localAddress(): String? = null
    fun bindProbeSocket(socket: Socket, host: String) {}
}

/**
 * Pure JVM / loopback Transport used by unit tests and the debug loopback self-test.
 */
class LoopbackTransport(
    override val label: String = "LOOPBACK"
) : Transport {

    @Volatile
    private var activeServer: ServerSocket? = null

    override fun startHost(preferredPort: Int, deviceId: String, displayName: String): HostEndpoint {
        stopHost()
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferredPort), 4)
        }
        activeServer = server
        return HostEndpoint(
            serverSocket = server,
            localIp = "127.0.0.1",
            port = server.localPort
        )
    }

    override fun stopHost() {
        try {
            activeServer?.close()
        } catch (_: Exception) {
        }
        activeServer = null
    }

    override fun startDiscovery(onPeerFound: (DiscoveredPeer) -> Unit) {
        // Loopback tests connect directly to 127.0.0.1:<port>
    }

    override fun stopDiscovery() {}

    override fun connect(host: String, port: Int, timeoutMs: Int): Socket {
        val validatedAddr = LocalAddressGuard.requireLocalNumericAddress(host)
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(validatedAddr, port), timeoutMs)
        return socket
    }

    override fun hasNetworkPath(): Boolean = true
    override fun localAddress(): String = "127.0.0.1"
}
