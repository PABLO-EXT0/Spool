package dev.pabloext0.spool.ui.screens

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.pabloext0.spool.link.ConnectionKind
import dev.pabloext0.spool.ui.ArchiveCandidate
import dev.pabloext0.spool.ui.ArchiveReport
import dev.pabloext0.spool.ui.SpoolActions
import dev.pabloext0.spool.ui.SpoolUiState
import dev.pabloext0.spool.ui.theme.CinemaColors
import dev.pabloext0.spool.ui.theme.TabularMono
import dev.pabloext0.spool.ui.theme.formatBytes

@Composable
fun ArchiveScreen(
    uiState: SpoolUiState,
    actions: SpoolActions,
) {
    val context = LocalContext.current
    val requiredPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_VIDEO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, requiredPermission) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        if (granted) {
            actions.loadArchiveQueue()
        }
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            actions.onArchiveDeleteCompleted(uiState.archiveReport?.verifiedUris?.size ?: 0)
        }
    }

    LaunchedEffect(hasPermission) {
        if (hasPermission && uiState.archiveCandidates.isEmpty()) {
            actions.loadArchiveQueue()
        }
    }

    val selected = uiState.archiveCandidates.filter { it.selected }
    val selectedBytes = selected.sumOf { it.sizeBytes }
    val isOnline = uiState.connectionKind != ConnectionKind.OFFLINE
    val destRoot = uiState.roots.firstOrNull { it.id == uiState.archiveDestRootId }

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
                    text = "Archive Phone Videos → PC",
                    color = CinemaColors.Text,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Transfer locally over Wi-Fi, verify byte counts + SHA-256, and never auto-delete phone copies.",
                    color = CinemaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }

        if (!hasPermission) {
            item(key = "permission_card") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Media permission needed",
                        color = CinemaColors.Text,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Allow Spool to read your camera videos so it can check which clips are already archived and stream unarchived videos to your PC.",
                        color = CinemaColors.Muted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                    Button(
                        onClick = { permissionLauncher.launch(requiredPermission) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CinemaColors.Gold,
                            contentColor = CinemaColors.GoldInk,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Grant Video Access",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
            return@LazyColumn
        }

        // Destination root selector
        item(key = "dest_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Destination Folder",
                            color = CinemaColors.Text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = destRoot?.path ?: "Select a media root on your PC",
                            color = CinemaColors.Muted,
                            fontSize = 11.sp,
                            style = TabularMono,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = when (uiState.connectionKind) {
                            ConnectionKind.HOME_LAN -> "Home LAN"
                            ConnectionKind.DIRECT_WIFI -> "Direct Wi-Fi"
                            ConnectionKind.REMOTE -> "Remote Relay"
                            ConnectionKind.OFFLINE -> "PC Offline"
                        },
                        color = if (isOnline) CinemaColors.Emerald else CinemaColors.Amber,
                        fontSize = 10.sp,
                        style = TabularMono,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (isOnline) CinemaColors.EmeraldBg else CinemaColors.AmberBg)
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }

                if (uiState.roots.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        uiState.roots.forEach { root ->
                            val active = root.id == uiState.archiveDestRootId
                            Text(
                                text = root.label.ifBlank { root.path.substringAfterLast('/') },
                                color = if (active) CinemaColors.GoldInk else CinemaColors.Muted,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) CinemaColors.Gold else CinemaColors.Inset)
                                    .border(
                                        1.dp,
                                        if (active) CinemaColors.Gold else CinemaColors.Border,
                                        RoundedCornerShape(8.dp),
                                    )
                                    .clickable { actions.setArchiveDestRoot(root.id) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }

        // Queue header
        item(key = "queue_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "CAMERA QUEUE",
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.7.sp,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "${selected.size} selected · ${formatBytes(selectedBytes)}",
                        color = CinemaColors.Muted,
                        fontSize = 11.sp,
                        style = TabularMono,
                    )
                    Text(
                        text = "Rescan",
                        color = CinemaColors.Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable(onClick = actions::loadArchiveQueue),
                    )
                }
            }
        }

        if (uiState.archiveCandidates.isEmpty()) {
            item(key = "queue_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Text(
                        text = "No camera videos found on this phone yet. Tap Rescan to check MediaStore again.",
                        color = CinemaColors.Muted,
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            items(
                items = uiState.archiveCandidates,
                key = { it.contentUri },
            ) { item ->
                ArchiveCandidateRow(
                    item = item,
                    onToggle = { actions.toggleArchiveSelection(item.contentUri) },
                )
            }
        }

        // Transfer & Verify action / live progress
        item(key = "transfer_action") {
            if (uiState.archiveBusy) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = CinemaColors.Gold,
                        strokeWidth = 2.dp,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = uiState.archiveProgressText.ifBlank {
                                "Streaming & verifying SHA-256 checksums…"
                            },
                            color = CinemaColors.Text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Zero phone files modified",
                            color = CinemaColors.Muted,
                            fontSize = 11.sp,
                            style = TabularMono,
                        )
                    }
                }
            } else {
                Button(
                    onClick = actions::startArchiveTransfer,
                    enabled = selected.isNotEmpty() && isOnline && uiState.archiveDestRootId != null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CinemaColors.Gold,
                        contentColor = CinemaColors.GoldInk,
                        disabledContainerColor = CinemaColors.Card,
                        disabledContentColor = CinemaColors.Muted,
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (!isOnline) {
                            "Connect to PC to Archive"
                        } else if (selected.isEmpty()) {
                            "Select Videos to Archive"
                        } else {
                            "Transfer & Verify ${selected.size} Videos (${formatBytes(selectedBytes)})"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                    )
                }
            }
        }

        // Verification Report Card (after transfer)
        val report = uiState.archiveReport
        if (report != null) {
            item(key = "verification_report") {
                VerificationReportCard(
                    report = report,
                    backupConfirmed = uiState.backupConfirmed,
                    onBackupConfirmedChange = actions::setBackupConfirmed,
                    onFreeStorage = {
                        val sender = actions.buildDeleteRequestIntentSender()
                        if (sender != null) {
                            deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ArchiveCandidateRow(
    item: ArchiveCandidate,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Card)
            .border(
                1.dp,
                if (item.selected) CinemaColors.Gold else CinemaColors.Border,
                RoundedCornerShape(10.dp),
            )
            .clickable(onClick = onToggle)
            .padding(end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = item.selected,
            onCheckedChange = { onToggle() },
            colors = CheckboxDefaults.colors(
                checkedColor = CinemaColors.Gold,
                checkmarkColor = CinemaColors.GoldInk,
                uncheckedColor = CinemaColors.Muted,
            ),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.fileName,
                color = CinemaColors.Text,
                fontSize = 12.sp,
                style = TabularMono,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(formatBytes(item.sizeBytes))
                    item.sha256Hex?.takeIf { it.length >= 12 }?.let {
                        append(" · SHA-256 ${it.take(6)}…${it.takeLast(4)}")
                    }
                },
                color = CinemaColors.Muted,
                fontSize = 10.sp,
                style = TabularMono,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (item.alreadyArchived) {
            Text(
                text = "Already archived",
                color = CinemaColors.Emerald,
                fontSize = 10.sp,
                style = TabularMono,
                modifier = Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .background(CinemaColors.EmeraldBg)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun VerificationReportCard(
    report: ArchiveReport,
    backupConfirmed: Boolean,
    onBackupConfirmedChange: (Boolean) -> Unit,
    onFreeStorage: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CinemaColors.EmeraldBg)
            .border(1.dp, CinemaColors.EmeraldBorder, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "✓ Verification Report",
                color = CinemaColors.Emerald,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = formatBytes(report.totalBytes),
                color = CinemaColors.Text,
                fontSize = 12.sp,
                style = TabularMono,
                fontWeight = FontWeight.SemiBold,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Verified: ${report.verifiedCount}",
                color = CinemaColors.Emerald,
                fontSize = 11.sp,
                style = TabularMono,
            )
            Text(
                text = "Failed: ${report.failedCount}",
                color = if (report.failedCount > 0) CinemaColors.Rose else CinemaColors.Muted,
                fontSize = 11.sp,
                style = TabularMono,
            )
        }

        if (report.errors.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(CinemaColors.RoseBg)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                report.errors.take(4).forEach { err ->
                    Text(
                        text = "• $err",
                        color = Color(0xFFFDA4AF),
                        fontSize = 10.sp,
                    )
                }
            }
        }

        // Explicit Second Verified Backup Recommendation
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(CinemaColors.AmberBg)
                .border(1.dp, CinemaColors.AmberBorder, RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "Second Verified Backup Recommended",
                color = Color(0xFFFCD34D),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Byte counts and SHA-256 hashes match on PC. Before freeing phone storage, keep a second verified backup (for example, an external drive or NAS copy).",
                color = CinemaColors.Text,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }

        if (report.verifiedUris.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onBackupConfirmedChange(!backupConfirmed) },
                verticalAlignment = Alignment.Top,
            ) {
                Checkbox(
                    checked = backupConfirmed,
                    onCheckedChange = onBackupConfirmedChange,
                    colors = CheckboxDefaults.colors(
                        checkedColor = CinemaColors.Emerald,
                        checkmarkColor = CinemaColors.GoldInk,
                        uncheckedColor = CinemaColors.Muted,
                    ),
                )
                Text(
                    text = "I have a second verified backup (or accept keeping one copy) and want Android to prompt me before removing these ${report.verifiedUris.size} phone copies.",
                    color = CinemaColors.Text,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }

            OutlinedButton(
                onClick = onFreeStorage,
                enabled = backupConfirmed,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(
                    1.dp,
                    if (backupConfirmed) CinemaColors.AmberBorder else CinemaColors.Border,
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (backupConfirmed) CinemaColors.AmberBg else CinemaColors.Card,
                    contentColor = Color(0xFFFCD34D),
                    disabledContentColor = CinemaColors.Muted,
                ),
            ) {
                Text(
                    text = "Free Phone Storage (${formatBytes(report.totalBytes)})",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}
