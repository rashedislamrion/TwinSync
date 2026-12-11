package com.example.twinsync.notif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRateLimiterTest {

    private class FakeTimeProvider(
        private var currentMs: Long = 1000L,
        private var elapsedMs: Long = 1000L
    ) : TimeProvider {
        override fun currentTimeMillis(): Long = currentMs
        override fun elapsedRealtime(): Long = elapsedMs

        fun advance(ms: Long) {
            currentMs += ms
            elapsedMs += ms
        }
    }

    @Test
    fun coalescesRepeatedUpdatesForSameHostNotifId() {
        val clock = FakeTimeProvider()
        val limiter = NotificationRateLimiter<String>(clock)

        val action1 = limiter.postOrEnqueue(hostNotifId = 42, notifId = 20042, payload = "v1", isCallOrAlarm = false)
        assertEquals(NotificationRateLimiter.PostAction.Enqueued, action1)
        assertEquals(1, limiter.queueSize)

        val action2 = limiter.postOrEnqueue(hostNotifId = 42, notifId = 20042, payload = "v2", isCallOrAlarm = false)
        assertEquals(NotificationRateLimiter.PostAction.Enqueued, action2)
        assertEquals(1, limiter.queueSize)

        val drain = limiter.pollNextDrainAction()
        assertTrue(drain is NotificationRateLimiter.DrainAction.Post)
        val post = drain as NotificationRateLimiter.DrainAction.Post
        assertEquals("v2", post.entry.payload)
        assertEquals(42, post.entry.hostNotifId)
    }

    @Test
    fun rateLimitsToMax4PostsPerSecond() {
        val clock = FakeTimeProvider()
        val limiter = NotificationRateLimiter<String>(clock, minPostIntervalMs = 250L)

        // Enqueue 3 items
        for (i in 1..3) {
            limiter.postOrEnqueue(hostNotifId = i, notifId = 20000 + i, payload = "msg$i", isCallOrAlarm = false)
        }
        assertEquals(3, limiter.queueSize)

        // 1st item drains immediately
        val drain1 = limiter.pollNextDrainAction()
        assertTrue(drain1 is NotificationRateLimiter.DrainAction.Post)
        assertEquals(1, (drain1 as NotificationRateLimiter.DrainAction.Post).entry.hostNotifId)

        // Immediate next drain must wait 250 ms
        val drainWait1 = limiter.pollNextDrainAction()
        assertTrue(drainWait1 is NotificationRateLimiter.DrainAction.Wait)
        assertEquals(250L, (drainWait1 as NotificationRateLimiter.DrainAction.Wait).waitMs)

        // Advance 100 ms -> still must wait 150 ms
        clock.advance(100L)
        val drainWait2 = limiter.pollNextDrainAction()
        assertTrue(drainWait2 is NotificationRateLimiter.DrainAction.Wait)
        assertEquals(150L, (drainWait2 as NotificationRateLimiter.DrainAction.Wait).waitMs)

        // Advance remaining 150 ms (total 250 ms) -> 2nd item drains
        clock.advance(150L)
        val drain2 = limiter.pollNextDrainAction()
        assertTrue(drain2 is NotificationRateLimiter.DrainAction.Post)
        assertEquals(2, (drain2 as NotificationRateLimiter.DrainAction.Post).entry.hostNotifId)

        // Advance 250 ms -> 3rd item drains
        clock.advance(250L)
        val drain3 = limiter.pollNextDrainAction()
        assertTrue(drain3 is NotificationRateLimiter.DrainAction.Post)
        assertEquals(3, (drain3 as NotificationRateLimiter.DrainAction.Post).entry.hostNotifId)

        // Queue now empty
        val drainEmpty = limiter.pollNextDrainAction()
        assertTrue(drainEmpty is NotificationRateLimiter.DrainAction.Empty)
    }

    @Test
    fun boundedQueueOf16DropsOldestNonCallOnBurst() {
        val clock = FakeTimeProvider()
        val limiter = NotificationRateLimiter<String>(clock, maxQueueCapacity = 16)

        // Enqueue 16 items
        for (i in 1..16) {
            limiter.postOrEnqueue(hostNotifId = i, notifId = 20000 + i, payload = "msg$i", isCallOrAlarm = false)
        }
        assertEquals(16, limiter.queueSize)

        // Enqueue 17th item -> should drop ID 1
        limiter.postOrEnqueue(hostNotifId = 17, notifId = 20017, payload = "msg17", isCallOrAlarm = false)
        assertEquals(16, limiter.queueSize)

        // First item polled should now be ID 2, NOT ID 1
        val drain = limiter.pollNextDrainAction()
        assertTrue(drain is NotificationRateLimiter.DrainAction.Post)
        assertEquals(2, (drain as NotificationRateLimiter.DrainAction.Post).entry.hostNotifId)
    }

    @Test
    fun callBypassesQueueDelayImmediatelyUpToCap() {
        val clock = FakeTimeProvider()
        val limiter = NotificationRateLimiter<String>(clock, minPostIntervalMs = 250L)

        // Enqueue 3 routine items
        limiter.postOrEnqueue(hostNotifId = 1, notifId = 20001, payload = "msg1", isCallOrAlarm = false)
        limiter.postOrEnqueue(hostNotifId = 2, notifId = 20002, payload = "msg2", isCallOrAlarm = false)

        // Incoming call arrives
        val callAction = limiter.postOrEnqueue(
            hostNotifId = 999,
            notifId = 20999,
            payload = "Incoming Call",
            isCallOrAlarm = true
        )

        // Call MUST post immediately (PostNow), bypassing queue
        assertTrue(callAction is NotificationRateLimiter.PostAction.PostNow)
        val postNow = callAction as NotificationRateLimiter.PostAction.PostNow
        assertEquals(999, postNow.entry.hostNotifId)
        assertTrue(postNow.entry.isCallOrAlarm)

        // Routine items remain in queue intact
        assertEquals(2, limiter.queueSize)
    }

    @Test
    fun batchedCancellationsWhenActiveCapExceeded() {
        val clock = FakeTimeProvider()
        val limiter = NotificationRateLimiter<String>(clock, maxVisibleAlerts = 3, minPostIntervalMs = 10L)

        // Post 3 items and drain them
        for (i in 1..3) {
            limiter.postOrEnqueue(hostNotifId = i, notifId = 20000 + i, payload = "msg$i", isCallOrAlarm = false)
            clock.advance(10L)
            val d = limiter.pollNextDrainAction()
            assertTrue(d is NotificationRateLimiter.DrainAction.Post)
            val post = d as NotificationRateLimiter.DrainAction.Post
            assertTrue("No cancels before cap exceeded", post.cancelsToFlush.isEmpty())
        }
        assertEquals(3, limiter.activeCount)

        // 4th item posted: active cap of 3 exceeded -> oldest (20001) should be evicted into cancelsToFlush
        limiter.postOrEnqueue(hostNotifId = 4, notifId = 20004, payload = "msg4", isCallOrAlarm = false)
        clock.advance(10L)
        val d4 = limiter.pollNextDrainAction()
        assertTrue(d4 is NotificationRateLimiter.DrainAction.Post)
        val post4 = d4 as NotificationRateLimiter.DrainAction.Post
        assertEquals(listOf(20001), post4.cancelsToFlush)
        assertEquals(3, limiter.activeCount)
    }

    @Test
    fun cancelRemovesFromQueueAndActiveSet() {
        val clock = FakeTimeProvider()
        val limiter = NotificationRateLimiter<String>(clock)

        limiter.postOrEnqueue(hostNotifId = 10, notifId = 20010, payload = "msg10", isCallOrAlarm = false)
        assertEquals(1, limiter.queueSize)

        // Cancel while still in queue
        val wasActive = limiter.cancel(hostNotifId = 10, notifId = 20010)
        assertFalse("Was not yet active", wasActive)
        assertEquals(0, limiter.queueSize)

        // Cancel all clears everything
        limiter.postOrEnqueue(hostNotifId = 1, notifId = 20001, payload = "msg1", isCallOrAlarm = false)
        limiter.pollNextDrainAction()
        assertEquals(1, limiter.activeCount)

        val cancelled = limiter.cancelAll()
        assertEquals(listOf(20001), cancelled)
        assertEquals(0, limiter.activeCount)
        assertEquals(0, limiter.queueSize)
    }
}
