package dev.pabloext0.spool.link

import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class RelayAwayException(
    message: String = "Your PC is offline or asleep",
) : IOException(message)

/**
 * Client for the blind Spool relay (`SPR1`).
 * Performs the HMAC-SHA256 phone handshake and returns the raw TCP [Socket]
 * without buffering so subsequent TLS bytes remain completely untouched.
 */
class RelayClient(
    private val config: RelayConfig,
    private val connectTimeoutMs: Int = 5_000,
    private val answerTimeoutMs: Int = 12_000,
) {
    fun dial(): Socket {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(config.host, config.port), connectTimeoutMs)
            socket.soTimeout = connectTimeoutMs

            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val greeting = readLine(input)
            val parts = greeting.split(' ')
            if (parts.size != 2 || parts[0] != GREETING || !NONCE_REGEX.matches(parts[1])) {
                throw IOException("Unexpected relay greeting: $greeting")
            }

            val nonce = parts[1]
            val line = "phone ${proof(nonce)}\n"
            output.write(line.toByteArray(Charsets.US_ASCII))
            output.flush()

            socket.soTimeout = answerTimeoutMs
            val reply = readLine(input)
            return when (reply) {
                "ok" -> {
                    socket.soTimeout = 0
                    socket
                }
                "away" -> {
                    socket.close()
                    throw RelayAwayException()
                }
                else -> throw IOException("Unexpected relay reply: $reply")
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    internal fun proof(nonce: String): String {
        val keyBytes = decodeHex(config.phoneKey)
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(keyBytes, HMAC_ALGORITHM))
        mac.update("phone".toByteArray(Charsets.US_ASCII))
        mac.update(0.toByte())
        mac.update(nonce.toByteArray(Charsets.US_ASCII))
        return encodeHex(mac.doFinal())
    }

    private fun readLine(input: InputStream): String {
        val buf = ByteArray(MAX_LINE)
        var count = 0
        while (true) {
            val b = input.read()
            if (b < 0) {
                throw IOException("Relay closed connection unexpectedly")
            }
            if (b == '\n'.code) {
                val end = if (count > 0 && buf[count - 1] == '\r'.code.toByte()) count - 1 else count
                return String(buf, 0, end, Charsets.US_ASCII)
            }
            if (count >= MAX_LINE) {
                throw IOException("Relay line exceeded $MAX_LINE bytes")
            }
            buf[count++] = b.toByte()
        }
    }

    companion object {
        const val GREETING: String = "SPR1"
        const val MAX_LINE: Int = 256
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private val NONCE_REGEX = Regex("^[0-9a-fA-F]{32}$")
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private fun decodeHex(hex: String): ByteArray {
            val len = hex.length
            require(len % 2 == 0) { "Hex string must have even length" }
            val out = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                val hi = Character.digit(hex[i], 16)
                val lo = Character.digit(hex[i + 1], 16)
                require(hi >= 0 && lo >= 0) { "Invalid hex character" }
                out[i / 2] = ((hi shl 4) or lo).toByte()
                i += 2
            }
            return out
        }

        private fun encodeHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xff
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0f]
            }
            return String(out)
        }
    }
}
