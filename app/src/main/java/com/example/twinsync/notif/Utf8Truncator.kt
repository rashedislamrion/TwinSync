package com.example.twinsync.notif

import java.nio.charset.StandardCharsets

/**
 * Truncates UTF-16 Kotlin Strings to a strict UTF-8 byte ceiling strictly on Unicode
 * code-point boundaries, so multi-byte scripts (e.g. Bangla 3-byte sequences) and
 * emoji surrogate pairs (4-byte UTF-8 sequences) never split or produce invalid UTF-8.
 */
object Utf8Truncator {

    const val MAX_PKG_BYTES = 128
    const val MAX_APP_NAME_BYTES = 48
    const val MAX_TITLE_BYTES = 96
    const val MAX_BODY_BYTES = 640
    const val MAX_REPLY_BYTES = 512

    fun truncate(input: String, maxBytes: Int): String {
        if (maxBytes <= 0 || input.isEmpty()) return ""
        val quickCheck = input.toByteArray(StandardCharsets.UTF_8)
        if (quickCheck.size <= maxBytes) return input

        var usedBytes = 0
        var idx = 0
        val len = input.length
        while (idx < len) {
            val cp = Character.codePointAt(input, idx)
            val charCount = Character.charCount(cp)
            val utf8Len = utf8LengthForCodePoint(cp)
            if (usedBytes + utf8Len > maxBytes) {
                break
            }
            usedBytes += utf8Len
            idx += charCount
        }
        return input.substring(0, idx)
    }

    fun utf8LengthForCodePoint(cp: Int): Int = when {
        cp <= 0x7F -> 1
        cp <= 0x7FF -> 2
        cp <= 0xFFFF -> 3
        else -> 4
    }
}
