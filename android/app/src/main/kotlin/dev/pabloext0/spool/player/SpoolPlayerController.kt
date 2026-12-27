package dev.pabloext0.spool.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.pabloext0.spool.link.SpoolApiClient
import dev.pabloext0.spool.ui.PlaybackState
import dev.pabloext0.spool.ui.UiVideoItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

/**
 * Manages Media3 [ExoPlayer] playback over pinned TLS + bearer authentication:
 * - Prefers local offline copies when present
 * - Streams directly via HTTP Range requests when supported
 * - Automatically falls back to `/v1/videos/{id}/remux` if needed or on direct stream error
 * - Syncs resume position periodically and on close
 */
@OptIn(UnstableApi::class)
class SpoolPlayerController(
    context: Context,
    private val scope: CoroutineScope,
    private val onResumeSync: (videoId: String, positionMs: Long) -> Unit,
) {
    private val appContext = context.applicationContext

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private var exoPlayer: ExoPlayer? = null
    private var resumeJob: Job? = null
    private var currentVideo: UiVideoItem? = null
    private var currentApiClient: SpoolApiClient? = null
    private var currentOkHttp: OkHttpClient? = null
    private var currentAuthHeaders: Map<String, String> = emptyMap()
    private var triedRemuxFallback = false

    fun obtainPlayer(): ExoPlayer {
        val existing = exoPlayer
        if (existing != null) return existing

        val created = ExoPlayer.Builder(appContext).build().apply {
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    val video = currentVideo ?: return
                    val api = currentApiClient
                    val state = _playbackState.value
                    if (!state.isOffline && !state.isRemux && !triedRemuxFallback && api != null) {
                        triedRemuxFallback = true
                        startStream(
                            video = video,
                            url = api.remuxUrl(video.id),
                            isRemux = true,
                            modeLabel = "Remux Fallback",
                            resumeMs = currentPosition.coerceAtLeast(video.resumeMs),
                        )
                    } else {
                        _playbackState.value = state.copy(
                            error = error.localizedMessage ?: "Playback failed",
                        )
                    }
                }
            })
        }
        exoPlayer = created
        return created
    }

    fun play(
        video: UiVideoItem,
        apiClient: SpoolApiClient?,
        okHttpClient: OkHttpClient?,
    ) {
        currentVideo = video
        currentApiClient = apiClient
        currentOkHttp = okHttpClient
        currentAuthHeaders = apiClient?.authHeaders().orEmpty()
        triedRemuxFallback = false

        val localFile = video.localPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
        if (localFile != null) {
            val player = obtainPlayer()
            val mediaItem = MediaItem.fromUri(Uri.fromFile(localFile))
            player.setMediaItem(mediaItem)
            if (video.resumeMs > 0L) player.seekTo(video.resumeMs)
            player.prepare()
            player.playWhenReady = true
            _playbackState.value = PlaybackState(
                video = video,
                modeLabel = "Offline Copy",
                isRemux = false,
                isOffline = true,
                error = null,
            )
            startResumeTicker()
            return
        }

        if (apiClient == null || okHttpClient == null) {
            _playbackState.value = PlaybackState(
                video = video,
                modeLabel = "Offline",
                isOffline = true,
                error = "Connect to your PC or pin this video to watch offline",
            )
            return
        }

        if (video.needsRemux) {
            triedRemuxFallback = true
            startStream(
                video = video,
                url = apiClient.remuxUrl(video.id),
                isRemux = true,
                modeLabel = "Live Remux",
                resumeMs = video.resumeMs,
            )
        } else {
            startStream(
                video = video,
                url = apiClient.streamUrl(video.id),
                isRemux = false,
                modeLabel = "Direct Stream",
                resumeMs = video.resumeMs,
            )
        }
    }

    private fun startStream(
        video: UiVideoItem,
        url: String,
        isRemux: Boolean,
        modeLabel: String,
        resumeMs: Long,
    ) {
        val okHttp = currentOkHttp ?: return
        val player = obtainPlayer()
        val httpFactory = OkHttpDataSource.Factory(okHttp)
            .setDefaultRequestProperties(currentAuthHeaders)
        val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)
        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(Uri.parse(url)))

        player.setMediaSource(mediaSource)
        if (resumeMs > 0L) player.seekTo(resumeMs)
        player.prepare()
        player.playWhenReady = true

        _playbackState.value = PlaybackState(
            video = video,
            modeLabel = modeLabel,
            isRemux = isRemux,
            isOffline = false,
            error = null,
        )
        startResumeTicker()
    }

    private fun startResumeTicker() {
        resumeJob?.cancel()
        resumeJob = scope.launch {
            while (isActive) {
                delay(5_000L)
                val video = currentVideo ?: continue
                val player = exoPlayer ?: continue
                if (player.isPlaying || player.currentPosition > 0L) {
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    onResumeSync(video.id, pos)
                }
            }
        }
    }

    fun close() {
        resumeJob?.cancel()
        resumeJob = null
        val video = currentVideo
        val player = exoPlayer
        if (video != null && player != null) {
            val pos = player.currentPosition.coerceAtLeast(0L)
            onResumeSync(video.id, pos)
        }
        player?.stop()
        player?.clearMediaItems()
        currentVideo = null
        _playbackState.value = PlaybackState()
    }

    fun openExternalPlayer(video: UiVideoItem, apiClient: SpoolApiClient?) {
        val localFile = video.localPath?.let { File(it) }?.takeIf { it.exists() }
        val targetUri = when {
            localFile != null -> Uri.fromFile(localFile)
            apiClient != null -> Uri.parse(apiClient.streamUrl(video.id))
            else -> return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(targetUri, "video/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (localFile == null && !video.thumbAuthHeader.isNullOrBlank()) {
                putExtra("headers", arrayOf("Authorization", video.thumbAuthHeader))
            }
        }
        runCatching { appContext.startActivity(intent) }
    }

    fun release() {
        close()
        exoPlayer?.release()
        exoPlayer = null
    }
}
