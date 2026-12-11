package com.example.twinsync.crypto

/**
 * Anti-replay sequence tracker supporting:
 * - [StrictMonotonicTracker] for ordered TCP streams (rejects any counter <= lastAccepted).
 * - [SlidingReplayWindow] (configurable 64 or 256 entry bitmask) for out-of-order UDP datagrams.
 *
 * Callers MUST check [canAccept] before AEAD decryption and call [record] ONLY after
 * authentication tag verification succeeds so forged packets cannot shift the window.
 */
interface ReplayTracker {
    fun canAccept(counter: Long): Boolean
    fun record(counter: Long)
}

enum class ReplayMode {
    STRICT_MONOTONIC,
    SLIDING_WINDOW_64,
    SLIDING_WINDOW_256
}

class StrictMonotonicTracker : ReplayTracker {
    private var lastAccepted: Long = -1L

    override fun canAccept(counter: Long): Boolean {
        return counter >= 0L && counter > lastAccepted
    }

    override fun record(counter: Long) {
        if (counter > lastAccepted) {
            lastAccepted = counter
        }
    }
}

/**
 * Zero-allocation bitmask sliding replay window supporting capacities in multiples of 64
 * (64 or 256 entries). Bit 0 of words[0] represents [highest]; bit `diff` represents
 * `highest - diff` for `0 <= diff < windowSize`.
 */
class SlidingReplayWindow(
    val windowSize: Int = DEFAULT_WINDOW_SIZE
) : ReplayTracker {
    init {
        require(windowSize > 0 && windowSize % 64 == 0) {
            "windowSize must be a positive multiple of 64, got $windowSize"
        }
    }

    private val wordCount = windowSize / 64
    private val words = LongArray(wordCount)
    private var highest: Long = -1L

    override fun canAccept(counter: Long): Boolean {
        if (counter < 0L) return false
        if (highest < 0L) return true
        if (counter > highest) return true

        val diff = highest - counter
        if (diff >= windowSize) return false
        val wordIdx = (diff ushr 6).toInt()
        val bitIdx = (diff and 63L).toInt()
        return (words[wordIdx] and (1L shl bitIdx)) == 0L
    }

    override fun record(counter: Long) {
        if (counter < 0L) return
        if (highest < 0L) {
            highest = counter
            words.fill(0L)
            words[0] = 1L
            return
        }
        if (counter > highest) {
            val shift = counter - highest
            if (shift >= windowSize) {
                words.fill(0L)
                words[0] = 1L
            } else {
                shiftLeft(shift.toInt())
                words[0] = words[0] or 1L
            }
            highest = counter
        } else {
            val diff = highest - counter
            if (diff < windowSize) {
                val wordIdx = (diff ushr 6).toInt()
                val bitIdx = (diff and 63L).toInt()
                words[wordIdx] = words[wordIdx] or (1L shl bitIdx)
            }
        }
    }

    private fun shiftLeft(bits: Int) {
        val wordShift = bits ushr 6
        val bitShift = bits and 63
        for (i in wordCount - 1 downTo 0) {
            val srcIdx = i - wordShift
            var v = if (srcIdx >= 0) words[srcIdx] else 0L
            if (bitShift != 0) {
                v = v shl bitShift
                val carryIdx = srcIdx - 1
                if (carryIdx >= 0) {
                    v = v or (words[carryIdx] ushr (64 - bitShift))
                }
            }
            words[i] = v
        }
    }

    companion object {
        const val WINDOW_SIZE_64 = 64
        const val WINDOW_SIZE_256 = 256
        const val DEFAULT_WINDOW_SIZE = WINDOW_SIZE_256
    }
}
