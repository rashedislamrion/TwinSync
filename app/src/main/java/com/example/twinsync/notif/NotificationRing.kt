package com.example.twinsync.notif

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NotifRecord(
    val hostNotifId: Int,
    val pkg: String,
    val appName: String,
    val title: String,
    val body: String,
    val timeMs: Long,
    val isCall: Boolean,
    val hasReply: Boolean,
    val isReplay: Boolean = false,
    val hostDeviceName: String = ""
)

/**
 * Fixed-capacity (15) array-based in-memory circular notification ring buffer.
 *
 * - Thread-safe under a single lock.
 * - Overwrites the oldest entry when full (never grows beyond capacity).
 * - Never serialized to disk.
 * - Maintains a bounded hostNotifId <-> sbnKey map (max capacity entries) for host-side
 *   dismissal and RemoteInput reply execution.
 */
class NotificationRing(
    val capacity: Int = DEFAULT_CAPACITY
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val lock = Any()
    private val slots = arrayOfNulls<NotifRecord>(capacity)
    private val slotKeys = arrayOfNulls<String>(capacity)
    private var head: Int = 0 // index of oldest item
    private var count: Int = 0

    private val idToKey = HashMap<Int, String>(capacity * 2)
    private val keyToId = HashMap<String, Int>(capacity * 2)

    private val _itemsFlow = MutableStateFlow<List<NotifRecord>>(emptyList())
    val itemsFlow: StateFlow<List<NotifRecord>> = _itemsFlow.asStateFlow()

    fun size(): Int = synchronized(lock) { count }

    /**
     * Inserts or updates an item in place (if the same hostNotifId is already present,
     * replaces it and promotes it to the newest position). Never exceeds [capacity].
     */
    fun put(record: NotifRecord, sbnKey: String? = null) {
        val snapshot: List<NotifRecord>
        synchronized(lock) {
            removeExistingLocked(record.hostNotifId)

            if (count == capacity) {
                // Evict oldest at head
                val evicted = slots[head]
                val evictedKey = slotKeys[head]
                if (evicted != null) {
                    idToKey.remove(evicted.hostNotifId)
                }
                if (evictedKey != null) {
                    keyToId.remove(evictedKey)
                }
                slots[head] = record
                slotKeys[head] = sbnKey
                head = (head + 1) % capacity
            } else {
                val tail = (head + count) % capacity
                slots[tail] = record
                slotKeys[tail] = sbnKey
                count++
            }

            if (sbnKey != null) {
                idToKey[record.hostNotifId] = sbnKey
                keyToId[sbnKey] = record.hostNotifId
            }
            snapshot = buildNewestFirstLocked()
        }
        _itemsFlow.value = snapshot
    }

    fun removeById(hostNotifId: Int): NotifRecord? {
        var removed: NotifRecord?
        val snapshot: List<NotifRecord>?
        synchronized(lock) {
            removed = removeExistingLocked(hostNotifId)
            snapshot = if (removed != null) buildNewestFirstLocked() else null
        }
        if (snapshot != null) {
            _itemsFlow.value = snapshot
        }
        return removed
    }

    fun removeByKey(sbnKey: String): Int? {
        val id: Int
        val snapshot: List<NotifRecord>
        synchronized(lock) {
            id = keyToId.remove(sbnKey) ?: return null
            idToKey.remove(id)
            removeExistingLocked(id)
            snapshot = buildNewestFirstLocked()
        }
        _itemsFlow.value = snapshot
        return id
    }

    fun removeByPackage(pkg: String): List<Int> {
        val removedIds = ArrayList<Int>()
        val snapshot: List<NotifRecord>?
        synchronized(lock) {
            val remaining = ArrayList<Pair<NotifRecord, String?>>(count)
            for (i in 0 until count) {
                val idx = (head + i) % capacity
                val item = slots[idx] ?: continue
                val key = slotKeys[idx]
                if (item.pkg == pkg) {
                    removedIds.add(item.hostNotifId)
                    idToKey.remove(item.hostNotifId)
                    if (key != null) keyToId.remove(key)
                } else {
                    remaining.add(item to key)
                }
                slots[idx] = null
                slotKeys[idx] = null
            }
            head = 0
            count = remaining.size
            for (i in remaining.indices) {
                slots[i] = remaining[i].first
                slotKeys[i] = remaining[i].second
            }
            snapshot = if (removedIds.isNotEmpty()) buildNewestFirstLocked() else null
        }
        if (snapshot != null) {
            _itemsFlow.value = snapshot
        }
        return removedIds
    }

    fun findKey(hostNotifId: Int): String? = synchronized(lock) { idToKey[hostNotifId] }

    fun findIdByKey(sbnKey: String): Int? = synchronized(lock) { keyToId[sbnKey] }

    fun findById(hostNotifId: Int): NotifRecord? = synchronized(lock) {
        for (i in 0 until count) {
            val item = slots[(head + i) % capacity]
            if (item != null && item.hostNotifId == hostNotifId) return item
        }
        null
    }

    fun snapshotNewestFirst(): List<NotifRecord> = synchronized(lock) { buildNewestFirstLocked() }

    /**
     * Returns up to [maxCount] entries newer than [maxAgeMs], ordered OLDEST first for replay.
     */
    fun recentForReplay(
        maxCount: Int = 5,
        maxAgeMs: Long = 30 * 60_000L,
        nowMs: Long = System.currentTimeMillis()
    ): List<NotifRecord> = synchronized(lock) {
        val cutoff = nowMs - maxAgeMs
        val eligible = ArrayList<NotifRecord>(count)
        for (i in 0 until count) {
            val item = slots[(head + i) % capacity] ?: continue
            if (item.timeMs >= cutoff) {
                eligible.add(item)
            }
        }
        if (eligible.size <= maxCount) eligible else eligible.subList(eligible.size - maxCount, eligible.size)
    }

    fun clear() {
        synchronized(lock) {
            slots.fill(null)
            slotKeys.fill(null)
            head = 0
            count = 0
            idToKey.clear()
            keyToId.clear()
        }
        _itemsFlow.value = emptyList()
    }

    private fun removeExistingLocked(hostNotifId: Int): NotifRecord? {
        var foundOffset = -1
        for (i in 0 until count) {
            val item = slots[(head + i) % capacity]
            if (item != null && item.hostNotifId == hostNotifId) {
                foundOffset = i
                break
            }
        }
        if (foundOffset < 0) return null

        val removedIdx = (head + foundOffset) % capacity
        val removed = slots[removedIdx]
        val removedKey = slotKeys[removedIdx]
        idToKey.remove(hostNotifId)
        if (removedKey != null) keyToId.remove(removedKey)

        // Shift subsequent elements left by 1 (capacity is only 15 -> tiny O(15) loop)
        for (i in foundOffset until count - 1) {
            val dst = (head + i) % capacity
            val src = (head + i + 1) % capacity
            slots[dst] = slots[src]
            slotKeys[dst] = slotKeys[src]
        }
        val lastIdx = (head + count - 1) % capacity
        slots[lastIdx] = null
        slotKeys[lastIdx] = null
        count--
        if (count == 0) head = 0
        return removed
    }

    private fun buildNewestFirstLocked(): List<NotifRecord> {
        if (count == 0) return emptyList()
        val list = ArrayList<NotifRecord>(count)
        for (i in count - 1 downTo 0) {
            slots[(head + i) % capacity]?.let { list.add(it) }
        }
        return list
    }

    companion object {
        const val DEFAULT_CAPACITY = 15
    }
}
