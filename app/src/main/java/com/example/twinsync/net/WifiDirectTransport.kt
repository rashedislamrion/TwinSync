package com.example.twinsync.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Optional advanced Transport backed by Android Wi-Fi Direct (WifiP2pManager).
 * Off by default; reachable only from the "Advanced: Wi-Fi Direct" option in Diagnostics.
 * Host acts as the Wi-Fi P2P group owner and listens on TCP port 45873.
 */
class WifiDirectTransport(
    context: Context
) : Transport {

    override val label: String = "WI-FI DIRECT"

    private val appContext = context.applicationContext
    private val p2pManager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var groupOwnerIp: String? = null

    private fun ensureChannel(): WifiP2pManager.Channel? {
        val mgr = p2pManager ?: return null
        if (channel == null) {
            channel = mgr.initialize(appContext, Looper.getMainLooper(), null)
        }
        return channel
    }

    @SuppressLint("MissingPermission")
    override fun startHost(preferredPort: Int, deviceId: String, displayName: String): HostEndpoint {
        stopHost()
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(preferredPort))
            }
        } catch (_: IOException) {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
        }
        serverSocket = server

        val mgr = p2pManager
        val ch = ensureChannel()
        if (mgr != null && ch != null) {
            try {
                mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        mgr.requestConnectionInfo(ch) { info ->
                            groupOwnerIp = info?.groupOwnerAddress?.hostAddress
                        }
                    }

                    override fun onFailure(reason: Int) {}
                })
            } catch (_: SecurityException) {
            }
        }

        return HostEndpoint(
            serverSocket = server,
            localIp = groupOwnerIp ?: DEFAULT_P2P_GO_IP,
            port = server.localPort
        )
    }

    override fun stopHost() {
        val mgr = p2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            try {
                mgr.removeGroup(ch, null)
            } catch (_: Exception) {
            }
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        groupOwnerIp = null
    }

    @SuppressLint("MissingPermission")
    override fun startDiscovery(onPeerFound: (DiscoveredPeer) -> Unit) {
        val mgr = p2pManager ?: return
        val ch = ensureChannel() ?: return
        try {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mgr.requestPeers(ch) { list ->
                        val firstPeer = list?.deviceList?.firstOrNull() ?: return@requestPeers
                        val cfg = WifiP2pConfig().apply {
                            deviceAddress = firstPeer.deviceAddress
                            groupOwnerIntent = 0 // Controller prefers client role
                        }
                        mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                mgr.requestConnectionInfo(ch) { info ->
                                    val goHost = info?.groupOwnerAddress?.hostAddress ?: return@requestConnectionInfo
                                    groupOwnerIp = goHost
                                    onPeerFound(
                                        DiscoveredPeer(
                                            serviceName = firstPeer.deviceName ?: "Wi-Fi Direct Host",
                                            shortDeviceId = firstPeer.deviceAddress.replace(":", "").take(8),
                                            displayName = firstPeer.deviceName ?: "Pocket Host",
                                            host = goHost,
                                            port = WifiLanTransport.DEFAULT_PORT
                                        )
                                    )
                                }
                            }

                            override fun onFailure(reason: Int) {}
                        })
                    }
                }

                override fun onFailure(reason: Int) {}
            })
        } catch (_: SecurityException) {
        }
    }

    override fun stopDiscovery() {
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        try {
            mgr.stopPeerDiscovery(ch, null)
        } catch (_: Exception) {
        }
    }

    override fun connect(host: String, port: Int, timeoutMs: Int): Socket {
        val validatedAddr = LocalAddressGuard.requireLocalNumericAddress(host)
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(validatedAddr, port), timeoutMs)
        return socket
    }

    override fun hasNetworkPath(): Boolean = p2pManager != null

    override fun defaultGatewayHost(): String = groupOwnerIp ?: DEFAULT_P2P_GO_IP

    override fun localAddress(): String = groupOwnerIp ?: DEFAULT_P2P_GO_IP

    companion object {
        const val DEFAULT_P2P_GO_IP = "192.168.49.1"
    }
}
