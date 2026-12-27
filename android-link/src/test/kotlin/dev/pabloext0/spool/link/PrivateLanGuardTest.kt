package dev.pabloext0.spool.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateLanGuardTest {
    @Test
    fun acceptsPrivateIpv4Ranges() {
        val allowed = listOf(
            "10.0.0.1",
            "10.255.255.254",
            "172.16.0.1",
            "172.24.10.5",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.1.42",
            "169.254.10.20",
            "127.0.0.1",
            "127.0.0.2",
        )
        for (host in allowed) {
            assertTrue("Expected $host to be accepted", PrivateLanGuard.isPrivateLanHost(host))
        }
    }

    @Test
    fun acceptsPrivateIpv6AndMdns() {
        val allowed = listOf(
            "::1",
            "[::1]",
            "fc00::1",
            "fd12:3456:789a::1",
            "[fd12:3456:789a::1]",
            "fe80::1",
            "fe80::1%eth0",
            "[fe80::1%wlan0]",
            "::ffff:192.168.1.10",
            "desktop.local",
            "my-pc.local.",
            "living-room.spool.local",
        )
        for (host in allowed) {
            assertTrue("Expected $host to be accepted", PrivateLanGuard.isPrivateLanHost(host))
        }
    }

    @Test
    fun handlesEmulatorHostFlag() {
        assertFalse(PrivateLanGuard.isPrivateLanHost("10.0.2.2", allowEmulatorHost = false))
        assertTrue(PrivateLanGuard.isPrivateLanHost("10.0.2.2", allowEmulatorHost = true))
    }

    @Test
    fun rejectsPublicIpsAndExternalDomains() {
        val rejected = listOf(
            "",
            "   ",
            "0.0.0.0",
            "::",
            "8.8.8.8",
            "1.1.1.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.169.0.1",
            "100.64.0.1",
            "2001:4860:4860::8888",
            "::ffff:8.8.8.8",
            "example.com",
            "spool.example.com",
            "google.com",
            "localhost",
            "myhost",
            ".local",
        )
        for (host in rejected) {
            assertFalse("Expected $host to be rejected", PrivateLanGuard.isPrivateLanHost(host))
        }
    }

    @Test
    fun detectsVpnCgnatIpv4Range() {
        val allowed = listOf(
            "100.64.0.0",
            "100.64.0.1",
            "100.100.100.100",
            "100.127.255.255",
        )
        for (host in allowed) {
            assertTrue("Expected $host to be CGNAT", PrivateLanGuard.isVpnCgnatIpv4(host))
        }

        val rejected = listOf(
            "100.63.255.255",
            "100.128.0.0",
            "192.168.1.1",
            "10.0.0.1",
            "8.8.8.8",
            "",
            "example.com",
        )
        for (host in rejected) {
            assertFalse("Expected $host not to be CGNAT", PrivateLanGuard.isVpnCgnatIpv4(host))
        }
    }

    @Test
    fun acceptsValidAwayHosts() {
        val allowed = listOf(
            "192.168.1.42",
            "10.0.0.1",
            "100.64.0.1",
            "100.127.255.254",
            "8.8.8.8",
            "203.0.113.10",
            "2001:4860:4860::8888",
            "[2001:4860:4860::8888]",
            "desktop.local",
            "spool.example.com",
            "my-node.tail1234.ts.net",
            "home.example.org.",
        )
        for (host in allowed) {
            assertTrue("Expected $host to be valid away host", PrivateLanGuard.isValidAwayHost(host))
        }
    }

    @Test
    fun rejectsInvalidAwayHosts() {
        val rejected = listOf(
            "",
            "   ",
            "0.0.0.0",
            "::",
            "[::]",
            "https://spool.example.com",
            "http://100.64.0.1",
            "spool.example.com/path",
            "spool.example.com/v1/info",
            "bad host.example.com",
            "999.999.999.999",
            "1.2.3",
            ".example.com",
            "a".repeat(254) + ".com",
        )
        for (host in rejected) {
            assertFalse("Expected $host to be rejected as away host", PrivateLanGuard.isValidAwayHost(host))
        }
    }

    @Test
    fun requireAllowedHostRespectsFlag() {
        assertEquals("192.168.1.10", PrivateLanGuard.requireAllowedHost(" 192.168.1.10 ", allowAwayHost = false))
        assertEquals("100.64.0.5", PrivateLanGuard.requireAllowedHost("100.64.0.5", allowAwayHost = true))
        assertEquals("spool.example.com", PrivateLanGuard.requireAllowedHost("spool.example.com", allowAwayHost = true))
        assertEquals("10.0.2.2", PrivateLanGuard.requireAllowedHost("10.0.2.2", allowAwayHost = false, allowEmulatorHost = true))

        val lanRejected = runCatching {
            PrivateLanGuard.requireAllowedHost("100.64.0.5", allowAwayHost = false)
        }
        assertTrue(lanRejected.exceptionOrNull() is IllegalArgumentException)

        val awayRejected = runCatching {
            PrivateLanGuard.requireAllowedHost("https://spool.example.com", allowAwayHost = true)
        }
        assertTrue(awayRejected.exceptionOrNull() is IllegalArgumentException)
    }
}
