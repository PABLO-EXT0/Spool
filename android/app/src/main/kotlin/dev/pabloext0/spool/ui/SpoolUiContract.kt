package dev.pabloext0.spool.ui

import android.content.IntentSender
import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
import coil.ImageLoader
import dev.pabloext0.spool.link.ConnectionKind
import dev.pabloext0.spool.link.MediaRoot
import dev.pabloext0.spool.link.PairedHost
import dev.pabloext0.spool.link.VideoAvailability
import kotlinx.coroutines.flow.StateFlow

enum class LibraryFilter { ALL, AVAILABLE, PINNED, FAVORITES, FOLDERS }
enum class SortOrder { DATE_DESC, TITLE_ASC, SIZE_DESC, DURATION_DESC }
enum class AppLockState {
    UNLOCKED_REAL,
    UNLOCKED_DECOY,
    LOCKED,
}

data class UiVideoItem(
    val id: String,
    val rootId: String,
    val title: String,
    val folder: String,
    val fileName: String,
    val fileSize: Long,
    val durationMs: Long?,
    val width: Int?,
    val height: Int?,
    val container: String,
    val videoCodec: String?,
    val audioCodec: String?,
    val needsRemux: Boolean,
    val thumbReady: Boolean,
    val favorite: Boolean,
    val resumeMs: Long,
    val availability: VideoAvailability,
    val pinned: Boolean,
    val cached: Boolean,
    val localPath: String?,
    val exportedMediaUri: String? = null,
    val thumbUrl: String?,
    val thumbAuthHeader: String?,
)

data class UiFolderItem(
    val rootId: String,
    val folder: String,
    val videoCount: Int,
    val totalBytes: Long,
    val online: Boolean,
)

data class DiscoveredHost(
    val name: String,
    val host: String,
    val port: Int,
    val fingerprintShort: String,
)

data class ArchiveCandidate(
    val contentUri: String,
    val fileName: String,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val selected: Boolean,
    val alreadyArchived: Boolean,
    val sha256Hex: String?,
)

data class ArchiveReport(
    val verifiedCount: Int,
    val failedCount: Int,
    val totalBytes: Long,
    val verifiedUris: List<String>,
    val errors: List<String>,
)

data class PlaybackState(
    val video: UiVideoItem? = null,
    val modeLabel: String = "",
    val isRemux: Boolean = false,
    val isOffline: Boolean = false,
    val error: String? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val isLooping: Boolean = false,
    val isMuted: Boolean = true,
    val awaitingUnmuteTap: Boolean = true,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
)

data class OfflineDownloadProgress(
    val videoId: String,
    val bytesDownloaded: Long,
    val totalBytes: Long,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val percent: Int
        get() = (fraction * 100f).toInt().coerceIn(0, 100)
}

data class AppUpdateState(
    val currentVersion: String = "0.2.0",
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val availableVersion: String? = null,
    val notes: String? = null,
    val statusText: String? = null,
    val error: String? = null,
)

data class SpoolUiState(
    val activeHost: PairedHost? = null,
    val hosts: List<PairedHost> = emptyList(),
    val connectionKind: ConnectionKind = ConnectionKind.OFFLINE,
    val statusMessage: String = "Pair your PC to browse your library",
    val isSyncing: Boolean = false,
    val searchQuery: String = "",
    val filter: LibraryFilter = LibraryFilter.ALL,
    val sortOrder: SortOrder = SortOrder.DATE_DESC,
    val selectedFolder: String? = null,
    val videos: List<UiVideoItem> = emptyList(),
    val continueWatching: List<UiVideoItem> = emptyList(),
    val folders: List<UiFolderItem> = emptyList(),
    val roots: List<MediaRoot> = emptyList(),
    val totalVideoCount: Int = 0,
    val cacheBudgetGb: Int = 12,
    val pinnedBytes: Long = 0L,
    val cachedUnpinnedBytes: Long = 0L,
    val pinnedVideos: List<UiVideoItem> = emptyList(),
    val offlineDownloads: Map<String, OfflineDownloadProgress> = emptyMap(),
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val pairingBusy: Boolean = false,
    val pairingError: String? = null,
    val archiveCandidates: List<ArchiveCandidate> = emptyList(),
    val archiveDestRootId: String? = null,
    val archiveBusy: Boolean = false,
    val archiveProgressText: String = "",
    val archiveReport: ArchiveReport? = null,
    val backupConfirmed: Boolean = false,
    val playback: PlaybackState = PlaybackState(),
    val appUpdate: AppUpdateState = AppUpdateState(),
    val notice: String? = null,
    val appLockState: AppLockState = AppLockState.UNLOCKED_REAL,
    val appLockEnabled: Boolean = false,
    val appLockHasDecoy: Boolean = false,
    val appLockError: String? = null,
    val awayMode: Boolean = false,
    val autoPlayNext: Boolean = true,
    val remoteSessionBytes: Long = 0L,
    val remoteTodayBytes: Long = 0L,
    val remoteMonthBytes: Long = 0L,
    val warnOnCellular: Boolean = false,
    val largeVideoWarnMb: Int = 100,
    val dailyCapMb: Int = 0,
    val monthlyCapMb: Int = 0,
    val pendingCellularVideo: UiVideoItem? = null,
    val cellularPromptReason: String? = null,
    val pcAsleepOrOffline: Boolean = false,
)

interface SpoolActions {
    val uiState: StateFlow<SpoolUiState>
    val imageLoader: ImageLoader
    fun updateSearch(query: String)
    fun setFilter(filter: LibraryFilter)
    fun setSort(sort: SortOrder)
    fun selectFolder(folder: String?)
    fun refreshLibrary()
    fun toggleFavorite(videoId: String)
    fun togglePin(videoId: String)
    fun setCacheBudgetGb(gb: Int)
    fun clearUnpinnedCache()
    fun openVideo(videoId: String)
    fun closePlayer()
    fun obtainPlayer(): ExoPlayer
    fun openExternalPlayer(video: UiVideoItem)
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun seekBy(deltaMs: Long)
    fun restartFromBeginning()
    fun setPlaybackSpeed(speed: Float)
    fun setLooping(enabled: Boolean)
    fun unmute()
    fun toggleMute()
    fun retryPlayback(forceRemux: Boolean = false)
    fun playNext()
    fun playPrevious()
    fun toggleAutoPlayNext()
    fun hasNextVideo(): Boolean
    fun hasPreviousVideo(): Boolean
    fun unlockApp(password: String)
    fun lockApp()
    fun configureAppLock(mainPassword: String, decoyPassword: String?)
    fun disableAppLock()
    fun toggleAwayMode()
    fun updateHostAwayEndpoint(hostId: String, awayAddress: String?, awayPort: Int)
    fun toggleOfflineMediaVisibility(videoId: String, visible: Boolean)
    fun switchHost(hostId: String)
    fun updateHostEndpointAndSwitch(hostId: String, address: String, port: Int)
    fun removeHost(hostId: String)
    fun startDiscovery()
    fun pairWithQr(rawUri: String)
    fun pairManually(host: String, port: Int, token: String, sasCode: String, fingerprintSha256: String, deviceName: String)
    fun connectDirectWifi(ssid: String, passphrase: String)
    fun loadArchiveQueue()
    fun toggleArchiveSelection(contentUri: String)
    fun setArchiveDestRoot(rootId: String)
    fun startArchiveTransfer()
    fun setBackupConfirmed(confirmed: Boolean)
    fun buildDeleteRequestIntentSender(): IntentSender?
    fun onArchiveDeleteCompleted(deletedCount: Int)
    fun checkForAppUpdates()
    fun downloadAndInstallAppUpdate()
    fun updateCellularSafeguards(
        warnOnCellular: Boolean,
        largeVideoWarnMb: Int,
        dailyCapMb: Int,
        monthlyCapMb: Int,
    )
    fun confirmCellularPlayback()
    fun dismissCellularPrompt()
    fun dismissNotice()
}
