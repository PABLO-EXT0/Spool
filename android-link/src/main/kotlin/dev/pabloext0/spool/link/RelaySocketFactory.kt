package dev.pabloext0.spool.link

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/**
 * [SocketFactory] that tunnels OkHttp TLS connections through a blind Spool relay.
 *
 * OkHttp typically calls [createSocket] with no arguments and then invokes
 * `connect(address, timeout)` on the returned socket. [CountingRelaySocket]
 * handles both deferred and immediate connection styles and counts raw
 * transferred bytes via [onBytesTransferred].
 */
class RelaySocketFactory(
    private val relay: RelayConfig,
    private val onBytesTransferred: (Long) -> Unit = {},
) : SocketFactory() {

    override fun createSocket(): Socket =
        CountingRelaySocket(relay, onBytesTransferred)

    override fun createSocket(host: String, port: Int): Socket =
        dialConnected()

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = dialConnected()

    override fun createSocket(host: InetAddress, port: Int): Socket =
        dialConnected()

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = dialConnected()

    private fun dialConnected(): Socket =
        CountingRelaySocket(relay, onBytesTransferred).apply {
            attach(RelayClient(relay).dial())
        }
}

internal class CountingRelaySocket(
    private val relay: RelayConfig,
    private val onBytesTransferred: (Long) -> Unit,
) : Socket() {
    private val lock = Any()

    @Volatile
    private var delegate: Socket? = null

    @Volatile
    private var closed: Boolean = false

    private var pendingSoTimeout: Int = 0
    private var pendingTcpNoDelay: Boolean? = null
    private var pendingKeepAlive: Boolean? = null
    private var pendingReuseAddress: Boolean? = null
    private var pendingSendBufferSize: Int? = null
    private var pendingReceiveBufferSize: Int? = null
    private var pendingOobInline: Boolean? = null
    private var pendingTrafficClass: Int? = null
    private var pendingSoLingerOn: Boolean? = null
    private var pendingSoLingerTimeout: Int = 0

    @Volatile
    private var wrappedInput: InputStream? = null

    @Volatile
    private var wrappedOutput: OutputStream? = null

    internal fun attach(socket: Socket) {
        synchronized(lock) {
            if (closed) {
                runCatching { socket.close() }
                throw IOException("Socket closed")
            }
            applyPendingOptions(socket)
            delegate = socket
        }
    }

    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, 0)
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        synchronized(lock) {
            if (closed) throw IOException("Socket closed")
            if (delegate != null) return
        }
        val connectTimeout = if (timeout > 0) timeout else 5_000
        val raw = RelayClient(relay, connectTimeoutMs = connectTimeout).dial()
        attach(raw)
    }

    private fun applyPendingOptions(socket: Socket) {
        if (pendingSoTimeout != 0) socket.soTimeout = pendingSoTimeout
        pendingTcpNoDelay?.let { socket.tcpNoDelay = it }
        pendingKeepAlive?.let { socket.keepAlive = it }
        pendingReuseAddress?.let { socket.reuseAddress = it }
        pendingSendBufferSize?.let { socket.sendBufferSize = it }
        pendingReceiveBufferSize?.let { socket.receiveBufferSize = it }
        pendingOobInline?.let { socket.oobInline = it }
        pendingTrafficClass?.let { socket.trafficClass = it }
        pendingSoLingerOn?.let { socket.setSoLinger(it, pendingSoLingerTimeout) }
    }

    private fun requireConnected(): Socket {
        return delegate ?: throw IOException("Relay socket is not connected")
    }

    override fun getInputStream(): InputStream {
        wrappedInput?.let { return it }
        synchronized(lock) {
            wrappedInput?.let { return it }
            val stream = CountingInputStream(requireConnected().getInputStream(), onBytesTransferred)
            wrappedInput = stream
            return stream
        }
    }

    override fun getOutputStream(): OutputStream {
        wrappedOutput?.let { return it }
        synchronized(lock) {
            wrappedOutput?.let { return it }
            val stream = CountingOutputStream(requireConnected().getOutputStream(), onBytesTransferred)
            wrappedOutput = stream
            return stream
        }
    }

    override fun close() {
        val toClose: Socket?
        synchronized(lock) {
            closed = true
            toClose = delegate
            delegate = null
            wrappedInput = null
            wrappedOutput = null
        }
        toClose?.close()
    }

    override fun isConnected(): Boolean = delegate?.isConnected == true
    override fun isClosed(): Boolean = closed || delegate?.isClosed == true
    override fun isBound(): Boolean = delegate?.isBound == true
    override fun isInputShutdown(): Boolean = delegate?.isInputShutdown == true
    override fun isOutputShutdown(): Boolean = delegate?.isOutputShutdown == true

    override fun shutdownInput() {
        delegate?.shutdownInput()
    }

    override fun shutdownOutput() {
        delegate?.shutdownOutput()
    }

    override fun getInetAddress(): InetAddress? = delegate?.inetAddress
    override fun getPort(): Int = delegate?.port ?: 0
    override fun getRemoteSocketAddress(): SocketAddress? = delegate?.remoteSocketAddress
    override fun getLocalAddress(): InetAddress = delegate?.localAddress ?: InetAddress.getLocalHost()
    override fun getLocalPort(): Int = delegate?.localPort ?: -1
    override fun getLocalSocketAddress(): SocketAddress? = delegate?.localSocketAddress

    override fun getSoTimeout(): Int = delegate?.soTimeout ?: pendingSoTimeout
    override fun setSoTimeout(timeout: Int) {
        synchronized(lock) {
            pendingSoTimeout = timeout
            delegate?.soTimeout = timeout
        }
    }

    override fun getTcpNoDelay(): Boolean = delegate?.tcpNoDelay ?: (pendingTcpNoDelay ?: true)
    override fun setTcpNoDelay(on: Boolean) {
        synchronized(lock) {
            pendingTcpNoDelay = on
            delegate?.tcpNoDelay = on
        }
    }

    override fun getKeepAlive(): Boolean = delegate?.keepAlive ?: (pendingKeepAlive ?: false)
    override fun setKeepAlive(on: Boolean) {
        synchronized(lock) {
            pendingKeepAlive = on
            delegate?.keepAlive = on
        }
    }

    override fun getReuseAddress(): Boolean = delegate?.reuseAddress ?: (pendingReuseAddress ?: false)
    override fun setReuseAddress(on: Boolean) {
        synchronized(lock) {
            pendingReuseAddress = on
            delegate?.reuseAddress = on
        }
    }

    override fun getSendBufferSize(): Int = delegate?.sendBufferSize ?: (pendingSendBufferSize ?: 0)
    override fun setSendBufferSize(size: Int) {
        synchronized(lock) {
            pendingSendBufferSize = size
            delegate?.sendBufferSize = size
        }
    }

    override fun getReceiveBufferSize(): Int = delegate?.receiveBufferSize ?: (pendingReceiveBufferSize ?: 0)
    override fun setReceiveBufferSize(size: Int) {
        synchronized(lock) {
            pendingReceiveBufferSize = size
            delegate?.receiveBufferSize = size
        }
    }

    override fun getOOBInline(): Boolean = delegate?.oobInline ?: (pendingOobInline ?: false)
    override fun setOOBInline(on: Boolean) {
        synchronized(lock) {
            pendingOobInline = on
            delegate?.oobInline = on
        }
    }

    override fun getTrafficClass(): Int = delegate?.trafficClass ?: (pendingTrafficClass ?: 0)
    override fun setTrafficClass(tc: Int) {
        synchronized(lock) {
            pendingTrafficClass = tc
            delegate?.trafficClass = tc
        }
    }

    override fun getSoLinger(): Int = delegate?.soLinger ?: if (pendingSoLingerOn == true) pendingSoLingerTimeout else -1
    override fun setSoLinger(on: Boolean, linger: Int) {
        synchronized(lock) {
            pendingSoLingerOn = on
            pendingSoLingerTimeout = linger
            delegate?.setSoLinger(on, linger)
        }
    }

    private class CountingInputStream(
        input: InputStream,
        private val onBytes: (Long) -> Unit,
    ) : FilterInputStream(input) {
        override fun read(): Int {
            val b = `in`.read()
            if (b >= 0) onBytes(1L)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = `in`.read(b, off, len)
            if (n > 0) onBytes(n.toLong())
            return n
        }
    }

    private class CountingOutputStream(
        output: OutputStream,
        private val onBytes: (Long) -> Unit,
    ) : FilterOutputStream(output) {
        override fun write(b: Int) {
            out.write(b)
            onBytes(1L)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            if (len > 0) onBytes(len.toLong())
        }
    }
}
