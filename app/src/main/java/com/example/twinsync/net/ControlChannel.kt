package com.example.twinsync.net

import com.example.twinsync.crypto.SessionKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ControlChannelConfig(
    val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS,
    val deadTimeoutMs: Long = DEFAULT_DEAD_TIMEOUT_MS,
    val maxQueueDepth: Int = 32
) {
    companion object {
        const val DEFAULT_PING_INTERVAL_MS = 10_000L
        const val DEFAULT_DEAD_TIMEOUT_MS = 25_000L
    }
}

/**
 * Encrypted, framed bidirectional TCP control channel.
 *
 * Uses one reader coroutine and one writer coroutine on Dispatchers.IO over blocking java.net.Socket
 * (chosen over NIO Selector for minimal RAM/code footprint and direct Network.bindSocket compatibility).
 * Outbound queue is strictly bounded: when full, oldest non-critical frames are dropped; control frames
 * (0x01..0x0F) are never dropped.
 */
class ControlChannel(
    private val socket: Socket,
    private val sessionKeys: SessionKeys,
    private val scope: CoroutineScope,
    private val config: ControlChannelConfig = ControlChannelConfig(),
    private val onMessage: suspend (IncomingMessage) -> Unit,
    private val onRttUpdated: (Int) -> Unit = {},
    private val onClosed: (reason: String, cleanBye: Boolean) -> Unit
) {
    private data class OutboundFrame(
        val type: Byte,
        val payload: ByteArray,
        val critical: Boolean
    )

    private val readCodec = FrameCodec()
    private val writeCodec = FrameCodec()

    private val queueLock = ReentrantLock()
    private val notEmpty = queueLock.newCondition()
    private val criticalQueue = ArrayDeque<OutboundFrame>(16)
    private val normalQueue = ArrayDeque<OutboundFrame>(config.maxQueueDepth)

    private val closed = AtomicBoolean(false)
    private val cleanByeReceived = AtomicBoolean(false)
    private val lastRxMs = AtomicLong(System.currentTimeMillis())
    private val lastTxMs = AtomicLong(System.currentTimeMillis())
    private val pingSeq = AtomicInteger(1)

    private var readerJob: Job? = null
    private var writerJob: Job? = null
    private var heartbeatJob: Job? = null

    fun start() {
        socket.tcpNoDelay = true
        socket.keepAlive = true
        // Wake up periodically so dead-peer detection fires accurately even on silent half-open TCP
        val pollSliceMs = minOf(2_000L, maxOf(200L, config.deadTimeoutMs / 4L)).toInt()
        socket.soTimeout = pollSliceMs

        val now = System.currentTimeMillis()
        lastRxMs.set(now)
        lastTxMs.set(now)

        val bufferedIn = BufferedInputStream(socket.getInputStream(), 16 * 1024)
        val bufferedOut = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)

        writerJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !closed.get()) {
                    val frame = takeNextFrame() ?: break
                    writeCodec.writeEncrypted(bufferedOut, sessionKeys.ctrlSend, frame.type, frame.payload)
                    lastTxMs.set(System.currentTimeMillis())
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    terminate("Write failure: ${e.message ?: e.javaClass.simpleName}", cleanBye = false)
                }
            }
        }

        readerJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !closed.get()) {
                    val frame = try {
                        readCodec.readEncrypted(bufferedIn, sessionKeys.ctrlRecv)
                    } catch (_: SocketTimeoutException) {
                        val idleMs = System.currentTimeMillis() - lastRxMs.get()
                        if (idleMs >= config.deadTimeoutMs) {
                            terminate("Heartbeat timeout (${idleMs}ms without valid frame)", cleanBye = false)
                            break
                        }
                        continue
                    }

                    lastRxMs.set(System.currentTimeMillis())
                    when (frame.type) {
                        ProtocolTypes.PING -> {
                            val ping = PingPongMessage.decode(frame.payload)
                            enqueue(ProtocolTypes.PONG, ping.encode(), critical = true)
                            onMessage(IncomingMessage(frame.type, frame.payload))
                        }
                        ProtocolTypes.PONG -> {
                            val pong = PingPongMessage.decode(frame.payload)
                            val rtt = (System.currentTimeMillis() - pong.timestampMs).toInt().coerceAtLeast(0)
                            onRttUpdated(rtt)
                            onMessage(IncomingMessage(frame.type, frame.payload))
                        }
                        ProtocolTypes.BYE -> {
                            cleanByeReceived.set(true)
                            onMessage(IncomingMessage(frame.type, frame.payload))
                            terminate("Peer disconnected cleanly", cleanBye = true)
                            break
                        }
                        else -> {
                            onMessage(IncomingMessage(frame.type, frame.payload))
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    terminate("Read failure: ${e.message ?: e.javaClass.simpleName}", cleanBye = false)
                }
            }
        }

        heartbeatJob = scope.launch(Dispatchers.Default) {
            val checkInterval = minOf(1_000L, maxOf(100L, config.pingIntervalMs / 2L))
            while (isActive && !closed.get()) {
                delay(checkInterval)
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastRxMs.get() >= config.deadTimeoutMs) {
                    terminate("Heartbeat timeout", cleanBye = false)
                    break
                }
                if (nowMs - lastTxMs.get() >= config.pingIntervalMs) {
                    val ping = PingPongMessage(nowMs, pingSeq.getAndIncrement())
                    enqueue(ProtocolTypes.PING, ping.encode(), critical = true)
                }
            }
        }
    }

    fun send(type: Byte, payload: ByteArray, critical: Boolean = ProtocolTypes.isPriorityType(type)): Boolean {
        if (closed.get()) return false
        return enqueue(type, payload, critical || ProtocolTypes.isPriorityType(type))
    }

    fun sendPing(): Int {
        val seq = pingSeq.getAndIncrement()
        val msg = PingPongMessage(System.currentTimeMillis(), seq)
        enqueue(ProtocolTypes.PING, msg.encode(), critical = true)
        return seq
    }

    fun sendByeAndClose(reason: Byte = ByeMessage.REASON_USER_DISCONNECT) {
        if (closed.get()) return
        enqueue(ProtocolTypes.BYE, ByeMessage(reason).encode(), critical = true)
        scope.launch(Dispatchers.IO) {
            delay(80L)
            terminate("Local disconnect", cleanBye = true)
        }
    }

    fun deriveStreamMediaCiphers(streamId: Int, isHost: Boolean): com.example.twinsync.crypto.StreamMediaCiphers? {
        if (closed.get()) return null
        return try {
            sessionKeys.deriveStreamMediaCiphers(streamId, isHost)
        } catch (_: IllegalStateException) {
            null
        }
    }

    fun deriveStreamAudioCiphers(streamId: Int, isHost: Boolean): com.example.twinsync.crypto.StreamMediaCiphers? {
        if (closed.get()) return null
        return try {
            sessionKeys.deriveStreamAudioCiphers(streamId, isHost)
        } catch (_: IllegalStateException) {
            null
        }
    }

    fun closeImmediately(reason: String = "Closed") {
        terminate(reason, cleanBye = cleanByeReceived.get())
    }

    private fun enqueue(type: Byte, payload: ByteArray, critical: Boolean): Boolean {
        queueLock.withLock {
            if (closed.get()) return false
            if (critical) {
                if (criticalQueue.size >= config.maxQueueDepth) {
                    criticalQueue.pollFirst()
                }
                criticalQueue.addLast(OutboundFrame(type, payload, true))
            } else {
                if (normalQueue.size >= config.maxQueueDepth) {
                    normalQueue.pollFirst()
                }
                normalQueue.addLast(OutboundFrame(type, payload, false))
            }
            notEmpty.signal()
            return true
        }
    }

    private fun takeNextFrame(): OutboundFrame? {
        queueLock.withLock {
            while (criticalQueue.isEmpty() && normalQueue.isEmpty() && !closed.get()) {
                try {
                    notEmpty.await()
                } catch (_: InterruptedException) {
                    return null
                }
            }
            if (closed.get()) return null
            return criticalQueue.pollFirst() ?: normalQueue.pollFirst()
        }
    }

    private fun terminate(reason: String, cleanBye: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        queueLock.withLock {
            criticalQueue.clear()
            normalQueue.clear()
            notEmpty.signalAll()
        }
        try {
            socket.close()
        } catch (_: IOException) {
        }
        heartbeatJob?.cancel()
        readerJob?.cancel()
        writerJob?.cancel()
        sessionKeys.destroy()
        onClosed(reason, cleanBye)
    }
}
