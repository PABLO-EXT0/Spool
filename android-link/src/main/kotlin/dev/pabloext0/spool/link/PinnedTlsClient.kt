package dev.pabloext0.spool.link

import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

object PinnedTlsClient {
    private val FINGERPRINT_HEX_REGEX = Regex("^[0-9a-f]{64}$")

    fun normalizeFingerprint(fingerprint: String): String =
        fingerprint.replace(":", "").replace(" ", "").trim().lowercase()

    fun sha256Hex(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return ArchiveHasher.bytesToLowerHex(digest)
    }

    /**
     * Builds an [OkHttpClient] that accepts only a peer leaf certificate whose
     * DER-encoded SHA-256 fingerprint matches [expectedFingerprintSha256] using
     * constant-time byte comparison. Redirects are disabled to prevent leaving the LAN.
     */
    fun buildPinnedClient(
        expectedFingerprintSha256: String,
        socketFactory: SocketFactory? = null,
        connectTimeoutMs: Long = 5000,
        readTimeoutMs: Long = 30000,
    ): OkHttpClient {
        val normalizedExpected = normalizeFingerprint(expectedFingerprintSha256)
        require(FINGERPRINT_HEX_REGEX.matches(normalizedExpected)) {
            "Expected certificate fingerprint must be a 64-character SHA-256 hex string"
        }
        val expectedBytes = ArchiveHasher.hexToBytes(normalizedExpected)

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificate authentication is not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Server presented an empty certificate chain")
                }
                val leaf = chain[0]
                val actualBytes = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
                    val actualHex = ArchiveHasher.bytesToLowerHex(actualBytes)
                    throw CertificateException(
                        "Pinned TLS certificate fingerprint mismatch: expected=$normalizedExpected actual=$actualHex"
                    )
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }

        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            // Authentication is strictly by pinned leaf certificate SHA-256 fingerprint,
            // as Spool hosts serve self-signed certs on dynamic LAN/Direct Wi-Fi IPs.
            .hostnameVerifier { _, _ -> true }
            .apply {
                if (socketFactory != null) {
                    socketFactory(socketFactory)
                }
            }
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
