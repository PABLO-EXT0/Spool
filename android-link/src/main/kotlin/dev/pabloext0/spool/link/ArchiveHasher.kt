package dev.pabloext0.spool.link

import java.io.InputStream
import java.security.MessageDigest

object ArchiveHasher {
    private const val CHUNK_SIZE_BYTES = 64 * 1024
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Streams [input] in 64 KiB chunks and returns `(bytesRead, lowercaseSha256Hex)`.
     */
    fun sha256Hex(input: InputStream): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK_SIZE_BYTES)
        var totalBytes = 0L

        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
            totalBytes += read
        }

        return totalBytes to bytesToLowerHex(digest.digest())
    }

    internal fun bytesToLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    internal fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { i ->
            val hi = hex[i * 2].digitToInt(16)
            val lo = hex[i * 2 + 1].digitToInt(16)
            ((hi shl 4) or lo).toByte()
        }
    }
}
