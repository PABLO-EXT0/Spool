package dev.pabloext0.spool.link

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Password hashing utility for Spool's local app lock.
 * Encodes hashes as `pbkdf2-sha256$<iterations>$<saltHex>$<hashHex>`.
 */
object AppLockHasher {
    private const val FORMAT_PREFIX = "pbkdf2-sha256"
    private const val JCE_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val DEFAULT_ITERATIONS = 120_000
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    private val secureRandom = SecureRandom()

    fun hashPassword(password: String): String {
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        val derived = deriveKey(password, salt, DEFAULT_ITERATIONS, KEY_BITS)
        return "$FORMAT_PREFIX$$DEFAULT_ITERATIONS$${salt.toHex()}$${derived.toHex()}"
    }

    fun verifyPassword(password: String, storedHash: String): Boolean {
        val parts = storedHash.split('$')
        if (parts.size != 4) return false
        if (parts[0] != FORMAT_PREFIX) return false

        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations <= 0) return false

        val salt = hexToBytes(parts[2]) ?: return false
        val expectedHash = hexToBytes(parts[3]) ?: return false
        if (salt.isEmpty() || expectedHash.isEmpty()) return false

        val actualHash = runCatching {
            deriveKey(password, salt, iterations, expectedHash.size * 8)
        }.getOrNull() ?: return false

        return MessageDigest.isEqual(actualHash, expectedHash)
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int, keyBits: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, keyBits)
        return try {
            val factory = SecretKeyFactory.getInstance(JCE_ALGORITHM)
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun ByteArray.toHex(): String {
        val chars = CharArray(size * 2)
        val hexDigits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hexDigits[v ushr 4]
            chars[i * 2 + 1] = hexDigits[v and 0x0F]
        }
        return String(chars)
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
