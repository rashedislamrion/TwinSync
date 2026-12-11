package com.example.twinsync.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Default TwinSync transport over the same Wi-Fi LAN or phone hotspot.
 *
 * - Host binds TCP ServerSocket on default port 45873 (falling back to an ephemeral port if busy)
 *   and advertises "_twinsync._tcp." via NsdManager with TXT attributes (v, id, name).
 * - Controller discovers "_twinsync._tcp." using API 34+ registerServiceInfoCallback or a
 *   strictly single-flight resolveService queue on API 29-33, stopping automatically after 30 s idle.
 * - All non-loopback client sockets are bound to TRANSPORT_WIFI via NetworkBinder.
 */
class WifiLanTransport(
    context: Context,
    private val networkBinder: NetworkBinder
) : Transport {

    override val label: String = "WI-FI LAN"

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? by lazy {
        try {
            appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        } catch (_: SecurityException) {
            null
        }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackExecutor: Executor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TwinSync-Nsd").apply { isDaemon = true }
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var registrationListener: NsdManager.RegistrationListener? = null
    @Volatile
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var discoveryCallback: ((DiscoveredPeer) -> Unit)? = null

    private val resolveLock = Any()
    private val pendingResolves = ArrayDeque<NsdServiceInfo>()
    private val resolveInFlight = AtomicBoolean(false)
    private val activeInfoCallbacks = CopyOnWriteArrayList<Any>()
    private val stopDiscoveryRunnable = Runnable { stopDiscovery() }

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
        val actualPort = server.localPort
        val shortId = deviceId.take(8)
        registerNsdService(actualPort, shortId, displayName.take(32))
        return HostEndpoint(
            serverSocket = server,
            localIp = networkBinder.localWifiIpv4(),
            port = actualPort
        )
    }

    override fun stopHost() {
        registrationListener?.let { listener ->
            try {
                nsdManager?.unregisterService(listener)
            } catch (_: Exception) {
            }
        }
        registrationListener = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    override fun startDiscovery(onPeerFound: (DiscoveredPeer) -> Unit) {
        stopDiscovery()
        val mgr = nsdManager ?: return
        discoveryCallback = onPeerFound

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains(SERVICE_TYPE_CORE) != true) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    resolveViaCallbackApi34(serviceInfo)
                } else {
                    enqueueSingleFlightResolve(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        discoveryListener = listener
        try {
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            mainHandler.removeCallbacks(stopDiscoveryRunnable)
            mainHandler.postDelayed(stopDiscoveryRunnable, DISCOVERY_IDLE_TIMEOUT_MS)
        } catch (_: Exception) {
            discoveryListener = null
        }
    }

    override fun stopDiscovery() {
        mainHandler.removeCallbacks(stopDiscoveryRunnable)
        discoveryCallback = null
        discoveryListener?.let { listener ->
            try {
                nsdManager?.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
        discoveryListener = null

        synchronized(resolveLock) {
            pendingResolves.clear()
            resolveInFlight.set(false)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (cb in activeInfoCallbacks) {
                try {
                    @Suppress("UNCHECKED_CAST")
                    nsdManager?.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                } catch (_: Exception) {
                }
            }
            activeInfoCallbacks.clear()
        }
    }

    override fun connect(host: String, port: Int, timeoutMs: Int): Socket {
        val validatedAddr = LocalAddressGuard.requireLocalNumericAddress(host)
        val first = Socket()
        return try {
            first.tcpNoDelay = true
            networkBinder.bindSocket(first, host)
            first.connect(InetSocketAddress(validatedAddr, port), timeoutMs)
            first
        } catch (_: IOException) {
            try {
                first.close()
            } catch (_: Exception) {
            }
            val unbound = Socket()
            try {
                unbound.tcpNoDelay = true
                unbound.connect(InetSocketAddress(validatedAddr, port), timeoutMs)
                unbound
            } catch (e: IOException) {
                try {
                    unbound.close()
                } catch (_: Exception) {
                }
                throw e
            }
        }
    }

    override fun hasNetworkPath(): Boolean = networkBinder.hasLocalLinkPath()

    override fun defaultGatewayHost(): String? = networkBinder.wifiGatewayIpv4()

    override fun localAddress(): String? = networkBinder.localWifiIpv4()

    override fun bindProbeSocket(socket: Socket, host: String) {
        networkBinder.bindSocket(socket, host)
    }

    private fun registerNsdService(port: Int, shortDeviceId: String, displayName: String) {
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "TwinSync-$shortDeviceId"
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute(TXT_VERSION, PROTOCOL_VERSION.toString())
            setAttribute(TXT_DEVICE_ID, shortDeviceId)
            setAttribute(TXT_NAME, displayName)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        val mgr = nsdManager ?: return
        registrationListener = listener
        try {
            mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            registrationListener = null
        }
    }

    private fun enqueueSingleFlightResolve(serviceInfo: NsdServiceInfo) {
        synchronized(resolveLock) {
            if (pendingResolves.size < 16) {
                pendingResolves.addLast(serviceInfo)
            }
        }
        drainResolveQueue()
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue() {
        val mgr = nsdManager ?: return
        if (!resolveInFlight.compareAndSet(false, true)) return
        val next = synchronized(resolveLock) { pendingResolves.pollFirst() }
        if (next == null) {
            resolveInFlight.set(false)
            return
        }

        try {
            mgr.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        resolveInFlight.set(false)
                        drainResolveQueue()
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        try {
                            val hostAddr = info.host?.hostAddress
                            if (!hostAddr.isNullOrBlank() && info.port > 0) {
                                emitDiscoveredPeer(info, hostAddr, info.port)
                            }
                        } finally {
                            resolveInFlight.set(false)
                            drainResolveQueue()
                        }
                    }
                }
            )
        } catch (_: Exception) {
            resolveInFlight.set(false)
        }
    }

    private fun resolveViaCallbackApi34(serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val mgr = nsdManager ?: return
        lateinit var callback: NsdManager.ServiceInfoCallback
        callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                activeInfoCallbacks.remove(callback)
            }

            override fun onServiceUpdated(updated: NsdServiceInfo) {
                val ipv4 = updated.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                    ?: updated.hostAddresses.firstOrNull()?.hostAddress
                if (!ipv4.isNullOrBlank() && updated.port > 0) {
                    emitDiscoveredPeer(updated, ipv4, updated.port)
                    try {
                        mgr.unregisterServiceInfoCallback(callback)
                    } catch (_: Exception) {
                    }
                    activeInfoCallbacks.remove(callback)
                }
            }

            override fun onServiceLost() {}

            override fun onServiceInfoCallbackUnregistered() {
                activeInfoCallbacks.remove(callback)
            }
        }
        activeInfoCallbacks.add(callback)
        try {
            mgr.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
        } catch (_: Exception) {
            activeInfoCallbacks.remove(callback)
        }
    }

    private fun emitDiscoveredPeer(info: NsdServiceInfo, host: String, port: Int) {
        val attrs = info.attributes
        val version = attrs[TXT_VERSION]?.toUtf8String()?.toIntOrNull() ?: 1
        val shortId = attrs[TXT_DEVICE_ID]?.toUtf8String().orEmpty()
        val displayName = attrs[TXT_NAME]?.toUtf8String()?.ifBlank { null } ?: info.serviceName
        discoveryCallback?.invoke(
            DiscoveredPeer(
                serviceName = info.serviceName,
                shortDeviceId = shortId,
                displayName = displayName,
                host = host,
                port = port,
                protocolVersion = version
            )
        )
    }

    private fun ByteArray.toUtf8String(): String = String(this, StandardCharsets.UTF_8)

    companion object {
        const val DEFAULT_PORT = 45873
        const val PROTOCOL_VERSION = 1
        private const val SERVICE_TYPE = "_twinsync._tcp."
        private const val SERVICE_TYPE_CORE = "_twinsync._tcp"
        private const val TXT_VERSION = "v"
        private const val TXT_DEVICE_ID = "id"
        private const val TXT_NAME = "name"
        private const val DISCOVERY_IDLE_TIMEOUT_MS = 30_000L
    }
}
