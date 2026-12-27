package dev.pabloext0.spool.link

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class RelayClientTest {
    private val phoneKey = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val nonce = "00112233445566778899aabbccddeeff"

    private fun withMockRelay(
        handler: (InputStream, java.io.OutputStream) -> Unit,
        block: (port: Int) -> Unit,
    ) {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverError = AtomicReference<Throwable?>(null)
        val worker = thread(isDaemon = true) {
            try {
                server.accept().use { sock ->
                    handler(sock.getInputStream(), sock.getOutputStream())
                }
            } catch (t: Throwable) {
                serverError.set(t)
            }
        }
        try {
            block(server.localPort)
        } finally {
            server.close()
            worker.join(3_000)
        }
    }

    private fun readAsciiLine(input: InputStream): String {
        val buf = ArrayList<Byte>()
        while (true) {
            val b = input.read()
            if (b < 0) break
            if (b == '\n'.code) break
            buf.add(b.toByte())
        }
        return String(buf.toByteArray(), Charsets.US_ASCII)
    }

    @Test
    fun handshakeSucceedsAndPassesBinaryPayloadWithByteCounting() {
        val outbound = ByteArray(256) { it.toByte() }
        val inbound = ByteArray(256) { (255 - it).toByte() }
        val receivedOnServer = AtomicReference<ByteArray>()
        val offeredProof = AtomicReference<String>()

        withMockRelay(
            handler = { input, output ->
                output.write("SPR1 $nonce\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                offeredProof.set(readAsciiLine(input))
                output.write("ok\n".toByteArray(Charsets.US_ASCII))
                output.flush()

                val buf = ByteArray(outbound.size)
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                receivedOnServer.set(buf.copyOf(read))

                output.write(inbound)
                output.flush()
            },
        ) { port ->
            val config = RelayConfig("127.0.0.1", port, phoneKey)
            val expectedProof = RelayClient(config).proof(nonce)
            val countedBytes = AtomicLong(0L)
            val factory = RelaySocketFactory(config) { countedBytes.addAndGet(it) }

            factory.createSocket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", 7433), 3_000)
                assertTrue(socket.isConnected)

                socket.getOutputStream().write(outbound)
                socket.getOutputStream().flush()

                val reply = ByteArray(inbound.size)
                var totalRead = 0
                while (totalRead < reply.size) {
                    val n = socket.getInputStream().read(reply, totalRead, reply.size - totalRead)
                    if (n < 0) break
                    totalRead += n
                }
                assertArrayEquals(inbound, reply)
            }

            assertEquals("phone $expectedProof", offeredProof.get())
            assertArrayEquals(outbound, receivedOnServer.get())
            assertEquals((outbound.size + inbound.size).toLong(), countedBytes.get())
        }
    }

    @Test(expected = RelayAwayException::class)
    fun awayReplyThrowsRelayAwayException() {
        withMockRelay(
            handler = { input, output ->
                output.write("SPR1 $nonce\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                readAsciiLine(input)
                output.write("away\n".toByteArray(Charsets.US_ASCII))
                output.flush()
            },
        ) { port ->
            RelayClient(RelayConfig("127.0.0.1", port, phoneKey)).dial()
        }
    }

    @Test(expected = IOException::class)
    fun invalidGreetingThrowsIOException() {
        withMockRelay(
            handler = { _, output ->
                output.write("HTTP/1.1 200 OK\n".toByteArray(Charsets.US_ASCII))
                output.flush()
            },
        ) { port ->
            RelayClient(RelayConfig("127.0.0.1", port, phoneKey)).dial()
        }
    }

    @Test(expected = IOException::class)
    fun closedSocketAfterProofThrowsIOException() {
        withMockRelay(
            handler = { input, output ->
                output.write("SPR1 $nonce\n".toByteArray(Charsets.US_ASCII))
                output.flush()
                readAsciiLine(input)
                // Simulate relay silently dropping connection on bad HMAC
            },
        ) { port ->
            RelayClient(RelayConfig("127.0.0.1", port, phoneKey)).dial()
        }
    }

    @Test
    fun relayConfigToStringDoesNotLeakPhoneKey() {
        val config = RelayConfig("relay.example.com", 47_821, phoneKey)
        val text = config.toString()
        assertEquals("RelayConfig(relay.example.com:47821)", text)
        assertFalse(text.contains(phoneKey))
    }

    @Test
    fun relayConfigValidationAndJsonRoundTrip() {
        val valid = RelayConfig.of("  relay.example.com  ", 47_821, phoneKey.uppercase())
        assertNotNull(valid)
        assertEquals("relay.example.com", valid!!.host)
        assertEquals(phoneKey, valid.phoneKey)

        assertNull(RelayConfig.of("", 47_821, phoneKey))
        assertNull(RelayConfig.of("relay.example.com", 0, phoneKey))
        assertNull(RelayConfig.of("relay.example.com", 47_821, "short"))

        val snake = RelayConfig.fromJson(valid.toJson())
        assertEquals(valid, snake)

        val camelJson = JSONObject()
            .put("host", "relay.example.com")
            .put("port", 47_821)
            .put("phoneKey", phoneKey)
        assertEquals(valid, RelayConfig.fromJson(camelJson))

        assertEquals(ConnectionKind.REMOTE, ConnectionKind.fromWire("remote"))
    }

    @Test
    fun proofUsesNulSeparatorMatchingSpoolRelay() {
        val config = RelayConfig("127.0.0.1", RelayConfig.DEFAULT_PORT, phoneKey)
        val actual = RelayClient(config).proof(nonce)

        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        val keyBytes = phoneKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        mac.init(javax.crypto.spec.SecretKeySpec(keyBytes, "HmacSHA256"))
        mac.update("phone\u0000$nonce".toByteArray(Charsets.US_ASCII))
        val expected = mac.doFinal().joinToString("") { "%02x".format(it) }

        assertEquals(expected, actual)
    }
}
