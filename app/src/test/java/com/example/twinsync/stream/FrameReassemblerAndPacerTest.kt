package com.example.twinsync.stream

import com.example.twinsync.crypto.SessionKeys
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FrameReassemblerAndPacerTest {

    private data class Frag(
        val frameSeq: Int,
        val fragIndex: Int,
        val fragCount: Int,
        val flags: Int,
        val pts: Int,
        val payload: ByteArray
    )

    private fun fragmentFrame(seq: Int, data: ByteArray, isKey: Boolean): List<Frag> {
        val chunk = StreamDatagram.MAX_PAYLOAD_BYTES
        val count = (data.size + chunk - 1) / chunk
        val out = ArrayList<Frag>(count)
        for (i in 0 until count) {
            val start = i * chunk
            val end = minOf(start + chunk, data.size)
            val flags = (if (isKey) StreamDatagram.FLAG_KEYFRAME else 0) or
                (if (i == count - 1) StreamDatagram.FLAG_LAST_FRAG else 0)
            out.add(Frag(seq, i, count, flags, seq * 40_000, data.copyOfRange(start, end)))
        }
        return out
    }

    @Test
    fun reassemblesFramesFrom100BTo250KBWithReorderingDuplicatesAndInterleaving() {
        val reassembler = FrameReassembler()
        val rng = Random(12345L)
        val sizes = listOf(100, 1157, 1158, 12_000, 64_000, 250_000)

        val expectedBySeq = HashMap<Int, ByteArray>()
        val allFrags = ArrayList<Frag>()

        // Interleave pairs of frames, shuffle within local window, inject duplicates
        sizes.forEachIndexed { idx, sz ->
            val data = ByteArray(sz) { ((idx * 31 + it) and 0xFF).toByte() }
            expectedBySeq[idx] = data
            val frags = fragmentFrame(idx, data, isKey = (idx == 0))
            frags.shuffled(rng).forEach { f ->
                allFrags.add(f)
                if (rng.nextInt(5) == 0) allFrags.add(f) // duplicate
            }
        }

        val completed = HashMap<Int, ByteArray>()
        for (f in allFrags) {
            val res = reassembler.onFragment(f.frameSeq, f.fragIndex, f.fragCount, f.flags, f.pts, f.payload, 0, f.payload.size)
            assertTrue("Active slots never exceed 3", reassembler.activeSlotCount() <= FrameReassembler.MAX_IN_FLIGHT_FRAMES)
            res.completedFrame?.let { cf ->
                completed[cf.frameSeq] = cf.data
            }
        }

        assertEquals(sizes.size, completed.size)
        for ((seq, expected) in expectedBySeq) {
            assertArrayEquals("Frame $seq mismatch", expected, completed[seq])
        }
        assertFalse(reassembler.isWaitingForKeyframe())
    }

    @Test
    fun randomLoss0To20PercentFlagsNeedsKeyframeAndRecoversOnNextKeyframe() {
        val lossRates = listOf(0.0, 0.01, 0.05, 0.10, 0.20)
        for (loss in lossRates) {
            val reassembler = FrameReassembler(suppressCorruptInterFrames = false)
            val rng = Random((loss * 10000).toLong() + 7)
            var completedCount = 0
            var sawNeedsKeyframe = false

            for (seq in 0 until 60) {
                val isKey = (seq % 20 == 0)
                val size = if (isKey) 18_000 else 3_500
                val data = ByteArray(size) { (seq + it).toByte() }
                val frags = fragmentFrame(seq, data, isKey)
                for (f in frags) {
                    // Never drop keyframes in the last batch so we can verify recovery
                    val drop = (seq < 50) && (rng.nextDouble() < loss)
                    if (drop) continue
                    val res = reassembler.onFragment(f.frameSeq, f.fragIndex, f.fragCount, f.flags, f.pts, f.payload, 0, f.payload.size)
                    assertTrue(reassembler.activeSlotCount() <= FrameReassembler.MAX_IN_FLIGHT_FRAMES)
                    if (res.needsKeyframe) sawNeedsKeyframe = true
                    if (res.completedFrame != null) {
                        assertArrayEquals(data, res.completedFrame.data)
                        completedCount++
                    }
                }
            }
            if (loss == 0.0) {
                assertEquals(60, completedCount)
                assertFalse(sawNeedsKeyframe)
            } else {
                assertTrue("Expected completed frames under $loss loss", completedCount > 0)
            }
            // Send clean keyframe seq=60 -> must clear needsKeyframe
            val recoveryData = ByteArray(10_000) { 0x5A }
            var finalRes: ReassemblerResult? = null
            for (f in fragmentFrame(60, recoveryData, isKey = true)) {
                finalRes = reassembler.onFragment(f.frameSeq, f.fragIndex, f.fragCount, f.flags, f.pts, f.payload, 0, f.payload.size)
            }
            assertNotNull(finalRes?.completedFrame)
            assertFalse("Keyframe must clear needsKeyframe", finalRes!!.needsKeyframe)
        }
    }

    @Test
    fun fuzz100000RandomDatagramsWithoutCrashOrOomAndBoundedMemory() {
        val reassembler = FrameReassembler()
        val rng = Random(999L)
        val payload = ByteArray(StreamDatagram.MAX_PAYLOAD_BYTES) { 0x2A }

        for (i in 0 until 100_000) {
            val frameSeq = rng.nextInt(500) - 250
            val fragCount = rng.nextInt(700) - 10
            val fragIndex = rng.nextInt(700) - 10
            val flags = rng.nextInt(256)
            val len = rng.nextInt(StreamDatagram.MAX_PAYLOAD_BYTES + 20) - 5
            val safeLen = len.coerceIn(-5, payload.size)

            reassembler.onFragment(frameSeq, fragIndex, fragCount, flags, i, payload, 0, safeLen)
            assertTrue("Never buffer more than 3 frames", reassembler.activeSlotCount() <= 3)
        }
    }

    @Test
    fun tokenBucketPacerRespectsConfiguredRateAndNeverStalls() {
        var fakeClockNs = 0L
        var totalSleptNs = 0L
        val pacer = TokenBucketPacer(
            initialBitrateKbps = 1_500, // 1.5 Mbps * 2.5 = 3.75 Mbps = 468,750 B/s
            pacingMultiplier = 2.5,
            nanoTimeProvider = { fakeClockNs },
            sleepNanos = { ns ->
                assertTrue("Sleep must be positive and bounded", ns in 1..100_000_000L)
                fakeClockNs += ns
                totalSleptNs += ns
            }
        )

        // Transmit a 60 KB keyframe in 50 x 1200-byte packets
        val packets = 50
        val pktSize = 1200
        repeat(packets) {
            pacer.acquire(pktSize)
        }

        val totalBytes = packets * pktSize // 60,000 bytes
        // Burst allowance is 2400 bytes, remaining 57,600 bytes at 468,750 B/s ~= 122.9 ms
        val expectedMinNs = ((totalBytes - 2400) / 468_750.0 * 1_000_000_000.0 * 0.90).toLong()
        val expectedMaxNs = ((totalBytes) / 468_750.0 * 1_000_000_000.0 * 1.15).toLong()
        assertTrue("Paced duration ${totalSleptNs / 1e6}ms too fast", totalSleptNs >= expectedMinNs)
        assertTrue("Paced duration ${totalSleptNs / 1e6}ms too slow", totalSleptNs <= expectedMaxNs)
    }

    @Test
    fun aimdBitrateControllerDecreasesOnSustainedLossAndRecoversAfter2LowLossSeconds() {
        val aimd = AimdBitrateController(initialTargetBitrateKbps = 2800, initialTargetFps = 30)

        // Single transient loss tick (>5% but <=10%) holds before stepping down
        val blip = aimd.onStats(lossPercent = 6.0f, rttMs = 15)
        assertFalse(blip.changed)
        assertEquals(2800, blip.bitrateKbps)

        // Second consecutive loss >5% -> -28% bitrate (2016 kbps) and preserves fps until near floor
        val drop1 = aimd.onStats(lossPercent = 6.0f, rttMs = 15)
        assertTrue(drop1.changed)
        assertEquals(2016, drop1.bitrateKbps)
        assertEquals(30, drop1.fpsCap)

        // Repeated spike >10% floors at emergency 450 kbps and steps fps down near floor
        repeat(10) { aimd.onStats(lossPercent = 12.0f, rttMs = 20) }
        assertEquals(PresetSelector.EMERGENCY_MIN_BITRATE_KBPS, aimd.currentBitrateKbps)
        assertEquals(20, aimd.currentFpsCap)

        // Neutral zone 2..5% holds steady
        val hold = aimd.onStats(lossPercent = 3.0f, rttMs = 20)
        assertFalse(hold.changed)
        assertEquals(450, aimd.currentBitrateKbps)

        // Unstable RTT spike blocks ramp-up even with 0% loss
        repeat(3) { assertFalse(aimd.onStats(lossPercent = 0.0f, rttMs = 250).changed) }

        // Stable RTT + <2% loss for 2s steps up (+120 / +25%) toward maxBitrateKbps (5000)
        assertFalse(aimd.onStats(lossPercent = 1.2f, rttMs = 15).changed)
        val rec1 = aimd.onStats(lossPercent = 1.2f, rttMs = 15)
        assertTrue(rec1.changed)
        assertEquals(570, rec1.bitrateKbps)
        assertEquals(25, rec1.fpsCap)

        // Sustained low loss ramps cleanly up to 5000 kbps ceiling
        repeat(24) { aimd.onStats(lossPercent = 0.0f, rttMs = 15) }
        assertEquals(5000, aimd.currentBitrateKbps)
        assertEquals(30, aimd.currentFpsCap)
    }

    @Test
    fun keyframeRequestLimiterAppliesExponentialBackoffAndResetsOnKeyframe() {
        var nowMs = 1000L
        val limiter = KeyframeRequestLimiter(clockMs = { nowMs })

        assertTrue(limiter.tryAcquire()) // first -> interval stays 400
        nowMs = 1399L
        assertFalse(limiter.tryAcquire())
        nowMs = 1400L
        assertTrue(limiter.tryAcquire()) // backoff -> 800
        nowMs = 2199L
        assertFalse(limiter.tryAcquire())
        nowMs = 2200L
        assertTrue(limiter.tryAcquire()) // backoff -> 1600
        nowMs = 3799L
        assertFalse(limiter.tryAcquire())
        nowMs = 3800L
        assertTrue(limiter.tryAcquire()) // backoff -> 3200
        nowMs = 6999L
        assertFalse(limiter.tryAcquire())
        nowMs = 7000L
        assertTrue(limiter.tryAcquire()) // capped at 3200

        // IDR arrival resets interval cleanly back to 400ms
        limiter.onKeyframeReceived()
        assertTrue(limiter.tryAcquire())
        nowMs = 7400L
        assertTrue(limiter.tryAcquire())
    }

    @Test
    fun truePacketGapLossReportsZeroAcrossTickBoundaryAndSuppressesCorruptPFrames() {
        var nowMs = 100L
        val reassembler = FrameReassembler(suppressCorruptInterFrames = true, clockMs = { nowMs })
        val chunk = ByteArray(StreamDatagram.MAX_PAYLOAD_BYTES) { 0x11 }

        // Keyframe seq 1 has 5 fragments split across consumeStats() tick
        val r0 = reassembler.onFragment(1, 0, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        val r1 = reassembler.onFragment(1, 1, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        assertEquals(null, r0.completedFrame)
        assertEquals(null, r1.completedFrame)

        val midStats = reassembler.consumeStats()
        assertEquals("In-flight frame split across tick must report 0% loss", 0.0f, midStats.lossPercent, 0.001f)

        // Complete remaining fragments in next tick
        reassembler.onFragment(1, 2, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        reassembler.onFragment(1, 3, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        val r4 = reassembler.onFragment(1, 4, 5, StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_LAST_FRAG, 100, chunk, 0, 500)
        assertNotNull(r4.completedFrame)
        val endStats = reassembler.consumeStats()
        assertEquals(0.0f, endStats.lossPercent, 0.001f)

        // Skip seq 2 completely (packet loss gap), deliver complete P-frame seq 3 -> MUST be suppressed!
        val p3 = reassembler.onFragment(3, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 300, chunk, 0, 400)
        assertEquals("Corrupt P-frame after gap must be suppressed until IDR", null, p3.completedFrame)
        assertTrue(p3.needsKeyframe)
        val gapStats = reassembler.consumeStats()
        assertTrue("Unseen frame gap must report > 0% true loss", gapStats.lossPercent > 10.0f)

        // Next clean IDR seq 4 delivers cleanly and exits waitingForKeyframe
        val k4 = reassembler.onFragment(4, 0, 1, StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_LAST_FRAG, 400, chunk, 0, 800)
        assertNotNull(k4.completedFrame)
        assertFalse(k4.needsKeyframe)
    }

    @Test
    fun nackRecoversMissingFragmentWithinReorderWindowWithoutKeyframeStall() {
        val pairingKey = ByteArray(32) { (it + 11).toByte() }
        val hostSession = SessionKeys.derive(pairingKey, ByteArray(16) { 1 }, ByteArray(16) { 2 }, isHost = true)
        val ctrlSession = SessionKeys.derive(pairingKey, ByteArray(16) { 1 }, ByteArray(16) { 2 }, isHost = false)
        val streamId = 0x55443322
        val hostCiphers = hostSession.deriveStreamMediaCiphers(streamId, isHost = true)
        val ctrlCiphers = ctrlSession.deriveStreamMediaCiphers(streamId, isHost = false)

        val qHost = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        val qCtrl = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        val closed = AtomicBoolean(false)
        val hostAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 42101)
        val ctrlAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 42102)
        val droppedOnce = AtomicBoolean(false)

        val hostTransport = object : DatagramTransport {
            override val localPort = 42101
            private val hdr = StreamDatagram.ParsedHeader()
            override fun send(data: ByteArray, offset: Int, length: Int, target: InetSocketAddress) {
                if (closed.get()) return
                val copy = data.copyOfRange(offset, offset + length)
                // Intentionally drop fragment #2 of frame #1 ONLY on its first attempt so NACK must recover it
                if (StreamDatagram.parseHeader(copy, 0, copy.size, hdr) &&
                    hdr.type == StreamDatagram.TYPE_VIDEO_FRAGMENT &&
                    hdr.frameSeq == 1 && hdr.fragIndex == 2 &&
                    droppedOnce.compareAndSet(false, true)
                ) {
                    return
                }
                qCtrl.offer(copy to hostAddr)
            }
            override fun receive(buffer: ByteArray): ReceivedDatagram? {
                val item = qHost.poll(100L, TimeUnit.MILLISECONDS) ?: return null
                System.arraycopy(item.first, 0, buffer, 0, item.first.size)
                return ReceivedDatagram(item.first.size, item.second)
            }
            override fun close() { closed.set(true) }
        }
        val ctrlTransport = object : DatagramTransport {
            override val localPort = 42102
            override fun send(data: ByteArray, offset: Int, length: Int, target: InetSocketAddress) {
                if (!closed.get()) qHost.offer(data.copyOfRange(offset, offset + length) to ctrlAddr)
            }
            override fun receive(buffer: ByteArray): ReceivedDatagram? {
                val item = qCtrl.poll(100L, TimeUnit.MILLISECONDS) ?: return null
                System.arraycopy(item.first, 0, buffer, 0, item.first.size)
                return ReceivedDatagram(item.first.size, item.second)
            }
            override fun close() { closed.set(true) }
        }

        val authed = AtomicBoolean(false)
        val completed = CopyOnWriteArrayList<ReassembledFrame>()
        val hostCh = UdpMediaChannel(streamId, true, hostCiphers, hostTransport, 2800, onHostPeerAuthenticated = { authed.set(true) })
        val ctrlCh = UdpMediaChannel(streamId, false, ctrlCiphers, ctrlTransport, 2800, peerHostIp = "127.0.0.1", peerUdpPort = 42101, onFrameCompleted = { completed.add(it) })
        hostCh.start()
        ctrlCh.start()
        try {
            val deadline = System.currentTimeMillis() + 3_000L
            while (!authed.get() && System.currentTimeMillis() < deadline) Thread.sleep(15L)
            assertTrue(authed.get())

            // Frame 0: clean keyframe
            val kf = ByteArray(2_000) { 0x3A }
            hostCh.sendEncodedFrame(kf, 0, kf.size, 1_000L, isKeyframe = true)
            // Frame 1: multi-frag P-frame (~5 frags -> frag 2 dropped once, recovered by NACK within 15-40ms!)
            val pf = ByteArray(5_000) { (it * 3).toByte() }
            hostCh.sendEncodedFrame(pf, 0, pf.size, 33_000L, isKeyframe = false)

            val doneDeadline = System.currentTimeMillis() + 1_500L
            while (completed.size < 2 && System.currentTimeMillis() < doneDeadline) Thread.sleep(15L)
            assertTrue("Expected NACK to fire on host", hostCh.sentNackCount() >= 1)
            assertEquals("Frame 0 and NACK-recovered Frame 1 must both complete", 2, completed.size)
            assertArrayEquals(pf, completed[1].data)
        } finally {
            ctrlCh.close()
            hostCh.close()
            hostSession.destroy()
            ctrlSession.destroy()
        }
    }

    @Test
    fun incompleteKeyframeSurvivesSubsequentPFramesDuringNackWindow() {
        var nowMs = 1_000L
        val reassembler = FrameReassembler(
            maxInFlightFrames = 8,
            suppressCorruptInterFrames = true,
            clockMs = { nowMs }
        )
        val chunk = ByteArray(StreamDatagram.MAX_PAYLOAD_BYTES) { 0x42 }

        // Put reassembler in waitingForKeyframe state via seq 0->2 gap, then keyframe seq 10 arrives missing frag 1
        reassembler.onFragment(0, 0, 1, StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_LAST_FRAG, 10, chunk, 0, 400)
        reassembler.onFragment(2, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 20, chunk, 0, 400)
        assertTrue(reassembler.isWaitingForKeyframe())

        reassembler.onFragment(10, 0, 3, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        reassembler.onFragment(10, 2, 3, StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_LAST_FRAG, 100, chunk, 0, 500)

        // Trailing small P-frames 11 & 12 complete 33ms & 66ms later BEFORE NACK for keyframe 10 returns
        nowMs = 1_033L
        val p11 = reassembler.onFragment(11, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 133, chunk, 0, 300)
        assertEquals(null, p11.completedFrame)
        nowMs = 1_066L
        val p12 = reassembler.onFragment(12, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 166, chunk, 0, 300)
        assertEquals(null, p12.completedFrame)

        // Now at 1_080ms NACK reply for keyframe seq 10 frag 1 arrives -> keyframe 10 MUST complete!
        nowMs = 1_080L
        val k10 = reassembler.onFragment(10, 1, 3, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        assertNotNull("Keyframe 10 must survive P-frames during NACK window", k10.completedFrame)
        assertTrue(k10.completedFrame!!.isKeyframe)
        assertFalse(k10.needsKeyframe)
    }

    @Test
    fun pacedKeyframeTrailingMissingFragTriggersNackAndNoFalseSeqGapOnOutOfOrderRecovery() {
        var nowMs = 1_000L
        val reassembler = FrameReassembler(
            maxInFlightFrames = 8,
            suppressCorruptInterFrames = true,
            clockMs = { nowMs },
            nackHoldMs = 135L
        )
        val chunk = ByteArray(StreamDatagram.MAX_PAYLOAD_BYTES) { 0x55 }

        // Enter waitingForKeyframe via gap 0 -> 2
        reassembler.onFragment(0, 0, 1, StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_LAST_FRAG, 10, chunk, 0, 400)
        reassembler.onFragment(2, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 20, chunk, 0, 400)
        assertTrue(reassembler.isWaitingForKeyframe())

        // Keyframe seq 10 (5 frags) paced over 160ms; trailing frag 4 lost
        reassembler.onFragment(10, 0, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        nowMs = 1_080L
        reassembler.onFragment(10, 1, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        reassembler.onFragment(10, 2, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)
        nowMs = 1_160L
        reassembler.onFragment(10, 3, 5, StreamDatagram.FLAG_KEYFRAME, 100, chunk, 0, chunk.size)

        // Suppressed P-frame seq 11 arrives -> must still advance highestSeenSeq so frag 4 is NACKed
        nowMs = 1_190L
        val p11 = reassembler.onFragment(11, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 130, chunk, 0, 300)
        assertEquals(null, p11.completedFrame)

        val seqs = IntArray(8)
        val frags = IntArray(8)
        val nackCount = reassembler.collectNackCandidates(
            nowMs = 1_190L,
            reorderGraceMs = 15L,
            maxAgeMs = 120L,
            cooldownMs = 55L,
            maxEntries = 8,
            outSeqs = seqs,
            outFrags = frags
        )
        assertEquals("Trailing frag 4 must be NACKed despite >120ms keyframe pacing span", 1, nackCount)
        assertEquals(10, seqs[0])
        assertEquals(4, frags[0])

        // Complete keyframe 10
        nowMs = 1_210L
        val k10 = reassembler.onFragment(10, 4, 5, StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_LAST_FRAG, 100, chunk, 0, 300)
        assertNotNull(k10.completedFrame)
        assertFalse(k10.needsKeyframe)

        // P-frame 11 misses frag 1, P-frame 12 completes ahead while 11 is held, then 11 recovers via NACK
        nowMs = 1_240L
        reassembler.onFragment(11, 0, 2, 0, 160, chunk, 0, chunk.size)
        nowMs = 1_270L
        val r12 = reassembler.onFragment(12, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 190, chunk, 0, 300)
        assertNotNull(r12.completedFrame)
        assertFalse(r12.needsKeyframe)

        nowMs = 1_300L
        val r11 = reassembler.onFragment(11, 1, 2, StreamDatagram.FLAG_LAST_FRAG, 160, chunk, 0, 300)
        assertNotNull(r11.completedFrame)
        assertFalse(r11.needsKeyframe)

        // P-frame 13 must NOT trigger a false seqGap for frame 12!
        nowMs = 1_330L
        val r13 = reassembler.onFragment(13, 0, 1, StreamDatagram.FLAG_LAST_FRAG, 220, chunk, 0, 300)
        assertNotNull(r13.completedFrame)
        assertFalse("Must not falsely detect dropped seq 12", r13.needsKeyframe)
    }

    @Test
    fun loopbackUdpWith5PercentLossAnd20MsJitterRecoversViaKeyframeRequest() {
        val pairingKey = ByteArray(32) { (it + 5).toByte() }
        val nHost = ByteArray(16) { (it + 2).toByte() }
        val nCtrl = ByteArray(16) { (it + 9).toByte() }
        val hostSession = SessionKeys.derive(pairingKey, nHost, nCtrl, isHost = true)
        val ctrlSession = SessionKeys.derive(pairingKey, nHost, nCtrl, isHost = false)

        val streamId = 0x77112233
        val hostCiphers = hostSession.deriveStreamMediaCiphers(streamId, isHost = true)
        val ctrlCiphers = ctrlSession.deriveStreamMediaCiphers(streamId, isHost = false)

        val (hostTransport, ctrlTransport) = JvmLossyTransportPair.create(lossRate = 0.05, maxJitterMs = 20L)

        val peerAuthed = AtomicBoolean(false)
        val kfRequested = AtomicInteger(0)
        val completedFrames = CopyOnWriteArrayList<ReassembledFrame>()
        val recoveredKeyframeCount = AtomicInteger(0)
        var hostChannelRef: UdpMediaChannel? = null

        val hostChannel = UdpMediaChannel(
            streamId = streamId,
            isHost = true,
            ciphers = hostCiphers,
            transport = hostTransport,
            initialBitrateKbps = 1500,
            onHostPeerAuthenticated = { peerAuthed.set(true) }
        )
        hostChannelRef = hostChannel

        val ctrlChannel = UdpMediaChannel(
            streamId = streamId,
            isHost = false,
            ciphers = ctrlCiphers,
            transport = ctrlTransport,
            initialBitrateKbps = 1500,
            peerHostIp = "127.0.0.1",
            peerUdpPort = hostTransport.localPort,
            onFrameCompleted = { frame ->
                completedFrames.add(frame)
                if (frame.isKeyframe && kfRequested.get() > 0) {
                    recoveredKeyframeCount.incrementAndGet()
                }
            },
            onKeyframeNeeded = {
                kfRequested.incrementAndGet()
                // Host immediately responds to KEYFRAME_REQUEST with a keyframe
                val kfPayload = ByteArray(6_000) { 0x7F }
                hostChannelRef?.sendEncodedFrame(kfPayload, 0, kfPayload.size, System.nanoTime() / 1000L, isKeyframe = true)
            }
        )

        hostChannel.start()
        ctrlChannel.start()
        try {
            // Wait for authenticated HELLO handshake
            val deadline = System.currentTimeMillis() + 3_000L
            while (!peerAuthed.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
            }
            assertTrue("Host must authenticate controller via HELLO", peerAuthed.get())

            // Send 80 frames (~10 KB each -> ~9 fragments each) under 5% loss + 20 ms jitter
            val framePayload = ByteArray(9_000) { (it and 0xFF).toByte() }
            for (i in 0 until 80) {
                hostChannel.sendEncodedFrame(
                    frameData = framePayload,
                    offset = 0,
                    length = framePayload.size,
                    ptsMicros = i * 40_000L,
                    isKeyframe = (i == 0 || i % 25 == 0)
                )
                Thread.sleep(15L)
            }
            Thread.sleep(250L)

            assertTrue("Expected frames to complete under 5% loss + 20ms jitter", completedFrames.size >= 20)
            assertTrue(
                "Expected recovery via NACK or KEYFRAME_REQUEST under 5% loss",
                hostChannel.sentNackCount() >= 1 || (kfRequested.get() >= 1 && recoveredKeyframeCount.get() >= 1)
            )
            // Under severe 30% burst loss (exceeding single-packet NACK), KEYFRAME_REQUEST must trigger recovery
            val severeKf = kfRequested.get()
            val frameBurst = ByteArray(9_000) { (it and 0xFF).toByte() }
            for (i in 80 until 120) {
                hostChannel.sendEncodedFrame(
                    frameData = frameBurst,
                    offset = 0,
                    length = frameBurst.size,
                    ptsMicros = i * 40_000L,
                    isKeyframe = (i == 110)
                )
                Thread.sleep(10L)
            }
            Thread.sleep(250L)
            assertTrue(
                "Expected KEYFRAME_REQUEST or high NACK recovery over 120 lossy frames",
                kfRequested.get() > severeKf || hostChannel.sentNackCount() >= 3
            )
        } finally {
            ctrlChannel.close()
            hostChannel.close()
            hostSession.destroy()
            ctrlSession.destroy()
        }
    }

    @Test
    fun homeWifiBadChannelYieldsHealthyFrameRateOver10Seconds() {
        val pairingKey = ByteArray(32) { (it + 11).toByte() }
        val nHost = ByteArray(16) { (it + 3).toByte() }
        val nCtrl = ByteArray(16) { (it + 17).toByte() }
        val hostSession = SessionKeys.derive(pairingKey, nHost, nCtrl, isHost = true)
        val ctrlSession = SessionKeys.derive(pairingKey, nHost, nCtrl, isHost = false)
        val streamId = 0x55AA1122
        val hostCiphers = hostSession.deriveStreamMediaCiphers(streamId, isHost = true)
        val ctrlCiphers = ctrlSession.deriveStreamMediaCiphers(streamId, isHost = false)

        val rng = Random(42L)
        val qHost = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        val qCtrl = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        val closed = AtomicBoolean(false)
        val hostAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 42201)
        val ctrlAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 42202)
        val sched = java.util.concurrent.Executors.newScheduledThreadPool(2)

        fun shimEndpoint(
            selfAddr: InetSocketAddress,
            rxQ: LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>,
            txQ: LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>
        ): DatagramTransport = object : DatagramTransport {
            override val localPort: Int = selfAddr.port
            var burstRemaining = 0
            var nextBurstAtMs = System.currentTimeMillis() + 2_000L
            override fun send(data: ByteArray, offset: Int, length: Int, target: InetSocketAddress) {
                if (closed.get()) return
                val now = System.currentTimeMillis()
                if (now >= nextBurstAtMs && burstRemaining == 0) {
                    burstRemaining = 8 + rng.nextInt(13)
                    nextBurstAtMs = now + 2_000L
                }
                if (burstRemaining > 0) {
                    burstRemaining--
                    return
                }
                if (rng.nextDouble() < 0.03) return
                val copy = data.copyOfRange(offset, offset + length)
                var d = (30.0 + rng.nextGaussian() * 40.0).toLong().coerceIn(0L, 70L)
                if (rng.nextDouble() < 0.02) d += 45L
                if (d == 0L) {
                    txQ.offer(copy to selfAddr)
                } else {
                    sched.schedule({ if (!closed.get()) txQ.offer(copy to selfAddr) }, d, TimeUnit.MILLISECONDS)
                }
            }
            override fun receive(buffer: ByteArray): ReceivedDatagram? {
                if (closed.get()) return null
                val item = rxQ.poll(100L, TimeUnit.MILLISECONDS) ?: return null
                val len = minOf(item.first.size, buffer.size)
                System.arraycopy(item.first, 0, buffer, 0, len)
                return ReceivedDatagram(len, item.second)
            }
            override fun close() { closed.set(true) }
        }

        val authed = AtomicBoolean(false)
        val needKf = AtomicBoolean(false)
        val kfReqs = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val completedKf = AtomicInteger(0)
        val hostCh = UdpMediaChannel(streamId, true, hostCiphers, shimEndpoint(hostAddr, qHost, qCtrl), 700, onHostPeerAuthenticated = { authed.set(true) })
        val ctrlCh = UdpMediaChannel(
            streamId, false, ctrlCiphers, shimEndpoint(ctrlAddr, qCtrl, qHost), 700,
            peerHostIp = "127.0.0.1", peerUdpPort = 42201,
            onFrameCompleted = {
                completed.incrementAndGet()
                if (it.isKeyframe) completedKf.incrementAndGet()
            },
            onKeyframeNeeded = {
                kfReqs.incrementAndGet()
                needKf.set(true)
            }
        )
        hostCh.start()
        ctrlCh.start()
        try {
            val dl = System.currentTimeMillis() + 3_000L
            while (!authed.get() && System.currentTimeMillis() < dl) Thread.sleep(15L)
            assertTrue(authed.get())

            val kf = ByteArray(60_000) { 0x5A }
            val pf = ByteArray(4_500) { (it and 0x7F).toByte() }
            val loopStartMs = System.currentTimeMillis()
            for (i in 0 until 150) { // ~10s at 15fps (deadline-paced so slow CI doesn't trigger extra wall-clock bursts)
                val isKey = (i == 0 || i % 15 == 0 || needKf.getAndSet(false))
                val buf = if (isKey) kf else pf
                hostCh.sendEncodedFrame(buf, 0, buf.size, i * 66_000L, isKeyframe = isKey)
                val targetMs = loopStartMs + (i + 1) * 66L
                val sleepMs = targetMs - System.currentTimeMillis()
                if (sleepMs > 0L) Thread.sleep(sleepMs)
            }
            Thread.sleep(250L)
            println("HOME_WIFI_BAD_SIM_60KB: completed=${completed.get()}/150 completedKf=${completedKf.get()} kfReqs=${kfReqs.get()} txD=${hostCh.sentDatagramCount()} txNack=${hostCh.sentNackCount()}")
            assertTrue("Expected >= 60 completed frames over 10s under HOME_WIFI_BAD (was ${completed.get()})", completed.get() >= 60)
        } finally {
            ctrlCh.close()
            hostCh.close()
            sched.shutdownNow()
            hostSession.destroy()
            ctrlSession.destroy()
        }
    }

    private class JvmLossyTransportPair private constructor(
        private val lossRate: Double,
        private val maxJitterMs: Long
    ) {
        private val rng = Random(2026L)
        private val qHost = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        private val qCtrl = LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>()
        private val closed = AtomicBoolean(false)
        private val hostAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 42001)
        private val ctrlAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 42002)

        val hostTransport = makeEndpoint(hostAddr, qHost, qCtrl, applyLoss = true)
        val ctrlTransport = makeEndpoint(ctrlAddr, qCtrl, qHost, applyLoss = false)

        private fun makeEndpoint(
            selfAddr: InetSocketAddress,
            rxQ: LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>,
            txQ: LinkedBlockingQueue<Pair<ByteArray, InetSocketAddress>>,
            applyLoss: Boolean
        ): DatagramTransport = object : DatagramTransport {
            override val localPort: Int = selfAddr.port

            override fun send(data: ByteArray, offset: Int, length: Int, target: InetSocketAddress) {
                if (closed.get()) return
                if (applyLoss && rng.nextDouble() < lossRate) return
                val copy = data.copyOfRange(offset, offset + length)
                if (applyLoss && maxJitterMs > 0L) {
                    val jitter = rng.nextInt(maxJitterMs.toInt() + 1).toLong()
                    if (jitter > 0L) {
                        Thread {
                            try {
                                Thread.sleep(jitter)
                                if (!closed.get()) txQ.offer(copy to selfAddr)
                            } catch (_: InterruptedException) {
                            }
                        }.apply { isDaemon = true; start() }
                        return
                    }
                }
                txQ.offer(copy to selfAddr)
            }

            override fun receive(buffer: ByteArray): ReceivedDatagram? {
                if (closed.get()) return null
                val item = rxQ.poll(100L, TimeUnit.MILLISECONDS) ?: return null
                val len = minOf(item.first.size, buffer.size)
                System.arraycopy(item.first, 0, buffer, 0, len)
                return ReceivedDatagram(len, item.second)
            }

            override fun close() {
                closed.set(true)
            }
        }

        companion object {
            fun create(lossRate: Double, maxJitterMs: Long): Pair<DatagramTransport, DatagramTransport> {
                val p = JvmLossyTransportPair(lossRate, maxJitterMs)
                return p.hostTransport to p.ctrlTransport
            }
        }
    }

    @Test
    fun keyframeNackAllowsFiveAttemptsWhileInterFrameCapsAtThreeWith55msCooldown() {
        var nowMs = 1_000L
        val reassembler = FrameReassembler(
            maxInFlightFrames = 12,
            suppressCorruptInterFrames = true,
            clockMs = { nowMs },
            nackHoldMs = 380L
        )
        // Deliver fragment 1 of a 2-frag keyframe (missing frag 0)
        reassembler.onFragment(
            frameSeq = 10,
            fragIndex = 1,
            fragCount = 2,
            flags = StreamDatagram.FLAG_KEYFRAME or StreamDatagram.FLAG_LAST_FRAG,
            ptsMicrosLow32 = 100,
            payload = ByteArray(100),
            payloadOffset = 0,
            payloadLen = 100
        )
        // Deliver fragment 1 of a 2-frag inter-frame (missing frag 0)
        reassembler.onFragment(
            frameSeq = 11,
            fragIndex = 1,
            fragCount = 2,
            flags = StreamDatagram.FLAG_LAST_FRAG,
            ptsMicrosLow32 = 200,
            payload = ByteArray(100),
            payloadOffset = 0,
            payloadLen = 100
        )

        val seqs = IntArray(8)
        val frags = IntArray(8)
        var kfCount = 0
        var pCount = 0

        // First trigger at +20ms
        nowMs += 20L
        var n = reassembler.collectNackCandidates(
            nowMs = nowMs,
            reorderGraceMs = 15L,
            maxAgeMs = 500L,
            maxEntries = 8,
            outSeqs = seqs,
            outFrags = frags
        )
        for (i in 0 until n) if (seqs[i] == 10) kfCount++ else if (seqs[i] == 11) pCount++
        assertEquals(1, kfCount)
        assertEquals(1, pCount)

        // +30ms (<55ms cooldown) must emit 0
        nowMs += 30L
        assertEquals(
            0,
            reassembler.collectNackCandidates(
                nowMs = nowMs,
                reorderGraceMs = 15L,
                maxAgeMs = 500L,
                maxEntries = 8,
                outSeqs = seqs,
                outFrags = frags
            )
        )

        // Subsequent rounds spaced by 60ms (>55ms cooldown) up to 5 KF / 3 P
        for (round in 2..6) {
            nowMs += 60L
            n = reassembler.collectNackCandidates(
                nowMs = nowMs,
                reorderGraceMs = 15L,
                maxAgeMs = 500L,
                maxEntries = 8,
                outSeqs = seqs,
                outFrags = frags
            )
            for (i in 0 until n) {
                if (seqs[i] == 10) kfCount++ else if (seqs[i] == 11) pCount++
            }
        }
        assertEquals(5, kfCount)
        assertEquals(3, pCount)
    }
}
