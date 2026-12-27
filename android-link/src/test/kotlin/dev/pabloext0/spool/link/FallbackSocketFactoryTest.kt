package dev.pabloext0.spool.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import javax.net.SocketFactory

class FallbackSocketFactoryTest {

    private class FakeSocketFactory(
        private val result: Socket? = null,
        private val failure: SocketException? = null,
    ) : SocketFactory() {
        var callCount: Int = 0

        private fun nextSocket(): Socket {
            callCount += 1
            failure?.let { throw it }
            return result ?: Socket()
        }

        override fun createSocket(): Socket = nextSocket()
        override fun createSocket(host: String, port: Int): Socket = nextSocket()
        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = nextSocket()
        override fun createSocket(host: InetAddress, port: Int): Socket = nextSocket()
        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = nextSocket()
    }

    @Test
    fun fallsBackWhenPrimaryThrowsEpermSocketException() {
        val fallbackSocket = Socket()
        val primary = FakeSocketFactory(
            failure = SocketException("Binding socket to network 250 failed: EPERM (Operation not permitted)"),
        )
        val fallback = FakeSocketFactory(result = fallbackSocket)
        val factory = FallbackSocketFactory(primary = primary, fallback = fallback)
        val loopback = InetAddress.getLoopbackAddress()

        assertSame(fallbackSocket, factory.createSocket())
        assertSame(fallbackSocket, factory.createSocket("192.168.1.10", 8443))
        assertSame(fallbackSocket, factory.createSocket("192.168.1.10", 8443, loopback, 0))
        assertSame(fallbackSocket, factory.createSocket(loopback, 8443))
        assertSame(fallbackSocket, factory.createSocket(loopback, 8443, loopback, 0))

        assertEquals(5, primary.callCount)
        assertEquals(5, fallback.callCount)
    }

    @Test
    fun returnsPrimarySocketAndNeverCallsFallbackOnSuccess() {
        val primarySocket = Socket()
        val primary = FakeSocketFactory(result = primarySocket)
        val fallback = FakeSocketFactory(result = Socket())
        val factory = FallbackSocketFactory(primary = primary, fallback = fallback)
        val loopback = InetAddress.getLoopbackAddress()

        assertSame(primarySocket, factory.createSocket())
        assertSame(primarySocket, factory.createSocket("192.168.1.10", 8443))
        assertSame(primarySocket, factory.createSocket("192.168.1.10", 8443, loopback, 0))
        assertSame(primarySocket, factory.createSocket(loopback, 8443))
        assertSame(primarySocket, factory.createSocket(loopback, 8443, loopback, 0))

        assertEquals(5, primary.callCount)
        assertEquals(0, fallback.callCount)
    }
}
