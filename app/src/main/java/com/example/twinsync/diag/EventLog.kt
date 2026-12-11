package com.example.twinsync.diag

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class EventEntry(
    val timestampMs: Long,
    val tag: String,
    val code: String
) {
    fun format(): String {
        val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return "${sdf.format(Date(timestampMs))} [$tag] $code"
    }
}

/**
 * In-memory circular ring buffer of 200 short telemetry/event entries.
 * Strictly NEVER writes content (no payloads, no notification text, no keys, no frame bytes).
 * Strictly NEVER writes to disk.
 */
object EventLog {
    const val CAPACITY = 200
    private val buffer = arrayOfNulls<EventEntry>(CAPACITY)
    private val head = AtomicInteger(0)
    private val lock = Any()

    fun log(tag: String, code: String) {
        val entry = EventEntry(
            timestampMs = System.currentTimeMillis(),
            tag = tag.take(24),
            code = code.take(64)
        )
        synchronized(lock) {
            val idx = head.getAndIncrement() % CAPACITY
            buffer[idx] = entry
        }
    }

    fun getEntries(): List<EventEntry> {
        synchronized(lock) {
            val count = head.get()
            val list = ArrayList<EventEntry>(minOf(count, CAPACITY))
            if (count < CAPACITY) {
                for (i in 0 until count) {
                    buffer[i]?.let { list.add(it) }
                }
            } else {
                val start = count % CAPACITY
                for (i in 0 until CAPACITY) {
                    buffer[(start + i) % CAPACITY]?.let { list.add(it) }
                }
            }
            return list
        }
    }

    fun clear() {
        synchronized(lock) {
            for (i in 0 until CAPACITY) {
                buffer[i] = null
            }
            head.set(0)
        }
    }
}
