package dev.pabloext0.spool.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionPriorityTest {
    @Test
    fun prefersHomeLanOverDirectWifi() {
        val selection = ConnectionPriority.select(
            homeLan = ConnectionCandidate(ConnectionKind.HOME_LAN, "192.168.1.20", 7433, reachable = true),
            directWifi = ConnectionCandidate(ConnectionKind.DIRECT_WIFI, "192.168.49.1", 7433, reachable = true),
            manualAddress = "10.0.0.5",
            manualReachable = true,
        )
        assertEquals(ConnectionKind.HOME_LAN, selection.kind)
        assertEquals("192.168.1.20", selection.host)
        assertEquals("home_lan", selection.source)
    }

    @Test
    fun fallsBackToDirectWifiWhenHomeLanUnreachable() {
        val selection = ConnectionPriority.select(
            homeLan = ConnectionCandidate(ConnectionKind.HOME_LAN, "192.168.1.20", 7433, reachable = false),
            directWifi = ConnectionCandidate(ConnectionKind.DIRECT_WIFI, "192.168.49.1", 7433, reachable = true),
        )
        assertEquals(ConnectionKind.DIRECT_WIFI, selection.kind)
        assertEquals("192.168.49.1", selection.host)
        assertEquals("direct_wifi", selection.source)
    }

    @Test
    fun fallsBackToValidatedManualAddress() {
        val selection = ConnectionPriority.select(
            homeLan = null,
            directWifi = ConnectionCandidate(ConnectionKind.DIRECT_WIFI, "192.168.49.1", 7433, reachable = false),
            manualAddress = "10.0.0.42",
            manualPort = 7444,
            manualReachable = true,
        )
        assertEquals(ConnectionKind.HOME_LAN, selection.kind)
        assertEquals("10.0.0.42", selection.host)
        assertEquals(7444, selection.port)
        assertEquals("manual", selection.source)
    }

    @Test
    fun rejectsPublicManualAddressAndReturnsOffline() {
        val selection = ConnectionPriority.select(
            homeLan = ConnectionCandidate(ConnectionKind.HOME_LAN, "8.8.8.8", 7433, reachable = true),
            directWifi = null,
            manualAddress = "example.com",
            manualReachable = true,
        )
        assertEquals(ConnectionKind.OFFLINE, selection.kind)
        assertNull(selection.host)
        assertNull(selection.port)
        assertEquals("offline", selection.source)
    }
}
