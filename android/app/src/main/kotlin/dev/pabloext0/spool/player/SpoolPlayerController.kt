package dev.pabloext0.spool.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import dev.pabloext0.spool.link.SpoolApiClient
import dev.pabloext0.spool.ui.PlaybackState
import dev.pabloext0.spool.ui.UiVideoItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

/**
 * Manages Media3 [ExoPlayer] playback over pinned TLS + bearer authentication:
 * - Prefers local offline copies when present
 * - Streams directly via HTTP Range requests when supported
 * - Automatically falls back to `/v1/videos/{id}/remux` if needed or on direct stream error
 * - Starts every video muted until the user taps for sound
 * - Polls playback progress and syncs resume position periodically and on close
 */
@OptIn(UnstableApi::class)
class SpoolPlayerController(
    context: Context,
    private val scope: CoroutineScope,
    private val onResumeSync: (videoId: String, positionMs: Long) -> Unit,
    private val onVideoEnded: () -> Unit = {},
) {
    private val appContext = context.applicationContext

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private var exoPlayer: ExoPlayer? = null
    private var progressJob: Job? = null
    private var currentVideo: UiVideoItem? = null
    private var currentApiClient: SpoolApiClient? = null
    private var currentOkHttp: OkHttpClient? = null
    private var currentAuthHeaders: Map<String, String> = emptyMap()
    private var triedRemuxFallback = false
    private var lastSyncAtMs = 0L

    fun obtainPlayer(): ExoPlayer {
        val existing = exoPlayer
        if (existing != null) return existing

        val created = ExoPlayer.Builder(appContext).build().apply {
            volume = 0f
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    _playbackState.update { it.copy(isPlaying = isPlaying) }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        Player.STATE_BUFFERING -> {
                            _playbackState.update { it.copy(isBuffering = true) }
                        }
                        Player.STATE_READY -> {
                            _playbackState.update {
                                it.copy(
                                    isBuffering = false,
                                    durationMs = duration.coerceAtLeast(0L),
                                    positionMs = currentPosition.coerceAtLeast(0L),
                                    bufferedMs = bufferedPosition.coerceAtLeast(0L),
                                )
                            }
                        }
                        Player.STATE_ENDED -> {
                            _playbackState.update {
                                it.copy(
                                    isBuffering = false,
                                    isPlaying = false,
                                    positionMs = duration.coerceAtLeast(0L),
                                )
                            }
                            if (repeatMode == Player.REPEAT_MODE_OFF) {
                                onVideoEnded()
                            }
                        }
                        Player.STATE_IDLE -> {
                            _playbackState.update { it.copy(isBuffering = false, isPlaying = false) }
                        }
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        _playbackState.update {
                            it.copy(
                                videoWidth = videoSize.width,
                                videoHeight = videoSize.height,
                            )
                        }
                    }
                }

                override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                    _playbackState.update { it.copy(playbackSpeed = playbackParameters.speed) }
                }

                override fun onRepeatModeChanged(repeatMode: Int) {
                    _playbackState.update { it.copy(isLooping = repeatMode == Player.REPEAT_MODE_ONE) }
                }

                override fun onVolumeChanged(volume: Float) {
                    _playbackState.update { it.copy(isMuted = volume <= 0.001f) }
                }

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
                        _playbackState.update {
                            it.copy(
                                error = error.localizedMessage ?: "Playback failed",
                                isBuffering = false,
                                isPlaying = false,
                            )
                        }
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
        lastSyncAtMs = System.currentTimeMillis()

        val localFile = video.localPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
        if (localFile != null) {
            val player = obtainPlayer()
            player.volume = 0f
            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(localFile)))
            if (video.resumeMs > 0L) player.seekTo(video.resumeMs)
            player.prepare()
            player.playWhenReady = true
            _playbackState.value = PlaybackState(
                video = video,
                modeLabel = "Offline Copy",
                isRemux = false,
                isOffline = true,
                error = null,
                isBuffering = true,
                positionMs = video.resumeMs.coerceAtLeast(0L),
                durationMs = (video.durationMs ?: 0L).coerceAtLeast(0L),
                playbackSpeed = player.playbackParameters.speed,
                isLooping = player.repeatMode == Player.REPEAT_MODE_ONE,
                isMuted = true,
                awaitingUnmuteTap = true,
                videoWidth = video.width ?: 0,
                videoHeight = video.height ?: 0,
            )
            startProgressTicker()
            return
        }

        if (apiClient == null || okHttpClient == null) {
            _playbackState.value = PlaybackState(
                video = video,
                modeLabel = "Offline",
                isOffline = true,
                error = "Connect to your PC or pin this video to watch offline",
                isMuted = true,
                awaitingUnmuteTap = true,
                videoWidth = video.width ?: 0,
                videoHeight = video.height ?: 0,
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
        player.volume = 0f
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
            isBuffering = true,
            positionMs = resumeMs.coerceAtLeast(0L),
            durationMs = (video.durationMs ?: 0L).coerceAtLeast(0L),
            playbackSpeed = player.playbackParameters.speed,
            isLooping = player.repeatMode == Player.REPEAT_MODE_ONE,
            isMuted = true,
            awaitingUnmuteTap = true,
            videoWidth = video.width ?: 0,
            videoHeight = video.height ?: 0,
        )
        startProgressTicker()
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                delay(250L)
                val video = currentVideo ?: continue
                val player = exoPlayer ?: continue
                val pos = player.currentPosition.coerceAtLeast(0L)
                val dur = player.duration.takeIf { it > 0L } ?: (video.durationMs ?: 0L).coerceAtLeast(0L)
                val buf = player.bufferedPosition.coerceAtLeast(0L)
                _playbackState.update { state ->
                    state.copy(
                        positionMs = pos,
                        durationMs = dur,
                        bufferedMs = buf,
                        isPlaying = player.isPlaying,
                        isBuffering = player.playbackState == Player.STATE_BUFFERING,
                    )
                }
                val now = System.currentTimeMillis()
                if (now - lastSyncAtMs >= 5_000L && (player.isPlaying || pos > 0L)) {
                    lastSyncAtMs = now
                    onResumeSync(video.id, pos)
                }
            }
        }
    }

    fun togglePlayPause() {
        val player = exoPlayer ?: return
        if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0L)
            player.playWhenReady = true
            return
        }
        player.playWhenReady = !player.playWhenReady
    }

    fun seekTo(positionMs: Long) {
        val player = exoPlayer ?: return
        val duration = player.duration.takeIf { it > 0L } ?: _playbackState.value.durationMs
        val clamped = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        player.seekTo(clamped)
        _playbackState.update { it.copy(positionMs = clamped) }
    }

    fun seekBy(deltaMs: Long) {
        val player = exoPlayer ?: return
        seekTo(player.currentPosition + deltaMs)
    }

    fun restartFromBeginning() {
        val player = exoPlayer ?: return
        player.seekTo(0L)
        player.playWhenReady = true
        _playbackState.update { it.copy(positionMs = 0L) }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        val player = exoPlayer ?: return
        player.playbackParameters = PlaybackParameters(clamped)
        _playbackState.update { it.copy(playbackSpeed = clamped) }
    }

    fun setLooping(enabled: Boolean) {
        val player = exoPlayer ?: return
        player.repeatMode = if (enabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        _playbackState.update { it.copy(isLooping = enabled) }
    }

    fun unmute() {
        val player = exoPlayer ?: return
        player.volume = 1f
        _playbackState.update {
            it.copy(
                isMuted = false,
                awaitingUnmuteTap = false,
            )
        }
    }

    fun toggleMute() {
        val player = exoPlayer ?: return
        val shouldMute = player.volume > 0.001f
        player.volume = if (shouldMute) 0f else 1f
        _playbackState.update {
            it.copy(
                isMuted = shouldMute,
                awaitingUnmuteTap = false,
            )
        }
    }

    fun retryCurrent(forceRemux: Boolean = false) {
        val video = currentVideo ?: return
        val api = currentApiClient
        val resumeMs = (exoPlayer?.currentPosition ?: 0L).coerceAtLeast(video.resumeMs)
        if (forceRemux && api != null && currentOkHttp != null) {
            triedRemuxFallback = true
            startStream(
                video = video,
                url = api.remuxUrl(video.id),
                isRemux = true,
                modeLabel = "Live Remux",
                resumeMs = resumeMs,
            )
        } else {
            play(video.copy(resumeMs = resumeMs), api, currentOkHttp)
        }
    }

    fun close() {
        progressJob?.cancel()
        progressJob = null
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
        val localFile = video.localPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
        if (localFile != null) {
            val contentUri = runCatching {
                FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    localFile,
                )
            }.getOrNull() ?: return

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "video/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra("title", video.title)
            }
            runCatching { appContext.startActivity(intent) }
            return
        }

        if (apiClient == null) return
        scope.launch(Dispatchers.IO) {
            val ticket = runCatching { apiClient.createStreamTicket(video.id) }.getOrNull()
            val url = if (!ticket.isNullOrBlank()) {
                apiClient.streamUrlWithTicket(video.id, ticket)
            } else {
                apiClient.streamUrl(video.id)
            }
            withContext(Dispatchers.Main) {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(url), "video/*")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra("title", video.title)
                }
                runCatching { appContext.startActivity(intent) }
            }
        }
    }

    fun release() {
        close()
        exoPlayer?.release()
        exoPlayer = null
    }
}
