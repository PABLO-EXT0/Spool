package dev.pabloext0.spool.link

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

const val DEFAULT_FEED_URL =
    "https://raw.githubusercontent.com/PABLO-EXT0/Spool/refs/heads/feed/latest.json"

const val TRUSTED_DOWNLOAD_PREFIX =
    "https://github.com/PABLO-EXT0/Spool/releases/download/"

private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
private const val STREAM_BUFFER_BYTES = 64 * 1024

data class AndroidUpdateInfo(
    val version: String,
    val notes: String,
    val downloadUrl: String,
    val sha256Hex: String,
)

/**
 * Strict numeric semver triplet comparison (major.minor.patch), ignoring an optional leading `v`.
 * Returns `false` if either string is not a valid numeric triplet.
 */
fun isNewerVersion(remote: String, current: String): Boolean {
    val r = parseSemverTriplet(remote) ?: return false
    val c = parseSemverTriplet(current) ?: return false
    for (i in 0 until 3) {
        if (r[i] != c[i]) return r[i] > c[i]
    }
    return false
}

private fun parseSemverTriplet(raw: String): IntArray? {
    val trimmed = raw.trim().removePrefix("v").removePrefix("V")
    val parts = trimmed.split('.')
    if (parts.size != 3) return null
    val out = IntArray(3)
    for (i in 0 until 3) {
        val part = parts[i]
        if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
        val value = part.toIntOrNull() ?: return null
        if (value < 0) return null
        out[i] = value
    }
    return out
}

/**
 * Parses the Spool release feed JSON for the `android-aarch64` artifact and enforces:
 * - `downloadUrl` starts with [TRUSTED_DOWNLOAD_PREFIX]
 * - `sha256Hex` matches `^[0-9a-f]{64}$` (case-insensitive, normalized to lowercase)
 */
fun parseAndroidFeed(jsonText: String): AndroidUpdateInfo {
    val root = JSONObject(jsonText)
    val version = root.getString("version").trim()
    require(version.isNotEmpty()) { "Feed version must not be blank" }
    val notes = root.optString("notes", "").trim()

    val platforms = root.getJSONObject("platforms")
    val android = platforms.getJSONObject("android-aarch64")
    val downloadUrl = android.getString("url").trim()
    if (!downloadUrl.startsWith(TRUSTED_DOWNLOAD_PREFIX)) {
        throw SecurityException("Untrusted Android update URL: $downloadUrl")
    }

    val sha256Hex = android.getString("sha256").trim().lowercase()
    if (!SHA256_HEX_REGEX.matches(sha256Hex)) {
        throw IllegalArgumentException("Invalid Android update SHA-256 digest")
    }

    return AndroidUpdateInfo(
        version = version,
        notes = notes,
        downloadUrl = downloadUrl,
        sha256Hex = sha256Hex,
    )
}

/**
 * Fetches and validates the latest Android release metadata from [feedUrl].
 */
fun fetchLatestAndroidUpdate(
    client: OkHttpClient = OkHttpClient(),
    feedUrl: String = DEFAULT_FEED_URL,
): AndroidUpdateInfo {
    val request = Request.Builder()
        .url(feedUrl)
        .header("Accept", "application/json")
        .get()
        .build()

    client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
            throw IOException("Update feed returned HTTP ${response.code}")
        }
        val body = response.body?.string()
            ?: throw IOException("Update feed response body was empty")
        return parseAndroidFeed(body)
    }
}

/**
 * Streams [info.downloadUrl] into a sibling `.part` file while computing SHA-256.
 * Deletes the `.part` file and throws [SecurityException] on hash mismatch.
 * Atomically moves `.part` to [destFile] only after an exact SHA-256 match.
 */
fun downloadAndVerifyApk(
    client: OkHttpClient,
    info: AndroidUpdateInfo,
    destFile: File,
    onProgress: (Long, Long) -> Unit = { _, _ -> },
): File {
    val expectedSha = info.sha256Hex.trim().lowercase()
    if (!SHA256_HEX_REGEX.matches(expectedSha)) {
        throw IllegalArgumentException("Invalid expected SHA-256 digest")
    }

    val parentDir = destFile.parentFile ?: File(".")
    if (!parentDir.exists() && !parentDir.mkdirs()) {
        throw IOException("Failed to create update directory: $parentDir")
    }
    val partFile = File(parentDir, "${destFile.name}.part")
    if (partFile.exists()) {
        partFile.delete()
    }

    val request = Request.Builder()
        .url(info.downloadUrl)
        .get()
        .build()

    val digest = MessageDigest.getInstance("SHA-256")
    try {
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("APK download failed with HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("APK download body was empty")
            val totalExpected = body.contentLength()
            var totalRead = 0L

            body.byteStream().use { input ->
                partFile.outputStream().buffered().use { output ->
                    val buffer = ByteArray(STREAM_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        totalRead += read
                        onProgress(totalRead, totalExpected)
                    }
                    output.flush()
                }
            }
        }

        val actualSha = ArchiveHasher.bytesToLowerHex(digest.digest())
        if (actualSha != expectedSha) {
            partFile.delete()
            throw SecurityException(
                "APK SHA-256 mismatch: expected $expectedSha, got $actualSha",
            )
        }

        try {
            Files.move(
                partFile.toPath(),
                destFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                partFile.toPath(),
                destFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }

        return destFile
    } catch (t: Throwable) {
        if (partFile.exists()) {
            partFile.delete()
        }
        throw t
    }
}
