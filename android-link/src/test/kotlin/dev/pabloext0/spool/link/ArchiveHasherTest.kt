package dev.pabloext0.spool.link

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class ArchiveHasherTest {
    @Test
    fun hashesEmptyStream() {
        val (bytes, hex) = ArchiveHasher.sha256Hex(ByteArrayInputStream(ByteArray(0)))
        assertEquals(0L, bytes)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", hex)
    }

    @Test
    fun hashesKnownInput() {
        val data = "hello world".toByteArray(StandardCharsets.UTF_8)
        val (bytes, hex) = ArchiveHasher.sha256Hex(ByteArrayInputStream(data))
        assertEquals(11L, bytes)
        assertEquals("b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9", hex)
    }

    @Test
    fun hashesMultiChunkStream() {
        val size = 200 * 1024 + 137 // spans multiple 64 KiB chunks
        val data = ByteArray(size) { i -> (i * 31 + 7).toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

        val (bytes, hex) = ArchiveHasher.sha256Hex(ByteArrayInputStream(data))
        assertEquals(size.toLong(), bytes)
        assertEquals(expected, hex)
    }
}
