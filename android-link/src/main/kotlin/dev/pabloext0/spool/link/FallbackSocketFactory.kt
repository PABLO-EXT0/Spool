package dev.pabloext0.spool.link

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Wraps a network-bound [SocketFactory] and falls back to [fallback] if creating
 * a socket fails with an [IOException] (for example, Android `netd` rejecting
 * `bindSocket()` with `EPERM` when a VPN or restricted network policy is active).
 */
class FallbackSocketFactory(
    private val primary: SocketFactory,
    private val fallback: SocketFactory = SocketFactory.getDefault(),
) : SocketFactory() {

    override fun createSocket(): Socket = try {
        primary.createSocket()
    } catch (_: IOException) {
        fallback.createSocket()
    }

    override fun createSocket(host: String, port: Int): Socket = try {
        primary.createSocket(host, port)
    } catch (_: IOException) {
        fallback.createSocket(host, port)
    }

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = try {
        primary.createSocket(host, port, localHost, localPort)
    } catch (_: IOException) {
        fallback.createSocket(host, port, localHost, localPort)
    }

    override fun createSocket(host: InetAddress, port: Int): Socket = try {
        primary.createSocket(host, port)
    } catch (_: IOException) {
        fallback.createSocket(host, port)
    }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = try {
        primary.createSocket(address, port, localAddress, localPort)
    } catch (_: IOException) {
        fallback.createSocket(address, port, localAddress, localPort)
    }
}
