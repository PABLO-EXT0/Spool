package dev.pabloext0.spool.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dev.pabloext0.spool.link.CacheEntry
import dev.pabloext0.spool.link.ConnectionKind
import dev.pabloext0.spool.link.DEFAULT_HTTPS_PORT
import dev.pabloext0.spool.link.LibraryQuery
import dev.pabloext0.spool.link.OfflineCacheManager
import dev.pabloext0.spool.link.PairClaimRequest
import dev.pabloext0.spool.link.PairedHost
import dev.pabloext0.spool.link.PairingUri
import dev.pabloext0.spool.link.PinnedTlsClient
import dev.pabloext0.spool.link.PrivateLanGuard
import dev.pabloext0.spool.link.RelayAwayException
import dev.pabloext0.spool.link.RelaySocketFactory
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
    val remoteDataTracker = RemoteDataTracker(appContext)
    private val offlineDir: File = File(appContext.filesDir, "offline").apply { mkdirs() }
    private val thumbCacheDir: File = File(appContext.cacheDir, "thumbs").apply { mkdirs() }

    @Volatile
    var lastConnectionKind: ConnectionKind = ConnectionKind.OFFLINE
        private set

    init {
        runCatching { File(offlineDir, ".nomedia").createNewFile() }
        runCatching { File(thumbCacheDir, ".nomedia").createNewFile() }
    }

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

    suspend fun getAwayMode(): Boolean = withContext(Dispatchers.IO) {
        db.appPrefDao().get(PREF_AWAY_MODE)?.toBooleanStrictOrNull() ?: false
    }

    suspend fun setAwayMode(enabled: Boolean) = withContext(Dispatchers.IO) {
        db.appPrefDao().put(AppPrefEntity(PREF_AWAY_MODE, enabled.toString()))
    }

    suspend fun updateHostAwayEndpoint(
        hostId: String,
        awayAddress: String?,
        awayPort: Int,
    ) = withContext(Dispatchers.IO) {
        require(awayPort in 1..65535) { "Away port must be in 1..65535" }
        val normalized = awayAddress?.trim()?.takeIf { it.isNotEmpty() }
        if (normalized != null) {
            require(PrivateLanGuard.isValidAwayHost(normalized)) {
                "Invalid away host address or hostname: $normalized"
            }
        }
        db.hostDao().updateAwayEndpoint(hostId, normalized, awayPort)
    }

    fun buildPinnedOkHttpClient(host: PairedHost, awayMode: Boolean = false): OkHttpClient {
        val client = PinnedTlsClient.buildPinnedClient(
            expectedFingerprintSha256 = host.certFingerprintSha256,
            socketFactory = wifiManager.activeSocketFactory(awayMode = awayMode),
            connectTimeoutMs = 5_000,
            readTimeoutMs = 30_000,
        )
        activeOkHttpRef.set(client)
        activeBearerRef.set(host.bearerToken)
        return client
    }

    fun buildRelayOkHttpClient(host: PairedHost): OkHttpClient {
        val relay = requireNotNull(host.relay) { "Relay is not configured for ${host.hostName}" }
        val client = PinnedTlsClient.buildPinnedClient(
            expectedFingerprintSha256 = host.certFingerprintSha256,
            socketFactory = RelaySocketFactory(relay) { bytes -> remoteDataTracker.addBytes(bytes) },
            connectTimeoutMs = 8_000,
            readTimeoutMs = 60_000,
        )
        activeOkHttpRef.set(client)
        activeBearerRef.set(host.bearerToken)
        return client
    }

    fun buildClientPair(
        host: PairedHost,
        route: ConnectionKind,
        awayMode: Boolean = false,
    ): Pair<OkHttpClient, SpoolApiClient> {
        if (route == ConnectionKind.REMOTE && host.relay != null) {
            val okHttp = buildRelayOkHttpClient(host)
            val api = SpoolApiClient(
                host = host.address,
                port = host.port,
                client = okHttp,
                bearerToken = host.bearerToken,
                allowAwayHost = true,
            )
            return okHttp to api
        }
        val okHttp = buildPinnedOkHttpClient(host, awayMode = awayMode)
        val targetHost = if (awayMode) {
            host.awayAddress?.takeIf { it.isNotBlank() } ?: host.address
        } else {
            host.address
        }
        val targetPort = if (awayMode) host.awayPort else host.port
        val api = SpoolApiClient(
            host = targetHost,
            port = targetPort,
            client = okHttp,
            bearerToken = host.bearerToken,
            allowAwayHost = awayMode,
        )
        return okHttp to api
    }

    private suspend fun buildActiveClientPair(host: PairedHost): Pair<OkHttpClient, SpoolApiClient> {
        val effectiveHost = db.hostDao().getById(host.hostId)?.toModel() ?: host
        if (lastConnectionKind == ConnectionKind.REMOTE && effectiveHost.relay != null) {
            val existingOkHttp = activeOkHttpRef.get()
            val api = SpoolApiClient(
                host = effectiveHost.address,
                port = effectiveHost.port,
                client = existingOkHttp,
                bearerToken = effectiveHost.bearerToken,
                allowAwayHost = true,
            )
            return existingOkHttp to api
        }
        return buildClientPair(effectiveHost, lastConnectionKind, awayMode = getAwayMode())
    }

    fun buildRelayApiClient(host: PairedHost): SpoolApiClient {
        val okHttp = buildRelayOkHttpClient(host)
        return SpoolApiClient(
            host = host.address,
            port = host.port,
            client = okHttp,
            bearerToken = host.bearerToken,
            allowAwayHost = true,
        )
    }

    suspend fun resolveAndBindRoute(host: PairedHost): ConnectionKind = withContext(Dispatchers.IO) {
        if (wifiManager.isWifiConnected() && wifiManager.probeTcpReachable(host.address, host.port, timeoutMs = 1_500)) {
            buildPinnedOkHttpClient(host, awayMode = false)
            val kind = if (wifiManager.connectionKind.value == ConnectionKind.DIRECT_WIFI) {
                ConnectionKind.DIRECT_WIFI
            } else {
                ConnectionKind.HOME_LAN
            }
            lastConnectionKind = kind
            return@withContext kind
        }
        if (host.relay != null) {
            buildRelayOkHttpClient(host)
            lastConnectionKind = ConnectionKind.REMOTE
            return@withContext ConnectionKind.REMOTE
        }
        lastConnectionKind = ConnectionKind.OFFLINE
        ConnectionKind.OFFLINE
    }

    fun buildApiClient(
        host: PairedHost,
        overrideAddress: String? = null,
        overridePort: Int? = null,
        awayMode: Boolean = false,
    ): SpoolApiClient {
        val okHttp = buildPinnedOkHttpClient(host, awayMode = awayMode)
        val targetHost = overrideAddress ?: if (awayMode) {
            host.awayAddress?.takeIf { it.isNotBlank() } ?: host.address
        } else {
            host.address
        }
        val targetPort = overridePort ?: if (awayMode) host.awayPort else host.port
        return SpoolApiClient(
            host = targetHost,
            port = targetPort,
            client = okHttp,
            bearerToken = host.bearerToken,
            allowAwayHost = awayMode,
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
            val entity = db.hostDao().getById(host.hostId)
            val since = entity?.lastSyncedAt?.takeIf { it > 0L }
            val effectiveHost = entity?.toModel() ?: host

            val route = resolveAndBindRoute(effectiveHost)
            val response = when (route) {
                ConnectionKind.HOME_LAN, ConnectionKind.DIRECT_WIFI -> {
                    try {
                        val api = buildApiClient(effectiveHost, awayMode = false)
                        api.sync(LibraryQuery(since = since))
                    } catch (e: IOException) {
                        if (effectiveHost.relay != null) {
                            lastConnectionKind = ConnectionKind.REMOTE
                            try {
                                buildRelayApiClient(effectiveHost).sync(LibraryQuery(since = since))
                            } catch (relayErr: RelayAwayException) {
                                lastConnectionKind = ConnectionKind.OFFLINE
                                throw RelayAwayException("Your PC is offline or asleep")
                            }
                        } else {
                            lastConnectionKind = ConnectionKind.OFFLINE
                            throw e
                        }
                    }
                }
                ConnectionKind.REMOTE -> {
                    try {
                        buildRelayApiClient(effectiveHost).sync(LibraryQuery(since = since))
                    } catch (relayErr: RelayAwayException) {
                        lastConnectionKind = ConnectionKind.OFFLINE
                        throw RelayAwayException("Your PC is offline or asleep")
                    }
                }
                ConnectionKind.OFFLINE -> {
                    lastConnectionKind = ConnectionKind.OFFLINE
                    throw IOException("Host unreachable (connect to Wi-Fi or configure remote relay on PC)")
                }
            }

            val relay = response.relay
            if (relay != null) {
                db.hostDao().updateRelayConfig(
                    hostId = effectiveHost.hostId,
                    relayHost = relay.host,
                    relayPort = relay.port,
                    relayPhoneKey = relay.phoneKey,
                )
            } else if (route != ConnectionKind.REMOTE) {
                db.hostDao().updateRelayConfig(
                    hostId = effectiveHost.hostId,
                    relayHost = null,
                    relayPort = null,
                    relayPhoneKey = null,
                )
            }

            val rootEntities = response.roots.map { MediaRootEntity.fromModel(effectiveHost.hostId, it) }
            val videoEntities = response.videos.map { VideoEntity.fromModel(effectiveHost.hostId, it) }

            db.applySyncDelta(
                hostId = effectiveHost.hostId,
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
            relay = claimResponse.relay,
        )
        db.hostDao().upsert(HostEntity.fromModel(paired, lastSyncedAt = 0L))
        claimResponse.relay?.let { relay ->
            db.hostDao().updateRelayConfig(
                hostId = paired.hostId,
                relayHost = relay.host,
                relayPort = relay.port,
                relayPhoneKey = relay.phoneKey,
            )
        }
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
                val (_, api) = buildActiveClientPair(host)
                api.updateVideoState(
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
                val (_, api) = buildActiveClientPair(host)
                api.updateVideoState(
                    videoId = videoId,
                    update = UpdateVideoStateRequest(resumeMs = clamped, lastPlayedAt = now),
                )
            }
        }

    suspend fun togglePin(
        host: PairedHost,
        videoId: String,
        onProgress: ((bytesWritten: Long, totalBytes: Long) -> Unit)? = null,
    ): Result<Boolean> =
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
                downloadToOfflineCache(host, video, pinned = true, onProgress = onProgress)
                true
            }
        }

    suspend fun downloadToOfflineCache(
        host: PairedHost,
        video: VideoEntity,
        pinned: Boolean,
        onProgress: ((bytesWritten: Long, totalBytes: Long) -> Unit)? = null,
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

        val (okHttp, api) = buildActiveClientPair(host)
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
                val totalBytes = body.contentLength().takeIf { it > 0L } ?: video.fileSize
                var lastReportedBytes = 0L
                onProgress?.invoke(0L, totalBytes)
                body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            bytesWritten += read
                            if (bytesWritten - lastReportedBytes >= 256L * 1024L || (totalBytes > 0L && bytesWritten >= totalBytes)) {
                                lastReportedBytes = bytesWritten
                                onProgress?.invoke(bytesWritten, totalBytes)
                            }
                        }
                    }
                }
                onProgress?.invoke(bytesWritten, totalBytes.coerceAtLeast(bytesWritten))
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

    suspend fun setOfflineMediaVisibility(
        hostId: String,
        videoId: String,
        visible: Boolean,
    ): String? = withContext(Dispatchers.IO) {
        val rowKey = VideoEntity.keyFor(hostId, videoId)
        val entry = db.cacheDao().get(hostId, videoId) ?: return@withContext null
        val resolver = appContext.contentResolver

        if (!visible) {
            val existingUri = entry.exportedMediaUri
            if (!existingUri.isNullOrBlank()) {
                runCatching { resolver.delete(Uri.parse(existingUri), null, null) }
            }
            db.cacheDao().updateExportedMediaUri(rowKey, null)
            return@withContext null
        }

        if (!entry.exportedMediaUri.isNullOrBlank()) {
            return@withContext entry.exportedMediaUri
        }

        val sourceFile = File(entry.filePath)
        if (!sourceFile.exists()) {
            throw IOException("Offline video file not found")
        }

        val video = db.videoDao().getById(hostId, videoId)
        val ext = sourceFile.extension.ifBlank { "mp4" }.lowercase()
        val displayName = buildString {
            append((video?.title ?: videoId).replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trim().ifBlank { videoId })
            if (!endsWith(".$ext", ignoreCase = true)) {
                append(".$ext")
            }
        }
        val mimeType = when (ext) {
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            else -> "video/mp4"
        }

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Spool")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val targetUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore entry")

        try {
            resolver.openOutputStream(targetUri)?.use { output ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: throw IOException("Failed to open MediaStore output stream")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val doneValues = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                resolver.update(targetUri, doneValues, null, null)
            }
        } catch (e: Exception) {
            runCatching { resolver.delete(targetUri, null, null) }
            throw e
        }

        val uriString = targetUri.toString()
        db.cacheDao().updateExportedMediaUri(rowKey, uriString)
        uriString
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
        const val PREF_AWAY_MODE = "away_mode"
        const val DEFAULT_CACHE_BUDGET_GB = 12
        private const val BYTES_PER_GB = 1024L * 1024L * 1024L
    }
}
