package com.example.twinsync.notif

/**
 * Pure Kotlin notification filtering, coalescing, and deduplication engine.
 * Free of Android framework dependencies so every rule is deterministically unit-tested on JVM.
 */
data class NotificationCandidate(
    val key: String,
    val pkg: String,
    val title: String,
    val body: String,
    val category: String?,
    val isOngoing: Boolean,
    val isForegroundService: Boolean,
    val isGroupSummary: Boolean,
    val isLocalOnly: Boolean,
    val debugBypassOwnPackage: Boolean = false
)

data class FilterDecision(
    val allow: Boolean,
    val isCall: Boolean,
    val dropReason: String? = null
)

class NotificationFilter(
    private val ownPackage: String,
    private val isMuted: (pkg: String) -> Boolean,
    private val coalesceWindowMs: Long = DEFAULT_COALESCE_WINDOW_MS
) {
    private data class RecentEntry(
        val lastForwardedMs: Long,
        val contentHash: Int
    )

    // Bounded LRU map (max 64 entries) to avoid unbounded memory growth
    private val recentByKey = object : LinkedHashMap<String, RecentEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RecentEntry>?): Boolean {
            return size > MAX_TRACKED_KEYS
        }
    }

    @Synchronized
    fun evaluate(candidate: NotificationCandidate, nowMs: Long = System.currentTimeMillis()): FilterDecision {
        if (candidate.pkg == ownPackage && !candidate.debugBypassOwnPackage) {
            return FilterDecision(false, isCall = false, dropReason = "own_package")
        }

        if (candidate.title.isBlank() && candidate.body.isBlank()) {
            return FilterDecision(false, isCall = false, dropReason = "empty_content")
        }

        val isCallOrAlarm = candidate.category == CATEGORY_CALL || candidate.category == CATEGORY_ALARM
        if (isCallOrAlarm) {
            // Calls and alarms are high priority and always pass (even if ongoing),
            // except exact duplicate content re-posts of the same key.
            val hash = contentHash(candidate.title, candidate.body)
            val prev = recentByKey[candidate.key]
            if (prev != null && prev.contentHash == hash) {
                return FilterDecision(false, isCall = true, dropReason = "identical_repost")
            }
            recentByKey[candidate.key] = RecentEntry(nowMs, hash)
            return FilterDecision(true, isCall = true)
        }

        if (candidate.isOngoing || candidate.isForegroundService) {
            return FilterDecision(false, isCall = false, dropReason = "ongoing_or_fgs")
        }
        if (candidate.isGroupSummary) {
            return FilterDecision(false, isCall = false, dropReason = "group_summary")
        }
        if (candidate.isLocalOnly) {
            return FilterDecision(false, isCall = false, dropReason = "local_only")
        }
        if (candidate.category != null && candidate.category in IGNORED_CATEGORIES) {
            return FilterDecision(false, isCall = false, dropReason = "ignored_category")
        }
        if (isMuted(candidate.pkg)) {
            return FilterDecision(false, isCall = false, dropReason = "muted_package")
        }

        val hash = contentHash(candidate.title, candidate.body)
        val prev = recentByKey[candidate.key]
        if (prev != null) {
            if (prev.contentHash == hash) {
                return FilterDecision(false, isCall = false, dropReason = "identical_repost")
            }
            if (nowMs - prev.lastForwardedMs < coalesceWindowMs) {
                return FilterDecision(false, isCall = false, dropReason = "coalesced")
            }
        }

        recentByKey[candidate.key] = RecentEntry(nowMs, hash)
        return FilterDecision(true, isCall = false)
    }

    @Synchronized
    fun onRemoved(key: String) {
        recentByKey.remove(key)
    }

    @Synchronized
    fun clear() {
        recentByKey.clear()
    }

    private fun contentHash(title: String, body: String): Int {
        var h = 17
        h = 31 * h + title.hashCode()
        h = 31 * h + body.hashCode()
        return h
    }

    companion object {
        const val DEFAULT_COALESCE_WINDOW_MS = 400L
        private const val MAX_TRACKED_KEYS = 64

        const val CATEGORY_CALL = "call"
        const val CATEGORY_ALARM = "alarm"
        const val CATEGORY_TRANSPORT = "transport"
        const val CATEGORY_PROGRESS = "progress"
        const val CATEGORY_SERVICE = "service"
        const val CATEGORY_SYSTEM = "sys"
        const val CATEGORY_STATUS = "status"

        private val IGNORED_CATEGORIES = setOf(
            CATEGORY_TRANSPORT,
            CATEGORY_PROGRESS,
            CATEGORY_SERVICE,
            CATEGORY_SYSTEM,
            CATEGORY_STATUS
        )
    }
}
