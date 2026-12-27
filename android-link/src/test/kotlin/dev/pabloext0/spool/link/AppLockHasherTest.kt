package dev.pabloext0.spool.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockHasherTest {
    @Test
    fun roundTripVerifiesMatchingPassword() {
        val hash = AppLockHasher.hashPassword("correct-horse-battery-staple")
        val parts = hash.split('$')
        assertEquals(4, parts.size)
        assertEquals("pbkdf2-sha256", parts[0])
        assertEquals("120000", parts[1])
        assertEquals(32, parts[2].length) // 16 bytes hex
        assertEquals(64, parts[3].length) // 32 bytes hex

        assertTrue(AppLockHasher.verifyPassword("correct-horse-battery-staple", hash))
    }

    @Test
    fun rejectsWrongPassword() {
        val hash = AppLockHasher.hashPassword("secret-pin-1234")
        assertFalse(AppLockHasher.verifyPassword("secret-pin-1235", hash))
        assertFalse(AppLockHasher.verifyPassword("", hash))
        assertFalse(AppLockHasher.verifyPassword("SECRET-PIN-1234", hash))
    }

    @Test
    fun rejectsMalformedHashes() {
        val malformed = listOf(
            "",
            "   ",
            "pbkdf2-sha256\$120000\$abcd",
            "pbkdf2-sha256\$120000\$abcd\$ef01\$extra",
            "scrypt\$120000\$00112233445566778899aabbccddeeff\$0011",
            "pbkdf2-sha256\$notanumber\$0011\$2233",
            "pbkdf2-sha256\$0\$0011\$2233",
            "pbkdf2-sha256\$-10\$0011\$2233",
            "pbkdf2-sha256\$120000\$zz\$2233",
            "pbkdf2-sha256\$120000\$abc\$2233",
            "pbkdf2-sha256\$120000\$\$2233",
            "pbkdf2-sha256\$120000\$0011\$",
        )
        for (stored in malformed) {
            assertFalse("Expected malformed hash '$stored' to be rejected", AppLockHasher.verifyPassword("password", stored))
        }
    }

    @Test
    fun usesDistinctSaltsForSamePassword() {
        val first = AppLockHasher.hashPassword("same-password")
        val second = AppLockHasher.hashPassword("same-password")
        assertNotEquals(first, second)
        assertTrue(AppLockHasher.verifyPassword("same-password", first))
        assertTrue(AppLockHasher.verifyPassword("same-password", second))
    }
}
