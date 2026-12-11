package com.example.twinsync.notif

import android.content.Context
import android.content.SharedPreferences
import com.example.twinsync.ui.model.DeviceRole

data class RecentHostEntry(
    val host: String,
    val port: Int,
    val name: String
)

/**
 * Bounded store of muted package names (max 50 package names; zero notification content ever stored).
 */
interface MuteStore {
    fun mute(pkg: String)
    fun unmute(pkg: String)
    fun isMuted(pkg: String): Boolean
    fun list(): Set<String>
    fun clear()

    companion object {
        const val MAX_MUTED_PACKAGES = 50
    }
}

class InMemoryMuteStore : MuteStore {
    private val muted = LinkedHashSet<String>()

    @Synchronized
    override fun mute(pkg: String) {
        val clean = pkg.trim()
        if (clean.isEmpty()) return
        muted.remove(clean)
        while (muted.size >= MuteStore.MAX_MUTED_PACKAGES) {
            val oldest = muted.first()
            muted.remove(oldest)
        }
        muted.add(clean)
    }

    @Synchronized
    override fun unmute(pkg: String) {
        muted.remove(pkg.trim())
    }

    @Synchronized
    override fun isMuted(pkg: String): Boolean = muted.contains(pkg)

    @Synchronized
    override fun list(): Set<String> = LinkedHashSet(muted)

    @Synchronized
    override fun clear() {
        muted.clear()
    }
}

/**
 * Tiny SharedPreferences persistence storing ONLY:
 * - Last-used role (CONTROLLER / HOST_STANDBY)
 * - Muted package names (ordered, max 50)
 * - Hide message text on controller boolean (default false)
 *
 * Notification titles, bodies, and app content are NEVER persisted here or anywhere on disk.
 */
class TwinSyncPrefs(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME
) : MuteStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    @Synchronized
    fun getLastRole(): DeviceRole {
        val raw = prefs.getString(KEY_LAST_ROLE, null)
        return if (raw == ROLE_HOST) DeviceRole.HOST_STANDBY else DeviceRole.CONTROLLER
    }

    @Synchronized
    fun setLastRole(role: DeviceRole) {
        val value = if (role == DeviceRole.HOST_STANDBY) ROLE_HOST else ROLE_CONTROLLER
        prefs.edit().putString(KEY_LAST_ROLE, value).apply()
    }

    @Synchronized
    fun isHideMessageText(): Boolean = prefs.getBoolean(KEY_HIDE_MESSAGE_TEXT, false)

    @Synchronized
    fun setHideMessageText(hide: Boolean) {
        prefs.edit().putBoolean(KEY_HIDE_MESSAGE_TEXT, hide).apply()
    }

    @Synchronized
    fun isRemoteControlAllowed(): Boolean = prefs.getBoolean(KEY_REMOTE_CONTROL_ALLOWED, true)

    @Synchronized
    fun setRemoteControlAllowed(allowed: Boolean) {
        prefs.edit().putBoolean(KEY_REMOTE_CONTROL_ALLOWED, allowed).apply()
    }

    @Synchronized
    fun isTouchSafeMode(): Boolean = prefs.getBoolean(KEY_TOUCH_SAFE_MODE, false)

    @Synchronized
    fun setTouchSafeMode(safe: Boolean) {
        prefs.edit().putBoolean(KEY_TOUCH_SAFE_MODE, safe).apply()
    }

    @Synchronized
    fun isDeviceAudioEnabled(): Boolean = prefs.getBoolean(KEY_DEVICE_AUDIO_ENABLED, true)

    @Synchronized
    fun setDeviceAudioEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DEVICE_AUDIO_ENABLED, enabled).apply()
    }

    @Synchronized
    fun wasHostAudioPrompted(): Boolean = prefs.getBoolean(KEY_HOST_AUDIO_PROMPTED, false)

    @Synchronized
    fun setHostAudioPrompted(prompted: Boolean) {
        prefs.edit().putBoolean(KEY_HOST_AUDIO_PROMPTED, prompted).apply()
    }

    @Synchronized
    override fun mute(pkg: String) {
        val clean = Utf8Truncator.truncate(pkg.trim(), Utf8Truncator.MAX_PKG_BYTES)
        if (clean.isEmpty() || clean.contains('\n')) return
        val ordered = readOrderedMuted().toMutableList()
        ordered.remove(clean)
        while (ordered.size >= MuteStore.MAX_MUTED_PACKAGES) {
            ordered.removeAt(0)
        }
        ordered.add(clean)
        prefs.edit().putString(KEY_MUTED_PACKAGES, ordered.joinToString("\n")).apply()
    }

    @Synchronized
    override fun unmute(pkg: String) {
        val ordered = readOrderedMuted().toMutableList()
        if (ordered.remove(pkg.trim())) {
            prefs.edit().putString(KEY_MUTED_PACKAGES, ordered.joinToString("\n")).apply()
        }
    }

    @Synchronized
    override fun isMuted(pkg: String): Boolean = readOrderedMuted().contains(pkg)

    @Synchronized
    override fun list(): Set<String> = LinkedHashSet(readOrderedMuted())

    @Synchronized
    override fun clear() {
        prefs.edit().remove(KEY_MUTED_PACKAGES).apply()
    }

    @Synchronized
    fun clearRecentHosts() {
        prefs.edit().remove(KEY_RECENT_HOSTS).apply()
    }

    @Synchronized
    fun addRecentHost(host: String, port: Int, name: String) {
        val cleanHost = host.trim().replace("\t", "").replace("\n", "")
        if (cleanHost.isEmpty() || port !in 1..65535) return
        val cleanName = name.trim().replace("\t", " ").replace("\n", " ").ifEmpty { cleanHost }
        val existing = getRecentHosts().filterNot { it.host == cleanHost && it.port == port }.toMutableList()
        existing.add(0, RecentHostEntry(cleanHost, port, cleanName))
        val trimmed = existing.take(MAX_RECENT_HOSTS)
        val encoded = trimmed.joinToString("\n") { "${it.host}\t${it.port}\t${it.name}" }
        prefs.edit().putString(KEY_RECENT_HOSTS, encoded).apply()
    }

    @Synchronized
    fun getRecentHosts(): List<RecentHostEntry> {
        val raw = prefs.getString(KEY_RECENT_HOSTS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 2) return@mapNotNull null
            val h = parts[0].trim()
            val p = parts[1].trim().toIntOrNull() ?: return@mapNotNull null
            val n = parts.getOrNull(2)?.trim()?.ifEmpty { h } ?: h
            if (h.isEmpty() || p !in 1..65535) null else RecentHostEntry(h, p, n)
        }.take(MAX_RECENT_HOSTS)
    }

    private fun readOrderedMuted(): List<String> {
        val raw = prefs.getString(KEY_MUTED_PACKAGES, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').filter { it.isNotBlank() }
    }

    companion object {
        private const val DEFAULT_PREFS_NAME = "twinsync_prefs"
        private const val KEY_LAST_ROLE = "last_role"
        private const val KEY_MUTED_PACKAGES = "muted_packages"
        private const val KEY_HIDE_MESSAGE_TEXT = "hide_message_text"
        private const val KEY_REMOTE_CONTROL_ALLOWED = "remote_control_allowed"
        private const val KEY_TOUCH_SAFE_MODE = "touch_safe_mode"
        private const val KEY_DEVICE_AUDIO_ENABLED = "device_audio_enabled"
        private const val KEY_HOST_AUDIO_PROMPTED = "host_audio_prompted"
        private const val KEY_RECENT_HOSTS = "recent_hosts"
        private const val MAX_RECENT_HOSTS = 3
        private const val ROLE_CONTROLLER = "CONTROLLER"
        private const val ROLE_HOST = "HOST"
    }
}
