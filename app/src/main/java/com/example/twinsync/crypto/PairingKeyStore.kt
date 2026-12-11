package com.example.twinsync.crypto

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PairedPeer(
    val deviceId: String,
    val displayName: String,
    val lastHost: String? = null,
    val lastPort: Int = 0,
    val pairedAtEpochMs: Long = 0L
)

interface PeerKeyStore {
    fun save(peer: PairedPeer, pairingKey: ByteArray)
    fun load(peerId: String): Pair<PairedPeer, ByteArray>?
    fun list(): List<PairedPeer>
    fun forget(peerId: String)
    fun updateEndpoint(peerId: String, host: String, port: Int)
    fun localDeviceId(): String

    companion object {
        const val MAX_PEERS = 4
    }
}

/**
 * Hardware-backed Android Keystore wrapper for pairing keys.
 * Wraps each 32-byte pairingKey using a non-exportable AES-256-GCM Keystore master key
 * and persists only the wrapped blob + peer metadata in a tiny private SharedPreferences file.
 * Plaintext keys are never written to disk or logged, and temporary byte arrays are zeroed.
 */
class PairingKeyStore(
    context: Context,
    private val prefsName: String = DEFAULT_PREFS_NAME,
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : PeerKeyStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    @Synchronized
    override fun localDeviceId(): String {
        val existing = prefs.getString(KEY_LOCAL_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_LOCAL_DEVICE_ID, hex).apply()
        return hex
    }

    @Synchronized
    override fun save(peer: PairedPeer, pairingKey: ByteArray) {
        require(pairingKey.size == PairingProtocol.PAIRING_KEY_LEN) {
            "pairingKey must be ${PairingProtocol.PAIRING_KEY_LEN} bytes"
        }

        val editor = prefs.edit()
        val ids = readPeerIds().toMutableList()
        ids.remove(peer.deviceId)
        while (ids.size >= PeerKeyStore.MAX_PEERS) {
            val evicted = ids.removeAt(0)
            removePeerKeys(evicted, editor)
        }
        ids.add(peer.deviceId)

        val wrapped = wrapKey(pairingKey, peer.deviceId)
        val encodedBlob = Base64.encodeToString(wrapped, Base64.NO_WRAP)

        editor
            .putString(KEY_PEER_IDS, ids.joinToString(","))
            .putString(keyBlob(peer.deviceId), encodedBlob)
            .putString(keyName(peer.deviceId), peer.displayName.take(64))
            .putString(keyHost(peer.deviceId), peer.lastHost)
            .putInt(keyPort(peer.deviceId), peer.lastPort)
            .putLong(keyTimestamp(peer.deviceId), peer.pairedAtEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis())
            .apply()
    }

    @Synchronized
    override fun load(peerId: String): Pair<PairedPeer, ByteArray>? {
        val encodedBlob = prefs.getString(keyBlob(peerId), null) ?: return null
        val displayName = prefs.getString(keyName(peerId), null) ?: return null
        val lastHost = prefs.getString(keyHost(peerId), null)
        val lastPort = prefs.getInt(keyPort(peerId), 0)
        val pairedAt = prefs.getLong(keyTimestamp(peerId), 0L)

        val wrapped = try {
            Base64.decode(encodedBlob, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return null
        }

        val plainKey = try {
            unwrapKey(wrapped, peerId)
        } catch (_: Exception) {
            return null
        }
        val peer = PairedPeer(
            deviceId = peerId,
            displayName = displayName,
            lastHost = lastHost,
            lastPort = lastPort,
            pairedAtEpochMs = pairedAt
        )
        return peer to plainKey
    }

    @Synchronized
    override fun list(): List<PairedPeer> {
        return readPeerIds().mapNotNull { id ->
            val name = prefs.getString(keyName(id), null) ?: return@mapNotNull null
            PairedPeer(
                deviceId = id,
                displayName = name,
                lastHost = prefs.getString(keyHost(id), null),
                lastPort = prefs.getInt(keyPort(id), 0),
                pairedAtEpochMs = prefs.getLong(keyTimestamp(id), 0L)
            )
        }
    }

    @Synchronized
    override fun updateEndpoint(peerId: String, host: String, port: Int) {
        if (!readPeerIds().contains(peerId)) return
        prefs.edit()
            .putString(keyHost(peerId), host)
            .putInt(keyPort(peerId), port)
            .apply()
    }

    @Synchronized
    override fun forget(peerId: String) {
        val ids = readPeerIds().toMutableList()
        ids.remove(peerId)
        val editor = prefs.edit().putString(KEY_PEER_IDS, ids.joinToString(","))
        removePeerKeys(peerId, editor)
        editor.apply()
    }

    private fun readPeerIds(): List<String> {
        val raw = prefs.getString(KEY_PEER_IDS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(',').filter { it.isNotBlank() }
    }

    private fun removePeerKeys(peerId: String, editor: SharedPreferences.Editor) {
        editor.remove(keyBlob(peerId))
            .remove(keyName(peerId))
            .remove(keyHost(peerId))
            .remove(keyPort(peerId))
            .remove(keyTimestamp(peerId))
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey)?.let { return it }

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun wrapKey(plainKey: ByteArray, peerId: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        cipher.updateAAD(peerId.toByteArray(StandardCharsets.UTF_8))
        val ciphertext = cipher.doFinal(plainKey)
        val iv = cipher.iv
        val out = ByteArray(1 + iv.size + ciphertext.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)
        return out
    }

    private fun unwrapKey(wrapped: ByteArray, peerId: String): ByteArray {
        if (wrapped.size < 2) throw IllegalArgumentException("Corrupt wrapped key")
        val ivLen = wrapped[0].toInt() and 0xFF
        if (ivLen <= 0 || wrapped.size <= 1 + ivLen) {
            throw IllegalArgumentException("Invalid wrapped key IV")
        }
        val iv = wrapped.copyOfRange(1, 1 + ivLen)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
        cipher.updateAAD(peerId.toByteArray(StandardCharsets.UTF_8))
        return cipher.doFinal(wrapped, 1 + ivLen, wrapped.size - 1 - ivLen)
    }

    private fun keyBlob(id: String) = "peer_${id}_blob"
    private fun keyName(id: String) = "peer_${id}_name"
    private fun keyHost(id: String) = "peer_${id}_host"
    private fun keyPort(id: String) = "peer_${id}_port"
    private fun keyTimestamp(id: String) = "peer_${id}_ts"

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_PREFS_NAME = "twinsync_peers"
        private const val DEFAULT_KEY_ALIAS = "twinsync_pairing_master_v1"
        private const val KEY_PEER_IDS = "peer_ids"
        private const val KEY_LOCAL_DEVICE_ID = "local_device_id"
    }
}

/**
 * In-memory PeerKeyStore for JVM unit tests.
 */
class InMemoryPeerKeyStore(
    private val deviceId: String = generateRandomDeviceId()
) : PeerKeyStore {

    private data class Entry(val peer: PairedPeer, val key: ByteArray)

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    override fun save(peer: PairedPeer, pairingKey: ByteArray) {
        require(pairingKey.size == PairingProtocol.PAIRING_KEY_LEN)
        entries.remove(peer.deviceId)?.let { Hkdf.wipe(it.key) }
        while (entries.size >= PeerKeyStore.MAX_PEERS) {
            val oldestKey = entries.keys.first()
            entries.remove(oldestKey)?.let { Hkdf.wipe(it.key) }
        }
        entries[peer.deviceId] = Entry(peer, pairingKey.copyOf())
    }

    @Synchronized
    override fun load(peerId: String): Pair<PairedPeer, ByteArray>? {
        val entry = entries[peerId] ?: return null
        return entry.peer to entry.key.copyOf()
    }

    @Synchronized
    override fun list(): List<PairedPeer> = entries.values.map { it.peer }

    @Synchronized
    override fun updateEndpoint(peerId: String, host: String, port: Int) {
        val existing = entries[peerId] ?: return
        entries[peerId] = existing.copy(
            peer = existing.peer.copy(lastHost = host, lastPort = port)
        )
    }

    @Synchronized
    override fun forget(peerId: String) {
        entries.remove(peerId)?.let { Hkdf.wipe(it.key) }
    }

    override fun localDeviceId(): String = deviceId

    @Synchronized
    fun clear() {
        entries.values.forEach { Hkdf.wipe(it.key) }
        entries.clear()
    }

    companion object {
        fun generateRandomDeviceId(): String {
            val b = ByteArray(12)
            SecureRandom().nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }
    }
}
