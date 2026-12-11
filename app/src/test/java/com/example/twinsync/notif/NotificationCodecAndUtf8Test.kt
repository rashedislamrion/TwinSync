package com.example.twinsync.notif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

class NotificationCodecAndUtf8Test {

    @Test
    fun allProtocolMessagesRoundTripAndStayUnder2Kb() {
        val posted = NotifPostedMessage(
            hostNotifId = 42,
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "বাংলা বার্তা 👋",
            body = "ব্যাংক OTP: 849-201 🚀",
            timeMs = 1_731_880_000_000L,
            flags = NotifTypes.FLAG_HAS_REPLY or NotifTypes.FLAG_IS_CALL
        )
        val encodedPosted = posted.encode()
        assertTrue(encodedPosted.size < 2048)
        assertEquals(posted, NotifPostedMessage.decode(encodedPosted))

        val removed = NotifRemovedMessage(42)
        assertEquals(removed, NotifRemovedMessage.decode(removed.encode()))

        val action = NotifActionMessage(42, NotifTypes.ACTION_REPLY, "ঠিক আছে 👍")
        val encodedAction = action.encode()
        assertTrue(encodedAction.size < 2048)
        assertEquals(action, NotifActionMessage.decode(encodedAction))

        val ack = NotifAckMessage(42, NotifTypes.ACK_OK)
        assertEquals(ack, NotifAckMessage.decode(ack.encode()))

        val mute = MuteAppMessage("com.example.noisy")
        assertEquals(mute, MuteAppMessage.decode(mute.encode()))
    }

    @Test
    fun maxSizedPacketStrictlyUnder2Kb() {
        val hugePosted = NotifPostedMessage(
            hostNotifId = Int.MAX_VALUE,
            pkg = "p".repeat(500),
            appName = "অ".repeat(200),
            title = "🎉".repeat(200),
            body = "বাংলা এবং ইমোজি 🚀 ".repeat(200),
            timeMs = Long.MAX_VALUE,
            flags = 0x07
        )
        val wire = hugePosted.encode()
        assertTrue("Encoded size ${wire.size} must be < 2048", wire.size < 2048)

        val decoded = NotifPostedMessage.decode(wire)
        assertTrue(decoded.pkg.toByteArray(StandardCharsets.UTF_8).size <= Utf8Truncator.MAX_PKG_BYTES)
        assertTrue(decoded.appName.toByteArray(StandardCharsets.UTF_8).size <= Utf8Truncator.MAX_APP_NAME_BYTES)
        assertTrue(decoded.title.toByteArray(StandardCharsets.UTF_8).size <= Utf8Truncator.MAX_TITLE_BYTES)
        assertTrue(decoded.body.toByteArray(StandardCharsets.UTF_8).size <= Utf8Truncator.MAX_BODY_BYTES)
        assertValidUtf16AndUtf8(decoded.appName)
        assertValidUtf16AndUtf8(decoded.title)
        assertValidUtf16AndUtf8(decoded.body)
    }

    @Test
    fun utf8TruncationPreservesBanglaAndEmojiBoundaries() {
        val bangla = "বাংলাদেশআমারসোনারবাংলা" // 3 bytes per char
        val emojis = "👋🚀🎉🔥💯✅📱🔒" // 4 bytes (surrogate pair) per emoji
        val mixed = "Hi বাংলা 👋 OTP 123 🚀 শেষ!"

        for (limit in 0..40) {
            for (input in listOf(bangla, emojis, mixed)) {
                val truncated = Utf8Truncator.truncate(input, limit)
                val bytes = truncated.toByteArray(StandardCharsets.UTF_8)
                assertTrue("Exceeded limit $limit: got ${bytes.size}", bytes.size <= limit)
                assertValidUtf16AndUtf8(truncated)
            }
        }
    }

    private fun assertValidUtf16AndUtf8(s: String) {
        // Check no dangling UTF-16 surrogates
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue("Unpaired high surrogate at $i", i + 1 < s.length && Character.isLowSurrogate(s[i + 1]))
                i += 2
            } else {
                assertFalse("Unpaired low surrogate at $i", Character.isLowSurrogate(c))
                i++
            }
        }
        // Strict UTF-8 round-trip decode check
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
        assertEquals(s, decoded)
    }
}
