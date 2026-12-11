package com.example.twinsync.stream

import com.example.twinsync.crypto.StreamMediaCiphers
import com.example.twinsync.net.LocalAddressGuard
import com.example.twinsync.net.NetworkBinder
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction over UDP datagram sockets so JVM unit tests can plug in a lossy/jittery shim
 * without requiring OS sockets or external libraries.
 */
interface DatagramTransport : Closeable {
    val localPort: Int
    fun send(data: ByteArray, offset: Int, length: Int, target: InetSocketAddress)
    /**
     * Blocks up to [soTimeoutMs] waiting for a datagram into [buffer].
     * Returns pair(length, sourceAddress) or null on timeout.
     */
    fun receive(buffer: ByteArray): ReceivedDatagram?
}

data class ReceivedDatagram(
    val length: Int,
    val source: InetSocketAddress
)

class RealDatagramTransport(
    networkBinder: NetworkBinder? = null,
    targetPeerHost: String? = null,
    socketBufferBytes: Int = DEFAULT_SOCKET_BUFFER_BYTES,
    soTimeoutMs: Int = DEFAULT_SO_TIMEOUT_MS,
    localBindPort: Int = 0
) : DatagramTransport {

    private val socket: DatagramSocket = (if (localBindPort > 0) DatagramSocket(localBindPort) else DatagramSocket(0)).apply {
        try {
            sendBufferSize = socketBufferBytes
            receiveBufferSize = socketBufferBytes
        } catch (_: Exception) {
        }
        try {
            trafficClass = IPTOS_LOWDELAY
        } catch (_: Exception) {
        }
        soTimeout = soTimeoutMs
    }

    init {
        if (targetPeerHost != null) {
            LocalAddressGuard.requireLocalNumericAddress(targetPeerHost)
        }
        networkBinder?.bindDatagramSocket(socket, targetPeerHost)
    }

    override val localPort: Int
        get() = socket.localPort

    override fun send(data: ByteArray, offset: Int, length: Int, target: InetSocketAddress) {
        val hostAddr = target.address?.hostAddress
            ?: throw SecurityException("Unresolved UDP target")
        LocalAddressGuard.requireLocalNumericAddress(hostAddr)
        val packet = DatagramPacket(data, offset, length, target.address, target.port)
        socket.send(packet)
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram? {
        val packet = DatagramPacket(buffer, 0, buffer.size)
        return try {
            socket.receive(packet)
            val srcAddr = packet.socketAddress as? InetSocketAddress
                ?: InetSocketAddress(packet.address, packet.port)
            ReceivedDatagram(packet.length, srcAddr)
        } catch (_: SocketTimeoutException) {
            null
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_SOCKET_BUFFER_BYTES = 524_288 // 512 KB
        const val DEFAULT_SO_TIMEOUT_MS = 200
        private const val IPTOS_LOWDELAY = 0x10
    }
}

/**
 * Encrypted, paced UDP video channel supporting both Host (sender) and Controller (receiver) roles.
 *
 * Security & lifecycle invariants:
 * - Fresh per-stream AES-256-GCM directional keys ([StreamMediaCiphers]) with 256-entry replay window.
 * - Host learns controller endpoint ONLY from an authenticated HELLO datagram from a local numeric IP.
 * - All AEAD/header failures are silently dropped (no replies, no amplification, no content logged)
 *   and tracked in a bounded counter ([aeadDropCount]).
 * - Host pauses frame transmission after 3 s without valid HELLO/KEEPALIVE, resumes on next valid
 *   datagram, and terminates the session after 15 s silence.
 * - Controller sends HELLO every 100 ms until first VIDEO_FRAGMENT arrives (max 5 s -> timeout),
 *   then sends KEEPALIVE every 1 s.
 */
class UdpMediaChannel(
    val streamId: Int,
    private val isHost: Boolean,
    private val ciphers: StreamMediaCiphers,
    private val transport: DatagramTransport,
    initialBitrateKbps: Int = StreamPreset.ECO.bitrateKbps,
    private val peerHostIp: String? = null,
    private val peerUdpPort: Int = 0,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onFrameCompleted: ((ReassembledFrame) -> Unit)? = null,
    private val onKeyframeNeeded: (() -> Unit)? = null,
    private val onHostPeerAuthenticated: ((InetSocketAddress) -> Unit)? = null,
    private val onHostResumedFromPause: (() -> Unit)? = null,
    private val onPeerTimeout: (() -> Unit)? = null,
    private val onHandshakeTimeout: (() -> Unit)? = null,
    private val onStatsTick: ((ReassemblerStatsSnapshot, Int) -> Unit)? = null,
    private val isControlLinkAlive: (() -> Boolean)? = null
) : Closeable {

    val localPort: Int get() = transport.localPort

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val sendingPaused = AtomicBoolean(false)
    private val receivedFirstVideo = AtomicBoolean(false)

    private val authenticatedPeer = AtomicReference<InetSocketAddress?>(null)
    private val frameSeqCounter = AtomicInteger(0)
    private val aeadDrops = AtomicLong(0L)
    private val txDatagrams = AtomicLong(0L)
    private val txNackDatagrams = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)
    private val rxValidDatagrams = AtomicLong(0L)

    @Volatile
    private var lastValidRxMs: Long = clockMs()
    @Volatile
    private var startedAtMs: Long = clockMs()

    private val bufferPool = DatagramBufferPool(capacity = 32)
    private val pacer = TokenBucketPacer(initialBitrateKbps)
    private val reassembler = FrameReassembler(
        maxInFlightFrames = 12,
        suppressCorruptInterFrames = false,
        clockMs = clockMs,
        nackHoldMs = 380L
    )
    private val keyframeLimiter = KeyframeRequestLimiter(
        minIntervalMs = 1_500L,
        maxIntervalMs = 3_000L,
        clockMs = clockMs
    )
    private var nackRing: NackRingBuffer? = if (isHost) NackRingBuffer(NACK_RING_CAPACITY) else null

    var onAudioDatagramReceived: ((packet: ByteArray, length: Int) -> Unit)? = null

    private var rxThread: Thread? = null
    private var housekeepThread: Thread? = null

    fun aeadDropCount(): Long = aeadDrops.get()
    fun sentDatagramCount(): Long = txDatagrams.get()
    fun sentNackCount(): Long = txNackDatagrams.get()
    fun sentByteCount(): Long = txBytes.get()
    fun validRxCount(): Long = rxValidDatagrams.get()
    fun isSendingPaused(): Boolean = sendingPaused.get()
    fun authenticatedPeerEndpoint(): InetSocketAddress? = authenticatedPeer.get()

    fun updatePacingBitrateKbps(bitrateKbps: Int) {
        pacer.updateBitrateKbps(bitrateKbps)
    }

    fun start() {
        if (closed.get() || !running.compareAndSet(false, true)) return
        startedAtMs = clockMs()
        lastValidRxMs = startedAtMs

        if (!isHost) {
            val hostIp = requireNotNull(peerHostIp) { "Controller UDP channel requires peerHostIp" }
            require(peerUdpPort in 1..65535) { "Invalid peer UDP port: $peerUdpPort" }
            LocalAddressGuard.requireLocalNumericAddress(hostIp)
            val addr = InetAddress.getByName(hostIp)
            authenticatedPeer.set(InetSocketAddress(addr, peerUdpPort))
        }

        rxThread = Thread({ runReceiveLoop() }, if (isHost) "TwinSync-UdpHostRx" else "TwinSync-UdpCtrlRx").apply {
            isDaemon = true
            start()
        }

        housekeepThread = Thread(
            { runHousekeepLoop() },
            if (isHost) "TwinSync-UdpHostWatch" else "TwinSync-UdpCtrlKeep"
        ).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Fragments, encrypts (allocation-free via [DatagramBufferPool]), paces, and transmits one
     * encoded H.264 frame from Host -> Controller.
     * Returns number of datagrams sent (0 if paused or peer not yet authenticated).
     */
    fun sendEncodedFrame(
        frameData: ByteArray,
        offset: Int,
        length: Int,
        ptsMicros: Long,
        isKeyframe: Boolean,
        isConfigRepeat: Boolean = false
    ): Int {
        if (!isHost || !running.get() || closed.get()) return 0
        if (sendingPaused.get()) return 0
        val peer = authenticatedPeer.get() ?: return 0
        if (length <= 0 || length > FrameReassembler.MAX_FRAME_BYTES) return 0

        val chunkSize = StreamDatagram.MAX_PAYLOAD_BYTES
        val fragCount = (length + chunkSize - 1) / chunkSize
        if (fragCount <= 0 || fragCount > 65535) return 0

        val seq = frameSeqCounter.getAndIncrement()
        val ptsLow32 = ptsMicros.toInt()
        val baseFlags = (if (isKeyframe) StreamDatagram.FLAG_KEYFRAME else 0) or
            (if (isConfigRepeat) StreamDatagram.FLAG_CONFIG_REPEAT else 0)

        var sent = 0
        var pos = offset
        var remaining = length
        for (fragIdx in 0 until fragCount) {
            if (!running.get() || closed.get() || sendingPaused.get()) break
            val sliceLen = minOf(chunkSize, remaining)
            val flags = if (fragIdx == fragCount - 1) {
                baseFlags or StreamDatagram.FLAG_LAST_FRAG
            } else {
                baseFlags
            }
            val pktBuf = bufferPool.borrow()
            try {
                val pktLen = StreamDatagram.sealInto(
                    cipher = ciphers.sendCipher,
                    type = StreamDatagram.TYPE_VIDEO_FRAGMENT,
                    streamId = streamId,
                    frameSeq = seq,
                    fragIndex = fragIdx,
                    fragCount = fragCount,
                    flags = flags,
                    ptsMicrosLow32 = ptsLow32,
                    payload = frameData,
                    payloadOffset = pos,
                    payloadLen = sliceLen,
                    outPacket = pktBuf
                )
                pacer.acquire(pktLen)
                nackRing?.store(
                    frameSeq = seq,
                    fragIndex = fragIdx,
                    fragCount = fragCount,
                    flags = flags,
                    ptsMicrosLow32 = ptsLow32,
                    src = frameData,
                    srcOffset = pos,
                    len = sliceLen,
                    sentAtMs = clockMs()
                )
                transport.send(pktBuf, 0, pktLen, peer)
                txDatagrams.incrementAndGet()
                txBytes.addAndGet(pktLen.toLong())
                sent++
            } catch (_: Exception) {
                // Socket closed or transient UDP error; stop current frame
                break
            } finally {
                bufferPool.release(pktBuf)
            }
            pos += sliceLen
            remaining -= sliceLen
        }
        return sent
    }

    fun sendPriorityAudioDatagram(data: ByteArray, offset: Int, length: Int): Boolean {
        if (!running.get() || closed.get()) return false
        val peer = authenticatedPeer.get() ?: return false
        return try {
            transport.send(data, offset, length, peer)
            txDatagrams.incrementAndGet()
            txBytes.addAndGet(length.toLong())
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sendControlDatagram(type: Byte, target: InetSocketAddress): Boolean {
        if (!running.get() || closed.get()) return false
        val pktBuf = bufferPool.borrow()
        return try {
            val pktLen = StreamDatagram.sealInto(
                cipher = ciphers.sendCipher,
                type = type,
                streamId = streamId,
                frameSeq = 0,
                fragIndex = 0,
                fragCount = 1,
                flags = StreamDatagram.FLAG_LAST_FRAG,
                ptsMicrosLow32 = (clockMs() and 0xFFFFFFFFL).toInt(),
                payload = EMPTY_BYTES,
                payloadOffset = 0,
                payloadLen = 0,
                outPacket = pktBuf
            )
            transport.send(pktBuf, 0, pktLen, target)
            txDatagrams.incrementAndGet()
            txBytes.addAndGet(pktLen.toLong())
            true
        } catch (_: Exception) {
            false
        } finally {
            bufferPool.release(pktBuf)
        }
    }

    private fun runReceiveLoop() {
        val rxBuf = ByteArray(StreamDatagram.MAX_DATAGRAM_BYTES)
        val plainBuf = ByteArray(StreamDatagram.MAX_PAYLOAD_BYTES + 32)
        val header = StreamDatagram.ParsedHeader()

        while (running.get() && !closed.get()) {
            val received = try {
                transport.receive(rxBuf)
            } catch (_: IOException) {
                if (!running.get() || closed.get()) break
                continue
            } catch (_: Exception) {
                if (!running.get() || closed.get()) break
                continue
            } ?: continue

            if (received.length > 0 && rxBuf[0] == StreamDatagram.TYPE_AUDIO_PACKET) {
                onAudioDatagramReceived?.invoke(rxBuf, received.length)
                continue
            }

            val plainLen = try {
                StreamDatagram.openInto(
                    cipher = ciphers.recvCipher,
                    packet = rxBuf,
                    packetOffset = 0,
                    packetLen = received.length,
                    expectedStreamId = streamId,
                    outHeader = header,
                    outPlaintext = plainBuf,
                    outOffset = 0
                )
            } catch (_: GeneralSecurityException) {
                // Silent drop: no reply, no amplification, no content logged
                incrementBoundedDropCount()
                continue
            } catch (_: Exception) {
                incrementBoundedDropCount()
                continue
            }

            // Authenticated datagram
            rxValidDatagrams.incrementAndGet()
            lastValidRxMs = clockMs()

            if (isHost) {
                handleHostAuthenticatedDatagram(header, received.source, plainBuf, plainLen)
            } else {
                handleControllerAuthenticatedDatagram(header, plainBuf, plainLen)
            }
        }
    }

    private fun handleHostAuthenticatedDatagram(
        header: StreamDatagram.ParsedHeader,
        source: InetSocketAddress,
        plainBuf: ByteArray,
        plainLen: Int
    ) {
        when (header.type) {
            StreamDatagram.TYPE_HELLO -> {
                val effectiveTarget = if (!peerHostIp.isNullOrBlank() && peerUdpPort > 0) {
                    try {
                        LocalAddressGuard.requireLocalNumericAddress(peerHostIp)
                        InetSocketAddress(InetAddress.getByName(peerHostIp), peerUdpPort)
                    } catch (_: Exception) {
                        source
                    }
                } else {
                    val addr = source.address?.hostAddress ?: return
                    try {
                        LocalAddressGuard.requireLocalNumericAddress(addr)
                    } catch (_: SecurityException) {
                        incrementBoundedDropCount()
                        return
                    }
                    source
                }
                val previous = authenticatedPeer.getAndSet(effectiveTarget)
                val wasPaused = sendingPaused.getAndSet(false)
                if (previous == null) {
                    onHostPeerAuthenticated?.invoke(effectiveTarget)
                } else if (wasPaused) {
                    onHostResumedFromPause?.invoke()
                }
            }

            StreamDatagram.TYPE_KEEPALIVE -> {
                if (authenticatedPeer.get() != null) {
                    val wasPaused = sendingPaused.getAndSet(false)
                    if (wasPaused) {
                        onHostResumedFromPause?.invoke()
                    }
                }
            }

            StreamDatagram.TYPE_NACK -> {
                val peer = authenticatedPeer.get() ?: return
                val ring = nackRing ?: return
                if (plainLen < 8 || sendingPaused.get()) return
                val count = (((plainBuf[0].toInt() and 0xFF) shl 8) or (plainBuf[1].toInt() and 0xFF))
                    .coerceIn(0, minOf(MAX_NACK_BATCH, (plainLen - 2) / 6))
                val now = clockMs()
                for (i in 0 until count) {
                    val base = 2 + i * 6
                    val fSeq = ((plainBuf[base].toInt() and 0xFF) shl 24) or
                        ((plainBuf[base + 1].toInt() and 0xFF) shl 16) or
                        ((plainBuf[base + 2].toInt() and 0xFF) shl 8) or
                        (plainBuf[base + 3].toInt() and 0xFF)
                    val fIdx = ((plainBuf[base + 4].toInt() and 0xFF) shl 8) or
                        (plainBuf[base + 5].toInt() and 0xFF)
                    val isKf = ring.isSlotKeyframe(fSeq, fIdx)
                    // Keyframe retransmissions get up to 40% overhead ceiling; inter-frames stay capped at 20%.
                    val nackScaled = txNackDatagrams.get() * 5L
                    val allowedThreshold = if (isKf) maxOf(20L, txDatagrams.get() * 2L) else maxOf(10L, txDatagrams.get())
                    if (nackScaled > allowedThreshold) {
                        if (isKf) break else continue
                    }
                    val pktBuf = bufferPool.borrow()
                    try {
                        val pktLen = ring.sealIfFresh(
                            cipher = ciphers.sendCipher,
                            streamId = streamId,
                            frameSeq = fSeq,
                            fragIndex = fIdx,
                            nowMs = now,
                            maxAgeMs = MAX_NACK_AGE_MS,
                            outPacket = pktBuf
                        )
                        if (pktLen > 0) {
                            transport.send(pktBuf, 0, pktLen, peer)
                            txNackDatagrams.incrementAndGet()
                            txBytes.addAndGet(pktLen.toLong())
                        }
                    } catch (_: Exception) {
                        break
                    } finally {
                        bufferPool.release(pktBuf)
                    }
                }
            }
        }
    }

    private fun handleControllerAuthenticatedDatagram(
        header: StreamDatagram.ParsedHeader,
        plainBuf: ByteArray,
        plainLen: Int
    ) {
        when (header.type) {
            StreamDatagram.TYPE_VIDEO_FRAGMENT -> {
                receivedFirstVideo.set(true)
                val result = reassembler.onFragment(
                    frameSeq = header.frameSeq,
                    fragIndex = header.fragIndex,
                    fragCount = header.fragCount,
                    flags = header.flags,
                    ptsMicrosLow32 = header.ptsMicrosLow32,
                    payload = plainBuf,
                    payloadOffset = 0,
                    payloadLen = plainLen
                )
                if (result.needsKeyframe && !reassembler.hasIncompleteKeyframe(clockMs()) && keyframeLimiter.tryAcquire()) {
                    onKeyframeNeeded?.invoke()
                }
                result.completedFrame?.let { frame ->
                    if (frame.isKeyframe) {
                        keyframeLimiter.onKeyframeReceived()
                    }
                    onFrameCompleted?.invoke(frame)
                }
            }

            StreamDatagram.TYPE_KEEPALIVE -> {
                // Keepalive acknowledged via lastValidRxMs
            }
        }
    }

    private fun runHousekeepLoop() {
        if (isHost) {
            runHostWatchdogLoop()
        } else {
            runControllerKeepaliveLoop()
        }
    }

    private fun runHostWatchdogLoop() {
        while (running.get() && !closed.get()) {
            try {
                Thread.sleep(HOST_WATCHDOG_TICK_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get() || closed.get()) break

            val now = clockMs()
            val peer = authenticatedPeer.get()
            if (peer == null) {
                if (now - startedAtMs >= HOST_SILENCE_STOP_MS) {
                    onPeerTimeout?.invoke()
                    break
                }
                continue
            }

            val silentMs = now - lastValidRxMs
            val ctrlAlive = isControlLinkAlive?.invoke() == true
            if (silentMs >= HOST_SILENCE_STOP_MS && !ctrlAlive) {
                onPeerTimeout?.invoke()
                break
            } else if (silentMs >= HOST_SILENCE_PAUSE_MS && !ctrlAlive) {
                sendingPaused.set(true)
            } else if (ctrlAlive && sendingPaused.get()) {
                sendingPaused.set(false)
                onHostResumedFromPause?.invoke()
            }
        }
    }

    private fun runControllerKeepaliveLoop() {
        val peer = authenticatedPeer.get() ?: return
        var lastStatsMs = clockMs()
        var lastKeepaliveMs = 0L
        val nackSeqs = IntArray(MAX_NACK_BATCH)
        val nackFrags = IntArray(MAX_NACK_BATCH)
        val nackPayload = ByteArray(2 + MAX_NACK_BATCH * 6)

        while (running.get() && !closed.get()) {
            val now = clockMs()

            if (!receivedFirstVideo.get()) {
                if (now - startedAtMs >= CONTROLLER_HELLO_TIMEOUT_MS) {
                    onHandshakeTimeout?.invoke()
                    break
                }
                sendControlDatagram(StreamDatagram.TYPE_HELLO, peer)
                try {
                    Thread.sleep(CONTROLLER_HELLO_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }

            if (now - lastKeepaliveMs >= CONTROLLER_KEEPALIVE_INTERVAL_MS) {
                sendControlDatagram(StreamDatagram.TYPE_KEEPALIVE, peer)
                lastKeepaliveMs = now
            }

            val nackCount = reassembler.collectNackCandidates(
                nowMs = now,
                reorderGraceMs = 15L,
                maxAgeMs = MAX_NACK_AGE_MS,
                cooldownMs = 55L,
                maxEntries = MAX_NACK_BATCH,
                outSeqs = nackSeqs,
                outFrags = nackFrags
            )
            if (nackCount > 0) {
                sendNackDatagram(peer, nackSeqs, nackFrags, nackCount, nackPayload)
            }

            val statsElapsed = now - lastStatsMs
            if (statsElapsed >= STATS_INTERVAL_MS) {
                val stats = reassembler.consumeStats()
                val kbps = if (statsElapsed > 0L) {
                    ((stats.bytesReceived * 8L) / statsElapsed).toInt()
                } else {
                    0
                }
                lastStatsMs = now
                onStatsTick?.invoke(stats, kbps)
            }

            try {
                Thread.sleep(CONTROLLER_HOUSEKEEP_TICK_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun sendNackDatagram(
        target: InetSocketAddress,
        seqs: IntArray,
        frags: IntArray,
        count: Int,
        payloadScratch: ByteArray
    ) {
        if (!running.get() || closed.get() || count <= 0) return
        payloadScratch[0] = (count ushr 8).toByte()
        payloadScratch[1] = count.toByte()
        for (i in 0 until count) {
            val base = 2 + i * 6
            val s = seqs[i]
            val f = frags[i]
            payloadScratch[base] = (s ushr 24).toByte()
            payloadScratch[base + 1] = (s ushr 16).toByte()
            payloadScratch[base + 2] = (s ushr 8).toByte()
            payloadScratch[base + 3] = s.toByte()
            payloadScratch[base + 4] = (f ushr 8).toByte()
            payloadScratch[base + 5] = f.toByte()
        }
        val payloadLen = 2 + count * 6
        val pktBuf = bufferPool.borrow()
        try {
            val pktLen = StreamDatagram.sealInto(
                cipher = ciphers.sendCipher,
                type = StreamDatagram.TYPE_NACK,
                streamId = streamId,
                frameSeq = 0,
                fragIndex = 0,
                fragCount = 1,
                flags = StreamDatagram.FLAG_LAST_FRAG,
                ptsMicrosLow32 = (clockMs() and 0xFFFFFFFFL).toInt(),
                payload = payloadScratch,
                payloadOffset = 0,
                payloadLen = payloadLen,
                outPacket = pktBuf
            )
            transport.send(pktBuf, 0, pktLen, target)
            txDatagrams.incrementAndGet()
            txBytes.addAndGet(pktLen.toLong())
        } catch (_: Exception) {
        } finally {
            bufferPool.release(pktBuf)
        }
    }

    private class NackRingBuffer(private val capacity: Int) {
        private class Slot {
            @Volatile var valid = false
            var frameSeq = 0
            var fragIndex = 0
            var fragCount = 0
            var flags = 0
            var ptsMicrosLow32 = 0
            var payloadLen = 0
            var sentAtMs = 0L
            val payload = ByteArray(StreamDatagram.MAX_PAYLOAD_BYTES)
        }

        private val slots = Array(capacity) { Slot() }
        private var writeIdx = 0

        @Synchronized
        fun store(
            frameSeq: Int,
            fragIndex: Int,
            fragCount: Int,
            flags: Int,
            ptsMicrosLow32: Int,
            src: ByteArray,
            srcOffset: Int,
            len: Int,
            sentAtMs: Long
        ) {
            if (len < 0 || len > StreamDatagram.MAX_PAYLOAD_BYTES) return
            val slot = slots[writeIdx]
            writeIdx = (writeIdx + 1) % capacity
            slot.frameSeq = frameSeq
            slot.fragIndex = fragIndex
            slot.fragCount = fragCount
            slot.flags = flags
            slot.ptsMicrosLow32 = ptsMicrosLow32
            slot.payloadLen = len
            slot.sentAtMs = sentAtMs
            if (len > 0) {
                System.arraycopy(src, srcOffset, slot.payload, 0, len)
            }
            slot.valid = true
        }

        @Synchronized
        fun isSlotKeyframe(frameSeq: Int, fragIndex: Int): Boolean {
            for (slot in slots) {
                if (slot.valid && slot.frameSeq == frameSeq && slot.fragIndex == fragIndex) {
                    return (slot.flags and StreamDatagram.FLAG_KEYFRAME) != 0
                }
            }
            return false
        }

        @Synchronized
        fun sealIfFresh(
            cipher: com.example.twinsync.crypto.PacketCipher,
            streamId: Int,
            frameSeq: Int,
            fragIndex: Int,
            nowMs: Long,
            maxAgeMs: Long,
            outPacket: ByteArray
        ): Int {
            for (slot in slots) {
                if (slot.valid && slot.frameSeq == frameSeq && slot.fragIndex == fragIndex) {
                    if (nowMs - slot.sentAtMs > maxAgeMs) return 0
                    return StreamDatagram.sealInto(
                        cipher = cipher,
                        type = StreamDatagram.TYPE_VIDEO_FRAGMENT,
                        streamId = streamId,
                        frameSeq = slot.frameSeq,
                        fragIndex = slot.fragIndex,
                        fragCount = slot.fragCount,
                        flags = slot.flags,
                        ptsMicrosLow32 = slot.ptsMicrosLow32,
                        payload = slot.payload,
                        payloadOffset = 0,
                        payloadLen = slot.payloadLen,
                        outPacket = outPacket
                    )
                }
            }
            return 0
        }

        @Synchronized
        fun clear() {
            for (s in slots) s.valid = false
        }
    }

    private fun incrementBoundedDropCount() {
        val cur = aeadDrops.get()
        if (cur < Long.MAX_VALUE) {
            aeadDrops.compareAndSet(cur, cur + 1L)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        sendingPaused.set(true)
        try {
            transport.close()
        } catch (_: Exception) {
        }
        rxThread?.interrupt()
        housekeepThread?.interrupt()
        val current = Thread.currentThread()
        if (rxThread != null && rxThread !== current) {
            try {
                rxThread?.join(500L)
            } catch (_: InterruptedException) {
            }
        }
        if (housekeepThread != null && housekeepThread !== current) {
            try {
                housekeepThread?.join(500L)
            } catch (_: InterruptedException) {
            }
        }
        rxThread = null
        housekeepThread = null
        reassembler.reset()
        nackRing?.clear()
        nackRing = null
        ciphers.destroy()
    }

    companion object {
        const val CONTROLLER_HELLO_INTERVAL_MS = 100L
        const val CONTROLLER_HELLO_TIMEOUT_MS = 12_000L
        const val CONTROLLER_KEEPALIVE_INTERVAL_MS = 400L
        const val CONTROLLER_HOUSEKEEP_TICK_MS = 10L
        const val HOST_WATCHDOG_TICK_MS = 250L
        const val HOST_SILENCE_PAUSE_MS = 8_000L
        const val HOST_SILENCE_STOP_MS = 20_000L
        const val STATS_INTERVAL_MS = 1_000L
        const val NACK_RING_CAPACITY = 1024
        const val MAX_NACK_AGE_MS = 500L
        const val MAX_NACK_BATCH = 24
        private val EMPTY_BYTES = ByteArray(0)
    }
}
