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
    private var remuxSeekJob: Job? = null
    private var remuxOffsetMs: Long = 0L
    private var pendingDirectSeekTargetMs: Long? = null
    private var pendingDirectSeekAtMs: Long = 0L
    private var currentVideo: UiVideoItem? = null
    private var currentApiClient: SpoolApiClient? = null
    private var currentOkHttp: OkHttpClient? = null
    private var currentAuthHeaders: Map<String, String> = emptyMap()
    private var triedRemuxFallback = false
    private var lastSyncAtMs = 0L

    private fun effectivePositionMs(player: ExoPlayer): Long =
        (remuxOffsetMs + player.currentPosition.coerceAtLeast(0L)).coerceAtLeast(0L)

    private fun effectiveBufferedMs(player: ExoPlayer): Long =
        (remuxOffsetMs + player.bufferedPosition.coerceAtLeast(0L)).coerceAtLeast(0L)

    private fun effectiveDurationMs(player: ExoPlayer, video: UiVideoItem?): Long {
        if (_playbackState.value.isRemux) {
            val metadataDuration = (video?.durationMs ?: 0L).coerceAtLeast(0L)
            if (metadataDuration > 0L) return metadataDuration
            return if (player.duration > 0L) remuxOffsetMs + player.duration else _playbackState.value.durationMs
        }
        return player.duration.takeIf { it > 0L } ?: (video?.durationMs ?: 0L).coerceAtLeast(0L)
    }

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
                            val video = currentVideo
                            _playbackState.update {
                                it.copy(
                                    isBuffering = false,
                                    durationMs = effectiveDurationMs(this@apply, video),
                                    positionMs = if (remuxSeekJob?.isActive == true) {
                                        it.positionMs
                                    } else {
                                        effectivePositionMs(this@apply)
                                    },
                                    bufferedMs = effectiveBufferedMs(this@apply),
                                )
                            }
                        }
                        Player.STATE_ENDED -> {
                            val dur = effectiveDurationMs(this@apply, currentVideo)
                            _playbackState.update {
                                it.copy(
                                    isBuffering = false,
                                    isPlaying = false,
                                    positionMs = dur,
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
                        val resumeMs = effectivePositionMs(this@apply).coerceAtLeast(video.resumeMs)
                        triedRemuxFallback = true
                        startStream(
                            video = video,
                            url = api.remuxUrl(video.id, startMs = resumeMs.coerceAtLeast(0L)),
                            isRemux = true,
                            modeLabel = "Remux Fallback",
                            resumeMs = resumeMs,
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
        remuxSeekJob?.cancel()
        remuxSeekJob = null
        remuxOffsetMs = 0L
        pendingDirectSeekTargetMs = null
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
            val resumeMs = video.resumeMs.coerceAtLeast(0L)
            triedRemuxFallback = true
            startStream(
                video = video,
                url = apiClient.remuxUrl(video.id, startMs = resumeMs),
                isRemux = true,
                modeLabel = "Live Remux",
                resumeMs = resumeMs,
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
        preservePlaybackSettings: Boolean = false,
    ) {
        val okHttp = currentOkHttp ?: return
        val player = obtainPlayer()
        val prevState = _playbackState.value
        val keepMuted = if (preservePlaybackSettings) prevState.isMuted else true
        val keepAwaitingUnmute = if (preservePlaybackSettings) prevState.awaitingUnmuteTap else true
        val keepPlayWhenReady = if (preservePlaybackSettings) player.playWhenReady else true

        if (!preservePlaybackSettings) {
            player.volume = 0f
        }
        val httpFactory = OkHttpDataSource.Factory(okHttp)
            .setDefaultRequestProperties(currentAuthHeaders)
        val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)
        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(Uri.parse(url)))

        pendingDirectSeekTargetMs = null
        player.setMediaSource(mediaSource)
        if (isRemux) {
            remuxOffsetMs = resumeMs.coerceAtLeast(0L)
        } else {
            remuxOffsetMs = 0L
            if (resumeMs > 0L) player.seekTo(resumeMs)
        }
        player.prepare()
        player.playWhenReady = keepPlayWhenReady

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
            isMuted = keepMuted,
            awaitingUnmuteTap = keepAwaitingUnmute,
            videoWidth = if (preservePlaybackSettings && prevState.videoWidth > 0) prevState.videoWidth else (video.width ?: 0),
            videoHeight = if (preservePlaybackSettings && prevState.videoHeight > 0) prevState.videoHeight else (video.height ?: 0),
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
                val pos = effectivePositionMs(player)
                val dur = effectiveDurationMs(player, video)
                val buf = effectiveBufferedMs(player)
                _playbackState.update { state ->
                    state.copy(
                        positionMs = if (remuxSeekJob?.isActive == true) state.positionMs else pos,
                        durationMs = dur,
                        bufferedMs = buf,
                        isPlaying = player.isPlaying,
                        isBuffering = remuxSeekJob?.isActive == true || player.playbackState == Player.STATE_BUFFERING,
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
            restartFromBeginning()
            return
        }
        player.playWhenReady = !player.playWhenReady
    }

    fun seekTo(positionMs: Long) {
        val player = exoPlayer ?: return
        val video = currentVideo
        val duration = effectiveDurationMs(player, video)
        val clamped = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        val state = _playbackState.value
        val needsRemuxSeek = !state.isOffline && (state.isRemux || !player.isCurrentMediaItemSeekable)

        if (needsRemuxSeek) {
            val currentVid = video ?: return
            val api = currentApiClient ?: return
            if (currentOkHttp == null) return
            pendingDirectSeekTargetMs = null
            _playbackState.update { it.copy(positionMs = clamped, isBuffering = true, error = null) }
            remuxSeekJob?.cancel()
            remuxSeekJob = scope.launch {
                delay(220L)
                triedRemuxFallback = true
                startStream(
                    video = currentVid,
                    url = api.remuxUrl(currentVid.id, startMs = clamped),
                    isRemux = true,
                    modeLabel = if (state.isRemux) state.modeLabel else "Remux Seek",
                    resumeMs = clamped,
                    preservePlaybackSettings = true,
                )
            }
            return
        }

        pendingDirectSeekTargetMs = clamped
        pendingDirectSeekAtMs = System.currentTimeMillis()
        player.seekTo(clamped)
        _playbackState.update { it.copy(positionMs = clamped) }
    }

    fun seekBy(deltaMs: Long) {
        val player = exoPlayer ?: return
        val pendingDirect = pendingDirectSeekTargetMs
        val basePos = when {
            remuxSeekJob?.isActive == true -> _playbackState.value.positionMs
            pendingDirect != null && System.currentTimeMillis() - pendingDirectSeekAtMs < 600L -> pendingDirect
            else -> effectivePositionMs(player)
        }
        seekTo(basePos + deltaMs)
    }

    fun restartFromBeginning() {
        val player = exoPlayer ?: return
        remuxSeekJob?.cancel()
        remuxSeekJob = null
        pendingDirectSeekTargetMs = null
        if (_playbackState.value.isRemux && remuxOffsetMs > 0L) {
            seekTo(0L)
            return
        }
        player.seekTo(0L)
        player.playWhenReady = true
        _playbackState.update { it.copy(positionMs = 0L) }
    }

    fun pause() {
        remuxSeekJob?.cancel()
        remuxSeekJob = null
        val player = exoPlayer ?: return
        if (player.playWhenReady || player.isPlaying) {
            player.playWhenReady = false
            player.pause()
        }
        val video = currentVideo
        if (video != null) {
            onResumeSync(video.id, effectivePositionMs(player))
        }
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
        val player = exoPlayer
        val resumeMs = (if (player != null) effectivePositionMs(player) else 0L).coerceAtLeast(video.resumeMs)
        if (forceRemux && api != null && currentOkHttp != null) {
            triedRemuxFallback = true
            startStream(
                video = video,
                url = api.remuxUrl(video.id, startMs = resumeMs.coerceAtLeast(0L)),
                isRemux = true,
                modeLabel = "Live Remux",
                resumeMs = resumeMs,
            )
        } else {
            play(video.copy(resumeMs = resumeMs), api, currentOkHttp)
        }
    }

    fun close() {
        remuxSeekJob?.cancel()
        remuxSeekJob = null
        progressJob?.cancel()
        progressJob = null
        val video = currentVideo
        val player = exoPlayer
        if (video != null && player != null) {
            val pos = effectivePositionMs(player)
            onResumeSync(video.id, pos)
        }
        remuxOffsetMs = 0L
        pendingDirectSeekTargetMs = null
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
