package com.example.twinsync.crypto

import java.nio.charset.StandardCharsets

class StreamMediaCiphers(
    val sendCipher: PacketCipher,
    val recvCipher: PacketCipher
) {
    fun destroy() {
        sendCipher.destroy()
        recvCipher.destroy()
    }
}

/**
 * Per-session directional key schedule derived via HKDF-SHA256 from pairingKey and fresh nonces.
 * Distinct keys and 4-byte channel IDs prevent reflection and cross-channel nonce reuse.
 */
class SessionKeys(
    val ctrlSend: PacketCipher,
    val ctrlRecv: PacketCipher,
    val mediaC2HKey: ByteArray,
    val mediaH2CKey: ByteArray,
    val audioC2HKey: ByteArray,
    val audioH2CKey: ByteArray
) {
    @Volatile
    private var destroyed = false

    /**
     * Derives fresh per-stream directional AES-256-GCM ciphers from the session media keys
     * salted with [streamId], using a 256-entry sliding replay window for UDP datagrams.
     */
    @Synchronized
    fun deriveStreamMediaCiphers(streamId: Int, isHost: Boolean): StreamMediaCiphers {
        check(!destroyed) { "SessionKeys have been destroyed" }
        val salt = byteArrayOf(
            (streamId ushr 24).toByte(),
            (streamId ushr 16).toByte(),
            (streamId ushr 8).toByte(),
            streamId.toByte()
        )
        val c2hStreamKey = Hkdf.derive(mediaC2HKey, salt, INFO_STREAM_MEDIA_C2H, PacketCipher.KEY_BYTES)
        val h2cStreamKey = Hkdf.derive(mediaH2CKey, salt, INFO_STREAM_MEDIA_H2C, PacketCipher.KEY_BYTES)
        return try {
            val send = if (isHost) {
                PacketCipher(h2cStreamKey, CHANNEL_MEDIA_H2C, ReplayMode.SLIDING_WINDOW_256)
            } else {
                PacketCipher(c2hStreamKey, CHANNEL_MEDIA_C2H, ReplayMode.SLIDING_WINDOW_256)
            }
            val recv = if (isHost) {
                PacketCipher(c2hStreamKey, CHANNEL_MEDIA_C2H, ReplayMode.SLIDING_WINDOW_256)
            } else {
                PacketCipher(h2cStreamKey, CHANNEL_MEDIA_H2C, ReplayMode.SLIDING_WINDOW_256)
            }
            StreamMediaCiphers(send, recv)
        } finally {
            Hkdf.wipe(c2hStreamKey, h2cStreamKey, salt)
        }
    }

    /**
     * Derives fresh per-stream directional AES-256-GCM ciphers from the session audio keys
     * salted with [streamId], using a 256-entry sliding replay window for audio UDP datagrams.
     * Distinct keys and channel IDs ensure nonces cannot collide with video datagrams.
     */
    @Synchronized
    fun deriveStreamAudioCiphers(streamId: Int, isHost: Boolean): StreamMediaCiphers {
        check(!destroyed) { "SessionKeys have been destroyed" }
        val salt = byteArrayOf(
            (streamId ushr 24).toByte(),
            (streamId ushr 16).toByte(),
            (streamId ushr 8).toByte(),
            streamId.toByte()
        )
        val c2hAudioKey = Hkdf.derive(audioC2HKey, salt, INFO_STREAM_AUDIO_C2H, PacketCipher.KEY_BYTES)
        val h2cAudioKey = Hkdf.derive(audioH2CKey, salt, INFO_STREAM_AUDIO_H2C, PacketCipher.KEY_BYTES)
        return try {
            val send = if (isHost) {
                PacketCipher(h2cAudioKey, CHANNEL_AUDIO_H2C, ReplayMode.SLIDING_WINDOW_256)
            } else {
                PacketCipher(c2hAudioKey, CHANNEL_AUDIO_C2H, ReplayMode.SLIDING_WINDOW_256)
            }
            val recv = if (isHost) {
                PacketCipher(c2hAudioKey, CHANNEL_AUDIO_C2H, ReplayMode.SLIDING_WINDOW_256)
            } else {
                PacketCipher(h2cAudioKey, CHANNEL_AUDIO_H2C, ReplayMode.SLIDING_WINDOW_256)
            }
            StreamMediaCiphers(send, recv)
        } finally {
            Hkdf.wipe(c2hAudioKey, h2cAudioKey, salt)
        }
    }

    @Synchronized
    fun destroy() {
        destroyed = true
        ctrlSend.destroy()
        ctrlRecv.destroy()
        Hkdf.wipe(mediaC2HKey, mediaH2CKey, audioC2HKey, audioH2CKey)
    }

    companion object {
        const val CHANNEL_CTRL_C2H = 0x01010001
        const val CHANNEL_CTRL_H2C = 0x01020001
        const val CHANNEL_MEDIA_C2H = 0x02010001
        const val CHANNEL_MEDIA_H2C = 0x02020001
        const val CHANNEL_AUDIO_C2H = 0x03010001
        const val CHANNEL_AUDIO_H2C = 0x03020001

        private val INFO_CTRL_C2H = "twinsync/v1/ctrl/c2h".toByteArray(StandardCharsets.UTF_8)
        private val INFO_CTRL_H2C = "twinsync/v1/ctrl/h2c".toByteArray(StandardCharsets.UTF_8)
        private val INFO_MEDIA_C2H = "twinsync/v1/media/c2h".toByteArray(StandardCharsets.UTF_8)
        private val INFO_MEDIA_H2C = "twinsync/v1/media/h2c".toByteArray(StandardCharsets.UTF_8)
        private val INFO_STREAM_MEDIA_C2H = "twinsync/v1/stream/media/c2h".toByteArray(StandardCharsets.UTF_8)
        private val INFO_STREAM_MEDIA_H2C = "twinsync/v1/stream/media/h2c".toByteArray(StandardCharsets.UTF_8)
        private val INFO_STREAM_AUDIO_C2H = "twinsync/v1/stream/audio/c2h".toByteArray(StandardCharsets.UTF_8)
        private val INFO_STREAM_AUDIO_H2C = "twinsync/v1/stream/audio/h2c".toByteArray(StandardCharsets.UTF_8)
        private val INFO_AUDIO_C2H = "twinsync/v1/audio/c2h".toByteArray(StandardCharsets.UTF_8)
        private val INFO_AUDIO_H2C = "twinsync/v1/audio/h2c".toByteArray(StandardCharsets.UTF_8)

        fun derive(
            pairingKey: ByteArray,
            nonceHost: ByteArray,
            nonceController: ByteArray,
            isHost: Boolean,
            maxCounter: Long = PacketCipher.DEFAULT_MAX_COUNTER
        ): SessionKeys {
            val salt = ByteArray(nonceHost.size + nonceController.size)
            System.arraycopy(nonceHost, 0, salt, 0, nonceHost.size)
            System.arraycopy(nonceController, 0, salt, nonceHost.size, nonceController.size)

            val prk = Hkdf.extract(salt, pairingKey)
            val ctrlC2H = Hkdf.expand(prk, INFO_CTRL_C2H, PacketCipher.KEY_BYTES)
            val ctrlH2C = Hkdf.expand(prk, INFO_CTRL_H2C, PacketCipher.KEY_BYTES)
            val mediaC2H = Hkdf.expand(prk, INFO_MEDIA_C2H, PacketCipher.KEY_BYTES)
            val mediaH2C = Hkdf.expand(prk, INFO_MEDIA_H2C, PacketCipher.KEY_BYTES)
            val audioC2H = Hkdf.expand(prk, INFO_AUDIO_C2H, PacketCipher.KEY_BYTES)
            val audioH2C = Hkdf.expand(prk, INFO_AUDIO_H2C, PacketCipher.KEY_BYTES)

            return try {
                val sendCipher = if (isHost) {
                    PacketCipher(ctrlH2C, CHANNEL_CTRL_H2C, ReplayMode.STRICT_MONOTONIC, maxCounter)
                } else {
                    PacketCipher(ctrlC2H, CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC, maxCounter)
                }
                val recvCipher = if (isHost) {
                    PacketCipher(ctrlC2H, CHANNEL_CTRL_C2H, ReplayMode.STRICT_MONOTONIC, maxCounter)
                } else {
                    PacketCipher(ctrlH2C, CHANNEL_CTRL_H2C, ReplayMode.STRICT_MONOTONIC, maxCounter)
                }
                SessionKeys(
                    ctrlSend = sendCipher,
                    ctrlRecv = recvCipher,
                    mediaC2HKey = mediaC2H,
                    mediaH2CKey = mediaH2C,
                    audioC2HKey = audioC2H,
                    audioH2CKey = audioH2C
                )
            } finally {
                Hkdf.wipe(prk, salt, ctrlC2H, ctrlH2C)
            }
        }
    }
}
