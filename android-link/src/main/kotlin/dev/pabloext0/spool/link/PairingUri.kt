package dev.pabloext0.spool.link

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class PairingPayload(
    val version: Int,
    val token: String,
    val sasCode: String,
    val host: String,
    val port: Int,
    val certFingerprintSha256: String,
    val hostName: String,
) {
    fun toUriString(): String {
        fun enc(v: String): String = URLEncoder.encode(v, StandardCharsets.UTF_8.name())
        return "spool://pair?v=$version" +
            "&token=${enc(token)}" +
            "&sas=${enc(sasCode)}" +
            "&host=${enc(host)}" +
            "&port=$port" +
            "&fp=${enc(certFingerprintSha256)}" +
            "&name=${enc(hostName)}"
    }
}

object PairingUri {
    private val SAS_REGEX = Regex("^\\d{6}$")
    private val FINGERPRINT_HEX_REGEX = Regex("^[0-9a-f]{64}$")

    fun parse(rawUri: String, allowEmulatorHost: Boolean = false): PairingPayload {
        val uri = try {
            URI(rawUri.trim())
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid pairing URI syntax: ${e.message}", e)
        }

        require(uri.scheme.equals("spool", ignoreCase = true)) {
            "Unsupported URI scheme: ${uri.scheme}"
        }
        require(uri.host.equals("pair", ignoreCase = true)) {
            "Unsupported pairing URI action: ${uri.host}"
        }

        val query = uri.rawQuery
        require(!query.isNullOrBlank()) { "Pairing URI is missing query parameters" }

        val params = parseQuery(query)

        val versionStr = params["v"]
        require(versionStr == PROTOCOL_VERSION.toString()) {
            "Unsupported protocol version: $versionStr (expected $PROTOCOL_VERSION)"
        }

        val token = params["token"]?.trim().orEmpty()
        require(token.isNotEmpty()) { "Pairing token must not be empty" }

        val sasCode = params["sas"]?.trim().orEmpty()
        require(SAS_REGEX.matches(sasCode)) { "SAS code must be exactly 6 digits" }

        val host = params["host"]?.trim().orEmpty()
        require(host.isNotEmpty()) { "Host must not be empty" }
        require(PrivateLanGuard.isPrivateLanHost(host, allowEmulatorHost)) {
            "Pairing host is not a permitted private LAN address: $host"
        }

        val portStr = params["port"]?.trim().orEmpty()
        val port = portStr.toIntOrNull()
        require(port != null && port in 1..65535) {
            "Port must be an integer in 1..65535, got: $portStr"
        }

        val fp = PinnedTlsClient.normalizeFingerprint(params["fp"].orEmpty())
        require(FINGERPRINT_HEX_REGEX.matches(fp)) {
            "Certificate fingerprint must be a 64-character SHA-256 hex string"
        }

        val name = params["name"]?.trim().takeUnless { it.isNullOrEmpty() } ?: host

        return PairingPayload(
            version = PROTOCOL_VERSION,
            token = token,
            sasCode = sasCode,
            host = host,
            port = port,
            certFingerprintSha256 = fp,
            hostName = name,
        )
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawValue = if (idx >= 0) pair.substring(idx + 1) else ""
            val key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name())
            val value = URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name())
            result[key] = value
        }
        return result
    }
}
