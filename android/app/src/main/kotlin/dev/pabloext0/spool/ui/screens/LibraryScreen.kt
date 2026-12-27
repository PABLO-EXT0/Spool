package dev.pabloext0.spool.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import dev.pabloext0.spool.link.ConnectionKind
import dev.pabloext0.spool.link.VideoAvailability
import dev.pabloext0.spool.ui.LibraryFilter
import dev.pabloext0.spool.ui.SortOrder
import dev.pabloext0.spool.ui.SpoolActions
import dev.pabloext0.spool.ui.SpoolUiState
import dev.pabloext0.spool.ui.UiFolderItem
import dev.pabloext0.spool.ui.UiVideoItem
import dev.pabloext0.spool.ui.theme.CinemaColors
import dev.pabloext0.spool.ui.theme.TabularMono
import dev.pabloext0.spool.ui.theme.formatBytes
import dev.pabloext0.spool.ui.theme.formatCount
import dev.pabloext0.spool.ui.theme.formatDuration
import dev.pabloext0.spool.ui.theme.formatResolution

@Composable
fun LibraryScreen(
    uiState: SpoolUiState,
    actions: SpoolActions,
    onNavigateToDevices: () -> Unit,
    onNavigateToArchive: () -> Unit,
) {
    val showFoldersGrid = uiState.filter == LibraryFilter.FOLDERS && uiState.selectedFolder == null
    val showContinueWatching = uiState.searchQuery.isBlank() &&
        uiState.filter == LibraryFilter.ALL &&
        uiState.continueWatching.isNotEmpty()
    val hasOfflineRoot = uiState.roots.any { !it.online }

    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = Modifier
            .fillMaxSize()
            .background(CinemaColors.Ground),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Top Header
        item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
            LibraryHeader(
                uiState = uiState,
                onLockApp = actions::lockApp,
                onRefresh = actions::refreshLibrary,
                onNavigateToArchive = onNavigateToArchive,
            )
        }

        // Honest banner when PC is asleep or offline over relay
        if (uiState.pcAsleepOrOffline) {
            item(key = "pc_asleep_notice", span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CinemaColors.AmberBg)
                        .border(1.dp, CinemaColors.AmberBorder, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Your PC appears asleep or turned off. Pinned offline videos remain playable.",
                        color = Color(0xFFFCD34D),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
            }
        }

        // Empty / Onboarding state when no PC is paired yet
        if (uiState.activeHost == null) {
            item(key = "onboarding", span = { GridItemSpan(maxLineSpan) }) {
                UnpairedOnboardingCard(onNavigateToDevices = onNavigateToDevices)
            }
        }

        // Search input
        item(key = "search", span = { GridItemSpan(maxLineSpan) }) {
            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = actions::updateSearch,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = {
                    Text(
                        text = if (uiState.totalVideoCount > 0) {
                            "Search ${formatCount(uiState.totalVideoCount)} videos or folders…"
                        } else {
                            "Search videos or folders…"
                        },
                        color = CinemaColors.Muted,
                        fontSize = 13.sp,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = CinemaColors.Muted,
                        modifier = Modifier.size(18.dp),
                    )
                },
                trailingIcon = {
                    if (uiState.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { actions.updateSearch("") }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear search",
                                tint = CinemaColors.Muted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                },
                shape = RoundedCornerShape(10.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CinemaColors.Card,
                    unfocusedContainerColor = CinemaColors.Card,
                    focusedBorderColor = CinemaColors.Gold,
                    unfocusedBorderColor = CinemaColors.Border,
                    focusedTextColor = CinemaColors.Text,
                    unfocusedTextColor = CinemaColors.Text,
                    cursorColor = CinemaColors.Gold,
                ),
            )
        }

        // Filter Pills
        item(key = "filters", span = { GridItemSpan(maxLineSpan) }) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterPill("All", uiState.filter == LibraryFilter.ALL) {
                    actions.setFilter(LibraryFilter.ALL)
                }
                FilterPill("Available", uiState.filter == LibraryFilter.AVAILABLE) {
                    actions.setFilter(LibraryFilter.AVAILABLE)
                }
                FilterPill("Pinned", uiState.filter == LibraryFilter.PINNED) {
                    actions.setFilter(LibraryFilter.PINNED)
                }
                FilterPill("Favorites", uiState.filter == LibraryFilter.FAVORITES) {
                    actions.setFilter(LibraryFilter.FAVORITES)
                }
                FilterPill("Folders", uiState.filter == LibraryFilter.FOLDERS) {
                    actions.setFilter(LibraryFilter.FOLDERS)
                }
            }
        }

        // Offline drive notice (preserves records!)
        if (hasOfflineRoot) {
            item(key = "offline_root_notice", span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CinemaColors.AmberBg)
                        .border(1.dp, CinemaColors.AmberBorder, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "External drive unplugged — records preserved, streaming paused for offline folders.",
                        color = Color(0xFFFCD34D),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
            }
        }

        // Continue Watching horizontal rail
        if (showContinueWatching) {
            item(key = "continue_section", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "CONTINUE WATCHING",
                            color = CinemaColors.Muted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.7.sp,
                        )
                        Text(
                            text = "Resume synced",
                            color = CinemaColors.Muted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(uiState.continueWatching, key = { "cw_${it.id}" }) { video ->
                            ContinueWatchingCard(
                                video = video,
                                connectionKind = uiState.connectionKind,
                                actions = actions,
                            )
                        }
                    }
                }
            }
        }

        // Folder Breadcrumb when drilled into a folder
        if (uiState.filter == LibraryFilter.FOLDERS && uiState.selectedFolder != null) {
            item(key = "folder_breadcrumb", span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
                        .clickable { actions.selectFolder(null) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "All folders",
                        tint = CinemaColors.Gold,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = uiState.selectedFolder,
                        color = CinemaColors.Text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "All folders",
                        color = CinemaColors.Muted,
                        fontSize = 11.sp,
                    )
                }
            }
        }

        // Section Label + Sort Dropdown
        item(key = "section_bar", span = { GridItemSpan(maxLineSpan) }) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (showFoldersGrid) {
                        "FOLDERS (${uiState.folders.size})"
                    } else {
                        "LIBRARY (${uiState.videos.size} SHOWN)"
                    },
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.7.sp,
                )
                if (!showFoldersGrid) {
                    SortDropdown(
                        selected = uiState.sortOrder,
                        onSelect = actions::setSort,
                    )
                }
            }
        }

        // Folder Grid or Video Grid
        if (showFoldersGrid) {
            if (uiState.folders.isEmpty()) {
                item(key = "folders_empty", span = { GridItemSpan(maxLineSpan) }) {
                    EmptyStateCard(
                        title = "No folders indexed yet",
                        subtitle = "Connect to your paired PC and tap refresh to sync your media roots.",
                    )
                }
            } else {
                items(
                    items = uiState.folders,
                    key = { "folder_${it.rootId}_${it.folder}" },
                ) { folder ->
                    FolderCard(
                        folder = folder,
                        onClick = { actions.selectFolder(folder.folder) },
                    )
                }
            }
        } else {
            if (uiState.videos.isEmpty()) {
                item(key = "videos_empty", span = { GridItemSpan(maxLineSpan) }) {
                    EmptyStateCard(
                        title = if (uiState.searchQuery.isNotBlank()) "No matching videos" else "No videos here yet",
                        subtitle = if (uiState.searchQuery.isNotBlank()) {
                            "Try a different title or folder keyword."
                        } else if (uiState.activeHost == null) {
                            "Pair your PC on the Devices tab to browse your local library."
                        } else {
                            "Add a media folder on your PC or change the active filter."
                        },
                    )
                }
            } else {
                items(
                    items = uiState.videos,
                    key = { it.id },
                ) { video ->
                    VideoGridCard(
                        video = video,
                        connectionKind = uiState.connectionKind,
                        downloadProgress = uiState.offlineDownloads[video.id],
                        actions = actions,
                    )
                }
            }
        }
    }

    val pendingVideo = uiState.pendingCellularVideo
    if (pendingVideo != null) {
        AlertDialog(
            onDismissRequest = actions::dismissCellularPrompt,
            containerColor = CinemaColors.Card,
            titleContentColor = CinemaColors.Text,
            textContentColor = CinemaColors.Muted,
            title = {
                Text(
                    text = "Stream over Mobile Data?",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = uiState.cellularPromptReason
                        ?: "Streaming \"${pendingVideo.title}\" remotely will use mobile data.",
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = actions::confirmCellularPlayback,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CinemaColors.Gold,
                        contentColor = CinemaColors.GoldInk,
                    ),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(text = "Play Anyway", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = actions::dismissCellularPrompt) {
                    Text(text = "Cancel", color = CinemaColors.Muted, fontSize = 12.sp)
                }
            },
        )
    }
}

@Composable
private fun LibraryHeader(
    uiState: SpoolUiState,
    onLockApp: () -> Unit,
    onRefresh: () -> Unit,
    onNavigateToArchive: () -> Unit,
) {
    val (connLabel, connDot) = when {
        uiState.connectionKind == ConnectionKind.HOME_LAN -> "Home Wi-Fi" to CinemaColors.Emerald
        uiState.connectionKind == ConnectionKind.DIRECT_WIFI -> "Direct Wi-Fi" to CinemaColors.Sky
        uiState.connectionKind == ConnectionKind.REMOTE -> "Remote" to CinemaColors.Gold
        uiState.pcAsleepOrOffline -> "PC Offline" to CinemaColors.Rose
        else -> "Offline" to CinemaColors.Amber
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Row 1: Brand + aligned 32dp action controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Spool",
                    color = CinemaColors.Text,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                )
                Text(
                    text = formatCount(uiState.totalVideoCount),
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    style = TabularMono,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Quick Archive button (32dp height matching icons)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                        .clickable(onClick = onNavigateToArchive)
                        .padding(horizontal = 10.dp),
                ) {
                    Text(
                        text = "↑ Archive",
                        color = CinemaColors.Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }

                // Manual lock button when App Lock is enabled (crisp 32dp Box)
                if (uiState.appLockEnabled) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(CinemaColors.Card)
                            .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                            .clickable(onClick = onLockApp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "Lock Spool",
                            tint = CinemaColors.Muted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                // Refresh button (crisp 32dp Box — avoids Material3 48dp IconButton inflation)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                        .clickable(enabled = !uiState.isSyncing, onClick = onRefresh),
                ) {
                    if (uiState.isSyncing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            color = CinemaColors.Gold,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh library",
                            tint = CinemaColors.Text,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        // Row 2: Connection status subtitle + one-tap Home Wi-Fi / Outside Home pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(connDot),
                )
                Text(
                    text = buildString {
                        append(connLabel)
                        uiState.activeHost?.let { append(" · ${it.hostName}") }
                    },
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            val (badgeText, pillColor, pillBg, pillBorder) = when (uiState.connectionKind) {
                ConnectionKind.HOME_LAN -> Quad(
                    "WAN: 0 B",
                    CinemaColors.Emerald,
                    CinemaColors.EmeraldBg,
                    CinemaColors.EmeraldBorder,
                )
                ConnectionKind.DIRECT_WIFI -> Quad(
                    "Direct · WAN: 0 B",
                    CinemaColors.Sky,
                    CinemaColors.Sky.copy(alpha = 0.14f),
                    CinemaColors.Sky.copy(alpha = 0.40f),
                )
                ConnectionKind.REMOTE -> Quad(
                    "Remote · ${formatBytes(uiState.remoteSessionBytes)}",
                    CinemaColors.Gold,
                    CinemaColors.Gold.copy(alpha = 0.14f),
                    CinemaColors.Gold.copy(alpha = 0.45f),
                )
                ConnectionKind.OFFLINE -> Quad(
                    if (uiState.pcAsleepOrOffline) "PC Offline" else "Offline",
                    if (uiState.pcAsleepOrOffline) CinemaColors.Rose else CinemaColors.Amber,
                    if (uiState.pcAsleepOrOffline) CinemaColors.RoseBg else CinemaColors.AmberBg,
                    if (uiState.pcAsleepOrOffline) CinemaColors.Rose.copy(alpha = 0.40f) else CinemaColors.AmberBorder,
                )
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(pillBg)
                    .border(1.dp, pillBorder, RoundedCornerShape(999.dp))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(pillColor),
                )
                Text(
                    text = badgeText,
                    color = pillColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)

@Composable
private fun UnpairedOnboardingCard(onNavigateToDevices: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Devices,
                contentDescription = null,
                tint = CinemaColors.Gold,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "Pair your PC to start streaming",
                color = CinemaColors.Text,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = "Spool streams directly over Home Wi-Fi or Direct Wi-Fi using pinned TLS certificates. Zero cloud accounts, zero relays, zero WAN traffic.",
            color = CinemaColors.Muted,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        Button(
            onClick = onNavigateToDevices,
            colors = ButtonDefaults.buttonColors(
                containerColor = CinemaColors.Gold,
                contentColor = CinemaColors.GoldInk,
            ),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "Pair PC / Open Devices",
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun FilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) CinemaColors.Gold else CinemaColors.Card
    val fg = if (selected) CinemaColors.GoldInk else CinemaColors.Muted
    val borderColor = if (selected) CinemaColors.Gold else CinemaColors.Border
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
private fun SortDropdown(
    selected: SortOrder,
    onSelect: (SortOrder) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val label = when (selected) {
        SortOrder.DATE_DESC -> "Date ↓"
        SortOrder.TITLE_ASC -> "Title A–Z"
        SortOrder.SIZE_DESC -> "Size ↓"
        SortOrder.DURATION_DESC -> "Duration ↓"
    }

    Box {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { expanded = true }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                color = CinemaColors.Muted,
                fontSize = 11.sp,
                style = TabularMono,
            )
            Icon(
                imageVector = Icons.Rounded.ArrowDropDown,
                contentDescription = "Sort order",
                tint = CinemaColors.Muted,
                modifier = Modifier.size(16.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = CinemaColors.Card,
        ) {
            listOf(
                SortOrder.DATE_DESC to "Date (Newest)",
                SortOrder.TITLE_ASC to "Title (A–Z)",
                SortOrder.SIZE_DESC to "File Size (Largest)",
                SortOrder.DURATION_DESC to "Duration (Longest)",
            ).forEach { (order, text) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = text,
                            color = if (order == selected) CinemaColors.Gold else CinemaColors.Text,
                            fontSize = 12.sp,
                        )
                    },
                    onClick = {
                        onSelect(order)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ContinueWatchingCard(
    video: UiVideoItem,
    connectionKind: ConnectionKind,
    actions: SpoolActions,
) {
    val badge = resolveAvailabilityBadge(video, connectionKind)
    val progress = video.durationMs?.takeIf { it > 0L }?.let {
        (video.resumeMs.toFloat() / it.toFloat()).coerceIn(0f, 1f)
    } ?: 0f

    Column(
        modifier = Modifier
            .width(176.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
            .alpha(if (badge.playable) 1f else 0.56f)
            .clickable { actions.openVideo(video.id) },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(CinemaColors.Inset),
        ) {
            VideoThumbnail(video = video, actions = actions)
            AvailabilityBadge(
                badge = badge,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp),
            )
            DurationPill(
                durationMs = video.durationMs,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp),
            )
            if (progress > 0f) {
                ProgressBar(
                    fraction = progress,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
        Column(modifier = Modifier.padding(8.dp)) {
            Text(
                text = video.title,
                color = CinemaColors.Text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = video.folder.ifBlank { "Root" },
                color = CinemaColors.Muted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun VideoGridCard(
    video: UiVideoItem,
    connectionKind: ConnectionKind,
    downloadProgress: dev.pabloext0.spool.ui.OfflineDownloadProgress? = null,
    actions: SpoolActions,
) {
    val badge = resolveAvailabilityBadge(video, connectionKind)
    val progress = video.durationMs?.takeIf { it > 0L }?.let {
        (video.resumeMs.toFloat() / it.toFloat()).coerceIn(0f, 1f)
    } ?: 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
            .alpha(if (badge.playable) 1f else 0.56f)
            .clickable { actions.openVideo(video.id) },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(CinemaColors.Inset),
        ) {
            VideoThumbnail(video = video, actions = actions)
            AvailabilityBadge(
                badge = badge,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp),
            )
            DurationPill(
                durationMs = video.durationMs,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(5.dp),
            )
            if (progress > 0f) {
                ProgressBar(
                    fraction = progress,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = video.title,
                color = CinemaColors.Text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (downloadProgress != null) {
                        "Offline ${downloadProgress.percent}%"
                    } else {
                        "${formatResolution(video.width, video.height)} · ${formatBytes(video.fileSize)}"
                    },
                    color = if (downloadProgress != null) CinemaColors.Gold else CinemaColors.Muted,
                    fontSize = 10.sp,
                    style = TabularMono,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (video.pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    contentDescription = if (video.pinned) "Unpin offline copy" else "Pin offline",
                    tint = when {
                        downloadProgress != null -> CinemaColors.Gold
                        video.pinned -> CinemaColors.Emerald
                        else -> CinemaColors.Muted
                    },
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .clickable(enabled = downloadProgress == null) { actions.togglePin(video.id) }
                        .padding(1.dp),
                )
            }
            if (downloadProgress != null) {
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { downloadProgress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = CinemaColors.Gold,
                    trackColor = CinemaColors.Border,
                )
            }
        }
    }
}

@Composable
private fun FolderCard(
    folder: UiFolderItem,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
            .alpha(if (folder.online) 1f else 0.6f)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                tint = if (folder.online) CinemaColors.Gold else CinemaColors.Amber,
                modifier = Modifier.size(18.dp),
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (folder.online) CinemaColors.Emerald else CinemaColors.Amber),
            )
        }
        Text(
            text = folder.folder.ifBlank { "Root" },
            color = CinemaColors.Text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = if (folder.online) {
                "${formatCount(folder.videoCount)} videos · ${formatBytes(folder.totalBytes)}"
            } else {
                "${formatCount(folder.videoCount)} videos · Drive unplugged"
            },
            color = CinemaColors.Muted,
            fontSize = 10.sp,
            style = TabularMono,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VideoThumbnail(
    video: UiVideoItem,
    actions: SpoolActions,
) {
    val context = LocalContext.current
    if (!video.thumbUrl.isNullOrBlank()) {
        val request = remember(video.thumbUrl, video.thumbAuthHeader) {
            ImageRequest.Builder(context)
                .data(video.thumbUrl)
                .apply {
                    val auth = video.thumbAuthHeader
                    if (!auth.isNullOrBlank()) {
                        addHeader("Authorization", auth)
                    }
                }
                .crossfade(false)
                .build()
        }
        AsyncImage(
            model = request,
            imageLoader = actions.imageLoader,
            contentDescription = video.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(CinemaColors.Inset),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Videocam,
                contentDescription = null,
                tint = CinemaColors.Border,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

private data class AvailabilityBadgeInfo(
    val label: String,
    val color: Color,
    val background: Color,
    val playable: Boolean,
)

private fun resolveAvailabilityBadge(
    video: UiVideoItem,
    connectionKind: ConnectionKind,
): AvailabilityBadgeInfo = when {
    video.pinned -> AvailabilityBadgeInfo(
        label = "Pinned Offline",
        color = CinemaColors.Emerald,
        background = Color(0xCC0C261E),
        playable = true,
    )

    video.cached -> AvailabilityBadgeInfo(
        label = "Cached",
        color = CinemaColors.Sky,
        background = Color(0xCC0E2238),
        playable = true,
    )

    connectionKind == ConnectionKind.OFFLINE -> AvailabilityBadgeInfo(
        label = "PC Offline",
        color = CinemaColors.OfflineText,
        background = Color(0xCC181B22),
        playable = false,
    )

    video.availability == VideoAvailability.ROOT_OFFLINE -> AvailabilityBadgeInfo(
        label = "Drive Unplugged",
        color = CinemaColors.Amber,
        background = Color(0xCC2C2109),
        playable = false,
    )

    video.availability == VideoAvailability.MISSING -> AvailabilityBadgeInfo(
        label = "Missing",
        color = CinemaColors.Rose,
        background = Color(0xCC2B0F17),
        playable = false,
    )

    else -> AvailabilityBadgeInfo(
        label = "On PC",
        color = CinemaColors.StreamText,
        background = Color(0xB8101216),
        playable = true,
    )
}

@Composable
private fun AvailabilityBadge(
    badge: AvailabilityBadgeInfo,
    modifier: Modifier = Modifier,
) {
    Text(
        text = badge.label,
        color = badge.color,
        fontSize = 9.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(badge.background)
            .padding(horizontal = 5.dp, vertical = 2.dp),
    )
}

@Composable
private fun DurationPill(
    durationMs: Long?,
    modifier: Modifier = Modifier,
) {
    Text(
        text = formatDuration(durationMs),
        color = Color.White,
        fontSize = 9.sp,
        style = TabularMono,
        fontWeight = FontWeight.Medium,
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xBF000000))
            .padding(horizontal = 4.dp, vertical = 1.dp),
    )
}

@Composable
private fun ProgressBar(
    fraction: Float,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(2.5.dp)
            .background(Color(0x33FFFFFF)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(2.5.dp)
                .background(CinemaColors.Gold),
        )
    }
}

@Composable
private fun EmptyStateCard(
    title: String,
    subtitle: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            color = CinemaColors.Text,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = subtitle,
            color = CinemaColors.Muted,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
        Spacer(Modifier.height(2.dp))
    }
}
