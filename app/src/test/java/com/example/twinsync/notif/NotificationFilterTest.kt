package com.example.twinsync.notif

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFilterTest {

    private fun baseCandidate(
        key: String = "0|com.whatsapp|1|null|100",
        pkg: String = "com.whatsapp",
        title: String = "Dad",
        body: String = "Call me back",
        category: String? = "msg",
        isOngoing: Boolean = false,
        isForegroundService: Boolean = false,
        isGroupSummary: Boolean = false,
        isLocalOnly: Boolean = false
    ) = NotificationCandidate(
        key = key,
        pkg = pkg,
        title = title,
        body = body,
        category = category,
        isOngoing = isOngoing,
        isForegroundService = isForegroundService,
        isGroupSummary = isGroupSummary,
        isLocalOnly = isLocalOnly
    )

    @Test
    fun enforcesEveryFilterRule() {
        val muted = setOf("com.spam.app")
        val filter = NotificationFilter("com.example.twinsync", isMuted = { it in muted })

        // Normal message passes
        val ok = filter.evaluate(baseCandidate(), nowMs = 1_000L)
        assertTrue(ok.allow)
        assertFalse(ok.isCall)

        // Own package skipped
        assertFalse(filter.evaluate(baseCandidate(key = "own", pkg = "com.example.twinsync"), 2_000L).allow)

        // Ongoing and foreground service skipped
        assertFalse(filter.evaluate(baseCandidate(key = "ong", isOngoing = true), 2_000L).allow)
        assertFalse(filter.evaluate(baseCandidate(key = "fgs", isForegroundService = true), 2_000L).allow)

        // Group summary and local-only skipped
        assertFalse(filter.evaluate(baseCandidate(key = "grp", isGroupSummary = true), 2_000L).allow)
        assertFalse(filter.evaluate(baseCandidate(key = "loc", isLocalOnly = true), 2_000L).allow)

        // Ignored categories skipped
        for (cat in listOf("transport", "progress", "service", "sys", "status")) {
            assertFalse("Expected $cat skipped", filter.evaluate(baseCandidate(key = "cat-$cat", category = cat), 2_000L).allow)
        }

        // Empty title AND empty body skipped
        assertFalse(filter.evaluate(baseCandidate(key = "empty", title = "  ", body = ""), 2_000L).allow)

        // Muted package skipped
        assertFalse(filter.evaluate(baseCandidate(key = "muted", pkg = "com.spam.app"), 2_000L).allow)

        // CALL and ALARM pass as high-priority even when ongoing
        val callDecision = filter.evaluate(
            baseCandidate(key = "call-1", category = "call", isOngoing = true),
            nowMs = 2_000L
        )
        assertTrue(callDecision.allow)
        assertTrue(callDecision.isCall)

        val alarmDecision = filter.evaluate(
            baseCandidate(key = "alarm-1", category = "alarm", isOngoing = true),
            nowMs = 2_000L
        )
        assertTrue(alarmDecision.allow)
        assertTrue(alarmDecision.isCall)
    }

    @Test
    fun coalescesRapidUpdatesAndDropsIdenticalReposts() {
        val filter = NotificationFilter("com.example.twinsync", isMuted = { false }, coalesceWindowMs = 400L)

        // First post passes
        assertTrue(filter.evaluate(baseCandidate(key = "k1", body = "msg 1"), nowMs = 1_000L).allow)

        // Update within 400 ms coalesced (dropped)
        assertFalse(filter.evaluate(baseCandidate(key = "k1", body = "msg 2"), nowMs = 1_200L).allow)

        // Different update after 400 ms passes
        assertTrue(filter.evaluate(baseCandidate(key = "k1", body = "msg 2"), nowMs = 1_500L).allow)

        // Identical re-post even much later is dropped
        assertFalse(filter.evaluate(baseCandidate(key = "k1", body = "msg 2"), nowMs = 10_000L).allow)

        // After removal, same content passes again
        filter.onRemoved("k1")
        assertTrue(filter.evaluate(baseCandidate(key = "k1", body = "msg 2"), nowMs = 10_100L).allow)
    }
}
