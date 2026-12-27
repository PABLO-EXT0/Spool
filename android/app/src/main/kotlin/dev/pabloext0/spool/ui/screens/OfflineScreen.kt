package dev.pabloext0.spool.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pabloext0.spool.ui.SpoolActions
import dev.pabloext0.spool.ui.SpoolUiState
import dev.pabloext0.spool.ui.UiVideoItem
import dev.pabloext0.spool.ui.theme.CinemaColors
import dev.pabloext0.spool.ui.theme.TabularMono
import dev.pabloext0.spool.ui.theme.formatBytes
import dev.pabloext0.spool.ui.theme.formatDuration
import kotlin.math.roundToInt

@Composable
fun OfflineScreen(
    uiState: SpoolUiState,
    actions: SpoolActions,
) {
    val budgetBytes = (uiState.cacheBudgetGb.coerceIn(2, 64)).toLong() * 1024L * 1024L * 1024L
    val pinnedFrac = if (budgetBytes > 0L) {
        (uiState.pinnedBytes.toFloat() / budgetBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val cachedFrac = if (budgetBytes > 0L) {
        (uiState.cachedUnpinnedBytes.toFloat() / budgetBytes.toFloat()).coerceIn(0f, 1f - pinnedFrac)
    } else {
        0f
    }
    val freeBytes = (budgetBytes - uiState.pinnedBytes - uiState.cachedUnpinnedBytes).coerceAtLeast(0L)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(CinemaColors.Ground),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "Offline & Cache Budget",
                    color = CinemaColors.Text,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Unpinned cache evicts automatically (LRU). Pinned videos and PC originals are never deleted automatically.",
                    color = CinemaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }

        // Storage Budget Card
        item(key = "budget_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Phone Cache Limit",
                        color = CinemaColors.Text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "${uiState.cacheBudgetGb} GB",
                        color = CinemaColors.Gold,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = TabularMono,
                    )
                }

                Slider(
                    value = uiState.cacheBudgetGb.coerceIn(2, 64).toFloat(),
                    onValueChange = { actions.setCacheBudgetGb(it.roundToInt().coerceIn(2, 64)) },
                    valueRange = 2f..64f,
                    colors = SliderDefaults.colors(
                        thumbColor = CinemaColors.Gold,
                        activeTrackColor = CinemaColors.Gold,
                        inactiveTrackColor = CinemaColors.Border,
                    ),
                )

                // Stacked bar: Pinned / Unpinned / Free
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(CinemaColors.Inset),
                ) {
                    if (pinnedFrac > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .weight(pinnedFrac)
                                .background(CinemaColors.Emerald),
                        )
                    }
                    if (cachedFrac > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .weight(cachedFrac)
                                .background(CinemaColors.Sky),
                        )
                    }
                    val remaining = (1f - pinnedFrac - cachedFrac).coerceAtLeast(0f)
                    if (remaining > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .weight(remaining)
                                .background(Color.Transparent),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    LegendDot(CinemaColors.Emerald, "Pinned ${formatBytes(uiState.pinnedBytes)}")
                    LegendDot(CinemaColors.Sky, "Cache ${formatBytes(uiState.cachedUnpinnedBytes)}")
                    LegendDot(CinemaColors.Muted, "Free ${formatBytes(freeBytes)}")
                }

                OutlinedButton(
                    onClick = actions::clearUnpinnedCache,
                    enabled = uiState.cachedUnpinnedBytes > 0L,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, CinemaColors.Border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = CinemaColors.Inset,
                        contentColor = CinemaColors.Text,
                        disabledContentColor = CinemaColors.Muted,
                    ),
                ) {
                    Text(
                        text = "Clear Unpinned Cache — Keep Pinned",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // Pinned list header
        item(key = "pinned_header") {
            Text(
                text = "PINNED FOR OFFLINE (${uiState.pinnedVideos.size})",
                color = CinemaColors.Muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.7.sp,
            )
        }

        if (uiState.pinnedVideos.isEmpty()) {
            item(key = "pinned_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Text(
                        text = "No videos pinned yet. Tap the star icon on any video in Library to keep a protected offline copy.",
                        color = CinemaColors.Muted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
        } else {
            items(
                items = uiState.pinnedVideos,
                key = { it.id },
            ) { video ->
                PinnedVideoRow(
                    video = video,
                    onOpen = { actions.openVideo(video.id) },
                    onUnpin = { actions.togglePin(video.id) },
                    onToggleVisibility = { visible ->
                        actions.toggleOfflineMediaVisibility(video.id, visible)
                    },
                )
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            color = CinemaColors.Muted,
            fontSize = 10.sp,
            style = TabularMono,
        )
    }
}

@Composable
private fun PinnedVideoRow(
    video: UiVideoItem,
    onOpen: () -> Unit,
    onUnpin: () -> Unit,
    onToggleVisibility: (Boolean) -> Unit,
) {
    val isVisibleToOtherApps = !video.exportedMediaUri.isNullOrBlank()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
            .clickable(onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = video.title,
                    color = CinemaColors.Text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${formatDuration(video.durationMs)} · ${formatBytes(video.fileSize)} · Protected",
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    style = TabularMono,
                )
            }
            Text(
                text = "Unpin",
                color = CinemaColors.Muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(7.dp))
                    .clickable(onClick = onUnpin)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(CinemaColors.Inset)
                .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = "Visible to other apps",
                    color = CinemaColors.Text,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = if (isVisibleToOtherApps) "Visible (Movies/Spool)" else "Hidden (Private)",
                    color = if (isVisibleToOtherApps) CinemaColors.Gold else CinemaColors.Muted,
                    fontSize = 10.sp,
                    style = TabularMono,
                )
            }
            Switch(
                checked = isVisibleToOtherApps,
                onCheckedChange = { onToggleVisibility(!isVisibleToOtherApps) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = CinemaColors.GoldInk,
                    checkedTrackColor = CinemaColors.Gold,
                    uncheckedThumbColor = CinemaColors.Muted,
                    uncheckedTrackColor = CinemaColors.Card,
                    uncheckedBorderColor = CinemaColors.Border,
                ),
            )
        }
    }
}
