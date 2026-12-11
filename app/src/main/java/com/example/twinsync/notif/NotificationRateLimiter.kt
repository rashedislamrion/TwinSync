package com.example.twinsync.notif

import java.util.ArrayDeque

/**
 * Pure Kotlin rate limiter and queue manager for native notification posts.
 *
 * Requirements:
 * - Max 4 system posts per second (250 ms minimum interval).
 * - Bounded queue of 16 items; drops oldest non-call if flooded.
 * - Coalesces repeated updates for the same [hostNotifId] in-place.
 * - High-priority calls and alarms bypass queue pacing up to visible cap (8).
 * - Collects batched cancellations when active cap is exceeded.
 */
class NotificationRateLimiter<T>(
    private val timeProvider: TimeProvider,
    val maxQueueCapacity: Int = DEFAULT_MAX_QUEUE_CAPACITY,
    val minPostIntervalMs: Long = DEFAULT_MIN_POST_INTERVAL_MS,
    val maxVisibleAlerts: Int = DEFAULT_MAX_VISIBLE_ALERTS
) {

    data class QueuedEntry<T>(
        val hostNotifId: Int,
        val notifId: Int,
        val payload: T,
        val isCallOrAlarm: Boolean,
        val enqueuedTimeMs: Long
    )

    sealed interface PostAction<out T> {
        data class PostNow<T>(val entry: QueuedEntry<T>, val cancelsToFlush: List<Int>) : PostAction<T>
        data object Enqueued : PostAction<Nothing>
    }

    sealed interface DrainAction<out T> {
        data class Post<T>(val entry: QueuedEntry<T>, val cancelsToFlush: List<Int>) : DrainAction<T>
        data class Wait(val waitMs: Long) : DrainAction<Nothing>
        data object Empty : DrainAction<Nothing>
    }

    private val lock = Any()
    private val queue = ArrayDeque<QueuedEntry<T>>(maxQueueCapacity + 2)
    private val activeIds = ArrayDeque<Int>(maxVisibleAlerts + 2)
    private val pendingCancels = LinkedHashSet<Int>()
    private var lastPostTime: Long = 0L

    val queueSize: Int
        get() = synchronized(lock) { queue.size }

    val activeCount: Int
        get() = synchronized(lock) { activeIds.size }

    fun postOrEnqueue(
        hostNotifId: Int,
        notifId: Int,
        payload: T,
        isCallOrAlarm: Boolean
    ): PostAction<T> {
        synchronized(lock) {
            val entry = QueuedEntry(
                hostNotifId = hostNotifId,
                notifId = notifId,
                payload = payload,
                isCallOrAlarm = isCallOrAlarm,
                enqueuedTimeMs = timeProvider.currentTimeMillis()
            )

            if (isCallOrAlarm) {
                // Calls/alarms bypass queue pacing and post immediately up to visible cap
                queue.removeAll { it.hostNotifId == hostNotifId }

                activeIds.remove(notifId)
                while (activeIds.size >= maxVisibleAlerts) {
                    activeIds.pollFirst()?.let { pendingCancels.add(it) }
                }
                activeIds.addLast(notifId)

                val cancels = if (pendingCancels.isNotEmpty()) {
                    val list = pendingCancels.toList()
                    pendingCancels.clear()
                    list
                } else emptyList()

                lastPostTime = timeProvider.elapsedRealtime()
                return PostAction.PostNow(entry, cancels)
            }

            // Routine notification: coalesce or enqueue with capacity bound
            var foundIndex = -1
            val currentList = queue.toList()
            for (i in currentList.indices) {
                if (currentList[i].hostNotifId == hostNotifId) {
                    foundIndex = i
                    break
                }
            }

            if (foundIndex >= 0) {
                // Coalesce in-place
                val updated = ArrayList(currentList)
                updated[foundIndex] = entry
                queue.clear()
                queue.addAll(updated)
            } else {
                if (queue.size >= maxQueueCapacity) {
                    // Drop oldest non-call item
                    val dropTarget = queue.firstOrNull { !it.isCallOrAlarm } ?: queue.firstOrNull()
                    if (dropTarget != null) {
                        queue.remove(dropTarget)
                    }
                }
                queue.addLast(entry)
            }
            return PostAction.Enqueued
        }
    }

    fun pollNextDrainAction(): DrainAction<T> {
        synchronized(lock) {
            if (queue.isEmpty()) {
                return DrainAction.Empty
            }

            val now = timeProvider.elapsedRealtime()
            val elapsed = now - lastPostTime
            if (elapsed < minPostIntervalMs && lastPostTime > 0L) {
                return DrainAction.Wait(minPostIntervalMs - elapsed)
            }

            val next = queue.pollFirst() ?: return DrainAction.Empty
            lastPostTime = now

            activeIds.remove(next.notifId)
            while (activeIds.size >= maxVisibleAlerts) {
                activeIds.pollFirst()?.let { pendingCancels.add(it) }
            }
            activeIds.addLast(next.notifId)

            val cancels = if (pendingCancels.isNotEmpty()) {
                val list = pendingCancels.toList()
                pendingCancels.clear()
                list
            } else emptyList()

            return DrainAction.Post(next, cancels)
        }
    }

    fun cancel(hostNotifId: Int, notifId: Int): Boolean {
        synchronized(lock) {
            queue.removeAll { it.hostNotifId == hostNotifId }
            return activeIds.remove(notifId)
        }
    }

    fun cancelAll(): List<Int> {
        synchronized(lock) {
            queue.clear()
            val toCancel = LinkedHashSet<Int>()
            toCancel.addAll(activeIds)
            activeIds.clear()
            toCancel.addAll(pendingCancels)
            pendingCancels.clear()
            return toCancel.toList()
        }
    }

    companion object {
        const val DEFAULT_MAX_QUEUE_CAPACITY = 16
        const val DEFAULT_MIN_POST_INTERVAL_MS = 250L // 4 posts/sec max
        const val DEFAULT_MAX_VISIBLE_ALERTS = 8
    }
}
