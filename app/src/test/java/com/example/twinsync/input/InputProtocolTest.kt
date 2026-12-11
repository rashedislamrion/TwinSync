package com.example.twinsync.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class InputProtocolTest {

    @Test
    fun testInputCapsRoundTrip() {
        val original = InputCapsMessage(
            accessibilityConnected = true,
            remoteControlAllowed = true,
            canPerformGestures = true,
            maxPointers = 2,
            textInputSupported = true
        )
        val encoded = original.encode()
        assertTrue("Encoded size must be < 1 KB", encoded.size < 1024)

        val decoded = InputCapsMessage.decode(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun testTapMessageRoundTripAndClamping() {
        val original = TapMessage(
            streamId = 12345,
            configGeneration = 3,
            nx = 32768,
            ny = 49152,
            pressMs = 85,
            count = 2
        )
        val encoded = original.encode()
        assertTrue("Encoded size must be < 1 KB", encoded.size < 1024)

        val decoded = TapMessage.decode(encoded)
        assertEquals(original, decoded)

        // Clamping checks
        val clamped = TapMessage(
            streamId = 1,
            configGeneration = 1,
            nx = -5,
            ny = 70000,
            pressMs = 5000,
            count = 10
        )
        val decodedClamped = TapMessage.decode(clamped.encode())
        assertEquals(0, decodedClamped.nx)
        assertEquals(65535, decodedClamped.ny)
        assertEquals(2000, decodedClamped.pressMs)
        assertEquals(2, decodedClamped.count)
    }

    @Test
    fun testLongPressTapPreserved() {
        val longPress = TapMessage(
            streamId = 1,
            configGeneration = 1,
            nx = 10000,
            ny = 20000,
            pressMs = 650,
            count = 1
        )
        val decoded = TapMessage.decode(longPress.encode())
        assertEquals(650, decoded.pressMs)
    }

    @Test
    fun testStrokeMessageRoundTrip() {
        val samples = listOf(
            StrokeSample(
                dtMs = 0,
                pointers = listOf(StrokePointer(1000, 2000), StrokePointer(5000, 6000))
            ),
            StrokeSample(
                dtMs = 16,
                pointers = listOf(StrokePointer(1100, 2100), StrokePointer(4900, 5900))
            ),
            StrokeSample(
                dtMs = 32,
                pointers = listOf(StrokePointer(1200, 2200), StrokePointer(4800, 5800))
            )
        )
        val original = StrokeMessage(
            streamId = 9999,
            configGeneration = 7,
            gestureId = 42,
            phase = StrokePhase.MOVE,
            pointerCount = 2,
            samples = samples
        )
        val encoded = original.encode()
        assertTrue("Encoded size must be < 1 KB", encoded.size < 1024)

        val decoded = StrokeMessage.decode(encoded)
        assertEquals(original.streamId, decoded.streamId)
        assertEquals(original.configGeneration, decoded.configGeneration)
        assertEquals(original.gestureId, decoded.gestureId)
        assertEquals(original.phase, decoded.phase)
        assertEquals(original.pointerCount, decoded.pointerCount)
        assertEquals(original.samples.size, decoded.samples.size)
        for (i in samples.indices) {
            assertEquals(samples[i].dtMs, decoded.samples[i].dtMs)
            assertEquals(samples[i].pointers, decoded.samples[i].pointers)
        }
    }

    @Test
    fun testKeyMessageRoundTrip() {
        for (action in KeyAction.entries) {
            val msg = KeyMessage(action)
            val enc = msg.encode()
            assertTrue(enc.size < 1024)
            val dec = KeyMessage.decode(enc)
            assertEquals(action, dec.action)
        }
    }

    @Test
    fun testTextMessageRoundTripWithBanglaAndEmoji() {
        val banglaAndEmoji = "হ্যালো ওয়ার্ল্ড! 🚀🇧🇩 TwinSync বাংলা টাইপিং টেস্ট"
        val msg = TextMessage(TextMode.APPEND, banglaAndEmoji)
        val enc = msg.encode()
        assertTrue(enc.size < 1024)
        val dec = TextMessage.decode(enc)
        assertEquals(TextMode.APPEND, dec.mode)
        assertEquals(banglaAndEmoji, dec.text)

        // Oversized text truncation <= 512 bytes
        val large = "A".repeat(1000)
        val msgLarge = TextMessage(TextMode.REPLACE_ALL, large)
        val decLarge = TextMessage.decode(msgLarge.encode())
        assertTrue(decLarge.text.toByteArray(Charsets.UTF_8).size <= 512)
    }

    @Test
    fun testInputAckRoundTrip() {
        for (reason in InputRejectReason.entries) {
            val original = InputAckMessage(
                injectedCount = 150,
                cancelledCount = 2,
                avgDispatchLatencyMs = 8,
                rejectedCount = 5,
                reason = reason
            )
            val enc = original.encode()
            assertTrue(enc.size < 1024)
            val dec = InputAckMessage.decode(enc)
            assertEquals(original, dec)
        }
    }

    @Test
    fun test10000MalformedFuzzNeverCrashes() {
        val rnd = Random(1337)
        for (i in 0 until 10_000) {
            val len = rnd.nextInt(256)
            val garbage = ByteArray(len)
            rnd.nextBytes(garbage)

            try {
                InputCapsMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                TapMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                StrokeMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                KeyMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                TextMessage.decode(garbage)
            } catch (_: Exception) {}

            try {
                InputAckMessage.decode(garbage)
            } catch (_: Exception) {}
        }
    }
}
