package dev.pabloext0.spool.data

import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import dev.pabloext0.spool.link.ArchiveCheckRequest
import dev.pabloext0.spool.link.ArchiveFileFingerprint
import dev.pabloext0.spool.link.ArchiveHasher
import dev.pabloext0.spool.link.SpoolApiClient
import dev.pabloext0.spool.ui.ArchiveCandidate
import dev.pabloext0.spool.ui.ArchiveReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Handles camera/local video archival to a paired Spool desktop host:
 * - Queries MediaStore for local videos (prioritizing DCIM/Camera)
 * - Computes streaming SHA-256 hashes via [ArchiveHasher]
 * - Checks for duplicates with `POST /v1/archive/check`
 * - Streams uploads via `POST /v1/archive/upload` with verified byte count + SHA-256
 * - Builds system delete confirmation [IntentSender] via [MediaStore.createDeleteRequest]
 */
class ArchiveManager(private val context: Context) {
    private val appContext = context.applicationContext

    suspend fun queryCameraVideos(): List<ArchiveCandidate> = withContext(Dispatchers.IO) {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
        )

        val candidates = mutableListOf<ArchiveCandidate>()
        runCatching {
            appContext.contentResolver.query(
                collection,
                projection,
                "${MediaStore.Video.Media.SIZE} > 0",
                null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val fileName = cursor.getString(nameCol) ?: "video_$id.mp4"
                    val sizeBytes = cursor.getLong(sizeCol)
                    val dateAddedSec = cursor.getLong(dateCol)
                    candidates.add(
                        ArchiveCandidate(
                            contentUri = uri.toString(),
                            fileName = fileName,
                            sizeBytes = sizeBytes,
                            dateAddedSec = dateAddedSec,
                            selected = false,
                            alreadyArchived = false,
                            sha256Hex = null,
                        )
                    )
                }
            }
        }
        candidates
    }

    suspend fun checkAndHashCandidates(
        apiClient: SpoolApiClient,
        rootId: String,
        candidates: List<ArchiveCandidate>,
        onProgress: (String) -> Unit,
    ): List<ArchiveCandidate> = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext emptyList()

        val updated = candidates.toMutableList()
        val fingerprints = mutableListOf<ArchiveFileFingerprint>()
        val indexByName = mutableMapOf<String, MutableList<Int>>()

        for (i in updated.indices) {
            val item = updated[i]
            onProgress("Hashing ${i + 1}/${updated.size}: ${item.fileName}")
            val hash = item.sha256Hex ?: runCatching {
                computeSha256(Uri.parse(item.contentUri)).second
            }.getOrNull()
            if (hash != null) {
                updated[i] = item.copy(sha256Hex = hash)
                fingerprints.add(
                    ArchiveFileFingerprint(
                        fileName = item.fileName,
                        fileSize = item.sizeBytes,
                        sha256Hex = hash,
                    )
                )
                indexByName.getOrPut(item.fileName) { mutableListOf() }.add(i)
            }
        }

        if (fingerprints.isNotEmpty()) {
            runCatching {
                val response = apiClient.checkArchive(
                    ArchiveCheckRequest(rootId = rootId, files = fingerprints)
                )
                val archivedHashes = response.results
                    .filter { it.alreadyArchived }
                    .map { it.sha256Hex.lowercase() }
                    .toSet()
                for (i in updated.indices) {
                    val item = updated[i]
                    val already = item.sha256Hex?.lowercase() in archivedHashes
                    if (already != item.alreadyArchived) {
                        updated[i] = item.copy(alreadyArchived = already, selected = if (already) false else item.selected)
                    }
                }
            }
        }
        updated
    }

    suspend fun uploadSelected(
        apiClient: SpoolApiClient,
        rootId: String,
        selected: List<ArchiveCandidate>,
        onProgress: (String) -> Unit,
    ): ArchiveReport = withContext(Dispatchers.IO) {
        var verifiedCount = 0
        var failedCount = 0
        var totalBytes = 0L
        val verifiedUris = mutableListOf<String>()
        val errors = mutableListOf<String>()

        selected.forEachIndexed { index, candidate ->
            val uri = Uri.parse(candidate.contentUri)
            try {
                onProgress("Preparing ${index + 1}/${selected.size}: ${candidate.fileName}")
                val (actualBytes, sha256) = if (candidate.sha256Hex != null) {
                    candidate.sizeBytes to candidate.sha256Hex
                } else {
                    computeSha256(uri)
                }

                val relPath = "PhoneArchive/${candidate.fileName}"
                val response = apiClient.uploadArchive(
                    rootId = rootId,
                    relPath = relPath,
                    expectedBytes = actualBytes,
                    expectedSha256 = sha256,
                    inputStreamProvider = {
                        appContext.contentResolver.openInputStream(uri)
                            ?: throw IOException("Cannot open ${candidate.fileName}")
                    },
                    onProgress = { sent, total ->
                        val pct = if (total > 0L) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                        onProgress("Uploading ${index + 1}/${selected.size} ($pct%): ${candidate.fileName}")
                    },
                )

                if (response.verified) {
                    verifiedCount += 1
                    totalBytes += response.bytesWritten
                    verifiedUris.add(candidate.contentUri)
                } else {
                    failedCount += 1
                    errors.add("${candidate.fileName}: server did not verify integrity")
                }
            } catch (e: Exception) {
                failedCount += 1
                errors.add("${candidate.fileName}: ${e.message ?: "upload failed"}")
            }
        }

        ArchiveReport(
            verifiedCount = verifiedCount,
            failedCount = failedCount,
            totalBytes = totalBytes,
            verifiedUris = verifiedUris,
            errors = errors,
        )
    }

    fun buildDeleteRequestIntentSender(verifiedUris: List<String>): IntentSender? {
        if (verifiedUris.isEmpty()) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val uris = verifiedUris.map { Uri.parse(it) }
        return runCatching {
            MediaStore.createDeleteRequest(appContext.contentResolver, uris).intentSender
        }.getOrNull()
    }

    private fun computeSha256(uri: Uri): Pair<Long, String> {
        val stream = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open video stream for $uri")
        return stream.use { ArchiveHasher.sha256Hex(it) }
    }
}
