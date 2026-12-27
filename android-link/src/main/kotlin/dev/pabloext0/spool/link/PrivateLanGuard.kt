package dev.pabloext0.spool.link

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Enforces Spool's local-only network boundary: only RFC1918 IPv4, link-local,
 * loopback, IPv6 ULA/link-local, `.local` mDNS hostnames, and optionally the
 * Android emulator host alias (`10.0.2.2`) are permitted.
 */
object PrivateLanGuard {
    private const val EMULATOR_HOST = "10.0.2.2"
    private val IPV6_LITERAL_CHARS = Regex("^[0-9a-fA-F:.]+(%[a-zA-Z0-9._-]+)?$")
    private val MDNS_LABEL = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

    fun isPrivateLanHost(host: String, allowEmulatorHost: Boolean = false): Boolean {
        val raw = host.trim()
        if (raw.isEmpty()) return false

        val unwrapped = if (raw.startsWith("[") && raw.endsWith("]")) {
            raw.substring(1, raw.length - 1)
        } else {
            raw
        }.lowercase()

        if (unwrapped.isEmpty()) return false

        // Reject unspecified addresses explicitly.
        if (unwrapped == "0.0.0.0" || unwrapped == "::") return false

        // mDNS `.local` hostnames.
        if (isValidMdnsHost(unwrapped)) return true

        // Literal IPv4 (parsed without DNS resolution).
        parseIpv4(unwrapped)?.let { octets ->
            return isPrivateIpv4(octets, allowEmulatorHost)
        }

        // Literal IPv6 (validated before InetAddress parsing so no DNS lookup occurs).
        if (unwrapped.contains(':') && IPV6_LITERAL_CHARS.matches(unwrapped)) {
            return isPrivateIpv6(unwrapped, allowEmulatorHost)
        }

        return false
    }

    fun requirePrivateLanHost(host: String, allowEmulatorHost: Boolean = false): String {
        val trimmed = host.trim()
        require(isPrivateLanHost(trimmed, allowEmulatorHost)) {
            "Host is not a permitted private LAN address: $host"
        }
        return trimmed
    }

    /**
     * Checks whether [host] is an IPv4 address in the RFC 6598 CGNAT range
     * (`100.64.0.0/10`), commonly used by mesh VPNs such as Tailscale.
     */
    fun isVpnCgnatIpv4(host: String): Boolean {
        val raw = host.trim()
        if (raw.isEmpty()) return false
        val octets = parseIpv4(raw) ?: return false
        return octets[0] == 100 && octets[1] in 64..127
    }

    /**
     * Validates a host for Away Mode connections: accepts private LAN hosts,
     * `100.64.0.0/10` CGNAT VPN IPv4 addresses, valid literal IPv4/IPv6 addresses
     * (excluding unspecified `0.0.0.0` and `::`), or valid DNS hostnames.
     */
    fun isValidAwayHost(host: String): Boolean {
        val raw = host.trim()
        if (raw.isEmpty()) return false
        if (raw.contains("://") || raw.contains('/') || raw.any { it.isWhitespace() }) return false

        val unwrapped = if (raw.startsWith("[") && raw.endsWith("]")) {
            raw.substring(1, raw.length - 1)
        } else {
            raw
        }.lowercase()

        if (unwrapped.isEmpty()) return false
        if (unwrapped == "0.0.0.0" || unwrapped == "::") return false

        if (isPrivateLanHost(unwrapped, allowEmulatorHost = false)) return true
        if (isVpnCgnatIpv4(unwrapped)) return true

        // Literal IPv4 (0.0.0.0 already rejected above).
        if (parseIpv4(unwrapped) != null) return true

        // Literal IPv6 (validated before InetAddress parsing so no DNS lookup occurs).
        if (unwrapped.contains(':') && IPV6_LITERAL_CHARS.matches(unwrapped)) {
            val bare = unwrapped.substringBefore('%')
            val address = runCatching { InetAddress.getByName(bare) }.getOrNull() ?: return false
            return !address.isAnyLocalAddress
        }

        // Valid DNS hostname.
        return isValidDnsHostname(unwrapped)
    }

    fun requireAllowedHost(
        host: String,
        allowAwayHost: Boolean,
        allowEmulatorHost: Boolean = false,
    ): String {
        val trimmed = host.trim()
        val allowed = if (allowAwayHost) {
            isValidAwayHost(trimmed)
        } else {
            isPrivateLanHost(trimmed, allowEmulatorHost)
        }
        require(allowed) {
            if (allowAwayHost) {
                "Host is not a permitted away address: $host"
            } else {
                "Host is not a permitted private LAN address: $host"
            }
        }
        return trimmed
    }

    private fun isValidDnsHostname(host: String): Boolean {
        val normalized = host.removeSuffix(".")
        if (normalized.isEmpty() || normalized.length > 253) return false
        if (normalized.contains('[') || normalized.contains(']') || normalized.contains(':')) return false
        val labels = normalized.split('.')
        if (!labels.all { MDNS_LABEL.matches(it) }) return false
        // Reject purely numeric strings such as malformed IPv4 literals (e.g. 999.999.999.999).
        if (labels.last().all { it in '0'..'9' }) return false
        return true
    }

    private fun isValidMdnsHost(host: String): Boolean {
        val normalized = host.removeSuffix(".")
        if (!normalized.endsWith(".local")) return false
        val prefix = normalized.removeSuffix(".local")
        if (prefix.isEmpty()) return false
        val labels = prefix.split('.')
        return labels.all { MDNS_LABEL.matches(it) }
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return octets
    }

    private fun isPrivateIpv4(octets: IntArray, allowEmulatorHost: Boolean): Boolean {
        val b0 = octets[0]
        val b1 = octets[1]
        val b2 = octets[2]
        val b3 = octets[3]

        // Check Android emulator host alias before the broader 10/8 range.
        if (b0 == 10 && b1 == 0 && b2 == 2 && b3 == 2) {
            return allowEmulatorHost
        }

        return when {
            b0 == 10 -> true                                     // 10.0.0.0/8 (RFC1918)
            b0 == 172 && b1 in 16..31 -> true                    // 172.16.0.0/12 (RFC1918)
            b0 == 192 && b1 == 168 -> true                       // 192.168.0.0/16 (RFC1918)
            b0 == 169 && b1 == 254 -> true                       // 169.254.0.0/16 (link-local)
            b0 == 127 -> true                                    // 127.0.0.0/8 (loopback)
            else -> false
        }
    }

    private fun isPrivateIpv6(hostWithOptionalZone: String, allowEmulatorHost: Boolean): Boolean {
        val bare = hostWithOptionalZone.substringBefore('%')
        val address = runCatching { InetAddress.getByName(bare) }.getOrNull() ?: return false
        if (address !is Inet6Address) {
            // InetAddress.getByName parses IPv4-mapped IPv6 (e.g. ::ffff:192.168.1.1) as Inet4Address.
            val bytes = address.address
            if (bytes.size == 4) {
                val octets = IntArray(4) { bytes[it].toInt() and 0xFF }
                return isPrivateIpv4(octets, allowEmulatorHost)
            }
            return false
        }

        val bytes = address.address
        // Loopback ::1
        if (address.isLoopbackAddress) return true
        // Unspecified ::
        if (address.isAnyLocalAddress) return false

        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF

        // Unique Local Address fc00::/7
        if ((b0 and 0xFE) == 0xFC) return true
        // Link-local fe80::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true

        return false
    }
}
