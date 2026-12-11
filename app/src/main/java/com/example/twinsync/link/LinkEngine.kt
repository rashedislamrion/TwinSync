package com.example.twinsync.link

import com.example.twinsync.crypto.AuthProtocol
import com.example.twinsync.crypto.Hkdf
import com.example.twinsync.crypto.PairedPeer
import com.example.twinsync.crypto.PairingProtocol
import com.example.twinsync.crypto.PeerKeyStore
import com.example.twinsync.crypto.SessionKeys
import com.example.twinsync.net.BinaryCodec
import com.example.twinsync.net.ByeMessage
import com.example.twinsync.net.ControlChannel
import com.example.twinsync.net.ControlChannelConfig
import com.example.twinsync.net.DeviceStateUpdateMessage
import com.example.twinsync.net.DiscoveredPeer
import com.example.twinsync.net.FrameCodec
import com.example.twinsync.net.HelloMessage
import com.example.twinsync.net.HostEndpoint
import com.example.twinsync.net.IncomingMessage
import com.example.twinsync.net.MessageDispatcher
import com.example.twinsync.net.ProtocolTypes
import com.example.twinsync.net.SwapRolesMessage
import com.example.twinsync.net.Transport
import com.example.twinsync.net.WifiLanTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.interfaces.ECPublicKey
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.random.Random

data class LinkConfig(
    val preferredPort: Int = WifiLanTransport.DEFAULT_PORT,
    val preAuthTimeoutMs: Int = 5_000,
    val connectTimeoutMs: Int = 2_000,
    val manualConnectTimeoutMs: Int = 5_000,
    val sasConfirmTimeoutMs: Long = 120_000L,
    val pairingWindowMs: Long = PairingGuard.DEFAULT_PAIRING_WINDOW_MS,
    val pairingLockoutMs: Long = PairingGuard.DEFAULT_LOCKOUT_DURATION_MS,
    val channelConfig: ControlChannelConfig = ControlChannelConfig(),
    val initialBackoffMs: Long = 500L,
    val maxBackoffMs: Long = 8_000L,
    val autoReconnect: Boolean = true
)

/**
 * Activity-independent secure link engine managing Host Standby & Controller modes,
 * commit-then-reveal ECDH pairing, mutual challenge-response reconnect auth,
 * encrypted ControlChannel lifecycle, local discovery, and exponential-backoff reconnection.
 */
class LinkEngine(
    private val keyStore: PeerKeyStore,
    initialTransport: Transport,
    private val localDeviceProvider: LocalDeviceProvider,
    private val config: LinkConfig = LinkConfig()
) {
    private enum class Mode { IDLE, HOST, CONTROLLER }

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pairingGuard = PairingGuard(
        pairingWindowMs = config.pairingWindowMs,
        lockoutDurationMs = config.pairingLockoutMs
    )

    @Volatile
    private var transport: Transport = initialTransport

    @Volatile
    private var mode: Mode = Mode.IDLE

    private val _state = MutableStateFlow<LinkState>(LinkState.Idle)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<IncomingMessage>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incoming: SharedFlow<IncomingMessage> = _incoming.asSharedFlow()

    private val _pairedPeers = MutableStateFlow<List<PairedPeer>>(keyStore.list())
    val pairedPeers: StateFlow<List<PairedPeer>> = _pairedPeers.asStateFlow()

    private val _roleConflict = MutableStateFlow<RoleConflictInfo?>(null)
    val roleConflict: StateFlow<RoleConflictInfo?> = _roleConflict.asStateFlow()

    private val _lastFailureReason = MutableStateFlow<String?>(null)
    val lastFailureReason: StateFlow<String?> = _lastFailureReason.asStateFlow()

    private val _currentQrUri = MutableStateFlow<String?>(null)
    val currentQrUri: StateFlow<String?> = _currentQrUri.asStateFlow()

    val dispatcher = MessageDispatcher()

    @Volatile
    var onBeforeRoleSwap: (() -> Unit)? = null
    @Volatile
    var onRoleChanged: ((isHost: Boolean) -> Unit)? = null

    private val activeChannel = AtomicReference<ControlChannel?>(null)
    private val sasDecision = AtomicReference<CompletableDeferred<Boolean>?>(null)
    private val pendingQrTokenRef = AtomicReference<ByteArray?>(null)
    private val swapAckSignal = AtomicReference<CompletableDeferred<Int>?>(null)
    private val roleSwapping = AtomicBoolean(false)
    private val manualDisconnectFlag = AtomicBoolean(false)
    private val reconnectWakeSignal = AtomicReference<CompletableDeferred<Unit>?>(null)

    @Volatile
    private var hostEndpoint: HostEndpoint? = null
    @Volatile
    private var lastTargetHost: String? = null
    @Volatile
    private var lastTargetPort: Int = 0
    @Volatile
    private var isWifiDirectEnabled: Boolean = false
    @Volatile
    var debugQrAdvertiseHost: String? = null

    private var acceptJob: Job? = null
    private var tickerJob: Job? = null
    private var controllerJob: Job? = null
    private var discoveryHintJob: Job? = null
    private var subnetScanJob: Job? = null

    private val discoveredMap = LinkedHashMap<String, DiscoveredPeer>()

    fun currentTransportLabel(): String = transport.label

    fun isUsingWifiDirect(): Boolean = isWifiDirectEnabled

    fun localDeviceId(): String = keyStore.localDeviceId()

    fun isHostMode(): Boolean = mode == Mode.HOST

    fun isControllerMode(): Boolean = mode == Mode.CONTROLLER

    fun isHostStartingOrActive(): Boolean =
        mode == Mode.HOST && (acceptJob?.isActive == true || hostEndpoint != null)

    fun isControllerStartingOrActive(): Boolean =
        mode == Mode.CONTROLLER && (controllerJob?.isActive == true || activeChannel.get() != null || _state.value !is LinkState.Idle)

    fun stopSession() {
        stopInternal(resetToIdle = true)
    }

    fun setTransport(newTransport: Transport, wifiDirect: Boolean) {
        val previousMode = mode
        if (transport === newTransport) return
        stopInternal(resetToIdle = false)
        transport = newTransport
        isWifiDirectEnabled = wifiDirect
        when (previousMode) {
            Mode.HOST -> startHostStandby()
            Mode.CONTROLLER -> startController()
            Mode.IDLE -> _state.value = LinkState.Idle
        }
    }

    fun startHostStandby() {
        stopInternal(resetToIdle = false)
        manualDisconnectFlag.set(false)
        mode = Mode.HOST
        _pairedPeers.value = keyStore.list()
        if (config.preferredPort > 0) {
            _state.value = LinkState.Listening(
                localIp = transport.localAddress(),
                port = config.preferredPort,
                pairingModeSecondsLeft = pairingGuard.pairingModeSecondsLeft(),
                pairingLockedSecondsLeft = pairingGuard.lockoutSecondsLeft()
            )
        }

        acceptJob = engineScope.launch(Dispatchers.IO) {
            val snapshot = localDeviceProvider.snapshot()
            val endpoint = try {
                transport.startHost(
                    preferredPort = config.preferredPort,
                    deviceId = keyStore.localDeviceId(),
                    displayName = snapshot.displayName
                )
            } catch (e: Exception) {
                _state.value = LinkState.Failed("Unable to bind host port: ${e.message ?: "socket error"}")
                return@launch
            }

            hostEndpoint = endpoint
            publishListeningState()
            startHostTicker()

            val server = endpoint.serverSocket
            while (isActive && mode == Mode.HOST && !server.isClosed) {
                val clientSocket = try {
                    server.accept()
                } catch (_: IOException) {
                    if (!isActive || mode != Mode.HOST) break
                    continue
                }

                // Enforce max 1 concurrent pre-auth handshake (authenticated reconnects from paired peer
                // supersede stale activeChannel cleanly inside promoteToControlChannel — fixes H1).
                if (!pairingGuard.tryAcquirePreAuth()) {
                    closeQuietly(clientSocket)
                    continue
                }

                launch(Dispatchers.IO) {
                    handleHostIncomingSocket(clientSocket)
                }
            }
        }
    }

    fun startController() {
        stopInternal(resetToIdle = false)
        manualDisconnectFlag.set(false)
        mode = Mode.CONTROLLER
        _pairedPeers.value = keyStore.list()

        synchronized(discoveredMap) { discoveredMap.clear() }
        _state.value = LinkState.Discovering(emptyList())

        transport.startDiscovery { peer ->
            if (mode != Mode.CONTROLLER || activeChannel.get() != null) return@startDiscovery
            discoveryHintJob?.cancel()
            val snapshot = synchronized(discoveredMap) {
                discoveredMap["${peer.host}:${peer.port}"] = peer
                discoveredMap.values.toList()
            }
            if (_state.value is LinkState.Discovering) {
                _state.value = LinkState.Discovering(
                    discoveredPeers = snapshot,
                    lastFailureReason = _lastFailureReason.value,
                    subnetScanning = subnetScanJob?.isActive == true
                )
            }
            wakeReconnector()
        }

        discoveryHintJob?.cancel()
        discoveryHintJob = engineScope.launch {
            delay(8_000L)
            val cur = _state.value
            if (cur is LinkState.Discovering && cur.discoveredPeers.isEmpty()) {
                _state.value = cur.copy(showTroubleshootHint = true)
                com.example.twinsync.diag.EventLog.log("Discovery", "No peer found after 8s; troubleshoot hint displayed")
            }
        }

        // Auto-attempt reconnect if we already have a paired peer
        if (keyStore.list().isNotEmpty()) {
            launchControllerReconnectLoop()
        }
    }

    fun openPairingMode(): Boolean {
        if (mode != Mode.HOST) {
            startHostStandby()
        }
        val opened = pairingGuard.openPairingMode()
        publishListeningState()
        return opened
    }

    fun closePairingMode() {
        pairingGuard.closePairingMode()
        _currentQrUri.value = null
        sasDecision.getAndSet(null)?.complete(false)
        publishListeningState()
    }

    fun confirmSas(match: Boolean) {
        val current = _state.value
        if (current is LinkState.Pairing && match) {
            _state.value = current.copy(localConfirmed = true)
        }
        sasDecision.get()?.complete(match)
    }

    fun connectWithQrPayload(payload: QrPairingPayload) {
        connectManual(
            ip = payload.host,
            port = payload.port,
            forcePairing = true,
            qrToken = payload.token
        )
    }

    fun setDebugQrTokenForTest(token: ByteArray) {
        pairingGuard.setDebugQrTokenForTest(token)
        publishListeningState()
    }

    fun connectManual(
        ip: String,
        port: Int,
        forcePairing: Boolean = false,
        qrToken: ByteArray? = null
    ) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank() || port !in 1..65535) {
            _state.value = LinkState.Failed("Invalid IP:port address")
            return
        }
        try {
            com.example.twinsync.net.LocalAddressGuard.requireLocalNumericAddress(cleanIp)
        } catch (e: SecurityException) {
            _state.value = LinkState.Failed(e.message ?: "Non-local address blocked")
            return
        }
        if (mode != Mode.CONTROLLER) {
            stopInternal(resetToIdle = false)
            mode = Mode.CONTROLLER
        } else {
            controllerJob?.cancel()
            activeChannel.getAndSet(null)?.closeImmediately("Switching endpoint")
            transport.stopDiscovery()
        }
        pendingQrTokenRef.getAndSet(qrToken?.copyOf())?.fill(0)
        stopSubnetScan()
        manualDisconnectFlag.set(false)
        _roleConflict.value = null
        _lastFailureReason.value = null

        lastTargetHost = cleanIp
        lastTargetPort = port
        val shouldPair = forcePairing || keyStore.list().isEmpty()

        controllerJob = engineScope.launch(Dispatchers.IO) {
            val outcome = connectAndHandshakeAsController(
                cleanIp,
                port,
                runPairing = shouldPair,
                timeoutMs = config.manualConnectTimeoutMs
            )
            if (!outcome.connected && !manualDisconnectFlag.get() && mode == Mode.CONTROLLER) {
                _lastFailureReason.value = outcome.reason
                if (outcome.shouldRetry && config.autoReconnect && keyStore.list().isNotEmpty()) {
                    launchControllerReconnectLoop()
                } else {
                    _state.value = LinkState.Failed(outcome.reason)
                }
            }
        }
    }

    fun startSubnetScan() {
        if (mode != Mode.CONTROLLER || activeChannel.get() != null) return
        val localIp = transport.localAddress()
        val prefix = localIp?.substringBeforeLast('.', "")?.takeIf { it.count { c -> c == '.' } == 2 }
        if (prefix.isNullOrBlank()) {
            _lastFailureReason.value = "No local Wi-Fi IPv4 address for subnet scan"
            updateDiscoveringState(subnetScanning = false)
            return
        }
        subnetScanJob?.cancel()
        updateDiscoveringState(subnetScanning = true)
        subnetScanJob = engineScope.launch(Dispatchers.IO) {
            try {
                val sem = Semaphore(32)
                val jobs = (1..254).mapNotNull { lastOctet ->
                    val candidate = "$prefix.$lastOctet"
                    if (candidate == localIp) null
                    else async {
                        sem.withPermit {
                            if (!isActive || mode != Mode.CONTROLLER || activeChannel.get() != null) return@withPermit
                            val sock = Socket()
                            try {
                                val validated = com.example.twinsync.net.LocalAddressGuard.requireLocalNumericAddress(candidate)
                                transport.bindProbeSocket(sock, candidate)
                                sock.connect(InetSocketAddress(validated, config.preferredPort), 200)
                                val peer = DiscoveredPeer(
                                    serviceName = "subnet-$candidate",
                                    shortDeviceId = "scan",
                                    displayName = "Host ($candidate)",
                                    host = candidate,
                                    port = config.preferredPort
                                )
                                synchronized(discoveredMap) {
                                    discoveredMap.putIfAbsent("${peer.host}:${peer.port}", peer)
                                }
                                updateDiscoveringState(subnetScanning = true)
                            } catch (_: Exception) {
                            } finally {
                                closeQuietly(sock)
                            }
                        }
                    }
                }
                jobs.forEach { it.await() }
            } finally {
                if (isActive) {
                    updateDiscoveringState(subnetScanning = false)
                }
            }
        }
    }

    fun stopSubnetScan() {
        subnetScanJob?.cancel()
        subnetScanJob = null
        updateDiscoveringState(subnetScanning = false)
    }

    private fun updateDiscoveringState(subnetScanning: Boolean) {
        val cur = _state.value
        if (cur is LinkState.Discovering) {
            val snap = synchronized(discoveredMap) { discoveredMap.values.toList() }
            _state.value = cur.copy(
                discoveredPeers = snap,
                lastFailureReason = _lastFailureReason.value,
                subnetScanning = subnetScanning
            )
        }
    }

    fun resolveRoleConflictAndRetry() {
        val conflict = _roleConflict.value ?: return
        _roleConflict.value = null
        val peer = (_state.value as? LinkState.Connected)?.peer
        onBeforeRoleSwap?.invoke()
        val becomeHost = (conflict.sharedRole == HelloMessage.ROLE_CONTROLLER)
        activeChannel.getAndSet(null)?.sendByeAndClose(ByeMessage.REASON_ROLE_SWITCH)
        if (becomeHost) {
            onRoleChanged?.invoke(true)
            startHostStandby()
        } else {
            onRoleChanged?.invoke(false)
            startController()
            val targetHost = peer?.hostAddress?.takeIf { it.isNotBlank() } ?: lastTargetHost
            if (!targetHost.isNullOrBlank()) {
                engineScope.launch {
                    delay(150L)
                    connectManual(targetHost, config.preferredPort, forcePairing = false)
                }
            }
        }
    }

    fun requestSwapRoles(): Boolean {
        val conn = _state.value as? LinkState.Connected ?: return false
        val ch = activeChannel.get() ?: return false
        if (!roleSwapping.compareAndSet(false, true)) return false

        engineScope.launch(Dispatchers.IO) {
            try {
                onBeforeRoleSwap?.invoke()
                val ackDeferred = CompletableDeferred<Int>()
                swapAckSignal.set(ackDeferred)
                val req = SwapRolesMessage(SwapRolesMessage.OP_REQUEST, config.preferredPort)
                ch.send(ProtocolTypes.SWAP_ROLES, req.encode(), critical = true)
                val peerListenPort = withTimeoutOrNull(350L) { ackDeferred.await() } ?: config.preferredPort
                swapAckSignal.compareAndSet(ackDeferred, null)
                performLocalRoleFlip(conn.peer, peerListenPort)
            } finally {
                roleSwapping.set(false)
            }
        }
        return true
    }

    private suspend fun performLocalRoleFlip(peer: ConnectedPeerInfo, peerListenPort: Int) {
        manualDisconnectFlag.set(true)
        _roleConflict.value = null
        _lastFailureReason.value = null
        val targetPort = peerListenPort.takeIf { it in 1..65535 } ?: config.preferredPort
        val targetHost = peer.hostAddress.takeIf { it.isNotBlank() }
            ?: keyStore.list().firstOrNull()?.lastHost
        if (!targetHost.isNullOrBlank()) {
            lastTargetHost = targetHost
            lastTargetPort = targetPort
            keyStore.updateEndpoint(peer.deviceId, targetHost, targetPort)
            _pairedPeers.value = keyStore.list()
        }
        val wasHost = isHostMode()
        if (wasHost) {
            transport.stopHost()
        }
        activeChannel.getAndSet(null)?.closeImmediately("Role swap")

        if (wasHost) {
            onRoleChanged?.invoke(false)
            if (!targetHost.isNullOrBlank()) {
                _state.value = LinkState.Connecting("$targetHost:$targetPort")
            }
            delay(150L)
            startController()
        } else {
            onRoleChanged?.invoke(true)
            startHostStandby()
        }
    }

    fun disconnect() {
        manualDisconnectFlag.set(true)
        _roleConflict.value = null
        stopSubnetScan()
        controllerJob?.cancel()
        controllerJob = null
        discoveryHintJob?.cancel()
        discoveryHintJob = null
        sasDecision.getAndSet(null)?.complete(false)
        activeChannel.getAndSet(null)?.sendByeAndClose(ByeMessage.REASON_USER_DISCONNECT)
        transport.stopDiscovery()

        if (mode == Mode.HOST) {
            publishListeningState()
        } else {
            mode = Mode.IDLE
            _state.value = LinkState.Idle
        }
    }

    fun forget(peerId: String) {
        val connectedPeer = (_state.value as? LinkState.Connected)?.peer
        keyStore.forget(peerId)
        _pairedPeers.value = keyStore.list()
        if (connectedPeer?.deviceId == peerId) {
            disconnect()
        }
    }

    fun send(type: Byte, payload: ByteArray, critical: Boolean = false): Boolean {
        val channel = activeChannel.get() ?: return false
        return channel.send(type, payload, critical)
    }

    fun deriveStreamMediaCiphers(streamId: Int): com.example.twinsync.crypto.StreamMediaCiphers? {
        val channel = activeChannel.get() ?: return null
        return channel.deriveStreamMediaCiphers(streamId, isHost = isHostMode())
    }

    fun deriveStreamAudioCiphers(streamId: Int): com.example.twinsync.crypto.StreamMediaCiphers? {
        val channel = activeChannel.get() ?: return null
        return channel.deriveStreamAudioCiphers(streamId, isHost = isHostMode())
    }

    fun sendPing(): Int? = activeChannel.get()?.sendPing()

    fun sendDeviceStateUpdate(update: DeviceStateUpdateMessage): Boolean {
        return send(ProtocolTypes.DEVICE_STATE_UPDATE, update.encode(), critical = true)
    }

    fun onWifiNetworkChanged(available: Boolean) {
        if (mode == Mode.HOST && activeChannel.get() == null) {
            publishListeningState()
        }
        if (available) {
            wakeReconnector()
        }
    }

    fun onAppForeground() {
        wakeReconnector()
    }

    fun boundHostPort(): Int = hostEndpoint?.port ?: 0

    fun stop() {
        stopInternal(resetToIdle = true)
        engineScope.cancel()
    }

    private fun stopInternal(resetToIdle: Boolean) {
        manualDisconnectFlag.set(true)
        _roleConflict.value = null
        _lastFailureReason.value = null
        subnetScanJob?.cancel()
        subnetScanJob = null
        pendingQrTokenRef.getAndSet(null)?.fill(0)
        _currentQrUri.value = null
        sasDecision.getAndSet(null)?.complete(false)
        controllerJob?.cancel()
        controllerJob = null
        discoveryHintJob?.cancel()
        discoveryHintJob = null
        tickerJob?.cancel()
        tickerJob = null
        acceptJob?.cancel()
        acceptJob = null
        activeChannel.getAndSet(null)?.closeImmediately("Engine stop")
        transport.stopDiscovery()
        transport.stopHost()
        hostEndpoint = null
        pairingGuard.reset()
        if (resetToIdle) {
            mode = Mode.IDLE
            _state.value = LinkState.Idle
        }
    }

    private fun startHostTicker() {
        tickerJob?.cancel()
        tickerJob = engineScope.launch(Dispatchers.Default) {
            while (isActive && mode == Mode.HOST) {
                delay(1_000L)
                if (activeChannel.get() == null && _state.value is LinkState.Listening) {
                    publishListeningState()
                }
            }
        }
    }

    private fun publishListeningState() {
        val ep = hostEndpoint ?: return
        val ip = transport.localAddress() ?: ep.localIp
        val qrIp = if (com.example.twinsync.BuildConfig.AUTOMATION) debugQrAdvertiseHost ?: ip else ip
        val tok = pairingGuard.activeQrTokenCopy()
        _currentQrUri.value = if (tok != null && qrIp != null) {
            try {
                QrPairingUri.buildUri(qrIp, ep.port, localDeviceProvider.snapshot().displayName, tok)
            } catch (_: Exception) {
                null
            } finally {
                tok.fill(0)
            }
        } else {
            tok?.fill(0)
            null
        }
        _state.value = LinkState.Listening(
            localIp = ip,
            port = ep.port,
            pairingModeSecondsLeft = pairingGuard.pairingModeSecondsLeft(),
            pairingLockedSecondsLeft = pairingGuard.lockoutSecondsLeft()
        )
    }

    private suspend fun handleHostIncomingSocket(socket: Socket) {
        var promotedToChannel = false
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = config.preAuthTimeoutMs
            val codec = FrameCodec()
            val inp = socket.getInputStream()
            val out = socket.getOutputStream()

            val firstFrame = codec.readPreAuth(inp)
            val remoteIp = socket.inetAddress?.hostAddress ?: "peer"
            val remotePort = socket.port

            when (firstFrame.type) {
                ProtocolTypes.PAIR_INIT -> {
                    if (activeChannel.get() != null && !pairingGuard.isPairingModeOpen()) {
                        return
                    }
                    val result = runHostPairing(socket, codec, firstFrame.payload, remoteIp, remotePort)
                    if (result != null) {
                        promotedToChannel = true
                        promoteToControlChannel(
                            socket = socket,
                            sessionKeys = result.sessionKeys,
                            peerDeviceId = result.peerDeviceId,
                            peerDisplayName = result.peerDisplayName,
                            remoteHost = remoteIp,
                            remotePort = config.preferredPort,
                            isHost = true
                        )
                    }
                }

                ProtocolTypes.AUTH_HELLO -> {
                    if (activeChannel.get() == null) {
                        _state.value = LinkState.Authenticating(remoteIp)
                    }
                    val result = runHostAuth(codec, inp, out, firstFrame.payload, remoteIp, remotePort)
                    if (result != null) {
                        promotedToChannel = true
                        promoteToControlChannel(
                            socket = socket,
                            sessionKeys = result.sessionKeys,
                            peerDeviceId = result.peerDeviceId,
                            peerDisplayName = result.peerDisplayName,
                            remoteHost = remoteIp,
                            remotePort = config.preferredPort,
                            isHost = true
                        )
                    } else if (mode == Mode.HOST && activeChannel.get() == null) {
                        publishListeningState()
                    }
                }

                else -> {
                    // Drop unexpected pre-auth frame immediately
                }
            }
        } catch (_: Exception) {
            if (mode == Mode.HOST && activeChannel.get() == null) {
                publishListeningState()
            }
        } finally {
            pairingGuard.releasePreAuth()
            if (!promotedToChannel) {
                closeQuietly(socket)
                if (mode == Mode.HOST && activeChannel.get() == null) {
                    publishListeningState()
                }
            }
        }
    }

    private data class HandshakeSuccess(
        val sessionKeys: SessionKeys,
        val peerDeviceId: String,
        val peerDisplayName: String
    )

    private suspend fun runHostPairing(
        socket: Socket,
        codec: FrameCodec,
        pubB: ByteArray,
        remoteIp: String,
        remotePort: Int
    ): HandshakeSuccess? {
        val inp = socket.getInputStream()
        val out = socket.getOutputStream()

        if (!pairingGuard.tryBeginPairingAttempt()) {
            try {
                codec.writePreAuth(out, ProtocolTypes.PAIR_ABORT, byteArrayOf(ABORT_PAIRING_CLOSED))
            } catch (_: Exception) {
            }
            return null
        }

        var shared: ByteArray? = null
        var pairingKey: ByteArray? = null
        try {
            if (pubB.size != PairingProtocol.UNCOMPRESSED_PUB_LEN) {
                pairingGuard.finishPairingFailure()
                return null
            }
            // Validate pubB is a valid secp256r1 curve point before committing
            PairingProtocol.decodeUncompressedPublicKey(pubB)

            val hostKp = PairingProtocol.generateEphemeralKeyPair()
            val pubA = PairingProtocol.encodeUncompressedPublicKey(hostKp.public as ECPublicKey)
            val nonceA = PairingProtocol.generateNonce()
            val commit = PairingProtocol.computeCommit(pubA, nonceA)

            codec.writePreAuth(out, ProtocolTypes.PAIR_COMMIT, commit)

            val nonceFrame = codec.readPreAuth(inp)
            if (nonceFrame.type != ProtocolTypes.PAIR_NONCE || nonceFrame.payload.size != PairingProtocol.NONCE_LEN) {
                pairingGuard.finishPairingFailure()
                return null
            }
            val nonceB = nonceFrame.payload

            val revealPayload = ByteArray(pubA.size + nonceA.size)
            System.arraycopy(pubA, 0, revealPayload, 0, pubA.size)
            System.arraycopy(nonceA, 0, revealPayload, pubA.size, nonceA.size)
            codec.writePreAuth(out, ProtocolTypes.PAIR_REVEAL, revealPayload)

            shared = PairingProtocol.computeSharedSecret(hostKp, pubB)
            val sas = PairingProtocol.computeSas(pubA, pubB, nonceA, nonceB)

            val decision = CompletableDeferred<Boolean>()
            sasDecision.set(decision)
            _state.value = LinkState.Pairing(
                sasCode = sas,
                peerLabel = remoteIp,
                isHost = true,
                localConfirmed = false
            )

            // Wait for user SAS decision OR QR token proof / peer frame concurrently
            socket.soTimeout = config.sasConfirmTimeoutMs.toInt()
            var qrAckToSend: ByteArray? = null
            var qrRejected = false
            var preReceivedConfirm: com.example.twinsync.net.WireFrame? = null
            val peerFrameDeferred = engineScope.async(Dispatchers.IO) {
                try {
                    codec.readPreAuth(inp)
                } catch (_: Exception) {
                    null
                }
            }
            val peerMonitorJob = engineScope.launch(Dispatchers.IO) {
                val frame = peerFrameDeferred.await()
                if (frame == null) {
                    decision.complete(false)
                } else if (frame.type == ProtocolTypes.PAIR_QR_PROOF) {
                    val ack = pairingGuard.verifyQrProofAndCreateAck(
                        controllerProof = frame.payload,
                        pubA = pubA,
                        pubB = pubB,
                        nonceA = nonceA,
                        nonceB = nonceB
                    )
                    if (ack != null) {
                        qrAckToSend = ack
                        val cur = _state.value
                        if (cur is LinkState.Pairing) {
                            _state.value = cur.copy(localConfirmed = true)
                        }
                        decision.complete(true)
                    } else {
                        qrRejected = true
                        decision.complete(false)
                    }
                } else if (frame.type == ProtocolTypes.PAIR_ABORT) {
                    decision.complete(false)
                } else {
                    preReceivedConfirm = frame
                }
            }

            val userConfirmed = withTimeoutOrNull(config.sasConfirmTimeoutMs) {
                decision.await()
            } ?: false
            sasDecision.compareAndSet(decision, null)
            peerMonitorJob.cancel()

            if (!userConfirmed) {
                val abortCode = if (qrRejected) ABORT_QR_INVALID else ABORT_USER_DECLINED
                try {
                    codec.writePreAuth(out, ProtocolTypes.PAIR_ABORT, byteArrayOf(abortCode))
                } catch (_: Exception) {
                }
                peerFrameDeferred.cancel()
                if (qrRejected) {
                    pairingGuard.finishQrAttemptRejected()
                    _currentQrUri.value = null
                } else {
                    pairingGuard.finishPairingFailure()
                }
                return null
            }

            qrAckToSend?.let { ack ->
                codec.writePreAuth(out, ProtocolTypes.PAIR_QR_ACK, ack)
            }

            val localId = keyStore.localDeviceId()
            val localName = localDeviceProvider.snapshot().displayName
            val hmacA = PairingProtocol.computeConfirmationHmac(
                sharedSecret = shared,
                isHostSide = true,
                pubA = pubA,
                pubB = pubB,
                nonceA = nonceA,
                nonceB = nonceB,
                signerDeviceId = localId
            )
            codec.writePreAuth(out, ProtocolTypes.PAIR_CONFIRM, encodePairConfirm(hmacA, localId, localName))

            val peerFrame = if (qrAckToSend != null) {
                withTimeoutOrNull(config.sasConfirmTimeoutMs) {
                    try {
                        codec.readPreAuth(inp)
                    } catch (_: Exception) {
                        null
                    }
                }
            } else {
                preReceivedConfirm ?: withTimeoutOrNull(config.sasConfirmTimeoutMs) {
                    peerFrameDeferred.await()
                }
            }
            if (peerFrame == null || peerFrame.type != ProtocolTypes.PAIR_CONFIRM) {
                pairingGuard.finishPairingFailure()
                return null
            }

            val (hmacB, peerId, peerName) = decodePairConfirm(peerFrame.payload)
            val verified = PairingProtocol.verifyConfirmationHmac(
                receivedHmac = hmacB,
                sharedSecret = shared,
                peerIsHostSide = false,
                pubA = pubA,
                pubB = pubB,
                nonceA = nonceA,
                nonceB = nonceB,
                peerDeviceId = peerId
            )
            if (!verified) {
                pairingGuard.finishPairingFailure()
                return null
            }

            pairingKey = PairingProtocol.derivePairingKey(shared, nonceA, nonceB)
            keyStore.save(
                PairedPeer(
                    deviceId = peerId,
                    displayName = peerName,
                    lastHost = remoteIp,
                    lastPort = config.preferredPort,
                    pairedAtEpochMs = System.currentTimeMillis()
                ),
                pairingKey
            )
            _pairedPeers.value = keyStore.list()
            pairingGuard.finishPairingSuccess()

            val sessionKeys = SessionKeys.derive(
                pairingKey = pairingKey,
                nonceHost = nonceA,
                nonceController = nonceB,
                isHost = true
            )
            return HandshakeSuccess(sessionKeys, peerId, peerName)
        } catch (_: Exception) {
            pairingGuard.finishPairingFailure()
            return null
        } finally {
            sasDecision.set(null)
            Hkdf.wipe(shared, pairingKey)
        }
    }

    private fun runHostAuth(
        codec: FrameCodec,
        inp: java.io.InputStream,
        out: java.io.OutputStream,
        authHelloPayload: ByteArray,
        remoteIp: String,
        remotePort: Int
    ): HandshakeSuccess? {
        var pairingKey: ByteArray? = null
        try {
            val (ctrlId, nonceB) = decodeAuthHello(authHelloPayload)
            val loaded = keyStore.load(ctrlId)
            if (loaded == null) {
                codec.writePreAuth(out, ProtocolTypes.AUTH_FAIL, byteArrayOf(AUTH_ERR_UNKNOWN_PEER))
                return null
            }
            val (peer, loadedKey) = loaded
            pairingKey = loadedKey

            val hostId = keyStore.localDeviceId()
            val nonceA = PairingProtocol.generateNonce()
            val proofA = AuthProtocol.computeHostProof(pairingKey, hostId, ctrlId, nonceA, nonceB)

            codec.writePreAuth(
                out,
                ProtocolTypes.AUTH_CHALLENGE,
                encodeAuthChallenge(hostId, nonceA, proofA)
            )

            val respFrame = codec.readPreAuth(inp)
            if (respFrame.type != ProtocolTypes.AUTH_RESPONSE || respFrame.payload.size != AuthProtocol.PROOF_LEN) {
                codec.writePreAuth(out, ProtocolTypes.AUTH_FAIL, byteArrayOf(AUTH_ERR_BAD_PROOF))
                return null
            }
            val ok = AuthProtocol.verifyControllerProof(
                receivedProof = respFrame.payload,
                pairingKey = pairingKey,
                hostDeviceId = hostId,
                ctrlDeviceId = ctrlId,
                nonceHost = nonceA,
                nonceCtrl = nonceB
            )
            if (!ok) {
                codec.writePreAuth(out, ProtocolTypes.AUTH_FAIL, byteArrayOf(AUTH_ERR_BAD_PROOF))
                return null
            }

            codec.writePreAuth(out, ProtocolTypes.AUTH_OK, byteArrayOf(1))
            keyStore.updateEndpoint(peer.deviceId, remoteIp, config.preferredPort)
            _pairedPeers.value = keyStore.list()

            val sessionKeys = SessionKeys.derive(
                pairingKey = pairingKey,
                nonceHost = nonceA,
                nonceController = nonceB,
                isHost = true
            )
            return HandshakeSuccess(sessionKeys, peer.deviceId, peer.displayName)
        } catch (_: Exception) {
            return null
        } finally {
            Hkdf.wipe(pairingKey)
        }
    }

    private data class ConnectOutcome(
        val connected: Boolean,
        val shouldRetry: Boolean,
        val reason: String
    )

    private suspend fun connectAndHandshakeAsController(
        host: String,
        port: Int,
        runPairing: Boolean,
        timeoutMs: Int = config.connectTimeoutMs
    ): ConnectOutcome {
        _state.value = LinkState.Connecting("$host:$port")
        val socket = try {
            transport.connect(host, port, timeoutMs)
        } catch (e: java.net.SocketTimeoutException) {
            return ConnectOutcome(
                false,
                shouldRetry = true,
                reason = "Timed out reaching $host:$port — check both phones are on the same Wi-Fi (or Hotspot) and router AP Isolation is off"
            )
        } catch (e: java.net.ConnectException) {
            return ConnectOutcome(
                false,
                shouldRetry = true,
                reason = "Connection refused at $host:$port — open TwinSync on Host in Pocket Host mode"
            )
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val readable = if (msg.contains("ECONNREFUSED", ignoreCase = true)) {
                "Connection refused at $host:$port — open TwinSync on Host in Pocket Host mode"
            } else {
                "Connect failed ($host:$port): ${e.message ?: "unreachable"}"
            }
            return ConnectOutcome(false, shouldRetry = true, reason = readable)
        }
        return connectWithExistingSocketAsController(host, port, socket, runPairing)
    }

    private suspend fun connectWithExistingSocketAsController(
        host: String,
        port: Int,
        socket: Socket,
        runPairing: Boolean
    ): ConnectOutcome {
        var promoted = false
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = config.preAuthTimeoutMs
            val codec = FrameCodec()

            val result = if (runPairing) {
                runControllerPairing(socket, codec, host, port)
            } else {
                _state.value = LinkState.Authenticating("$host:$port")
                runControllerAuth(socket, codec, host, port)
            }

            if (result.handshake == null) {
                return ConnectOutcome(false, shouldRetry = result.shouldRetry, reason = result.reason)
            }

            promoted = true
            transport.stopDiscovery()
            stopSubnetScan()
            _lastFailureReason.value = null
            promoteToControlChannel(
                socket = socket,
                sessionKeys = result.handshake.sessionKeys,
                peerDeviceId = result.handshake.peerDeviceId,
                peerDisplayName = result.handshake.peerDisplayName,
                remoteHost = host,
                remotePort = port,
                isHost = false
            )
            return ConnectOutcome(true, shouldRetry = false, reason = "Connected")
        } catch (e: Exception) {
            return ConnectOutcome(false, shouldRetry = true, reason = e.message ?: "Handshake failed")
        } finally {
            if (!promoted) {
                closeQuietly(socket)
            }
        }
    }

    private data class HandshakeAttempt(
        val handshake: HandshakeSuccess?,
        val shouldRetry: Boolean,
        val reason: String
    )

    private suspend fun runControllerPairing(
        socket: Socket,
        codec: FrameCodec,
        host: String,
        port: Int
    ): HandshakeAttempt {
        val inp = socket.getInputStream()
        val out = socket.getOutputStream()
        var shared: ByteArray? = null
        var pairingKey: ByteArray? = null

        try {
            val ctrlKp = PairingProtocol.generateEphemeralKeyPair()
            val pubB = PairingProtocol.encodeUncompressedPublicKey(ctrlKp.public as ECPublicKey)
            val nonceB = PairingProtocol.generateNonce()

            codec.writePreAuth(out, ProtocolTypes.PAIR_INIT, pubB)

            val commitFrame = codec.readPreAuth(inp)
            if (commitFrame.type == ProtocolTypes.PAIR_ABORT) {
                val code = commitFrame.payload.firstOrNull() ?: 0
                val msg = if (code == ABORT_PAIRING_CLOSED) {
                    "Host is not in Pairing Mode — tap QR button on Host"
                } else {
                    "Pairing declined by host"
                }
                return HandshakeAttempt(null, shouldRetry = false, reason = msg)
            }
            if (commitFrame.type != ProtocolTypes.PAIR_COMMIT || commitFrame.payload.size != PairingProtocol.COMMIT_LEN) {
                return HandshakeAttempt(null, shouldRetry = false, reason = "Invalid pairing commit")
            }
            val commit = commitFrame.payload

            codec.writePreAuth(out, ProtocolTypes.PAIR_NONCE, nonceB)

            val revealFrame = codec.readPreAuth(inp)
            if (revealFrame.type != ProtocolTypes.PAIR_REVEAL ||
                revealFrame.payload.size != PairingProtocol.UNCOMPRESSED_PUB_LEN + PairingProtocol.NONCE_LEN
            ) {
                return HandshakeAttempt(null, shouldRetry = false, reason = "Invalid pairing reveal")
            }
            val pubA = revealFrame.payload.copyOfRange(0, PairingProtocol.UNCOMPRESSED_PUB_LEN)
            val nonceA = revealFrame.payload.copyOfRange(
                PairingProtocol.UNCOMPRESSED_PUB_LEN,
                PairingProtocol.UNCOMPRESSED_PUB_LEN + PairingProtocol.NONCE_LEN
            )

            if (!PairingProtocol.verifyCommit(commit, pubA, nonceA)) {
                return HandshakeAttempt(null, shouldRetry = false, reason = "Pairing commit verification failed")
            }

            shared = PairingProtocol.computeSharedSecret(ctrlKp, pubA)
            val sas = PairingProtocol.computeSas(pubA, pubB, nonceA, nonceB)

            val qrTok = pendingQrTokenRef.getAndSet(null)
            var qrAutoConfirmed = false
            if (qrTok != null) {
                try {
                    val ctrlProof = PairingProtocol.computeQrProof(
                        qrToken = qrTok,
                        isControllerSigner = true,
                        pubA = pubA,
                        pubB = pubB,
                        nonceA = nonceA,
                        nonceB = nonceB
                    )
                    codec.writePreAuth(out, ProtocolTypes.PAIR_QR_PROOF, ctrlProof)
                    val ackFrame = codec.readPreAuth(inp)
                    if (ackFrame.type != ProtocolTypes.PAIR_QR_ACK) {
                        val reason = if (ackFrame.type == ProtocolTypes.PAIR_ABORT) {
                            "QR token expired or rejected by Host"
                        } else {
                            "Unexpected response during QR verification"
                        }
                        return HandshakeAttempt(null, shouldRetry = false, reason = reason)
                    }
                    val ackValid = PairingProtocol.verifyQrProof(
                        receivedProof = ackFrame.payload,
                        qrToken = qrTok,
                        peerIsControllerSigner = false,
                        pubA = pubA,
                        pubB = pubB,
                        nonceA = nonceA,
                        nonceB = nonceB
                    )
                    if (!ackValid) {
                        codec.writePreAuth(out, ProtocolTypes.PAIR_ABORT, byteArrayOf(ABORT_QR_INVALID))
                        return HandshakeAttempt(null, shouldRetry = false, reason = "QR verification HMAC mismatch")
                    }
                    qrAutoConfirmed = true
                } finally {
                    qrTok.fill(0)
                }
            }

            socket.soTimeout = config.sasConfirmTimeoutMs.toInt()
            val peerFrameDeferred = engineScope.async(Dispatchers.IO) {
                try {
                    codec.readPreAuth(inp)
                } catch (_: Exception) {
                    null
                }
            }

            val userConfirmed = if (qrAutoConfirmed) {
                true
            } else {
                val decision = CompletableDeferred<Boolean>()
                sasDecision.set(decision)
                _state.value = LinkState.Pairing(
                    sasCode = sas,
                    peerLabel = "$host:$port",
                    isHost = false,
                    localConfirmed = false
                )

                val decided = withTimeoutOrNull(config.sasConfirmTimeoutMs) {
                    decision.await()
                } ?: false
                sasDecision.compareAndSet(decision, null)
                decided
            }

            if (!userConfirmed) {
                try {
                    codec.writePreAuth(out, ProtocolTypes.PAIR_ABORT, byteArrayOf(ABORT_USER_DECLINED))
                } catch (_: Exception) {
                }
                peerFrameDeferred.cancel()
                return HandshakeAttempt(null, shouldRetry = false, reason = "SAS code did not match")
            }

            val localId = keyStore.localDeviceId()
            val localName = localDeviceProvider.snapshot().displayName
            val hmacB = PairingProtocol.computeConfirmationHmac(
                sharedSecret = shared,
                isHostSide = false,
                pubA = pubA,
                pubB = pubB,
                nonceA = nonceA,
                nonceB = nonceB,
                signerDeviceId = localId
            )
            codec.writePreAuth(out, ProtocolTypes.PAIR_CONFIRM, encodePairConfirm(hmacB, localId, localName))

            val peerFrame = withTimeoutOrNull(config.sasConfirmTimeoutMs) {
                peerFrameDeferred.await()
            }
            if (peerFrame == null || peerFrame.type != ProtocolTypes.PAIR_CONFIRM) {
                return HandshakeAttempt(null, shouldRetry = false, reason = "Host declined or aborted pairing")
            }

            val (hmacA, peerId, peerName) = decodePairConfirm(peerFrame.payload)
            val verified = PairingProtocol.verifyConfirmationHmac(
                receivedHmac = hmacA,
                sharedSecret = shared,
                peerIsHostSide = true,
                pubA = pubA,
                pubB = pubB,
                nonceA = nonceA,
                nonceB = nonceB,
                peerDeviceId = peerId
            )
            if (!verified) {
                return HandshakeAttempt(null, shouldRetry = false, reason = "Key confirmation HMAC failed")
            }

            pairingKey = PairingProtocol.derivePairingKey(shared, nonceA, nonceB)
            keyStore.save(
                PairedPeer(
                    deviceId = peerId,
                    displayName = peerName,
                    lastHost = host,
                    lastPort = port,
                    pairedAtEpochMs = System.currentTimeMillis()
                ),
                pairingKey
            )
            _pairedPeers.value = keyStore.list()

            val sessionKeys = SessionKeys.derive(
                pairingKey = pairingKey,
                nonceHost = nonceA,
                nonceController = nonceB,
                isHost = false
            )
            return HandshakeAttempt(HandshakeSuccess(sessionKeys, peerId, peerName), false, "Paired")
        } catch (e: Exception) {
            return HandshakeAttempt(null, shouldRetry = false, reason = e.message ?: "Pairing error")
        } finally {
            sasDecision.set(null)
            Hkdf.wipe(shared, pairingKey)
        }
    }

    private fun runControllerAuth(
        socket: Socket,
        codec: FrameCodec,
        host: String,
        port: Int
    ): HandshakeAttempt {
        val inp = socket.getInputStream()
        val out = socket.getOutputStream()
        var pairingKey: ByteArray? = null

        try {
            val ctrlId = keyStore.localDeviceId()
            val nonceB = PairingProtocol.generateNonce()
            codec.writePreAuth(out, ProtocolTypes.AUTH_HELLO, encodeAuthHello(ctrlId, nonceB))

            val resp = codec.readPreAuth(inp)
            if (resp.type == ProtocolTypes.AUTH_FAIL) {
                val code = resp.payload.firstOrNull() ?: 0
                val msg = if (code == AUTH_ERR_UNKNOWN_PEER) {
                    "Host does not recognize this device"
                } else {
                    "Authentication rejected by host"
                }
                return HandshakeAttempt(null, shouldRetry = false, reason = msg)
            }
            if (resp.type != ProtocolTypes.AUTH_CHALLENGE) {
                return HandshakeAttempt(null, shouldRetry = true, reason = "Unexpected auth frame")
            }

            val (hostId, nonceA, proofA) = decodeAuthChallenge(resp.payload)
            val loaded = keyStore.load(hostId)
            if (loaded == null) {
                codec.writePreAuth(out, ProtocolTypes.AUTH_FAIL, byteArrayOf(AUTH_ERR_UNKNOWN_PEER))
                return HandshakeAttempt(null, shouldRetry = false, reason = "Unknown host device")
            }
            val (peer, loadedKey) = loaded
            pairingKey = loadedKey

            val hostOk = AuthProtocol.verifyHostProof(
                receivedProof = proofA,
                pairingKey = pairingKey,
                hostDeviceId = hostId,
                ctrlDeviceId = ctrlId,
                nonceHost = nonceA,
                nonceCtrl = nonceB
            )
            if (!hostOk) {
                codec.writePreAuth(out, ProtocolTypes.AUTH_FAIL, byteArrayOf(AUTH_ERR_BAD_PROOF))
                return HandshakeAttempt(null, shouldRetry = false, reason = "Host authentication proof failed")
            }

            val proofB = AuthProtocol.computeControllerProof(pairingKey, hostId, ctrlId, nonceA, nonceB)
            codec.writePreAuth(out, ProtocolTypes.AUTH_RESPONSE, proofB)

            val okFrame = codec.readPreAuth(inp)
            if (okFrame.type != ProtocolTypes.AUTH_OK) {
                return HandshakeAttempt(null, shouldRetry = false, reason = "Host rejected authentication")
            }

            keyStore.updateEndpoint(peer.deviceId, host, port)
            _pairedPeers.value = keyStore.list()

            val sessionKeys = SessionKeys.derive(
                pairingKey = pairingKey,
                nonceHost = nonceA,
                nonceController = nonceB,
                isHost = false
            )
            return HandshakeAttempt(HandshakeSuccess(sessionKeys, peer.deviceId, peer.displayName), false, "Authenticated")
        } catch (e: Exception) {
            return HandshakeAttempt(null, shouldRetry = true, reason = e.message ?: "Auth error")
        } finally {
            Hkdf.wipe(pairingKey)
        }
    }

    private fun promoteToControlChannel(
        socket: Socket,
        sessionKeys: SessionKeys,
        peerDeviceId: String,
        peerDisplayName: String,
        remoteHost: String,
        remotePort: Int,
        isHost: Boolean
    ) {
        val initialPeer = ConnectedPeerInfo(
            deviceId = peerDeviceId,
            displayName = peerDisplayName,
            model = peerDisplayName,
            appVersion = "",
            role = if (isHost) HelloMessage.ROLE_CONTROLLER else HelloMessage.ROLE_HOST,
            capabilities = 0,
            screenWidthPx = 0,
            screenHeightPx = 0,
            densityDpi = 0,
            rotation = 0,
            batteryPercent = -1,
            screenOn = true,
            hostAddress = remoteHost,
            port = remotePort,
            transportLabel = transport.label
        )

        lateinit var channel: ControlChannel
        channel = ControlChannel(
            socket = socket,
            sessionKeys = sessionKeys,
            scope = engineScope,
            config = config.channelConfig,
            onMessage = { msg -> handleIncomingControlMessage(msg) },
            onRttUpdated = { rtt ->
                val cur = _state.value
                if (cur is LinkState.Connected) {
                    _state.value = cur.copy(rttMs = rtt)
                }
            },
            onClosed = { reason, cleanBye ->
                handleChannelClosed(channel, reason, cleanBye)
            }
        )

        activeChannel.getAndSet(channel)?.closeImmediately("Replaced by new session")
        _roleConflict.value = null
        _lastFailureReason.value = null
        _state.value = LinkState.Connected(initialPeer, rttMs = 0)
        channel.start()

        val snap = localDeviceProvider.snapshot()
        val hello = HelloMessage(
            deviceId = keyStore.localDeviceId(),
            displayName = snap.displayName,
            model = snap.model,
            appVersion = snap.appVersion,
            role = if (isHost) HelloMessage.ROLE_HOST else HelloMessage.ROLE_CONTROLLER,
            capabilities = snap.capabilities,
            screenWidthPx = snap.screenWidthPx,
            screenHeightPx = snap.screenHeightPx,
            densityDpi = snap.densityDpi,
            rotation = snap.rotation,
            batteryPercent = snap.batteryPercent
        )
        channel.send(ProtocolTypes.HELLO, hello.encode(), critical = true)
    }

    private suspend fun handleIncomingControlMessage(msg: IncomingMessage) {
        when (msg.type) {
            ProtocolTypes.HELLO -> {
                try {
                    val hello = HelloMessage.decode(msg.payload)
                    val cur = _state.value
                    if (cur is LinkState.Connected) {
                        val peerName = hello.displayName.ifBlank { cur.peer.displayName }
                        _state.value = cur.copy(
                            peer = cur.peer.copy(
                                displayName = peerName,
                                model = hello.model,
                                appVersion = hello.appVersion,
                                role = hello.role,
                                capabilities = hello.capabilities,
                                screenWidthPx = hello.screenWidthPx,
                                screenHeightPx = hello.screenHeightPx,
                                densityDpi = hello.densityDpi,
                                rotation = hello.rotation,
                                batteryPercent = hello.batteryPercent
                            )
                        )
                        val hasConflict = (mode == Mode.HOST && hello.role == HelloMessage.ROLE_HOST) ||
                            (mode == Mode.CONTROLLER && hello.role == HelloMessage.ROLE_CONTROLLER)
                        _roleConflict.value = if (hasConflict) {
                            com.example.twinsync.diag.EventLog.log(
                                "Link",
                                "Role conflict detected with $peerName (both role=${hello.role})"
                            )
                            RoleConflictInfo(peerName, hello.role)
                        } else {
                            null
                        }
                    }
                } catch (_: Exception) {
                }
            }

            ProtocolTypes.SWAP_ROLES -> {
                try {
                    val swap = SwapRolesMessage.decode(msg.payload)
                    if (swap.op == SwapRolesMessage.OP_ACK) {
                        swapAckSignal.getAndSet(null)?.complete(swap.hostListenPort)
                    } else if (swap.op == SwapRolesMessage.OP_REQUEST) {
                        val cur = _state.value as? LinkState.Connected ?: return
                        if (!roleSwapping.compareAndSet(false, true)) return
                        engineScope.launch(Dispatchers.IO) {
                            try {
                                onBeforeRoleSwap?.invoke()
                                if (isHostMode()) {
                                    acceptJob?.cancel()
                                    acceptJob = null
                                    transport.stopHost()
                                }
                                activeChannel.get()?.send(
                                    ProtocolTypes.SWAP_ROLES,
                                    SwapRolesMessage(SwapRolesMessage.OP_ACK, config.preferredPort).encode(),
                                    critical = true
                                )
                                delay(70L)
                                performLocalRoleFlip(cur.peer, swap.hostListenPort)
                            } finally {
                                roleSwapping.set(false)
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            ProtocolTypes.DEVICE_STATE_UPDATE -> {
                try {
                    val upd = DeviceStateUpdateMessage.decode(msg.payload)
                    val cur = _state.value
                    if (cur is LinkState.Connected) {
                        _state.value = cur.copy(
                            peer = cur.peer.copy(
                                batteryPercent = upd.batteryPercent,
                                rotation = upd.rotation,
                                screenOn = upd.screenOn,
                                screenWidthPx = upd.screenWidthPx,
                                screenHeightPx = upd.screenHeightPx
                            )
                        )
                    }
                } catch (_: Exception) {
                }
            }
        }
        _incoming.tryEmit(msg)
        dispatcher.dispatch(msg)
    }

    private fun handleChannelClosed(closedChannel: ControlChannel, reason: String, cleanBye: Boolean) {
        if (!activeChannel.compareAndSet(closedChannel, null)) {
            return
        }
        _roleConflict.value = null
        if (manualDisconnectFlag.get()) {
            if (mode == Mode.HOST) publishListeningState() else _state.value = LinkState.Idle
            return
        }
        if (!cleanBye) {
            _lastFailureReason.value = reason
        }

        when (mode) {
            Mode.HOST -> publishListeningState()
            Mode.CONTROLLER -> {
                if (!cleanBye && config.autoReconnect && keyStore.list().isNotEmpty()) {
                    launchControllerReconnectLoop()
                } else if (cleanBye) {
                    _state.value = LinkState.Discovering(
                        discoveredPeers = synchronized(discoveredMap) { discoveredMap.values.toList() },
                        lastFailureReason = _lastFailureReason.value
                    )
                } else {
                    _state.value = LinkState.Failed(reason)
                }
            }
            Mode.IDLE -> _state.value = LinkState.Idle
        }
    }

    private fun launchControllerReconnectLoop() {
        controllerJob?.cancel()
        controllerJob = engineScope.launch(Dispatchers.IO) {
            var attempt = 0
            var backoffMs = 0L // Schedule: immediate 0s first try, then 0.5, 1, 2, 4s (cap 8s)

            while (isActive && mode == Mode.CONTROLLER && !manualDisconnectFlag.get() && activeChannel.get() == null) {
                if (!transport.hasNetworkPath()) {
                    _state.value = LinkState.Reconnecting(
                        attempt = attempt,
                        nextRetrySeconds = 0,
                        waitingForWifi = true,
                        lastFailureReason = _lastFailureReason.value ?: "No Wi-Fi / hotspot path"
                    )
                    waitForWakeSignal(timeoutMs = 30_000L)
                    backoffMs = 0L
                    continue
                }

                val candidates = buildCandidateEndpoints()
                val outcome = raceConnectCandidates(candidates)
                if (outcome.connected) break

                _lastFailureReason.value = outcome.reason
                if (!outcome.shouldRetry) {
                    _state.value = LinkState.Failed(outcome.reason)
                    return@launch
                }

                attempt++
                val nextBaseMs = if (backoffMs <= 0L) config.initialBackoffMs else backoffMs
                val jitterFactor = 0.8 + Random.nextDouble(0.0, 0.4)
                val waitMs = (nextBaseMs * jitterFactor).toLong().coerceIn(250L, config.maxBackoffMs)
                if (!isActive || mode != Mode.CONTROLLER || manualDisconnectFlag.get()) break
                _state.value = LinkState.Reconnecting(
                    attempt = attempt,
                    nextRetrySeconds = ((waitMs + 999L) / 1000L).toInt(),
                    waitingForWifi = false,
                    lastFailureReason = outcome.reason
                )
                waitForWakeSignal(timeoutMs = waitMs)
                backoffMs = min(nextBaseMs * 2L, config.maxBackoffMs)
            }
        }
    }

    private suspend fun raceConnectCandidates(candidates: List<Pair<String, Int>>): ConnectOutcome {
        if (candidates.isEmpty()) {
            return ConnectOutcome(false, shouldRetry = true, reason = "No host endpoints available yet")
        }
        if (candidates.size == 1) {
            val (h, p) = candidates[0]
            return connectAndHandshakeAsController(h, p, runPairing = false)
        }

        _state.value = LinkState.Connecting("${candidates.first().first}:${candidates.first().second}")
        val timeoutMs = config.connectTimeoutMs.coerceAtMost(1_500)
        val winnerRef = AtomicReference<Triple<String, Int, Socket>?>(null)
        val winnerDeferred = CompletableDeferred<Triple<String, Int, Socket>?>()
        val remaining = AtomicInteger(candidates.size)

        val probes = candidates.mapIndexed { idx, (host, port) ->
            engineScope.async(Dispatchers.IO) {
                try {
                    if (idx > 0) delay(idx * 75L)
                    if (!isActive || winnerRef.get() != null) return@async
                    val sock = transport.connect(host, port, timeoutMs)
                    val entry = Triple(host, port, sock)
                    if (!winnerRef.compareAndSet(null, entry)) {
                        closeQuietly(sock)
                    } else {
                        winnerDeferred.complete(entry)
                    }
                } catch (_: Exception) {
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        winnerDeferred.complete(winnerRef.get())
                    }
                }
            }
        }

        val totalRaceWaitMs = timeoutMs.toLong() + (candidates.size - 1) * 75L + 150L
        val winner = withTimeoutOrNull(totalRaceWaitMs) {
            winnerDeferred.await()
        } ?: winnerRef.get()

        for (p in probes) {
            if (!p.isCompleted) p.cancel()
        }

        return if (winner != null) {
            val (host, port, sock) = winner
            connectWithExistingSocketAsController(host, port, sock, runPairing = false)
        } else {
            ConnectOutcome(
                false,
                shouldRetry = true,
                reason = "Host unreachable across ${candidates.size} address(es) (${timeoutMs}ms)"
            )
        }
    }

    private fun buildCandidateEndpoints(): List<Pair<String, Int>> {
        val list = LinkedHashSet<Pair<String, Int>>()
        // 1. Last explicit/working target (wins first without multi-path contention)
        val lh = lastTargetHost
        if (!lh.isNullOrBlank() && lastTargetPort in 1..65535) {
            list.add(lh to lastTargetPort)
        }
        // 2. Last-known IP:port per paired peer
        for (paired in keyStore.list()) {
            val host = paired.lastHost
            if (!host.isNullOrBlank() && paired.lastPort in 1..65535) {
                list.add(host to paired.lastPort)
            }
        }
        // 3. NSD / subnet discovered peers
        synchronized(discoveredMap) {
            for (peer in discoveredMap.values) {
                list.add(peer.host to peer.port)
            }
        }
        // 4. Wi-Fi default gateway IP on default link port (phone hotspot fallback)
        transport.defaultGatewayHost()?.takeIf { it.isNotBlank() }?.let { gw ->
            list.add(gw to config.preferredPort)
        }
        // 5. Standard Android hotspot gateway fallback
        list.add("192.168.43.1" to config.preferredPort)
        return list.toList()
    }

    private suspend fun waitForWakeSignal(timeoutMs: Long) {
        val gate = CompletableDeferred<Unit>()
        reconnectWakeSignal.set(gate)
        try {
            withTimeoutOrNull(timeoutMs) { gate.await() }
        } finally {
            reconnectWakeSignal.compareAndSet(gate, null)
        }
    }

    private fun wakeReconnector() {
        reconnectWakeSignal.getAndSet(null)?.complete(Unit)
    }

    private fun encodePairConfirm(hmac: ByteArray, deviceId: String, displayName: String): ByteArray {
        val baos = ByteArrayOutputStream(160)
        val out = DataOutputStream(baos)
        BinaryCodec.writeFixedBytes(out, hmac, PairingProtocol.CONFIRM_HMAC_LEN)
        BinaryCodec.writeBoundedUtf8(out, deviceId, 64)
        BinaryCodec.writeBoundedUtf8(out, displayName, 64)
        return baos.toByteArray()
    }

    private fun decodePairConfirm(payload: ByteArray): Triple<ByteArray, String, String> {
        val inp = DataInputStream(ByteArrayInputStream(payload))
        val hmac = BinaryCodec.readFixedBytes(inp, PairingProtocol.CONFIRM_HMAC_LEN)
        val id = BinaryCodec.readBoundedUtf8(inp, 64)
        val name = BinaryCodec.readBoundedUtf8(inp, 64)
        return Triple(hmac, id, name)
    }

    private fun encodeAuthHello(ctrlId: String, nonceB: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(96)
        val out = DataOutputStream(baos)
        BinaryCodec.writeBoundedUtf8(out, ctrlId, 64)
        BinaryCodec.writeFixedBytes(out, nonceB, AuthProtocol.NONCE_LEN)
        return baos.toByteArray()
    }

    private fun decodeAuthHello(payload: ByteArray): Pair<String, ByteArray> {
        val inp = DataInputStream(ByteArrayInputStream(payload))
        val id = BinaryCodec.readBoundedUtf8(inp, 64)
        val nonce = BinaryCodec.readFixedBytes(inp, AuthProtocol.NONCE_LEN)
        return id to nonce
    }

    private fun encodeAuthChallenge(hostId: String, nonceA: ByteArray, proofA: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(128)
        val out = DataOutputStream(baos)
        BinaryCodec.writeBoundedUtf8(out, hostId, 64)
        BinaryCodec.writeFixedBytes(out, nonceA, AuthProtocol.NONCE_LEN)
        BinaryCodec.writeFixedBytes(out, proofA, AuthProtocol.PROOF_LEN)
        return baos.toByteArray()
    }

    private fun decodeAuthChallenge(payload: ByteArray): Triple<String, ByteArray, ByteArray> {
        val inp = DataInputStream(ByteArrayInputStream(payload))
        val id = BinaryCodec.readBoundedUtf8(inp, 64)
        val nonce = BinaryCodec.readFixedBytes(inp, AuthProtocol.NONCE_LEN)
        val proof = BinaryCodec.readFixedBytes(inp, AuthProtocol.PROOF_LEN)
        return Triple(id, nonce, proof)
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val ABORT_PAIRING_CLOSED: Byte = 1
        private const val ABORT_USER_DECLINED: Byte = 2
        private const val ABORT_QR_INVALID: Byte = 3
        private const val AUTH_ERR_UNKNOWN_PEER: Byte = 1
        private const val AUTH_ERR_BAD_PROOF: Byte = 2
    }
}
