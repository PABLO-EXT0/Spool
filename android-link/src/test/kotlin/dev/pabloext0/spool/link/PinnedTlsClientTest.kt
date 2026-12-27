package dev.pabloext0.spool.link

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import javax.net.ssl.SSLHandshakeException

class PinnedTlsClientTest {
    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        server?.shutdown()
        server = null
    }

    @Test
    fun matchingFingerprintSucceedsAndStreamsVerifiedArchive() {
        val localhost = InetAddress.getByName("127.0.0.1").canonicalHostName
        val serverCert = HeldCertificate.Builder()
            .addSubjectAlternativeName(localhost)
            .addSubjectAlternativeName("127.0.0.1")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(serverCert)
            .build()

        val mockServer = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        server = mockServer

        val expectedFp = PinnedTlsClient.sha256Hex(serverCert.certificate)
        val payload = "verified archive payload bytes".repeat(100).toByteArray()
        val (expectedBytes, expectedHash) = ArchiveHasher.sha256Hex(ByteArrayInputStream(payload))

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "host_id": "host-1",
                      "host_name": "Test PC",
                      "version": "0.1.0",
                      "protocol_version": 1,
                      "cert_fingerprint_sha256": "$expectedFp",
                      "total_videos": 42,
                      "roots_online": 1,
                      "roots_total": 1
                    }
                    """.trimIndent()
                )
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "verified": true,
                      "bytes_written": $expectedBytes,
                      "sha256_hex": "$expectedHash",
                      "root_id": "root-1",
                      "dest_rel_path": "DCIM/clip.mp4",
                      "video_id": "vid-99"
                    }
                    """.trimIndent()
                )
        )

        val client = PinnedTlsClient.buildPinnedClient(expectedFingerprintSha256 = expectedFp)
        val api = SpoolApiClient(
            host = "127.0.0.1",
            port = mockServer.port,
            client = client,
            bearerToken = "tok-secret",
        )

        val info = api.getInfo()
        assertEquals("host-1", info.hostId)
        assertEquals(42L, info.totalVideos)

        val progressCalls = mutableListOf<Long>()
        val upload = api.uploadArchive(
            rootId = "root-1",
            relPath = "DCIM/clip.mp4",
            expectedBytes = expectedBytes,
            expectedSha256 = expectedHash,
            inputStreamProvider = { ByteArrayInputStream(payload) },
            onProgress = { sent, _ -> progressCalls.add(sent) },
        )
        assertTrue(upload.verified)
        assertEquals(expectedBytes, upload.bytesWritten)
        assertEquals(expectedHash, upload.sha256Hex)
        assertEquals(expectedBytes, progressCalls.last())

        mockServer.takeRequest() // /v1/info
        val uploadReq = mockServer.takeRequest()
        assertEquals("Bearer tok-secret", uploadReq.getHeader("Authorization"))
        assertEquals("root-1", uploadReq.getHeader("X-Spool-Root-Id"))
        assertEquals("DCIM/clip.mp4", uploadReq.getHeader("X-Spool-Rel-Path"))
        assertEquals(expectedBytes.toString(), uploadReq.getHeader("X-Spool-Expected-Bytes"))
        assertEquals(expectedHash, uploadReq.getHeader("X-Spool-Expected-Sha256"))
    }

    @Test(expected = SSLHandshakeException::class)
    fun wrongFingerprintThrowsSslHandshakeException() {
        val serverCert = HeldCertificate.Builder()
            .addSubjectAlternativeName("127.0.0.1")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(serverCert)
            .build()

        val mockServer = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        server = mockServer
        mockServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val wrongFp = "a".repeat(64)
        val client = PinnedTlsClient.buildPinnedClient(expectedFingerprintSha256 = wrongFp)
        val request = Request.Builder()
            .url("https://127.0.0.1:${mockServer.port}/v1/info")
            .get()
            .build()

        client.newCall(request).execute().use { }
    }
}
