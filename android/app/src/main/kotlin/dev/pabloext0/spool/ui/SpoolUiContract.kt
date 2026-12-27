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
)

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
    fun dismissNotice()
}
