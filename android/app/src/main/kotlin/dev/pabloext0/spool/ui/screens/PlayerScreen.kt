package dev.pabloext0.spool.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import dev.pabloext0.spool.ui.SpoolActions
import dev.pabloext0.spool.ui.SpoolUiState
import dev.pabloext0.spool.ui.theme.CinemaColors
import dev.pabloext0.spool.ui.theme.TabularMono
import dev.pabloext0.spool.ui.theme.formatBytes
import dev.pabloext0.spool.ui.theme.formatDuration
import dev.pabloext0.spool.ui.theme.formatResolution

@Composable
fun PlayerScreen(
    uiState: SpoolUiState,
    actions: SpoolActions,
) {
    val video = uiState.playback.video ?: return
    val playback = uiState.playback

    BackHandler {
        actions.closePlayer()
    }

    // Keep clean lifecycle detach if composable leaves composition unexpectedly
    DisposableEffect(video.id) {
        onDispose { }
    }

    val modeLabel = playback.modeLabel.ifBlank {
        when {
            playback.isOffline || video.pinned -> "Offline Copy"
            playback.isRemux || video.needsRemux -> "Lightweight Remux"
            else -> "Direct Stream · Original"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CinemaColors.Ground)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        // Top minimal bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = actions::closePlayer) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back to library",
                    tint = CinemaColors.Text,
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

        // Media3 PlayerView viewport
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(Color.Black),
        ) {
            AndroidView(
                factory = { context ->
                    PlayerView(context).apply {
                        useController = true
                        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                        player = actions.obtainPlayer()
                    }
                },
                update = { view ->
                    val current = actions.obtainPlayer()
                    if (view.player !== current) {
                        view.player = current
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Metadata & Controls sheet
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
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

            // Playback error banner
            if (!playback.error.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CinemaColors.RoseBg)
                        .border(1.dp, CinemaColors.Rose.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                        .padding(12.dp),
                ) {
                    Text(
                        text = playback.error,
                        color = Color(0xFFFDA4AF),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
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

            // Quick Actions: Pin & Favorite
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { actions.togglePin(video.id) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        if (video.pinned) CinemaColors.EmeraldBorder else CinemaColors.Border,
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (video.pinned) CinemaColors.EmeraldBg else CinemaColors.Card,
                        contentColor = if (video.pinned) CinemaColors.Emerald else CinemaColors.Text,
                    ),
                ) {
                    Icon(
                        imageVector = if (video.pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = if (video.pinned) " Pinned" else " Pin Offline",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                OutlinedButton(
                    onClick = { actions.toggleFavorite(video.id) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(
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

            // External Player button
            OutlinedButton(
                onClick = { actions.openExternalPlayer(video) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CinemaColors.Border),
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
                    text = "  Open External Player",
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
