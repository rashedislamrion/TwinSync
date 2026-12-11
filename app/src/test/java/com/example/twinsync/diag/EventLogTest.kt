package com.example.twinsync.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EventLogTest {

    @Before
    fun setUp() {
        EventLog.clear()
    }

    @Test
    fun testEventLogCapacityAndRingBufferWrapping() {
        // Log 250 entries into the 200-capacity ring buffer
        for (i in 1..250) {
            EventLog.log("Tag$i", "Code$i")
        }

        val entries = EventLog.getEntries()
        assertEquals(200, entries.size)

        // Oldest 50 entries (1..50) must have been evicted
        assertEquals("Tag51", entries.first().tag)
        assertEquals("Code51", entries.first().code)

        // Newest entry must be Tag250
        assertEquals("Tag250", entries.last().tag)
        assertEquals("Code250", entries.last().code)
    }

    @Test
    fun testTagAndCodeLengthClamping() {
        val longTag = "A".repeat(50)
        val longCode = "B".repeat(100)

        EventLog.log(longTag, longCode)
        val entry = EventLog.getEntries().first()

        assertEquals(24, entry.tag.length)
        assertEquals(64, entry.code.length)
    }

    @Test
    fun testClearEmptiesBuffer() {
        EventLog.log("Tag1", "Code1")
        EventLog.clear()
        assertTrue(EventLog.getEntries().isEmpty())
    }
}
