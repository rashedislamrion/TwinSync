package com.example.twinsync.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Enforces TwinSync's strict zero-internet policy at the socket boundary.
 *
 * Android OS requires android.permission.INTERNET (AID_INET) to create any AF_INET socket
 * or connect to NsdManager, even on loopback or a local Wi-Fi subnet. This guard ensures
 * TwinSync NEVER performs DNS lookups and NEVER connects to a public/routable IP address:
 * only numeric RFC 1918 private IPv4, link-local, RFC 4193 ULA IPv6, and loopback literals
 * are permitted.
 */
object LocalAddressGuard {

    fun requireLocalNumericAddress(host: String): InetAddress {
        val trimmed = host.trim()
        require(trimmed.isNotEmpty()) { "Host address is blank" }
        val clean = trimmed.substringBefore('%') // strip IPv6 zone index for parsing check

        val rawBytes = parseNumericLiteral(clean)
            ?: throw SecurityException("Rejected non-numeric host (DNS lookups disabled): '$trimmed'")

        val address = InetAddress.getByAddress(rawBytes)
        if (!isStrictlyLocal(address)) {
            throw SecurityException("Rejected non-local IP address (zero-internet policy): $trimmed")
        }
        return address
    }

    fun isStrictlyLocal(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isMulticastAddress) return false
        if (address.isLoopbackAddress || address.isLinkLocalAddress) return true

        return when (address) {
            is Inet4Address -> {
                val b = address.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                when {
                    b0 == 10 -> true // 10.0.0.0/8 (RFC 1918)
                    b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
                    b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC 1918)
                    b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 (link-local)
                    b0 == 127 -> true // 127.0.0.0/8 (loopback)
                    else -> false
                }
            }
            is Inet6Address -> {
                val b0 = address.address[0].toInt() and 0xFF
                // fc00::/7 (RFC 4193 ULA) or fe80::/10 (link-local)
                (b0 and 0xFE) == 0xFC || address.isLinkLocalAddress || address.isLoopbackAddress
            }
            else -> false
        }
    }

    private fun parseNumericLiteral(literal: String): ByteArray? {
        if (literal.contains('.')) {
            return parseIpv4Literal(literal)
        }
        if (literal.contains(':')) {
            return parseIpv6Literal(literal)
        }
        return null
    }

    private fun parseIpv4Literal(literal: String): ByteArray? {
        val parts = literal.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun parseIpv6Literal(literal: String): ByteArray? {
        val unbracketed = if (literal.startsWith('[') && literal.endsWith(']')) {
            literal.substring(1, literal.length - 1)
        } else {
            literal
        }
        if (unbracketed.isEmpty()) return null
        if (!unbracketed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' }) {
            return null
        }
        val doubleColonCount = unbracketed.windowed(2).count { it == "::" }
        if (doubleColonCount > 1) return null

        val halves = unbracketed.split("::")
        val leftGroups = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val rightGroups = if (halves.size == 2 && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()

        val totalExplicit = leftGroups.size + rightGroups.size
        if (halves.size == 1 && totalExplicit != 8) return null
        if (halves.size == 2 && totalExplicit >= 8) return null

        val zeroFill = 8 - totalExplicit
        val allGroups = ArrayList<String>(8)
        allGroups.addAll(leftGroups)
        repeat(zeroFill) { allGroups.add("0") }
        allGroups.addAll(rightGroups)

        val out = ByteArray(16)
        for (i in 0 until 8) {
            val g = allGroups[i]
            if (g.isEmpty() || g.length > 4) return null
            val v = g.toIntOrNull(16) ?: return null
            out[i * 2] = (v ushr 8).toByte()
            out[i * 2 + 1] = (v and 0xFF).toByte()
        }
        return out
    }
}
