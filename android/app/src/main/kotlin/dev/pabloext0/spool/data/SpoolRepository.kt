package dev.pabloext0.spool.data

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dev.pabloext0.spool.link.CacheEntry
import dev.pabloext0.spool.link.DEFAULT_HTTPS_PORT
import dev.pabloext0.spool.link.LibraryQuery
import dev.pabloext0.spool.link.OfflineCacheManager
import dev.pabloext0.spool.link.PairClaimRequest
import dev.pabloext0.spool.link.PairedHost
import dev.pabloext0.spool.link.PairingUri
import dev.pabloext0.spool.link.PinnedTlsClient
import dev.pabloext0.spool.link.PrivateLanGuard
import dev.pabloext0.spool.link.SpoolApiClient
import dev.pabloext0.spool.link.UpdateVideoStateRequest
import dev.pabloext0.spool.net.LocalWifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates Room persistence, pinned TLS HTTPS API sync, authenticated Coil
 * thumbnail loading, and atomic LRU offline cache management.
 */
class SpoolRepository(
    context: Context,
    val db: SpoolDatabase,
    private val wifiManager: LocalWifiManager,
) {
    private val appContext = context.applicationContext
    private val offlineDir: File = File(appContext.filesDir, "offline").apply { mkdirs() }
    private val thumbCacheDir: File = File(appContext.cacheDir, "thumbs").apply { mkdirs() }

    private val activeOkHttpRef = AtomicReference<OkHttpClient>(OkHttpClient())
    private val activeBearerRef = AtomicReference<String?>(null)

    private val dynamicThumbCallFactory = Call.Factory { request ->
        val bearer = activeBearerRef.get()
        val finalRequest = if (!bearer.isNullOrBlank() && request.header("Authorization") == null) {
            request.newBuilder()
                .header("Authorization", "Bearer $bearer")
                .build()
        } else {
            request
        }
        activeOkHttpRef.get().newCall(finalRequest)
    }

    val imageLoader: ImageLoader = ImageLoader.Builder(appContext)
        .callFactory(dynamicThumbCallFactory)
        .memoryCache {
            MemoryCache.Builder(appContext)
                .maxSizePercent(0.20)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(thumbCacheDir)
                .maxSizeBytes(250L * 1024L * 1024L)
                .build()
        }
        .crossfade(true)
        .build()

    fun observeHosts(): Flow<List<HostEntity>> = db.hostDao().observeAll()

    fun observeRoots(hostId: String): Flow<List<MediaRootEntity>> =
        db.mediaRootDao().observeForHost(hostId)

    fun observeVideos(hostId: String): Flow<List<VideoEntity>> =
        db.videoDao().observeForHost(hostId)

    fun observeCacheEntries(hostId: String): Flow<List<CacheEntryEntity>> =
        db.cacheDao().observeForHost(hostId)

    suspend fun getActiveHostId(): String? = withContext(Dispatchers.IO) {
        db.appPrefDao().get(PREF_ACTIVE_HOST_ID)
    }

    suspend fun setActiveHostId(hostId: String) = withContext(Dispatchers.IO) {
        db.appPrefDao().put(AppPrefEntity(PREF_ACTIVE_HOST_ID, hostId))
    }

    suspend fun getCacheBudgetGb(): Int = withContext(Dispatchers.IO) {
        db.appPrefDao().get(PREF_CACHE_BUDGET_GB)?.toIntOrNull()?.coerceIn(1, 256) ?: DEFAULT_CACHE_BUDGET_GB
    }

    suspend fun setCacheBudgetGb(gb: Int) = withContext(Dispatchers.IO) {
        val clamped = gb.coerceIn(1, 256)
        db.appPrefDao().put(AppPrefEntity(PREF_CACHE_BUDGET_GB, clamped.toString()))
        enforceCacheBudget(clamped)
    }

    fun buildPinnedOkHttpClient(host: PairedHost): OkHttpClient {
        val client = PinnedTlsClient.buildPinnedClient(
            expectedFingerprintSha256 = host.certFingerprintSha256,
            socketFactory = wifiManager.activeSocketFactory(),
            connectTimeoutMs = 5_000,
            readTimeoutMs = 30_000,
        )
        activeOkHttpRef.set(client)
        activeBearerRef.set(host.bearerToken)
        return client
    }

    fun buildApiClient(
        host: PairedHost,
        overrideAddress: String? = null,
        overridePort: Int? = null,
    ): SpoolApiClient {
        val okHttp = buildPinnedOkHttpClient(host)
        return SpoolApiClient(
            host = overrideAddress ?: host.address,
            port = overridePort ?: host.port,
            client = okHttp,
            bearerToken = host.bearerToken,
        )
    }

    suspend fun searchVideosFts(hostId: String, rawQuery: String): Set<String>? =
        withContext(Dispatchers.IO) {
            val ftsQuery = buildFtsQuery(rawQuery) ?: return@withContext null
            runCatching {
                db.videoDao().searchFts(hostId, ftsQuery).mapTo(mutableSetOf()) { it.videoId }
            }.getOrNull()
        }

    suspend fun syncHost(host: PairedHost): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val api = buildApiClient(host)
            val entity = db.hostDao().getById(host.hostId)
            val since = entity?.lastSyncedAt?.takeIf { it > 0L }

            val response = api.sync(LibraryQuery(since = since))
            val rootEntities = response.roots.map { MediaRootEntity.fromModel(host.hostId, it) }
            val videoEntities = response.videos.map { VideoEntity.fromModel(host.hostId, it) }

            db.applySyncDelta(
                hostId = host.hostId,
                roots = rootEntities,
                videos = videoEntities,
                serverTime = response.serverTime,
            )
            response.videos.size
        }
    }

    suspend fun pairWithQr(rawUri: String, deviceName: String): Result<PairedHost> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = PairingUri.parse(rawUri)
                claimPairing(
                    host = payload.host,
                    port = payload.port,
                    token = payload.token,
                    sasCode = payload.sasCode,
                    fingerprintSha256 = payload.certFingerprintSha256,
                    deviceName = deviceName,
                )
            }
        }

    suspend fun pairManually(
        host: String,
        port: Int,
        token: String,
        sasCode: String,
        fingerprintSha256: String,
        deviceName: String,
    ): Result<PairedHost> = withContext(Dispatchers.IO) {
        runCatching {
            claimPairing(
                host = host,
                port = port,
                token = token,
                sasCode = sasCode,
                fingerprintSha256 = fingerprintSha256,
                deviceName = deviceName,
            )
        }
    }

    private suspend fun claimPairing(
        host: String,
        port: Int,
        token: String,
        sasCode: String,
        fingerprintSha256: String,
        deviceName: String,
    ): PairedHost {
        if (!wifiManager.isWifiConnected()) {
            throw IllegalStateException(
                "Connect to Wi-Fi or Direct Wi-Fi to pair (Spool never uses mobile data)"
            )
        }
        val cleanHost = PrivateLanGuard.requirePrivateLanHost(host.trim())
        val cleanPort = port.takeIf { it in 1..65535 } ?: DEFAULT_HTTPS_PORT
        val cleanToken = token.trim()
        require(cleanToken.isNotEmpty()) { "Pairing token cannot be empty" }
        val cleanSas = sasCode.trim()
        require(cleanSas.length == 6 && cleanSas.all { it.isDigit() }) {
            "SAS code must be exactly 6 digits"
        }
        val cleanFp = PinnedTlsClient.normalizeFingerprint(fingerprintSha256)

        val pinnedClient = PinnedTlsClient.buildPinnedClient(
            expectedFingerprintSha256 = cleanFp,
            socketFactory = wifiManager.activeSocketFactory(),
        )
        val unauthedApi = SpoolApiClient(
            host = cleanHost,
            port = cleanPort,
            client = pinnedClient,
        )
        val claimResponse = try {
            unauthedApi.claimPairing(
                PairClaimRequest(
                    oneTimeToken = cleanToken,
                    sasCode = cleanSas,
                    deviceName = deviceName.ifBlank { "Android Phone" },
                    devicePublicKeyB64 = UUID.randomUUID().toString(),
                )
            )
        } catch (e: IOException) {
            if (wifiManager.hasActiveVpn()) {
                throw IOException(
                    (e.message ?: "Connection failed") +
                        " (VPN active: enable Local Network Sharing / LAN access in your VPN, or enter your laptop's VPN address)",
                    e,
                )
            }
            throw e
        }

        val paired = PairedHost(
            hostId = claimResponse.hostId,
            hostName = claimResponse.hostName,
            address = cleanHost,
            port = cleanPort,
            certFingerprintSha256 = PinnedTlsClient.normalizeFingerprint(claimResponse.certFingerprintSha256),
            bearerToken = claimResponse.bearerToken,
            deviceId = claimResponse.deviceId,
        )
        db.hostDao().upsert(HostEntity.fromModel(paired, lastSyncedAt = 0L))
        setActiveHostId(paired.hostId)
        buildPinnedOkHttpClient(paired)
        return paired
    }

    suspend fun removeHost(hostId: String) = withContext(Dispatchers.IO) {
        val entries = db.cacheDao().getAll().filter { it.hostId == hostId }
        for (entry in entries) {
            runCatching { File(entry.filePath).delete() }
        }
        db.deleteHostCascade(hostId)
    }

    suspend fun toggleFavorite(host: PairedHost, videoId: String): Boolean =
        withContext(Dispatchers.IO) {
            val current = db.videoDao().getById(host.hostId, videoId) ?: return@withContext false
            val next = !current.favorite
            db.videoDao().updateFavorite(host.hostId, videoId, next)
            runCatching {
                buildApiClient(host).updateVideoState(
                    videoId = videoId,
                    update = UpdateVideoStateRequest(favorite = next),
                )
            }
            next
        }

    suspend fun syncResume(host: PairedHost, videoId: String, positionMs: Long) =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis() / 1000L
            val clamped = positionMs.coerceAtLeast(0L)
            db.videoDao().updateResume(host.hostId, videoId, clamped, now)
            runCatching {
                buildApiClient(host).updateVideoState(
                    videoId = videoId,
                    update = UpdateVideoStateRequest(resumeMs = clamped, lastPlayedAt = now),
                )
            }
        }

    suspend fun togglePin(host: PairedHost, videoId: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rowKey = VideoEntity.keyFor(host.hostId, videoId)
                val existing = db.cacheDao().get(host.hostId, videoId)
                if (existing != null) {
                    val nextPinned = !existing.pinned
                    db.cacheDao().setPinned(rowKey, nextPinned)
                    if (!nextPinned) {
                        enforceCacheBudget(getCacheBudgetGb())
                    }
                    return@runCatching nextPinned
                }

                // Not yet cached locally — download atomically and mark pinned.
                val video = db.videoDao().getById(host.hostId, videoId)
                    ?: throw IOException("Video not found locally")
                downloadToOfflineCache(host, video, pinned = true)
                true
            }
        }

    suspend fun downloadToOfflineCache(
        host: PairedHost,
        video: VideoEntity,
        pinned: Boolean,
    ): File = withContext(Dispatchers.IO) {
        val rowKey = VideoEntity.keyFor(host.hostId, video.videoId)
        val safeName = sha256Short(rowKey) + "." + video.container.ifBlank { "mp4" }.lowercase()
        val finalFile = File(offlineDir, safeName)
        val partFile = File(offlineDir, "$safeName.part")

        val budgetBytes = getCacheBudgetGb().toLong() * BYTES_PER_GB
        val currentEntries = db.cacheDao().getAll().map {
            CacheEntry(
                videoId = it.rowKey,
                sizeBytes = it.sizeBytes,
                lastAccessedMs = it.lastAccessedMs,
                pinned = it.pinned,
                filePath = it.filePath,
            )
        }
        val plan = OfflineCacheManager.planEviction(currentEntries, budgetBytes, video.fileSize)
        if (!pinned && !plan.canFit) {
            throw IOException("Offline cache budget (${getCacheBudgetGb()} GB) is full with pinned items")
        }
        evictEntries(plan.toEvict)

        val api = buildApiClient(host)
        val okHttp = activeOkHttpRef.get()
        val request = Request.Builder()
            .url(api.streamUrl(video.videoId))
            .header("Authorization", "Bearer ${host.bearerToken}")
            .get()
            .build()

        var bytesWritten = 0L
        try {
            okHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Offline download failed with HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Empty response body")
                body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            bytesWritten += read
                        }
                    }
                }
            }
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
        } catch (e: Exception) {
            partFile.delete()
            throw e
        }

        db.cacheDao().upsert(
            CacheEntryEntity(
                rowKey = rowKey,
                hostId = host.hostId,
                videoId = video.videoId,
                filePath = finalFile.absolutePath,
                sizeBytes = bytesWritten,
                lastAccessedMs = System.currentTimeMillis(),
                pinned = pinned,
            )
        )
        finalFile
    }

    suspend fun clearUnpinnedCache(): Int = withContext(Dispatchers.IO) {
        val unpinned = db.cacheDao().getAll().filter { !it.pinned }
        var removed = 0
        for (entry in unpinned) {
            runCatching { File(entry.filePath).delete() }
            db.cacheDao().deleteByKey(entry.rowKey)
            removed += 1
        }
        removed
    }

    suspend fun touchCacheEntry(hostId: String, videoId: String) = withContext(Dispatchers.IO) {
        val rowKey = VideoEntity.keyFor(hostId, videoId)
        db.cacheDao().touch(rowKey, System.currentTimeMillis())
    }

    private suspend fun enforceCacheBudget(budgetGb: Int) {
        val budgetBytes = budgetGb.toLong() * BYTES_PER_GB
        val entries = db.cacheDao().getAll().map {
            CacheEntry(
                videoId = it.rowKey,
                sizeBytes = it.sizeBytes,
                lastAccessedMs = it.lastAccessedMs,
                pinned = it.pinned,
                filePath = it.filePath,
            )
        }
        val plan = OfflineCacheManager.planEviction(entries, budgetBytes, incomingBytes = 0L)
        evictEntries(plan.toEvict)
    }

    private suspend fun evictEntries(entries: List<CacheEntry>) {
        for (entry in entries) {
            if (entry.pinned) continue
            runCatching { File(entry.filePath).delete() }
            db.cacheDao().deleteByKey(entry.videoId)
        }
    }

    private fun buildFtsQuery(raw: String): String? {
        val tokens = raw
            .trim()
            .split(Regex("\\s+"))
            .map { token -> token.replace(Regex("[^\\p{L}\\p{N}_]"), "") }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        return tokens.joinToString(" ") { "\"$it\"*" }
    }

    private fun sha256Short(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val PREF_ACTIVE_HOST_ID = "active_host_id"
        const val PREF_CACHE_BUDGET_GB = "cache_budget_gb"
        const val DEFAULT_CACHE_BUDGET_GB = 12
        private const val BYTES_PER_GB = 1024L * 1024L * 1024L
    }
}
