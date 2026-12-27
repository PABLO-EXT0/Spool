package dev.pabloext0.spool.link

import org.junit.Assert.assertEquals
import org.junit.Test

class PairingUriTest {
    private val validFp = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun parsesValidPairingUri() {
        val uri = "spool://pair?v=1&token=tok_abc123&sas=482910&host=192.168.1.50&port=7433&fp=$validFp&name=Living%20Room%20PC"
        val parsed = PairingUri.parse(uri)

        assertEquals(1, parsed.version)
        assertEquals("tok_abc123", parsed.token)
        assertEquals("482910", parsed.sasCode)
        assertEquals("192.168.1.50", parsed.host)
        assertEquals(7433, parsed.port)
        assertEquals(validFp, parsed.certFingerprintSha256)
        assertEquals("Living Room PC", parsed.hostName)
    }

    @Test
    fun normalizesUppercaseAndColonFingerprint() {
        val colonFp = validFp.uppercase().chunked(2).joinToString(":")
        val uri = "spool://pair?v=1&token=t1&sas=000123&host=desktop.local&port=7433&fp=$colonFp&name=PC"
        val parsed = PairingUri.parse(uri)
        assertEquals(validFp, parsed.certFingerprintSha256)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWrongScheme() {
        PairingUri.parse("https://pair?v=1&token=t1&sas=123456&host=192.168.1.10&port=7433&fp=$validFp&name=PC")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedVersion() {
        PairingUri.parse("spool://pair?v=2&token=t1&sas=123456&host=192.168.1.10&port=7433&fp=$validFp&name=PC")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidSas() {
        PairingUri.parse("spool://pair?v=1&token=t1&sas=12ab56&host=192.168.1.10&port=7433&fp=$validFp&name=PC")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidFingerprint() {
        PairingUri.parse("spool://pair?v=1&token=t1&sas=123456&host=192.168.1.10&port=7433&fp=deadbeef&name=PC")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidPort() {
        PairingUri.parse("spool://pair?v=1&token=t1&sas=123456&host=192.168.1.10&port=70000&fp=$validFp&name=PC")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPublicHost() {
        PairingUri.parse("spool://pair?v=1&token=t1&sas=123456&host=8.8.8.8&port=7433&fp=$validFp&name=PC")
    }

    @Test
    fun respectsAllowEmulatorHostFlag() {
        val uri = "spool://pair?v=1&token=t1&sas=123456&host=10.0.2.2&port=7433&fp=$validFp&name=Emu"
        val failed = runCatching { PairingUri.parse(uri, allowEmulatorHost = false) }.isFailure
        assertEquals(true, failed)

        val parsed = PairingUri.parse(uri, allowEmulatorHost = true)
        assertEquals("10.0.2.2", parsed.host)
    }
}
