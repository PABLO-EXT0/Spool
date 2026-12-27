package dev.pabloext0.spool.ui

import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.exoplayer.ExoPlayer
import coil.ImageLoader
import dev.pabloext0.spool.data.AppLockManager
import dev.pabloext0.spool.data.ArchiveManager
import dev.pabloext0.spool.data.CacheEntryEntity
import dev.pabloext0.spool.data.HostEntity
import dev.pabloext0.spool.data.LockVerifyResult
import dev.pabloext0.spool.data.MediaRootEntity
import dev.pabloext0.spool.data.SpoolDatabase
import dev.pabloext0.spool.data.SpoolRepository
import dev.pabloext0.spool.data.VideoEntity
import dev.pabloext0.spool.link.AndroidUpdateInfo
import dev.pabloext0.spool.link.ConnectionKind
import dev.pabloext0.spool.link.MediaRoot
import dev.pabloext0.spool.link.PairedHost
import dev.pabloext0.spool.link.RelayAwayException
import dev.pabloext0.spool.link.SpoolApiClient
import dev.pabloext0.spool.link.VideoAvailability
import dev.pabloext0.spool.link.downloadAndVerifyApk
import dev.pabloext0.spool.link.fetchLatestAndroidUpdate
import dev.pabloext0.spool.link.isNewerVersion
import dev.pabloext0.spool.net.LocalWifiManager
import dev.pabloext0.spool.player.SpoolPlayerController
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

class SpoolViewModel(application: Application) : AndroidViewModel(application), SpoolActions {
    private val wifiManager = LocalWifiManager(application)
    private val db = SpoolDatabase.getInstance(application)
    private val repository = SpoolRepository(application, db, wifiManager)
    private val archiveManager = ArchiveManager(application)
    private val appLockManager = AppLockManager(application)

    private val playerController = SpoolPlayerController(
        context = application,
        scope = viewModelScope,
        onResumeSync = { videoId, posMs ->
            val host = _uiState.value.activeHost ?: return@SpoolPlayerController
            viewModelScope.launch {
                repository.syncResume(host, videoId, posMs)
            }
        },
        onVideoEnded = {
            handleVideoEnded()
        },
    )

    override val imageLoader: ImageLoader get() = repository.imageLoader

    private val currentAppVersion: String = try {
        application.packageManager.getPackageInfo(application.packageName, 0).versionName ?: "0.2.0"
    } catch (_: Exception) {
        "0.2.0"
    }

    private val initialLockEnabled = appLockManager.isEnabled()
    private val initialLockHasDecoy = appLockManager.hasDecoy()

    private val _uiState = MutableStateFlow(
        SpoolUiState(
            appUpdate = AppUpdateState(currentVersion = currentAppVersion),
            appLockEnabled = initialLockEnabled,
            appLockHasDecoy = initialLockHasDecoy,
            appLockState = if (initialLockEnabled) AppLockState.LOCKED else AppLockState.UNLOCKED_REAL,
        ),
    )
    override val uiState: StateFlow<SpoolUiState> = _uiState.asStateFlow()

    private var pendingUpdateInfo: AndroidUpdateInfo? = null

    private var cachedRawVideos: List<VideoEntity> = emptyList()
    private var cachedRawRoots: List<MediaRootEntity> = emptyList()
    private var cachedEntries: List<CacheEntryEntity> = emptyList()
    private var ftsMatchingIds: Set<String>? = null
    private var activeHostJob: kotlinx.coroutines.Job? = null
    private var currentApiClient: SpoolApiClient? = null
    private var currentOkHttp: okhttp3.OkHttpClient? = null
    private var lastInteractionElapsedMs: Long = android.os.SystemClock.elapsedRealtime()
    private var backgroundedAtElapsedMs: Long? = null

    init {
        wifiManager.onWifiAvailable = {
            val host = _uiState.value.activeHost
            if (host != null && (_uiState.value.connectionKind == ConnectionKind.REMOTE || _uiState.value.connectionKind == ConnectionKind.OFFLINE)) {
                viewModelScope.launch {
                    val resolved = repository.resolveAndBindRoute(host)
                    if (resolved == ConnectionKind.HOME_LAN || resolved == ConnectionKind.DIRECT_WIFI) {
                        val (okHttp, api) = repository.buildClientPair(host, resolved, awayMode = false)
                        currentOkHttp = okHttp
                        currentApiClient = api
                        _uiState.update {
                            it.copy(
                                connectionKind = resolved,
                                pcAsleepOrOffline = false,
                                statusMessage = "Back on ${if (resolved == ConnectionKind.DIRECT_WIFI) "Direct Wi-Fi" else "Home Wi-Fi"} · ${host.hostName}",
                            )
                        }
                        refreshLibrary()
                    }
                }
            }
        }
        wifiManager.onWifiLost = {
            val host = _uiState.value.activeHost
            if (host != null && host.relay != null && _uiState.value.connectionKind != ConnectionKind.DIRECT_WIFI) {
                refreshLibrary()
            }
        }
        wifiManager.startMonitoring()

        viewModelScope.launch {
            repository.remoteDataTracker.state.collectLatest { snap ->
                _uiState.update {
                    it.copy(
                        remoteSessionBytes = snap.sessionBytes,
                        remoteTodayBytes = snap.todayBytes,
                        remoteMonthBytes = snap.monthBytes,
                        warnOnCellular = snap.warnOnCellular,
                        largeVideoWarnMb = snap.largeVideoWarnMb,
                        dailyCapMb = snap.dailyCapMb,
                        monthlyCapMb = snap.monthlyCapMb,
                    )
                }
            }
        }

        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(10_000L)
                val state = _uiState.value
                if (state.appLockEnabled &&
                    state.appLockState != AppLockState.LOCKED &&
                    !state.playback.isPlaying
                ) {
                    val idleMs = android.os.SystemClock.elapsedRealtime() - lastInteractionElapsedMs
                    if (idleMs >= 120_000L) {
                        lockApp()
                    }
                }
            }
        }

        viewModelScope.launch {
            runCatching { db.videoDao().deleteAllMissing() }
            val budget = repository.getCacheBudgetGb()
            val awayMode = repository.getAwayMode()
            _uiState.update { it.copy(cacheBudgetGb = budget, awayMode = awayMode) }
        }

        viewModelScope.launch {
            wifiManager.discoveredHosts.collectLatest { discovered ->
                _uiState.update { it.copy(discoveredHosts = discovered) }
            }
        }

        viewModelScope.launch {
            wifiManager.connectionKind.collectLatest { kind ->
                _uiState.update { state ->
                    if (state.connectionKind == ConnectionKind.REMOTE && kind == ConnectionKind.OFFLINE) {
                        state
                    } else {
                        state.copy(connectionKind = kind)
                    }
                }
            }
        }

        viewModelScope.launch {
            playerController.playbackState.collectLatest { playback ->
                _uiState.update { it.copy(playback = playback) }
            }
        }

        viewModelScope.launch {
            repository.observeHosts().collectLatest { hostEntities ->
                val hosts = hostEntities.map { it.toModel() }
                val storedActiveId = repository.getActiveHostId()
                val currentActive = _uiState.value.activeHost
                val nextActive = hosts.firstOrNull { it.hostId == currentActive?.hostId }
                    ?: hosts.firstOrNull { it.hostId == storedActiveId }
                    ?: hosts.firstOrNull()

                val hostChanged = nextActive?.hostId != currentActive?.hostId
                _uiState.update { state ->
                    state.copy(
                        hosts = hosts,
                        activeHost = nextActive,
                        statusMessage = if (nextActive == null) {
                            "Pair your PC to browse your library"
                        } else if (state.statusMessage == "Pair your PC to browse your library") {
                            "Connected to ${nextActive.hostName}"
                        } else {
                            state.statusMessage
                        },
                    )
                }

                if (nextActive != null && (hostChanged || activeHostJob == null)) {
                    bindToHost(nextActive)
                } else if (nextActive == null) {
                    activeHostJob?.cancel()
                    activeHostJob = null
                    currentApiClient = null
                    currentOkHttp = null
                    cachedRawVideos = emptyList()
                    cachedRawRoots = emptyList()
                    cachedEntries = emptyList()
                    rebuildDerivedState()
                }
            }
        }
    }

    private fun bindToHost(host: PairedHost) {
        activeHostJob?.cancel()
        val initialRoute = if (!wifiManager.isWifiConnected() && host.relay != null) {
            ConnectionKind.REMOTE
        } else {
            ConnectionKind.HOME_LAN
        }
        val (okHttp, api) = repository.buildClientPair(host, initialRoute, awayMode = _uiState.value.awayMode)
        currentOkHttp = okHttp
        currentApiClient = api

        activeHostJob = viewModelScope.launch {
            launch {
                repository.observeRoots(host.hostId).collectLatest { roots ->
                    cachedRawRoots = roots
                    val defaultDest = _uiState.value.archiveDestRootId
                        ?.takeIf { id -> roots.any { it.rootId == id } }
                        ?: roots.firstOrNull { it.online }?.rootId
                        ?: roots.firstOrNull()?.rootId
                    _uiState.update { it.copy(archiveDestRootId = defaultDest) }
                    rebuildDerivedState()
                }
            }
            launch {
                repository.observeVideos(host.hostId).collectLatest { videos ->
                    cachedRawVideos = videos
                    rebuildDerivedState()
                }
            }
            launch {
                repository.observeCacheEntries(host.hostId).collectLatest { entries ->
                    cachedEntries = entries
                    rebuildDerivedState()
                }
            }
        }

        refreshLibrary()
    }

    private fun rebuildDerivedState() {
        val state = _uiState.value
        val host = state.activeHost
        val api = currentApiClient
        val cacheByVideoId = cachedEntries.associateBy { it.videoId }
        val rootOnlineMap = cachedRawRoots.associate { it.rootId to it.online }
        val authHeader = host?.bearerToken?.let { "Bearer $it" }

        val allUiItems = cachedRawVideos
            .filter { it.availabilityEnum() != VideoAvailability.MISSING }
            .map { entity ->
            val cache = cacheByVideoId[entity.videoId]
            UiVideoItem(
                id = entity.videoId,
                rootId = entity.rootId,
                title = entity.title,
                folder = entity.folder,
                fileName = entity.fileName,
                fileSize = entity.fileSize,
                durationMs = entity.durationMs,
                width = entity.width,
                height = entity.height,
                container = entity.container,
                videoCodec = entity.videoCodec,
                audioCodec = entity.audioCodec,
                needsRemux = entity.needsRemux,
                thumbReady = entity.thumbReady,
                favorite = entity.favorite,
                resumeMs = entity.resumeMs,
                availability = entity.availabilityEnum(),
                pinned = cache?.pinned == true,
                cached = cache != null,
                localPath = cache?.filePath,
                exportedMediaUri = cache?.exportedMediaUri,
                thumbUrl = if (entity.thumbReady) api?.thumbnailUrl(entity.videoId) else null,
                thumbAuthHeader = if (entity.thumbReady) authHeader else null,
            )
        }

        val query = state.searchQuery.trim()
        val ftsIds = ftsMatchingIds
        val filtered = allUiItems.filter { item ->
            val matchesFilter = when (state.filter) {
                LibraryFilter.ALL -> true
                LibraryFilter.AVAILABLE -> item.availability == VideoAvailability.AVAILABLE || item.cached
                LibraryFilter.PINNED -> item.pinned
                LibraryFilter.FAVORITES -> item.favorite
                LibraryFilter.FOLDERS -> state.selectedFolder == null || item.folder == state.selectedFolder
            }
            val matchesFolder = state.selectedFolder == null || item.folder == state.selectedFolder
            val matchesQuery = when {
                query.isEmpty() -> true
                ftsIds != null -> item.id in ftsIds
                else -> item.title.contains(query, ignoreCase = true) ||
                    item.folder.contains(query, ignoreCase = true) ||
                    item.fileName.contains(query, ignoreCase = true)
            }
            matchesFilter && matchesFolder && matchesQuery
        }

        val addedAtById = cachedRawVideos.associate { it.videoId to it.addedAt }
        val sorted = when (state.sortOrder) {
            SortOrder.DATE_DESC -> filtered.sortedByDescending { addedAtById[it.id] ?: 0L }
            SortOrder.TITLE_ASC -> filtered.sortedBy { it.title.lowercase() }
            SortOrder.SIZE_DESC -> filtered.sortedByDescending { it.fileSize }
            SortOrder.DURATION_DESC -> filtered.sortedByDescending { it.durationMs ?: 0L }
        }

        val continueWatching = allUiItems
            .filter { it.resumeMs > 0L && (it.durationMs == null || it.resumeMs < it.durationMs - 15_000L) }
            .take(12)

        val folders = allUiItems
            .groupBy { it.rootId to it.folder }
            .map { (key, list) ->
                UiFolderItem(
                    rootId = key.first,
                    folder = key.second.ifBlank { "/" },
                    videoCount = list.size,
                    totalBytes = list.sumOf { it.fileSize },
                    online = rootOnlineMap[key.first] ?: true,
                )
            }
            .sortedBy { it.folder.lowercase() }

        val pinnedBytes = cachedEntries.filter { it.pinned }.sumOf { it.sizeBytes }
        val cachedUnpinnedBytes = cachedEntries.filter { !it.pinned }.sumOf { it.sizeBytes }
        val pinnedVideos = allUiItems.filter { it.pinned }
        val roots: List<MediaRoot> = cachedRawRoots.map { it.toModel() }

        _uiState.update {
            it.copy(
                videos = sorted,
                continueWatching = continueWatching,
                folders = folders,
                roots = roots,
                totalVideoCount = allUiItems.size,
                pinnedBytes = pinnedBytes,
                cachedUnpinnedBytes = cachedUnpinnedBytes,
                pinnedVideos = pinnedVideos,
            )
        }
    }

    override fun updateSearch(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        val host = _uiState.value.activeHost
        if (query.isBlank() || host == null) {
            ftsMatchingIds = null
            rebuildDerivedState()
            return
        }
        viewModelScope.launch {
            ftsMatchingIds = repository.searchVideosFts(host.hostId, query)
            rebuildDerivedState()
        }
    }

    override fun setFilter(filter: LibraryFilter) {
        _uiState.update {
            it.copy(
                filter = filter,
                selectedFolder = if (filter != LibraryFilter.FOLDERS) null else it.selectedFolder,
            )
        }
        rebuildDerivedState()
    }

    override fun setSort(sort: SortOrder) {
        _uiState.update { it.copy(sortOrder = sort) }
        rebuildDerivedState()
    }

    override fun selectFolder(folder: String?) {
        _uiState.update { it.copy(selectedFolder = folder) }
        rebuildDerivedState()
    }

    override fun refreshLibrary() {
        val host = _uiState.value.activeHost ?: return
        if (_uiState.value.isSyncing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true, statusMessage = "Syncing with ${host.hostName}...") }
            val result = repository.syncHost(host)
            result.onSuccess { count ->
                val resolved = repository.lastConnectionKind
                val effectiveHost = _uiState.value.activeHost ?: host
                when (resolved) {
                    ConnectionKind.REMOTE -> {
                        if (effectiveHost.relay != null) {
                            val (okHttp, api) = repository.buildClientPair(effectiveHost, ConnectionKind.REMOTE)
                            currentOkHttp = okHttp
                            currentApiClient = api
                        }
                    }
                    ConnectionKind.HOME_LAN, ConnectionKind.DIRECT_WIFI -> {
                        val (okHttp, api) = repository.buildClientPair(effectiveHost, resolved, awayMode = false)
                        currentOkHttp = okHttp
                        currentApiClient = api
                    }
                    ConnectionKind.OFFLINE -> Unit
                }
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        connectionKind = resolved,
                        pcAsleepOrOffline = false,
                        statusMessage = if (count > 0) {
                            "Synced $count updates from ${host.hostName}"
                        } else {
                            "Up to date with ${host.hostName}"
                        },
                    )
                }
                rebuildDerivedState()
            }.onFailure { err ->
                val isAway = err is RelayAwayException
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        connectionKind = ConnectionKind.OFFLINE,
                        pcAsleepOrOffline = isAway,
                        statusMessage = if (isAway) {
                            "Your PC is offline or asleep"
                        } else {
                            "Offline — ${err.message ?: "host unreachable"}"
                        },
                    )
                }
            }
        }
    }

    override fun toggleFavorite(videoId: String) {
        val host = _uiState.value.activeHost ?: return
        viewModelScope.launch {
            repository.toggleFavorite(host, videoId)
        }
    }

    override fun togglePin(videoId: String) {
        val host = _uiState.value.activeHost ?: return
        if (_uiState.value.offlineDownloads.containsKey(videoId)) return
        val expectedSize = _uiState.value.videos.firstOrNull { it.id == videoId }?.fileSize
            ?: _uiState.value.pinnedVideos.firstOrNull { it.id == videoId }?.fileSize
            ?: _uiState.value.playback.video?.takeIf { it.id == videoId }?.fileSize
            ?: 0L
        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    notice = "Updating offline pin...",
                    offlineDownloads = state.offlineDownloads + (
                        videoId to OfflineDownloadProgress(
                            videoId = videoId,
                            bytesDownloaded = 0L,
                            totalBytes = expectedSize,
                        )
                    ),
                )
            }
            val result = try {
                repository.togglePin(host, videoId) { written, total ->
                    _uiState.update { state ->
                        state.copy(
                            offlineDownloads = state.offlineDownloads + (
                                videoId to OfflineDownloadProgress(
                                    videoId = videoId,
                                    bytesDownloaded = written,
                                    totalBytes = total.coerceAtLeast(written),
                                )
                            ),
                        )
                    }
                }
            } finally {
                _uiState.update { state ->
                    state.copy(offlineDownloads = state.offlineDownloads - videoId)
                }
            }
            result.onSuccess { pinned ->
                _uiState.update {
                    it.copy(notice = if (pinned) "Pinned for offline playback" else "Unpinned from offline cache")
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(notice = "Pin failed: ${err.message ?: "unknown error"}")
                }
            }
        }
    }

    override fun setCacheBudgetGb(gb: Int) {
        val clamped = gb.coerceIn(1, 256)
        _uiState.update { it.copy(cacheBudgetGb = clamped) }
        viewModelScope.launch {
            repository.setCacheBudgetGb(clamped)
        }
    }

    override fun clearUnpinnedCache() {
        viewModelScope.launch {
            val count = repository.clearUnpinnedCache()
            _uiState.update { it.copy(notice = "Cleared $count unpinned cached video(s)") }
        }
    }

    override fun openVideo(videoId: String) {
        val item = _uiState.value.videos.firstOrNull { it.id == videoId }
            ?: _uiState.value.continueWatching.firstOrNull { it.id == videoId }
            ?: _uiState.value.pinnedVideos.firstOrNull { it.id == videoId }
            ?: return
        val isRemoteOnCellular = _uiState.value.connectionKind == ConnectionKind.REMOTE &&
            wifiManager.isOnCellular() &&
            !item.pinned &&
            !item.cached
        if (isRemoteOnCellular) {
            val reason = repository.remoteDataTracker.checkCellularPlaybackAllowed(item.fileSize, true)
            if (reason != null) {
                _uiState.update {
                    it.copy(
                        pendingCellularVideo = item,
                        cellularPromptReason = reason,
                    )
                }
                return
            }
        }
        playVideoNow(item)
    }

    private fun playVideoNow(item: UiVideoItem) {
        val host = _uiState.value.activeHost
        if (host != null && item.cached) {
            viewModelScope.launch {
                repository.touchCacheEntry(host.hostId, item.id)
            }
        }
        playerController.play(item, currentApiClient, currentOkHttp)
    }

    override fun confirmCellularPlayback() {
        val item = _uiState.value.pendingCellularVideo ?: return
        _uiState.update {
            it.copy(
                pendingCellularVideo = null,
                cellularPromptReason = null,
            )
        }
        playVideoNow(item)
    }

    override fun dismissCellularPrompt() {
        _uiState.update {
            it.copy(
                pendingCellularVideo = null,
                cellularPromptReason = null,
            )
        }
    }

    override fun updateCellularSafeguards(
        warnOnCellular: Boolean,
        largeVideoWarnMb: Int,
        dailyCapMb: Int,
        monthlyCapMb: Int,
    ) {
        repository.remoteDataTracker.updateSafeguards(
            warnOnCellular = warnOnCellular,
            largeVideoWarnMb = largeVideoWarnMb,
            dailyCapMb = dailyCapMb,
            monthlyCapMb = monthlyCapMb,
        )
        _uiState.update { it.copy(notice = "Saved mobile data preferences") }
    }

    override fun closePlayer() {
        playerController.close()
    }

    override fun obtainPlayer(): ExoPlayer = playerController.obtainPlayer()

    override fun openExternalPlayer(video: UiVideoItem) {
        playerController.openExternalPlayer(video, currentApiClient)
    }

    override fun togglePlayPause() {
        playerController.togglePlayPause()
    }

    override fun seekTo(positionMs: Long) {
        playerController.seekTo(positionMs)
    }

    override fun seekBy(deltaMs: Long) {
        playerController.seekBy(deltaMs)
    }

    override fun restartFromBeginning() {
        playerController.restartFromBeginning()
    }

    override fun setPlaybackSpeed(speed: Float) {
        playerController.setPlaybackSpeed(speed)
    }

    override fun setLooping(enabled: Boolean) {
        playerController.setLooping(enabled)
    }

    override fun unmute() {
        playerController.unmute()
    }

    override fun toggleMute() {
        playerController.toggleMute()
    }

    override fun retryPlayback(forceRemux: Boolean) {
        playerController.retryCurrent(forceRemux)
    }

    private fun currentQueueIndex(): Int {
        val currentId = _uiState.value.playback.video?.id ?: return -1
        return _uiState.value.videos.indexOfFirst { it.id == currentId }
    }

    override fun hasNextVideo(): Boolean {
        val idx = currentQueueIndex()
        return idx >= 0 && idx + 1 < _uiState.value.videos.size
    }

    override fun hasPreviousVideo(): Boolean {
        val idx = currentQueueIndex()
        return idx > 0
    }

    override fun playNext() {
        val idx = currentQueueIndex()
        val list = _uiState.value.videos
        if (idx >= 0 && idx + 1 < list.size) {
            openVideo(list[idx + 1].id)
        }
    }

    override fun playPrevious() {
        val idx = currentQueueIndex()
        val list = _uiState.value.videos
        if (idx > 0 && idx < list.size) {
            openVideo(list[idx - 1].id)
        }
    }

    override fun toggleAutoPlayNext() {
        _uiState.update { it.copy(autoPlayNext = !it.autoPlayNext) }
    }

    private fun handleVideoEnded() {
        if (_uiState.value.autoPlayNext && hasNextVideo()) {
            playNext()
        }
    }

    override fun unlockApp(password: String) {
        when (appLockManager.verify(password)) {
            LockVerifyResult.UNLOCKED_REAL -> {
                _uiState.update {
                    it.copy(
                        appLockState = AppLockState.UNLOCKED_REAL,
                        appLockError = null,
                    )
                }
            }

            LockVerifyResult.UNLOCKED_DECOY -> {
                playerController.close()
                _uiState.update {
                    it.copy(
                        appLockState = AppLockState.UNLOCKED_DECOY,
                        appLockError = null,
                    )
                }
            }

            LockVerifyResult.DENIED -> {
                _uiState.update {
                    it.copy(
                        appLockState = AppLockState.LOCKED,
                        appLockError = "Incorrect password",
                    )
                }
            }
        }
    }

    override fun lockApp() {
        if (!appLockManager.isEnabled()) return
        playerController.close()
        _uiState.update {
            it.copy(
                appLockState = AppLockState.LOCKED,
                appLockError = null,
                notice = null,
            )
        }
    }

    override fun configureAppLock(mainPassword: String, decoyPassword: String?) {
        runCatching {
            appLockManager.configure(mainPassword, decoyPassword)
        }.onSuccess {
            _uiState.update {
                it.copy(
                    appLockEnabled = appLockManager.isEnabled(),
                    appLockHasDecoy = appLockManager.hasDecoy(),
                    appLockError = null,
                    notice = if (appLockManager.hasDecoy()) {
                        "App lock updated with decoy password"
                    } else {
                        "App lock enabled"
                    },
                )
            }
        }.onFailure { err ->
            _uiState.update {
                it.copy(appLockError = err.message ?: "Failed to configure app lock")
            }
        }
    }

    override fun disableAppLock() {
        appLockManager.disable()
        _uiState.update {
            it.copy(
                appLockEnabled = false,
                appLockHasDecoy = false,
                appLockState = AppLockState.UNLOCKED_REAL,
                appLockError = null,
                notice = "App lock disabled",
            )
        }
    }

    override fun toggleAwayMode() {
        val next = !_uiState.value.awayMode
        _uiState.update {
            it.copy(
                awayMode = next,
                notice = if (next) "Switched to Outside Home mode" else "Switched to Home Wi-Fi mode",
            )
        }
        viewModelScope.launch {
            repository.setAwayMode(next)
            val host = _uiState.value.activeHost
            if (host != null) {
                bindToHost(host)
            }
        }
    }

    override fun updateHostAwayEndpoint(hostId: String, awayAddress: String?, awayPort: Int) {
        val host = _uiState.value.hosts.firstOrNull { it.hostId == hostId } ?: return
        val normalized = awayAddress?.trim()?.takeIf { it.isNotEmpty() }
        viewModelScope.launch {
            runCatching {
                repository.updateHostAwayEndpoint(hostId, normalized, awayPort)
            }.onSuccess {
                val updated = host.copy(awayAddress = normalized, awayPort = awayPort)
                _uiState.update { state ->
                    state.copy(
                        hosts = state.hosts.map { if (it.hostId == hostId) updated else it },
                        activeHost = if (state.activeHost?.hostId == hostId) updated else state.activeHost,
                        notice = if (normalized != null) {
                            "Saved away address: $normalized:$awayPort"
                        } else {
                            "Cleared away address"
                        },
                    )
                }
                if (_uiState.value.activeHost?.hostId == hostId && _uiState.value.awayMode) {
                    bindToHost(updated)
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(notice = "Invalid away address: ${err.message ?: "check format"}")
                }
            }
        }
    }

    override fun toggleOfflineMediaVisibility(videoId: String, visible: Boolean) {
        val host = _uiState.value.activeHost ?: return
        viewModelScope.launch {
            runCatching {
                repository.setOfflineMediaVisibility(host.hostId, videoId, visible)
            }.onSuccess { uri ->
                _uiState.update {
                    it.copy(
                        notice = if (!uri.isNullOrBlank()) {
                            "Video exported to Movies/Spool"
                        } else {
                            "Video hidden from other apps"
                        },
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(notice = "Visibility update failed: ${err.message ?: "unknown error"}")
                }
            }
        }
    }

    override fun switchHost(hostId: String) {
        val target = _uiState.value.hosts.firstOrNull { it.hostId == hostId } ?: return
        viewModelScope.launch {
            repository.setActiveHostId(hostId)
            _uiState.update { it.copy(activeHost = target, notice = "Switched to ${target.hostName}") }
            bindToHost(target)
        }
    }

    override fun updateHostEndpointAndSwitch(hostId: String, address: String, port: Int) {
        val host = _uiState.value.hosts.firstOrNull { it.hostId == hostId } ?: return
        val cleanAddress = address.trim()
        if (cleanAddress.isEmpty() || port !in 1..65535) return
        viewModelScope.launch {
            db.hostDao().updateEndpoint(hostId, cleanAddress, port)
            repository.setActiveHostId(hostId)
            val updated = host.copy(address = cleanAddress, port = port)
            _uiState.update { state ->
                state.copy(
                    hosts = state.hosts.map { if (it.hostId == hostId) updated else it },
                    activeHost = updated,
                    notice = "Reconnecting to ${host.hostName} ($cleanAddress)...",
                )
            }
            bindToHost(updated)
        }
    }

    override fun removeHost(hostId: String) {
        viewModelScope.launch {
            repository.removeHost(hostId)
            _uiState.update { it.copy(notice = "Removed paired PC") }
        }
    }

    override fun startDiscovery() {
        wifiManager.startDiscovery()
        _uiState.update { it.copy(notice = "Scanning local network for Spool hosts...") }
    }

    override fun pairWithQr(rawUri: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(pairingBusy = true, pairingError = null) }
            val result = repository.pairWithQr(rawUri, Build.MODEL ?: "Android Phone")
            result.onSuccess { host ->
                _uiState.update {
                    it.copy(
                        pairingBusy = false,
                        pairingError = null,
                        activeHost = host,
                        notice = "Paired with ${host.hostName}",
                    )
                }
                bindToHost(host)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        pairingBusy = false,
                        pairingError = err.message ?: "QR pairing failed",
                    )
                }
            }
        }
    }

    override fun pairManually(
        host: String,
        port: Int,
        token: String,
        sasCode: String,
        fingerprintSha256: String,
        deviceName: String,
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(pairingBusy = true, pairingError = null) }
            val result = repository.pairManually(
                host = host,
                port = port,
                token = token,
                sasCode = sasCode,
                fingerprintSha256 = fingerprintSha256,
                deviceName = deviceName.ifBlank { Build.MODEL ?: "Android Phone" },
            )
            result.onSuccess { paired ->
                _uiState.update {
                    it.copy(
                        pairingBusy = false,
                        pairingError = null,
                        activeHost = paired,
                        notice = "Paired with ${paired.hostName}",
                    )
                }
                bindToHost(paired)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        pairingBusy = false,
                        pairingError = err.message ?: "Manual pairing failed",
                    )
                }
            }
        }
    }

    override fun connectDirectWifi(ssid: String, passphrase: String) {
        _uiState.update { it.copy(pairingBusy = true, pairingError = null) }
        wifiManager.connectDirectWifi(ssid, passphrase) { result ->
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        pairingBusy = false,
                        connectionKind = ConnectionKind.DIRECT_WIFI,
                        notice = "Connected to Direct Wi-Fi '$ssid'",
                    )
                }
                _uiState.value.activeHost?.let { host ->
                    val (okHttp, api) = repository.buildClientPair(host, ConnectionKind.DIRECT_WIFI, awayMode = false)
                    currentOkHttp = okHttp
                    currentApiClient = api
                    refreshLibrary()
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        pairingBusy = false,
                        pairingError = err.message ?: "Direct Wi-Fi failed",
                    )
                }
            }
        }
    }

    override fun loadArchiveQueue() {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    archiveBusy = true,
                    archiveProgressText = "Scanning camera videos...",
                    archiveReport = null,
                    backupConfirmed = false,
                )
            }
            val found = archiveManager.queryCameraVideos()
            _uiState.update {
                it.copy(
                    archiveCandidates = found,
                    archiveBusy = false,
                    archiveProgressText = if (found.isEmpty()) "No local videos found" else "${found.size} videos ready",
                )
            }
        }
    }

    override fun toggleArchiveSelection(contentUri: String) {
        _uiState.update { state ->
            state.copy(
                archiveCandidates = state.archiveCandidates.map { candidate ->
                    if (candidate.contentUri == contentUri && !candidate.alreadyArchived) {
                        candidate.copy(selected = !candidate.selected)
                    } else {
                        candidate
                    }
                }
            )
        }
    }

    override fun setArchiveDestRoot(rootId: String) {
        _uiState.update { it.copy(archiveDestRootId = rootId) }
    }

    override fun startArchiveTransfer() {
        val state = _uiState.value
        val api = currentApiClient ?: run {
            _uiState.update { it.copy(notice = "Connect to your PC before archiving") }
            return
        }
        val destRootId = state.archiveDestRootId ?: state.roots.firstOrNull { it.online }?.id ?: run {
            _uiState.update { it.copy(notice = "Select a destination library root") }
            return
        }
        val selected = state.archiveCandidates.filter { it.selected }
        if (selected.isEmpty()) {
            _uiState.update { it.copy(notice = "Select at least one video to archive") }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    archiveBusy = true,
                    archiveReport = null,
                    backupConfirmed = false,
                    archiveProgressText = "Checking duplicates on PC...",
                )
            }
            val checked = archiveManager.checkAndHashCandidates(
                apiClient = api,
                rootId = destRootId,
                candidates = selected,
                onProgress = { msg -> _uiState.update { it.copy(archiveProgressText = msg) } },
            )
            val toUpload = checked.filter { !it.alreadyArchived }
            val report = archiveManager.uploadSelected(
                apiClient = api,
                rootId = destRootId,
                selected = toUpload,
                onProgress = { msg -> _uiState.update { it.copy(archiveProgressText = msg) } },
            )

            val verifiedSet = report.verifiedUris.toSet()
            _uiState.update { s ->
                s.copy(
                    archiveBusy = false,
                    archiveReport = report,
                    archiveProgressText = "Verified ${report.verifiedCount} video(s)" +
                        if (report.failedCount > 0) ", ${report.failedCount} failed" else "",
                    archiveCandidates = s.archiveCandidates.map { candidate ->
                        if (candidate.contentUri in verifiedSet) {
                            candidate.copy(alreadyArchived = true, selected = false)
                        } else {
                            candidate
                        }
                    },
                )
            }
            if (report.verifiedCount > 0) refreshLibrary()
        }
    }

    override fun setBackupConfirmed(confirmed: Boolean) {
        _uiState.update { it.copy(backupConfirmed = confirmed) }
    }

    override fun buildDeleteRequestIntentSender(): IntentSender? {
        val state = _uiState.value
        if (!state.backupConfirmed) return null
        val verified = state.archiveReport?.verifiedUris.orEmpty()
        return archiveManager.buildDeleteRequestIntentSender(verified)
    }

    override fun onArchiveDeleteCompleted(deletedCount: Int) {
        _uiState.update {
            it.copy(
                backupConfirmed = false,
                archiveReport = null,
                notice = "Deleted $deletedCount archived video(s) from phone",
            )
        }
        loadArchiveQueue()
    }

    override fun checkForAppUpdates() {
        val current = _uiState.value.appUpdate
        if (current.checking || current.downloading) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    appUpdate = it.appUpdate.copy(
                        checking = true,
                        statusText = "Checking for updates...",
                        error = null,
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                runCatching { fetchLatestAndroidUpdate() }
            }
            result.onSuccess { info ->
                if (isNewerVersion(info.version, currentAppVersion)) {
                    pendingUpdateInfo = info
                    _uiState.update {
                        it.copy(
                            appUpdate = it.appUpdate.copy(
                                checking = false,
                                availableVersion = info.version,
                                notes = info.notes.ifBlank { null },
                                statusText = "Update v${info.version} is available",
                                error = null,
                            ),
                        )
                    }
                } else {
                    pendingUpdateInfo = null
                    _uiState.update {
                        it.copy(
                            appUpdate = it.appUpdate.copy(
                                checking = false,
                                availableVersion = null,
                                notes = null,
                                statusText = "You're up to date (v$currentAppVersion)",
                                error = null,
                            ),
                        )
                    }
                }
            }.onFailure { err ->
                pendingUpdateInfo = null
                _uiState.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            checking = false,
                            availableVersion = null,
                            notes = null,
                            statusText = null,
                            error = err.message ?: "Failed to check for updates",
                        ),
                    )
                }
            }
        }
    }

    override fun downloadAndInstallAppUpdate() {
        val info = pendingUpdateInfo ?: return
        if (_uiState.value.appUpdate.downloading) return
        val app = getApplication<Application>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !app.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${app.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(settingsIntent)
            _uiState.update {
                it.copy(
                    notice = "Allow Spool to install updates, then tap Download & Install again.",
                    appUpdate = it.appUpdate.copy(
                        statusText = "Allow Spool to install updates and tap again.",
                        error = null,
                    ),
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    appUpdate = it.appUpdate.copy(
                        downloading = true,
                        statusText = "Downloading v${info.version}...",
                        error = null,
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val destFile = File(app.cacheDir, "updates/Spool-${info.version}.apk")
                    var lastReportedPct = -1
                    downloadAndVerifyApk(
                        client = OkHttpClient(),
                        info = info,
                        destFile = destFile,
                        onProgress = { read, total ->
                            if (total > 0L) {
                                val pct = ((read * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct && (pct % 5 == 0 || pct == 100)) {
                                    lastReportedPct = pct
                                    _uiState.update {
                                        it.copy(
                                            appUpdate = it.appUpdate.copy(
                                                statusText = "Downloading v${info.version} ($pct%)...",
                                            ),
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }

            result.onSuccess { verifiedFile ->
                val uri = FileProvider.getUriForFile(
                    app,
                    "${app.packageName}.fileprovider",
                    verifiedFile,
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(installIntent)
                _uiState.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            downloading = false,
                            statusText = "Verified v${info.version} — launching installer",
                            error = null,
                        ),
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            downloading = false,
                            statusText = null,
                            error = err.message ?: "Update download failed",
                        ),
                    )
                }
            }
        }
    }

    fun recordUserActivity() {
        lastInteractionElapsedMs = android.os.SystemClock.elapsedRealtime()
    }

    fun pausePlayback() {
        playerController.pause()
    }

    fun onAppBackgrounded() {
        backgroundedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
        playerController.pause()
    }

    fun onAppForegrounded() {
        val bgAt = backgroundedAtElapsedMs
        backgroundedAtElapsedMs = null
        if (_uiState.value.appLockEnabled &&
            bgAt != null &&
            (android.os.SystemClock.elapsedRealtime() - bgAt) >= 60_000L
        ) {
            lockApp()
        } else if (_uiState.value.appLockState != AppLockState.LOCKED) {
            lastInteractionElapsedMs = android.os.SystemClock.elapsedRealtime()
        }
    }

    override fun dismissNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    override fun onCleared() {
        super.onCleared()
        playerController.release()
        wifiManager.close()
    }
}
