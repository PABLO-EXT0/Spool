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

    @Test
    fun roundTripsWithoutAndWithRelay() {
        val phoneKey = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val withoutRelay = PairingPayload(
            version = 1,
            token = "tok_1",
            sasCode = "482910",
            host = "192.168.1.50",
            port = 7433,
            certFingerprintSha256 = validFp,
            hostName = "Desk PC",
        )
        val parsedPlain = PairingUri.parse(withoutRelay.toUriString())
        assertEquals(withoutRelay, parsedPlain)

        val withRelay = withoutRelay.copy(
            relay = RelayConfig("relay.example.com", 47_821, phoneKey),
        )
        val uriWithRelay = withRelay.toUriString()
        assertEquals(true, uriWithRelay.contains("&relay="))
        assertEquals(true, uriWithRelay.contains("&rk="))
        assertEquals(withRelay, PairingUri.parse(uriWithRelay))

        val withIpv6Relay = withoutRelay.copy(
            relay = RelayConfig("2001:db8::1", 47_822, phoneKey),
        )
        assertEquals(withIpv6Relay, PairingUri.parse(withIpv6Relay.toUriString()))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPartialRelayParams() {
        val uri = "spool://pair?v=1&token=t1&sas=123456&host=192.168.1.10&port=7433&fp=$validFp&name=PC&relay=relay.example.com:47821"
        PairingUri.parse(uri)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedRelayKey() {
        val uri = "spool://pair?v=1&token=t1&sas=123456&host=192.168.1.10&port=7433&fp=$validFp&name=PC&relay=relay.example.com:47821&rk=nothex"
        PairingUri.parse(uri)
    }
}
