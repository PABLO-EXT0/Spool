package dev.pabloext0.spool.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pabloext0.spool.link.ConnectionKind
import dev.pabloext0.spool.ui.screens.ArchiveScreen
import dev.pabloext0.spool.ui.screens.LibraryScreen
import dev.pabloext0.spool.ui.screens.LockScreen
import dev.pabloext0.spool.ui.screens.OfflineScreen
import dev.pabloext0.spool.ui.screens.PairingScreen
import dev.pabloext0.spool.ui.screens.PlayerScreen
import dev.pabloext0.spool.ui.theme.CinemaColors

private enum class SpoolTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    LIBRARY("Library", Icons.Rounded.VideoLibrary, Icons.Outlined.VideoLibrary),
    OFFLINE("Offline", Icons.Rounded.DownloadForOffline, Icons.Outlined.DownloadForOffline),
    ARCHIVE("Archive", Icons.Rounded.CloudUpload, Icons.Outlined.CloudUpload),
    DEVICES("Devices", Icons.Rounded.Devices, Icons.Outlined.Devices),
}

@Composable
fun SpoolNavHost(
    actions: SpoolActions,
    isInPipMode: Boolean = false,
    onEnterPip: () -> Unit = {},
) {
    val uiState by actions.uiState.collectAsStateWithLifecycle()
    var currentTab by rememberSaveable { mutableStateOf(SpoolTab.LIBRARY) }

    if (uiState.appLockState == AppLockState.LOCKED) {
        LockScreen(
            uiState = uiState,
            onUnlock = actions::unlockApp,
        )
        return
    }

    val displayState = if (uiState.appLockState == AppLockState.UNLOCKED_DECOY) {
        uiState.copy(
            activeHost = null,
            hosts = emptyList(),
            connectionKind = ConnectionKind.OFFLINE,
            statusMessage = "Pair your PC to browse your library",
            isSyncing = false,
            videos = emptyList(),
            continueWatching = emptyList(),
            folders = emptyList(),
            roots = emptyList(),
            totalVideoCount = 0,
            pinnedBytes = 0L,
            cachedUnpinnedBytes = 0L,
            pinnedVideos = emptyList(),
            discoveredHosts = emptyList(),
            archiveCandidates = emptyList(),
            archiveDestRootId = null,
            archiveBusy = false,
            archiveProgressText = "",
            archiveReport = null,
            backupConfirmed = false,
            playback = PlaybackState(),
            notice = null,
            appLockEnabled = false,
            appLockHasDecoy = false,
            appLockState = AppLockState.UNLOCKED_DECOY,
        )
    } else {
        uiState
    }

    val isPlaying = displayState.playback.video != null

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CinemaColors.Ground),
    ) {
        if (isPlaying) {
            PlayerScreen(
                uiState = displayState,
                actions = actions,
                isInPipMode = isInPipMode,
                onEnterPip = onEnterPip,
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    when (currentTab) {
                        SpoolTab.LIBRARY -> LibraryScreen(
                            uiState = displayState,
                            actions = actions,
                            onNavigateToDevices = { currentTab = SpoolTab.DEVICES },
                            onNavigateToArchive = { currentTab = SpoolTab.ARCHIVE },
                        )

                        SpoolTab.OFFLINE -> OfflineScreen(
                            uiState = displayState,
                            actions = actions,
                        )

                        SpoolTab.ARCHIVE -> ArchiveScreen(
                            uiState = displayState,
                            actions = actions,
                        )

                        SpoolTab.DEVICES -> PairingScreen(
                            uiState = displayState,
                            actions = actions,
                        )
                    }
                }

                CinemaBottomBar(
                    currentTab = currentTab,
                    onSelectTab = { currentTab = it },
                )
            }
        }

        // Dismissible subtle notice banner
        val notice = displayState.notice
        if (!notice.isNullOrBlank()) {
            NoticeBanner(
                message = notice,
                onDismiss = actions::dismissNotice,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 14.dp, vertical = if (isPlaying) 20.dp else 74.dp),
            )
        }
    }
}

@Composable
private fun CinemaBottomBar(
    currentTab: SpoolTab,
    onSelectTab: (SpoolTab) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(CinemaColors.Ground)
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        HorizontalDivider(color = CinemaColors.Border, thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SpoolTab.entries.forEach { tab ->
                val selected = tab == currentTab
                val tint = if (selected) CinemaColors.Gold else CinemaColors.Muted
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelectTab(tab) }
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(if (selected) CinemaColors.Gold else Color.Transparent),
                    )
                    Icon(
                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                        contentDescription = tab.label,
                        tint = tint,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = tab.label,
                        color = tint,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun NoticeBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(CinemaColors.Gold),
        )
        Text(
            text = message,
            color = CinemaColors.Text,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.size(30.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Dismiss",
                tint = CinemaColors.Muted,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
