package com.example.twinsync.link

import com.example.twinsync.net.LocalAddressGuard
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Validated payload extracted from a TwinSync QR pairing URI:
 * `twinsync://p1?h=<localIp>&p=<port>&n=<deviceName>&t=<base64url-16B-token>`
 */
data class QrPairingPayload(
    val host: String,
    val port: Int,
    val deviceName: String,
    val token: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrPairingPayload) return false
        return host == other.host &&
            port == other.port &&
            deviceName == other.deviceName &&
            token.contentEquals(other.token)
    }

    override fun hashCode(): Int {
        var result = host.hashCode()
        result = 31 * result + port
        result = 31 * result + deviceName.hashCode()
        result = 31 * result + token.contentHashCode()
        return result
    }

    fun wipe() {
        token.fill(0)
    }
}

object QrPairingUri {
    const val SCHEME = "twinsync"
    const val HOST_VERSION = "p1"
    const val TOKEN_LEN = 16
    const val MAX_URI_LENGTH = 512
    const val MAX_NAME_LENGTH = 48

    private val URL_SAFE_B64_REGEX = Regex("^[A-Za-z0-9_-]{22}$")

    fun buildUri(host: String, port: Int, deviceName: String, token: ByteArray): String {
        val cleanHost = host.trim()
        LocalAddressGuard.requireLocalNumericAddress(cleanHost)
        require(port in 1..65535) { "Invalid port: $port" }
        require(token.size == TOKEN_LEN) { "QR token must be $TOKEN_LEN bytes" }

        val cleanName = sanitizeName(deviceName)
        val encodedName = URLEncoder.encode(cleanName, StandardCharsets.UTF_8.name())
        val encodedToken = Base64.getUrlEncoder().withoutPadding().encodeToString(token)
        val formattedHost = if (cleanHost.contains(':')) "[$cleanHost]" else cleanHost
        return "$SCHEME://$HOST_VERSION?h=$formattedHost&p=$port&n=$encodedName&t=$encodedToken"
    }

    fun parse(raw: String?): QrPairingPayload? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URI_LENGTH) return null

        val prefix = "$SCHEME://$HOST_VERSION?"
        if (!trimmed.startsWith(prefix)) return null
        val query = trimmed.substring(prefix.length)
        if (query.isEmpty()) return null

        var hostParam: String? = null
        var portParam: String? = null
        var nameParam = ""
        var tokenParam: String? = null

        for (pair in query.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) return null
            val k = pair.substring(0, eqIdx)
            val v = pair.substring(eqIdx + 1)
            when (k) {
                "h" -> hostParam = decodeParam(v) ?: return null
                "p" -> portParam = decodeParam(v) ?: return null
                "n" -> nameParam = decodeParam(v) ?: return null
                "t" -> tokenParam = v
            }
        }

        val rawHost = hostParam?.trim()?.removePrefix("[")?.removeSuffix("]") ?: return null
        if (rawHost.isEmpty()) return null
        try {
            LocalAddressGuard.requireLocalNumericAddress(rawHost)
        } catch (_: SecurityException) {
            return null
        }

        val port = portParam?.trim()?.toIntOrNull() ?: return null
        if (port !in 1..65535) return null

        val tokStr = tokenParam?.trim() ?: return null
        if (!URL_SAFE_B64_REGEX.matches(tokStr)) return null
        val tokenBytes = try {
            Base64.getUrlDecoder().decode(tokStr)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (tokenBytes.size != TOKEN_LEN) {
            tokenBytes.fill(0)
            return null
        }

        val cleanName = sanitizeName(nameParam)
        return QrPairingPayload(
            host = rawHost,
            port = port,
            deviceName = cleanName.ifEmpty { rawHost },
            token = tokenBytes
        )
    }

    private fun decodeParam(value: String): String? {
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeName(name: String): String {
        val sb = StringBuilder(MAX_NAME_LENGTH)
        for (ch in name.trim()) {
            if (ch >= ' ' && ch != '\u007f') {
                sb.append(ch)
                if (sb.length >= MAX_NAME_LENGTH) break
            }
        }
        return sb.toString().trim()
    }
}
