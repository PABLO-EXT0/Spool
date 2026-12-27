package dev.pabloext0.spool.link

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
}
