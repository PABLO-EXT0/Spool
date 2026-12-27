package dev.pabloext0.spool.link

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdateCheckerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun isNewerVersionHandlesSemverTripletsAndOptionalLeadingV() {
        assertTrue(isNewerVersion("0.2.1", "0.2.0"))
        assertTrue(isNewerVersion("v0.3.0", "0.2.9"))
        assertTrue(isNewerVersion("1.0.0", "v0.9.9"))
        assertTrue(isNewerVersion("0.10.0", "0.2.0"))

        assertFalse(isNewerVersion("0.2.0", "0.2.0"))
        assertFalse(isNewerVersion("v0.2.0", "0.2.0"))
        assertFalse(isNewerVersion("0.1.9", "0.2.0"))
        assertFalse(isNewerVersion("0.2.0-beta.1", "0.2.0"))
        assertFalse(isNewerVersion("invalid", "0.2.0"))
        assertFalse(isNewerVersion("0.2.1", "invalid"))
    }

    @Test
    fun parseAndroidFeedAcceptsValidTrustedFeedAndLowercasesSha() {
        val upperSha = "A".repeat(64)
        val url = "${TRUSTED_DOWNLOAD_PREFIX}v0.3.0/Spool-0.3.0.apk"
        val json = """
            {
              "version": "0.3.0",
              "notes": "Bug fixes and speed improvements",
              "platforms": {
                "android-aarch64": {
                  "url": "$url",
                  "sha256": "$upperSha"
                }
              }
            }
        """.trimIndent()

        val info = parseAndroidFeed(json)
        assertEquals("0.3.0", info.version)
        assertEquals("Bug fixes and speed improvements", info.notes)
        assertEquals(url, info.downloadUrl)
        assertEquals("a".repeat(64), info.sha256Hex)
    }

    @Test
    fun parseAndroidFeedRejectsUntrustedDownloadUrl() {
        val json = """
            {
              "version": "0.3.0",
              "notes": "Evil",
              "platforms": {
                "android-aarch64": {
                  "url": "https://evil.example.com/Spool-0.3.0.apk",
                  "sha256": "${"b".repeat(64)}"
                }
              }
            }
        """.trimIndent()

        assertFailsWith<SecurityException> {
            parseAndroidFeed(json)
        }
    }

    @Test
    fun parseAndroidFeedRejectsInvalidSha256() {
        val url = "${TRUSTED_DOWNLOAD_PREFIX}v0.3.0/Spool-0.3.0.apk"
        val badShort = """
            {
              "version": "0.3.0",
              "platforms": {
                "android-aarch64": {
                  "url": "$url",
                  "sha256": "deadbeef"
                }
              }
            }
        """.trimIndent()
        val badChars = """
            {
              "version": "0.3.0",
              "platforms": {
                "android-aarch64": {
                  "url": "$url",
                  "sha256": "${"z".repeat(64)}"
                }
              }
            }
        """.trimIndent()

        assertFailsWith<IllegalArgumentException> { parseAndroidFeed(badShort) }
        assertFailsWith<IllegalArgumentException> { parseAndroidFeed(badChars) }
    }

    @Test
    fun downloadAndVerifyApkPassesOnExactSha256Match() {
        val payload = "Spool fake APK bytes for SHA-256 verification".toByteArray()
        val (_, expectedSha) = ArchiveHasher.sha256Hex(ByteArrayInputStream(payload))

        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(payload)),
        )
        server.start()
        try {
            val dest = File(tempFolder.root, "updates/Spool-0.3.0.apk")
            val part = File(dest.parentFile, "${dest.name}.part")
            val progressCalls = mutableListOf<Pair<Long, Long>>()
            val info = AndroidUpdateInfo(
                version = "0.3.0",
                notes = "",
                downloadUrl = server.url("/Spool-0.3.0.apk").toString(),
                sha256Hex = expectedSha,
            )

            val result = downloadAndVerifyApk(
                client = OkHttpClient(),
                info = info,
                destFile = dest,
                onProgress = { read, total -> progressCalls.add(read to total) },
            )

            assertEquals(dest, result)
            assertTrue(dest.exists())
            assertFalse(part.exists())
            assertContentEquals(payload, dest.readBytes())
            assertTrue(progressCalls.isNotEmpty())
            assertEquals(payload.size.toLong(), progressCalls.last().first)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun downloadAndVerifyApkDeletesPartFileAndThrowsOnTamper() {
        val expectedPayload = "original clean APK".toByteArray()
        val tamperedPayload = "tampered evil APK!".toByteArray()
        val (_, expectedSha) = ArchiveHasher.sha256Hex(ByteArrayInputStream(expectedPayload))

        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(tamperedPayload)),
        )
        server.start()
        try {
            val dest = File(tempFolder.root, "updates/Spool-0.3.0.apk")
            val part = File(dest.parentFile, "${dest.name}.part")
            val info = AndroidUpdateInfo(
                version = "0.3.0",
                notes = "",
                downloadUrl = server.url("/Spool-0.3.0.apk").toString(),
                sha256Hex = expectedSha,
            )

            assertFailsWith<SecurityException> {
                downloadAndVerifyApk(OkHttpClient(), info, dest)
            }

            assertFalse(part.exists(), ".part file must be deleted on SHA-256 mismatch")
            assertFalse(dest.exists(), "destination APK must not exist on SHA-256 mismatch")
        } finally {
            server.shutdown()
        }
    }
}
