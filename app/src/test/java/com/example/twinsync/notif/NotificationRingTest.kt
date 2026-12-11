package com.example.twinsync.notif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NotificationRingTest {

    private fun sample(id: Int, timeMs: Long = 100_000L + id): NotifRecord = NotifRecord(
        hostNotifId = id,
        pkg = "com.app.$id",
        appName = "App$id",
        title = "Title $id",
        body = "Body $id",
        timeMs = timeMs,
        isCall = false,
        hasReply = false
    )

    @Test
    fun wraparoundAt15OrderAndClear() {
        val ring = NotificationRing(15)
        for (i in 1..40) {
            ring.put(sample(i), sbnKey = "key-$i")
        }
        assertEquals(15, ring.size())
        val items = ring.snapshotNewestFirst()
        assertEquals(15, items.size)
        assertEquals(40, items.first().hostNotifId)
        assertEquals(26, items.last().hostNotifId)

        // Oldest 25 keys were evicted
        assertNull(ring.findKey(1))
        assertNull(ring.findKey(25))
        assertEquals("key-26", ring.findKey(26))
        assertEquals("key-40", ring.findKey(40))

        // Clear empties ring and maps
        ring.clear()
        assertEquals(0, ring.size())
        assertTrue(ring.snapshotNewestFirst().isEmpty())
        assertNull(ring.findKey(40))
    }

    @Test
    fun recentForReplayReturnsLast5NewerThan30MinOldestFirst() {
        val ring = NotificationRing(15)
        val now = 10_000_000L
        // 2 old entries (> 30 min old)
        ring.put(sample(1, now - 40 * 60_000L))
        ring.put(sample(2, now - 31 * 60_000L))
        // 7 fresh entries (< 30 min old)
        for (i in 3..9) {
            ring.put(sample(i, now - (10 - i) * 60_000L))
        }

        val replay = ring.recentForReplay(maxCount = 5, maxAgeMs = 30 * 60_000L, nowMs = now)
        assertEquals(listOf(5, 6, 7, 8, 9), replay.map { it.hostNotifId })
    }

    @Test
    fun concurrentInsertFrom4ThreadsNeverGrowsOrCorrupts() {
        val ring = NotificationRing(15)
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        var error: Throwable? = null

        for (t in 0 until 4) {
            pool.execute {
                try {
                    for (i in 0 until 200) {
                        val id = t * 1000 + i
                        ring.put(sample(id), sbnKey = "k-$id")
                    }
                } catch (e: Throwable) {
                    error = e
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertNull("Concurrent error: $error", error)
        assertEquals(15, ring.size())
        assertEquals(15, ring.snapshotNewestFirst().size)
    }
}
