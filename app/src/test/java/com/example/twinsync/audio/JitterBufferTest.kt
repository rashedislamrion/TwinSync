package com.example.twinsync.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {

    @Test
    fun testSequentialPlayout() {
        val jb = JitterBuffer(initialTargetDelayMs = 60L, frameDurationMs = 20L)

        val data1 = byteArrayOf(1, 2)
        val data2 = byteArrayOf(3, 4)
        val data3 = byteArrayOf(5, 6)

        // Push 3 frames at 0ms, 20ms, 40ms arrival
        jb.push(audioSeq = 1, ptsMicros = 0L, data = data1, arrivalTimeMs = 1000L)
        jb.push(audioSeq = 2, ptsMicros = 20_000L, data = data2, arrivalTimeMs = 1020L)
        jb.push(audioSeq = 3, ptsMicros = 40_000L, data = data3, arrivalTimeMs = 1040L)

        assertEquals(3, jb.size())

        // At t=1030ms (before target delay 1000+60=1060ms), poll returns null (jitter absorption)
        assertNull(jb.poll(1030L))

        // At t=1060ms, frame 1 is ready
        val p1 = jb.poll(1060L)
        assertNotNull(p1)
        assertEquals(1, p1!!.audioSeq)

        // At t=1080ms, frame 2 is ready
        val p2 = jb.poll(1080L)
        assertNotNull(p2)
        assertEquals(2, p2!!.audioSeq)

        // At t=1100ms, frame 3 is ready
        val p3 = jb.poll(1100L)
        assertNotNull(p3)
        assertEquals(3, p3!!.audioSeq)

        assertEquals(3, jb.totalPlayed)
        assertEquals(0, jb.size())
    }

    @Test
    fun testReorderingOfOutOfOrderPackets() {
        val jb = JitterBuffer(initialTargetDelayMs = 60L, frameDurationMs = 20L)

        // Arrive out of order: seq 1, seq 3, then seq 2
        jb.push(audioSeq = 1, ptsMicros = 0L, data = byteArrayOf(1), arrivalTimeMs = 1000L)
        jb.push(audioSeq = 3, ptsMicros = 40_000L, data = byteArrayOf(3), arrivalTimeMs = 1010L)
        jb.push(audioSeq = 2, ptsMicros = 20_000L, data = byteArrayOf(2), arrivalTimeMs = 1020L)

        // Playout starts at 1060ms
        val p1 = jb.poll(1060L)
        assertEquals(1, p1?.audioSeq)

        val p2 = jb.poll(1080L)
        assertEquals(2, p2?.audioSeq)

        val p3 = jb.poll(1100L)
        assertEquals(3, p3?.audioSeq)
    }

    @Test
    fun testOverflowCatchUp() {
        // maxDelay = 200 ms => max 10 packets of 20 ms
        val jb = JitterBuffer(
            initialTargetDelayMs = 60L,
            maxDelayMs = 200L,
            frameDurationMs = 20L
        )

        // Push 15 packets in burst
        for (seq in 1..15) {
            jb.push(
                audioSeq = seq,
                ptsMicros = (seq - 1) * 20_000L,
                data = byteArrayOf(seq.toByte()),
                arrivalTimeMs = 1000L
            )
        }

        // Buffer should have dropped oldest 5 packets to stay <= 10 packets (200 ms)
        assertEquals(10, jb.size())
        assertEquals(5, jb.overflowDropped)

        // Remaining packets start from seq=6
        val firstOut = jb.poll(1200L)
        assertEquals(6, firstOut?.audioSeq)
    }

    @Test
    fun testLatePacketDrop() {
        val jb = JitterBuffer(initialTargetDelayMs = 60L, frameDurationMs = 20L)

        // Establish clock at 1000ms (scheduled playout 1060ms)
        jb.push(audioSeq = 1, ptsMicros = 0L, data = byteArrayOf(1), arrivalTimeMs = 1000L)

        // Poll frame 1 at 1060ms
        jb.poll(1060L)

        // A very late packet (seq=2, pts=20ms, scheduled for 1080ms) arrives at t=1200ms
        val accepted = jb.push(
            audioSeq = 2,
            ptsMicros = 20_000L,
            data = byteArrayOf(2),
            arrivalTimeMs = 1200L
        )

        assertEquals(false, accepted)
        assertEquals(1, jb.lateDropped)
    }

    @Test
    fun testUnderrunCounting() {
        val jb = JitterBuffer(initialTargetDelayMs = 60L, frameDurationMs = 20L)

        jb.push(audioSeq = 1, ptsMicros = 0L, data = byteArrayOf(1), arrivalTimeMs = 1000L)
        jb.poll(1060L) // Consumes seq 1

        // Poll when empty -> underrun
        assertNull(jb.poll(1080L))
        assertEquals(1, jb.underruns)

        assertNull(jb.poll(1100L))
        assertEquals(2, jb.underruns)
    }

    @Test
    fun testFadeOutSilenceGeneration() {
        // Test silence with fade from sample 1000
        val pcm = JitterBuffer.generateSilenceWithFade(lastPcmSample = 1000, frameDurationMs = 20)
        assertEquals(960 * 4, pcm.size) // 48kHz * 20ms = 960 stereo samples * 4 bytes = 3840 bytes

        // First sample should be close to 1000
        val s0 = (pcm[0].toInt() and 0xFF) or ((pcm[1].toInt()) shl 8)
        assertTrue(s0 in 900..1000)

        // 64th sample and beyond should be 0
        val sLast = (pcm[3838].toInt() and 0xFF) or ((pcm[3839].toInt()) shl 8)
        assertEquals(0, sLast)
    }

    @Test
    fun testMuteGapResyncDoesNotDropResumedPackets() {
        val jb = JitterBuffer(initialTargetDelayMs = 60L, frameDurationMs = 20L)

        // Initial packet at t=1000ms
        assertTrue(jb.push(audioSeq = 1, ptsMicros = 0L, data = byteArrayOf(1), arrivalTimeMs = 1000L))
        assertNotNull(jb.poll(1060L))

        // Simulate 3-second mute gap (> 500 ms) where Host clock also drifts slightly behind arrival
        assertTrue(jb.push(audioSeq = 2, ptsMicros = 2_800_000L, data = byteArrayOf(2), arrivalTimeMs = 4000L))
        assertEquals(0, jb.lateDropped)
        assertNotNull(jb.poll(4060L))
    }

    @Test
    fun testClockSkewResyncPreventsPermanentStarvation() {
        val jb = JitterBuffer(initialTargetDelayMs = 60L, frameDurationMs = 20L)

        // Simulate 5 minutes (15,000 packets) where Controller wall arrival runs +0.25% slower than Host PTS (+750ms drift)
        for (i in 0 until 15_000) {
            val ptsUs = i * 20_000L
            val arrivalMs = 1000L + (i * 20.05).toLong()
            jb.push(audioSeq = i, ptsMicros = ptsUs, data = byteArrayOf(1), arrivalTimeMs = arrivalMs)
            jb.poll(arrivalMs + 60L)
        }

        // Only the small threshold batches (~5 packets) drop on rare rebases; nearly all 15,000 frames play
        assertTrue("Expected >14900 played despite +750ms cumulative skew, got ${jb.totalPlayed}", jb.totalPlayed > 14_900)
    }

    @Test
    fun testPositiveClockSkewPreventsOverflowStarvation() {
        val jb = JitterBuffer(initialTargetDelayMs = 60L, frameDurationMs = 20L)

        // Simulate AAC-style PTS advancing faster than Controller wall arrival (e.g., 21.333 ms PTS per 20 ms arrival)
        for (i in 0 until 2_000) {
            val ptsUs = i * 21_333L
            val arrivalMs = 1000L + (i * 20L)
            jb.push(audioSeq = i, ptsMicros = ptsUs, data = byteArrayOf(1), arrivalTimeMs = arrivalMs)
            jb.poll(arrivalMs + 60L)
        }

        assertTrue("Expected >=1990 played despite fast sender PTS skew, got ${jb.totalPlayed}", jb.totalPlayed >= 1990)
        assertTrue("Expected zero/minimal overflow drops, got ${jb.overflowDropped}", jb.overflowDropped <= 5)
    }
}
