@file:kotlin.OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.pabloext0.spool.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.BrightnessMedium
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.pabloext0.spool.ui.SpoolActions
import dev.pabloext0.spool.ui.SpoolUiState
import dev.pabloext0.spool.ui.theme.CinemaColors
import dev.pabloext0.spool.ui.theme.TabularMono
import dev.pabloext0.spool.ui.theme.formatBytes
import dev.pabloext0.spool.ui.theme.formatDuration
import dev.pabloext0.spool.ui.theme.formatResolution
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class AspectMode(val label: String, val resizeMode: Int) {
    FIT("Fit", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    FILL("Fill", AspectRatioFrameLayout.RESIZE_MODE_FILL),
    ZOOM("Zoom", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    ORIGINAL("1:1", AspectRatioFrameLayout.RESIZE_MODE_FIT),
}

private val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    uiState: SpoolUiState,
    actions: SpoolActions,
    isInPipMode: Boolean = false,
    onEnterPip: () -> Unit = {},
) {
    val video = uiState.playback.video ?: return
    val playback = uiState.playback
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    var isFullscreen by remember { mutableStateOf(false) }
    var isHudVisible by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var showSpeedRow by remember { mutableStateOf(false) }
    var showRemainingTime by remember { mutableStateOf(false) }
    var aspectMode by remember { mutableStateOf(AspectMode.FIT) }
    var pinchScale by remember { mutableFloatStateOf(1f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    // Scrubber drag state
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPositionMs by remember { mutableLongStateOf(0L) }

    // Transient HUD feedback states
    var seekBadgeText by remember { mutableStateOf<String?>(null) }
    var seekBadgeAccumSec by remember { mutableIntStateOf(0) }
    var seekBadgeDirection by remember { mutableIntStateOf(0) }
    var overlayBadgeText by remember { mutableStateOf<String?>(null) }
    var isHolding2x by remember { mutableStateOf(false) }
    var speedBeforeHold by remember { mutableFloatStateOf(1.0f) }

    // Handle system bars for fullscreen immersive mode (#1)
    LaunchedEffect(isFullscreen, isInPipMode) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (isFullscreen || isInPipMode) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Keep screen on while video is playing (#4)
    DisposableEffect(playback.isPlaying) {
        val window = activity?.window
        if (playback.isPlaying) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Restore orientation and system bars on dispose (#1, #2)
    DisposableEffect(Unit) {
        onDispose {
            activity?.let { act ->
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                val controller = WindowCompat.getInsetsController(act.window, view)
                controller.show(WindowInsetsCompat.Type.systemBars())
                val lp = act.window.attributes
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                act.window.attributes = lp
            }
        }
    }

    // Auto-hide HUD after 3s while playing (#11)
    LaunchedEffect(isHudVisible, playback.isPlaying, isScrubbing, showSpeedRow, isLocked, playback.awaitingUnmuteTap) {
        if (isHudVisible && playback.isPlaying && !isScrubbing && !showSpeedRow && !isLocked && !playback.awaitingUnmuteTap) {
            delay(3_000L)
            isHudVisible = false
        }
    }

    // Reset stacked seek badge after brief inactivity (#6)
    LaunchedEffect(seekBadgeText) {
        if (seekBadgeText != null) {
            delay(900L)
            seekBadgeText = null
            seekBadgeAccumSec = 0
            seekBadgeDirection = 0
        }
    }

    // Reset transient overlay badge (#7, #8)
    LaunchedEffect(overlayBadgeText) {
        if (overlayBadgeText != null && !isHolding2x && !isScrubbing) {
            delay(900L)
            overlayBadgeText = null
        }
    }

    BackHandler {
        when {
            isLocked -> isLocked = false
            isFullscreen -> {
                isFullscreen = false
                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            else -> actions.closePlayer()
        }
    }

    val effectiveWidth = if (playback.videoWidth > 0) playback.videoWidth else (video.width ?: 0)
    val effectiveHeight = if (playback.videoHeight > 0) playback.videoHeight else (video.height ?: 0)
    val isPortraitVideo = effectiveHeight > effectiveWidth && effectiveWidth > 0
    val naturalRatio = if (effectiveWidth > 0 && effectiveHeight > 0) {
        (effectiveWidth.toFloat() / effectiveHeight.toFloat()).coerceIn(0.5625f, 2.39f)
    } else {
        16f / 9f
    }

    val modeLabel = playback.modeLabel.ifBlank {
        when {
            playback.isOffline || video.pinned -> "Offline Copy"
            playback.isRemux || video.needsRemux -> "Lightweight Remux"
            else -> "Direct Stream · Original"
        }
    }

    val displayPositionMs = if (isScrubbing) scrubPositionMs else playback.positionMs
    val durationMs = playback.durationMs.coerceAtLeast(video.durationMs ?: 0L)

    fun triggerDoubleTapSeek(forward: Boolean) {
        val dir = if (forward) 1 else -1
        if (seekBadgeDirection == dir) {
            seekBadgeAccumSec += 10
        } else {
            seekBadgeDirection = dir
            seekBadgeAccumSec = 10
        }
        val deltaMs = if (forward) 10_000L else -10_000L
        actions.seekBy(deltaMs)
        seekBadgeText = if (forward) "+${seekBadgeAccumSec}s" else "-${seekBadgeAccumSec}s"
    }

    fun toggleOrientation() {
        val act = activity ?: return
        val current = act.resources.configuration.orientation
        act.requestedOrientation = if (current == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    val rootModifier = if (isFullscreen || isInPipMode) {
        Modifier
            .fillMaxSize()
            .background(Color.Black)
    } else {
        Modifier
            .fillMaxSize()
            .background(CinemaColors.Ground)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    }

    Column(modifier = rootModifier) {
        // Dedicated Cinema Sheet top bar above the video in non-fullscreen mode
        // so the video frame is never overlapped by the title / back UI.
        if (!isFullscreen && !isInPipMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CinemaColors.Ground)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconButton(
                    onClick = actions::closePlayer,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back to library",
                        tint = CinemaColors.Text,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    text = video.title,
                    color = CinemaColors.Text,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${formatResolution(video.width, video.height)} · ${video.container.uppercase()}",
                    color = CinemaColors.Muted,
                    fontSize = 10.sp,
                    style = TabularMono,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }

        // Video viewport
        val viewportModifier = when {
            isInPipMode || isFullscreen -> Modifier
                .fillMaxSize()
                .background(Color.Black)
            isPortraitVideo -> Modifier
                .fillMaxWidth()
                .weight(0.62f, fill = true)
                .background(Color.Black)
            else -> Modifier
                .fillMaxWidth()
                .aspectRatio(naturalRatio.coerceIn(1.3f, 2.2f))
                .background(Color.Black)
        }

        Box(
            modifier = viewportModifier
                .onSizeChanged { viewportSize = it }
                .pointerInput(isLocked, isInPipMode) {
                    if (isInPipMode || isLocked) return@pointerInput
                    detectTransformGestures { _, _, zoom, _ ->
                        if (abs(zoom - 1f) > 0.01f) {
                            pinchScale = (pinchScale * zoom).coerceIn(1f, 3f)
                            overlayBadgeText = String.format(Locale.US, "Zoom %.1f×", pinchScale)
                        }
                    }
                }
                .pointerInput(isLocked, isInPipMode, playback.awaitingUnmuteTap, playback.playbackSpeed) {
                    if (isInPipMode) return@pointerInput
                    if (isLocked) {
                        detectTapGestures(onTap = { isHudVisible = !isHudVisible })
                        return@pointerInput
                    }
                    detectTapGestures(
                        onTap = { offset ->
                            if (playback.awaitingUnmuteTap) {
                                actions.unmute()
                                isHudVisible = true
                            } else {
                                isHudVisible = !isHudVisible
                                if (!isHudVisible) showSpeedRow = false
                            }
                        },
                        onDoubleTap = { offset ->
                            if (playback.awaitingUnmuteTap) {
                                actions.unmute()
                            }
                            val width = viewportSize.width.coerceAtLeast(1)
                            triggerDoubleTapSeek(forward = offset.x >= width / 2f)
                        },
                        onLongPress = {
                            if (playback.awaitingUnmuteTap) {
                                actions.unmute()
                            }
                            speedBeforeHold = playback.playbackSpeed
                            isHolding2x = true
                            actions.setPlaybackSpeed(2.0f)
                            overlayBadgeText = "2.0× Speed"
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (isHolding2x) {
                                isHolding2x = false
                                actions.setPlaybackSpeed(speedBeforeHold)
                                overlayBadgeText = null
                            }
                        },
                    )
                }
                .pointerInput(isLocked, isInPipMode, durationMs) {
                    if (isInPipMode || isLocked) return@pointerInput
                    var dragMode = 0 // 0=undecided, 1=horiz scrub, 2=left bright, 3=right volume
                    var startX = 0f
                    var totalDx = 0f
                    var totalDy = 0f
                    var startPosMs = 0L
                    var startBrightness = 0.5f
                    var startVolume = 0
                    val maxVol = (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)

                    detectDragGestures(
                        onDragStart = { start ->
                            dragMode = 0
                            startX = start.x
                            totalDx = 0f
                            totalDy = 0f
                            startPosMs = playback.positionMs
                            val currentBright = activity?.window?.attributes?.screenBrightness ?: -1f
                            startBrightness = if (currentBright < 0f) 0.5f else currentBright
                            startVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            totalDx += dragAmount.x
                            totalDy += dragAmount.y
                            val width = viewportSize.width.coerceAtLeast(1).toFloat()
                            val height = viewportSize.height.coerceAtLeast(1).toFloat()

                            if (dragMode == 0 && (abs(totalDx) > 18f || abs(totalDy) > 18f)) {
                                dragMode = if (abs(totalDx) > abs(totalDy)) {
                                    1
                                } else if (startX < width / 2f) {
                                    2
                                } else {
                                    3
                                }
                                if (dragMode == 1) {
                                    isScrubbing = true
                                }
                            }

                            when (dragMode) {
                                1 -> {
                                    if (durationMs > 0L) {
                                        val deltaMs = ((totalDx / width) * 90_000f).toLong()
                                        val target = (startPosMs + deltaMs).coerceIn(0L, durationMs)
                                        scrubPositionMs = target
                                        val sign = if (deltaMs >= 0L) "+" else "-"
                                        overlayBadgeText = "$sign${formatDuration(abs(deltaMs))} → ${formatDuration(target)}"
                                    }
                                }
                                2 -> {
                                    val delta = -totalDy / (height * 0.7f)
                                    val next = (startBrightness + delta).coerceIn(0.05f, 1.0f)
                                    activity?.window?.let { win ->
                                        val lp = win.attributes
                                        lp.screenBrightness = next
                                        win.attributes = lp
                                    }
                                    overlayBadgeText = "Brightness ${(next * 100).roundToInt()}%"
                                }
                                3 -> {
                                    val delta = (-totalDy / (height * 0.7f)) * maxVol
                                    val next = (startVolume + delta).roundToInt().coerceIn(0, maxVol)
                                    audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                    val pct = ((next.toFloat() / maxVol.toFloat()) * 100).roundToInt()
                                    overlayBadgeText = "Volume $pct%"
                                }
                            }
                        },
                        onDragEnd = {
                            if (dragMode == 1 && durationMs > 0L) {
                                actions.seekTo(scrubPositionMs)
                            }
                            isScrubbing = false
                            dragMode = 0
                            scope.launch {
                                delay(500L)
                                if (!isScrubbing && !isHolding2x) overlayBadgeText = null
                            }
                        },
                        onDragCancel = {
                            isScrubbing = false
                            dragMode = 0
                            overlayBadgeText = null
                        },
                    )
                },
        ) {
            // ExoPlayer surface (#11 stock controller disabled)
            val effectiveScale = if (aspectMode == AspectMode.ORIGINAL) 1f else pinchScale
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                        resizeMode = aspectMode.resizeMode
                        player = actions.obtainPlayer()
                    }
                },
                update = { view ->
                    val current = actions.obtainPlayer()
                    if (view.player !== current) {
                        view.player = current
                    }
                    view.resizeMode = aspectMode.resizeMode
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = effectiveScale,
                        scaleY = effectiveScale,
                    ),
            )

            // Everything below is hidden in PiP mode (#5)
            if (!isInPipMode) {
                // Buffering spinner
                if (playback.isBuffering && playback.error.isNullOrBlank()) {
                    CircularProgressIndicator(
                        color = CinemaColors.Gold,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier
                            .size(40.dp)
                            .align(Alignment.Center),
                    )
                }

                // Double-tap seek feedback badge (#6)
                androidx.compose.animation.AnimatedVisibility(
                    visible = seekBadgeText != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(
                        if (seekBadgeDirection >= 0) Alignment.CenterEnd else Alignment.CenterStart,
                    ).padding(horizontal = 28.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.Black.copy(alpha = 0.72f))
                            .border(1.dp, CinemaColors.Gold.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = if (seekBadgeDirection >= 0) Icons.Rounded.FastForward else Icons.Rounded.FastRewind,
                            contentDescription = null,
                            tint = CinemaColors.Gold,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = seekBadgeText.orEmpty(),
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TabularMono,
                        )
                    }
                }

                // Transient center HUD badge for brightness / volume / scrub / 2× hold / zoom
                androidx.compose.animation.AnimatedVisibility(
                    visible = overlayBadgeText != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 56.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.Black.copy(alpha = 0.78f))
                            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (overlayBadgeText?.startsWith("Brightness") == true) {
                            Icon(
                                imageVector = Icons.Rounded.BrightnessMedium,
                                contentDescription = null,
                                tint = CinemaColors.Gold,
                                modifier = Modifier.size(14.dp),
                            )
                        } else if (overlayBadgeText?.startsWith("Volume") == true) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                                contentDescription = null,
                                tint = CinemaColors.Gold,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Text(
                            text = overlayBadgeText.orEmpty(),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            style = TabularMono,
                        )
                    }
                }

                // Prominent Muted pill while awaiting first unmute tap
                androidx.compose.animation.AnimatedVisibility(
                    visible = playback.awaitingUnmuteTap && !isLocked,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = if (isFullscreen) 56.dp else 14.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(CinemaColors.Gold)
                            .clickable { actions.unmute() }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.VolumeOff,
                            contentDescription = null,
                            tint = CinemaColors.GoldInk,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = "Muted · Tap video for sound",
                            color = CinemaColors.GoldInk,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                // Screen lock pill (#10)
                if (isLocked) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.Black.copy(alpha = 0.78f))
                            .border(1.dp, CinemaColors.Gold.copy(alpha = 0.6f), RoundedCornerShape(999.dp))
                            .clickable {
                                isLocked = false
                                isHudVisible = true
                            }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.LockOpen,
                                contentDescription = "Unlock screen",
                                tint = CinemaColors.Gold,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Screen Locked · Tap to Unlock",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                // Custom Cinema Sheet HUD (#11)
                androidx.compose.animation.AnimatedVisibility(
                    visible = isHudVisible && !isLocked,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Black.copy(alpha = 0.72f),
                                        Color.Transparent,
                                        Color.Transparent,
                                        Color.Black.copy(alpha = 0.84f),
                                    ),
                                ),
                            )
                            .padding(
                                horizontal = if (isFullscreen) 18.dp else 8.dp,
                                vertical = if (isFullscreen) 12.dp else 6.dp,
                            ),
                    ) {
                        // Top HUD bar (Back + title only in fullscreen; inline mode has a dedicated header bar above the video)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (isFullscreen) {
                                IconButton(
                                    onClick = {
                                        isFullscreen = false
                                        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                    },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                        contentDescription = "Exit fullscreen",
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Text(
                                    text = video.title,
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.weight(1f))
                            }
                            // Mute toggle
                            IconButton(
                                onClick = { actions.toggleMute() },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = if (playback.isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                                    contentDescription = "Toggle mute",
                                    tint = if (playback.isMuted) CinemaColors.Gold else Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            // Screen Lock (#10)
                            IconButton(
                                onClick = {
                                    isLocked = true
                                    isHudVisible = false
                                    showSpeedRow = false
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Lock,
                                    contentDescription = "Lock screen",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            // Aspect ratio cycle (#3)
                            IconButton(
                                onClick = {
                                    val values = AspectMode.entries
                                    aspectMode = values[(aspectMode.ordinal + 1) % values.size]
                                    pinchScale = 1f
                                    overlayBadgeText = "Aspect: ${aspectMode.label}"
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AspectRatio,
                                    contentDescription = "Cycle aspect ratio",
                                    tint = if (aspectMode == AspectMode.FIT) Color.White else CinemaColors.Gold,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            // Rotate (#2)
                            IconButton(
                                onClick = ::toggleOrientation,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ScreenRotation,
                                    contentDescription = "Rotate screen",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            // PiP (#5)
                            IconButton(
                                onClick = onEnterPip,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.PictureInPictureAlt,
                                    contentDescription = "Picture in picture",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        // Center transport controls
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            IconButton(
                                onClick = actions::playPrevious,
                                enabled = actions.hasPreviousVideo(),
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipPrevious,
                                    contentDescription = "Previous video",
                                    tint = if (actions.hasPreviousVideo()) Color.White else Color.White.copy(alpha = 0.35f),
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                            IconButton(
                                onClick = { triggerDoubleTapSeek(forward = false) },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Replay10,
                                    contentDescription = "Seek back 10 seconds",
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(CircleShape)
                                    .background(CinemaColors.Gold)
                                    .clickable {
                                        if (playback.awaitingUnmuteTap) {
                                            actions.unmute()
                                        }
                                        actions.togglePlayPause()
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (playback.isPlaying) "Pause" else "Play",
                                    tint = CinemaColors.GoldInk,
                                    modifier = Modifier.size(34.dp),
                                )
                            }
                            IconButton(
                                onClick = { triggerDoubleTapSeek(forward = true) },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Forward10,
                                    contentDescription = "Seek forward 10 seconds",
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                            IconButton(
                                onClick = actions::playNext,
                                enabled = actions.hasNextVideo(),
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipNext,
                                    contentDescription = "Next video",
                                    tint = if (actions.hasNextVideo()) Color.White else Color.White.copy(alpha = 0.35f),
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                        }

                        // Bottom HUD scrubber & utility chips
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.BottomCenter),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            // Speed selector row (#12)
                            AnimatedVisibility(visible = showSpeedRow) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 4.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SPEED_OPTIONS.forEach { spd ->
                                        val selected = abs(playback.playbackSpeed - spd) < 0.01f
                                        Text(
                                            text = if (spd == 1.0f) "1×" else "${spd}×",
                                            color = if (selected) CinemaColors.GoldInk else Color.White,
                                            fontSize = 11.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            style = TabularMono,
                                            modifier = Modifier
                                                .padding(horizontal = 3.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(if (selected) CinemaColors.Gold else Color.Black.copy(alpha = 0.6f))
                                                .clickable {
                                                    actions.setPlaybackSpeed(spd)
                                                    showSpeedRow = false
                                                }
                                                .padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }

                            // Gold scrubber bar with buffered progress
                            val maxDur = durationMs.coerceAtLeast(1L).toFloat()
                            val sliderVal = displayPositionMs.coerceIn(0L, durationMs.coerceAtLeast(1L)).toFloat()
                            Slider(
                                value = sliderVal,
                                onValueChange = { next ->
                                    isScrubbing = true
                                    scrubPositionMs = next.toLong()
                                },
                                onValueChangeFinished = {
                                    actions.seekTo(scrubPositionMs)
                                    isScrubbing = false
                                },
                                valueRange = 0f..maxDur,
                                colors = SliderDefaults.colors(
                                    thumbColor = CinemaColors.Gold,
                                    activeTrackColor = CinemaColors.Gold,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(22.dp),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                // Current / Remaining time (tap duration to toggle)
                                val rightTimeText = if (showRemainingTime && durationMs > 0L) {
                                    "-${formatDuration((durationMs - displayPositionMs).coerceAtLeast(0L))}"
                                } else {
                                    formatDuration(durationMs)
                                }
                                Text(
                                    text = "${formatDuration(displayPositionMs)} / $rightTimeText",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    style = TabularMono,
                                    modifier = Modifier
                                        .clickable { showRemainingTime = !showRemainingTime }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                                Spacer(modifier = Modifier.weight(1f))

                                // Start from 0:00 (#15)
                                HudChip(
                                    text = "0:00",
                                    active = false,
                                    onClick = actions::restartFromBeginning,
                                )
                                // Loop (#14)
                                IconButton(
                                    onClick = { actions.setLooping(!playback.isLooping) },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(
                                        imageVector = if (playback.isLooping) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                                        contentDescription = "Loop",
                                        tint = if (playback.isLooping) CinemaColors.Gold else Color.White,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                                // Speed (#12)
                                HudChip(
                                    text = if (playback.playbackSpeed == 1.0f) "1×" else String.format(Locale.US, "%.2g×", playback.playbackSpeed),
                                    active = showSpeedRow || abs(playback.playbackSpeed - 1.0f) > 0.01f,
                                    onClick = { showSpeedRow = !showSpeedRow },
                                )
                                // Fullscreen (#1)
                                IconButton(
                                    onClick = {
                                        isFullscreen = !isFullscreen
                                        if (!isFullscreen) {
                                            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                        }
                                    },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(
                                        imageVector = if (isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                        contentDescription = if (isFullscreen) "Exit fullscreen" else "Fullscreen",
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Metadata & controls sheet (hidden in fullscreen and PiP)
        if (!isFullscreen && !isInPipMode) {
            PlayerMetadataSheet(
                uiState = uiState,
                modeLabel = modeLabel,
                aspectMode = aspectMode,
                actions = actions,
                onEnterPip = onEnterPip,
                onRotate = ::toggleOrientation,
                onCycleAspect = {
                    val values = AspectMode.entries
                    aspectMode = values[(aspectMode.ordinal + 1) % values.size]
                    pinchScale = 1f
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerMetadataSheet(
    uiState: SpoolUiState,
    modeLabel: String,
    aspectMode: AspectMode,
    actions: SpoolActions,
    onEnterPip: () -> Unit,
    onRotate: () -> Unit,
    onCycleAspect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val playback = uiState.playback
    val video = playback.video ?: return

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = video.title,
                color = CinemaColors.Text,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "${video.folder.ifBlank { "Root" }} · ${formatBytes(video.fileSize)} · ${formatDuration(video.durationMs)}",
                color = CinemaColors.Muted,
                fontSize = 12.sp,
                style = TabularMono,
            )
        }

        // Playback error banner with Retry & Force Remux
        if (!playback.error.isNullOrBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(CinemaColors.RoseBg)
                    .border(1.dp, CinemaColors.Rose.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = playback.error,
                    color = Color(0xFFFDA4AF),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { actions.retryPlayback(forceRemux = false) },
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, CinemaColors.Rose.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFDA4AF)),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Retry", fontSize = 12.sp)
                    }
                    if (!playback.isOffline) {
                        OutlinedButton(
                            onClick = { actions.retryPlayback(forceRemux = true) },
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, CinemaColors.AmberBorder),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = CinemaColors.Amber),
                        ) {
                            Text("Force Remux", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Stream Mode Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CinemaColors.Card)
                .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Playback Path",
                    color = CinemaColors.Text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = if (playback.isOffline || video.pinned) "Local Copy" else "WAN: 0 B",
                    color = CinemaColors.Emerald,
                    fontSize = 11.sp,
                    style = TabularMono,
                )
            }
            Text(
                text = modeLabel,
                color = if (playback.isRemux) CinemaColors.Amber else CinemaColors.Muted,
                fontSize = 12.sp,
            )
        }

        // Quick playback chips (#12, #13, #14, #15)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            QuickChip(
                label = if (uiState.autoPlayNext) "Auto-Play: On" else "Auto-Play: Off",
                active = uiState.autoPlayNext,
                onClick = actions::toggleAutoPlayNext,
            )
            QuickChip(
                label = if (playback.isLooping) "Loop: On" else "Loop: Off",
                active = playback.isLooping,
                onClick = { actions.setLooping(!playback.isLooping) },
            )
            QuickChip(
                label = "Restart 0:00",
                active = false,
                onClick = actions::restartFromBeginning,
            )
            QuickChip(
                label = "Aspect: ${aspectMode.label}",
                active = aspectMode != AspectMode.FIT,
                onClick = onCycleAspect,
            )
            QuickChip(
                label = "Rotate",
                active = false,
                onClick = onRotate,
            )
            QuickChip(
                label = "PiP",
                active = false,
                onClick = onEnterPip,
            )
        }

        // Pin & Favorite
        val activeDownload = uiState.offlineDownloads[video.id]
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { actions.togglePin(video.id) },
                enabled = activeDownload == null,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(
                    1.dp,
                    if (video.pinned) CinemaColors.EmeraldBorder else CinemaColors.Border,
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (video.pinned) CinemaColors.EmeraldBg else CinemaColors.Card,
                    contentColor = if (video.pinned) CinemaColors.Emerald else CinemaColors.Text,
                    disabledContainerColor = CinemaColors.Card,
                    disabledContentColor = CinemaColors.Gold,
                ),
            ) {
                Icon(
                    imageVector = if (video.pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = when {
                        activeDownload != null -> " Downloading ${activeDownload.percent}%"
                        video.pinned -> " Pinned"
                        else -> " Pin Offline"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            OutlinedButton(
                onClick = { actions.toggleFavorite(video.id) },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(
                    1.dp,
                    if (video.favorite) CinemaColors.Gold.copy(alpha = 0.55f) else CinemaColors.Border,
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (video.favorite) Color(0x26EAB34A) else CinemaColors.Card,
                    contentColor = if (video.favorite) CinemaColors.Gold else CinemaColors.Text,
                ),
            ) {
                Icon(
                    imageVector = if (video.favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = if (video.favorite) " Favorited" else " Favorite",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        if (activeDownload != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Gold.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Saving offline (${activeDownload.percent}%)",
                        color = CinemaColors.Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "${formatBytes(activeDownload.bytesDownloaded)} / ${formatBytes(activeDownload.totalBytes)}",
                        color = CinemaColors.Muted,
                        fontSize = 10.sp,
                        style = TabularMono,
                    )
                }
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { activeDownload.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = CinemaColors.Gold,
                    trackColor = CinemaColors.Border,
                )
            }
        }

        // External Player button
        OutlinedButton(
            onClick = { actions.openExternalPlayer(video) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, CinemaColors.Border),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = CinemaColors.Card,
                contentColor = CinemaColors.Text,
            ),
        ) {
            Icon(
                imageVector = Icons.Rounded.OpenInNew,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "  Open External Player (VLC / mpv)",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        // Media Details Grid
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CinemaColors.Card)
                .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Media Details",
                color = CinemaColors.Text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Row(modifier = Modifier.fillMaxWidth()) {
                DetailCell(
                    label = "Resolution",
                    value = if (video.width != null && video.height != null) {
                        "${video.width}×${video.height}"
                    } else {
                        formatResolution(video.width, video.height)
                    },
                    modifier = Modifier.weight(1f),
                )
                DetailCell(
                    label = "Container",
                    value = video.container.uppercase(),
                    modifier = Modifier.weight(1f),
                )
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                DetailCell(
                    label = "Video Codec",
                    value = video.videoCodec ?: "—",
                    modifier = Modifier.weight(1f),
                )
                DetailCell(
                    label = "Audio Codec",
                    value = video.audioCodec ?: "—",
                    modifier = Modifier.weight(1f),
                )
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                DetailCell(
                    label = "File Size",
                    value = formatBytes(video.fileSize),
                    modifier = Modifier.weight(1f),
                )
                DetailCell(
                    label = "Resume",
                    value = if (video.resumeMs > 0L) formatDuration(video.resumeMs) else "Start",
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HudChip(
    text: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = text,
        color = if (active) CinemaColors.GoldInk else Color.White,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        style = TabularMono,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) CinemaColors.Gold else Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 4.dp),
    )
}

@Composable
private fun QuickChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        color = if (active) CinemaColors.Gold else CinemaColors.Text,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Color(0x26EAB34A) else CinemaColors.Card)
            .border(
                1.dp,
                if (active) CinemaColors.Gold.copy(alpha = 0.55f) else CinemaColors.Border,
                RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun DetailCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            text = label,
            color = CinemaColors.Muted,
            fontSize = 10.sp,
        )
        Text(
            text = value,
            color = CinemaColors.Text,
            fontSize = 11.sp,
            style = TabularMono,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
