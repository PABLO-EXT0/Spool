package dev.pabloext0.spool.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.pabloext0.spool.link.DEFAULT_HTTPS_PORT
import dev.pabloext0.spool.link.PairedHost
import dev.pabloext0.spool.ui.DiscoveredHost
import dev.pabloext0.spool.ui.AppLockState
import dev.pabloext0.spool.ui.SpoolActions
import dev.pabloext0.spool.ui.SpoolUiState
import dev.pabloext0.spool.ui.theme.CinemaColors
import dev.pabloext0.spool.ui.theme.TabularMono
import dev.pabloext0.spool.ui.theme.formatBytes
import kotlinx.coroutines.launch

@Composable
fun PairingScreen(
    uiState: SpoolUiState,
    actions: SpoolActions,
) {
    var manualHost by rememberSaveable { mutableStateOf("") }
    var manualPort by rememberSaveable { mutableStateOf(DEFAULT_HTTPS_PORT.toString()) }
    var manualToken by rememberSaveable { mutableStateOf("") }
    var manualSas by rememberSaveable { mutableStateOf("") }
    var manualFingerprint by rememberSaveable { mutableStateOf("") }
    var manualDeviceName by rememberSaveable { mutableStateOf("Android Phone") }

    var directSsid by rememberSaveable { mutableStateOf("") }
    var directPassphrase by rememberSaveable { mutableStateOf("") }

    var selectedUnpairedHost by remember { mutableStateOf<DiscoveredHost?>(null) }
    var pairLinkInput by rememberSaveable { mutableStateOf("") }

    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val manualPairCardIndex = 4 + uiState.discoveredHosts.size.coerceAtLeast(1)

    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (!contents.isNullOrBlank()) {
            actions.pairWithQr(contents)
        }
    }

    fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scan Spool Pairing QR Code")
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        qrLauncher.launch(options)
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .background(CinemaColors.Ground),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "Devices & Pairing",
                    color = CinemaColors.Text,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "One-time encrypted pairing with pinned TLS certificates. Zero accounts or cloud relays.",
                    color = CinemaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }

        // Scan QR Primary Action
        item(key = "qr_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Scan Pairing QR Code",
                    color = CinemaColors.Text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Open Spool on your PC, click Pair Phone, and scan the QR code. Confirm the 6-digit code matches.",
                    color = CinemaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
                Button(
                    onClick = ::launchQrScanner,
                    enabled = !uiState.pairingBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CinemaColors.Gold,
                        contentColor = CinemaColors.GoldInk,
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (uiState.pairingBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = CinemaColors.GoldInk,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Text(
                        text = if (uiState.pairingBusy) "  Pairing…" else "  Scan QR Code",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                    )
                }

                if (!uiState.pairingError.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(CinemaColors.RoseBg)
                            .border(1.dp, CinemaColors.Rose.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                            .padding(10.dp),
                    ) {
                        Text(
                            text = uiState.pairingError,
                            color = Color(0xFFFDA4AF),
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }

        // Discovered LAN PCs
        item(key = "discovered_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "DISCOVERED ON LAN (${uiState.discoveredHosts.size})",
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.7.sp,
                )
                OutlinedButton(
                    onClick = actions::startDiscovery,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, CinemaColors.Border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = CinemaColors.Card,
                        contentColor = CinemaColors.Gold,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(text = "Scan LAN", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        if (uiState.discoveredHosts.isEmpty()) {
            item(key = "discovered_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                ) {
                    Text(
                        text = "No PCs discovered yet. Make sure spoold is running on the same Wi-Fi and tap Scan LAN.",
                        color = CinemaColors.Muted,
                        fontSize = 11.sp,
                    )
                }
            }
        } else {
            items(
                items = uiState.discoveredHosts,
                key = { "${it.host}:${it.port}" },
            ) { host ->
                val matchedHost = findMatchingPairedHost(host, uiState.hosts)
                DiscoveredHostRow(
                    host = host,
                    isPaired = matchedHost != null,
                    onClick = {
                        if (matchedHost != null) {
                            actions.updateHostEndpointAndSwitch(
                                hostId = matchedHost.hostId,
                                address = host.host,
                                port = host.port,
                            )
                        } else {
                            pairLinkInput = ""
                            selectedUnpairedHost = host
                        }
                    },
                )
            }
        }

        // Direct Wi-Fi Quick Connect
        item(key = "direct_wifi_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = null,
                        tint = CinemaColors.Sky,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Direct Wi-Fi (No Router)",
                        color = CinemaColors.Text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "Connect directly to your PC's local Spool-Direct hotspot when away from Home Wi-Fi.",
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                )
                CinemaTextField(
                    value = directSsid,
                    onValueChange = { directSsid = it },
                    label = "Hotspot SSID (e.g. Spool-Direct-XXXX)",
                )
                CinemaTextField(
                    value = directPassphrase,
                    onValueChange = { directPassphrase = it },
                    label = "Passphrase",
                    isPassword = true,
                )
                OutlinedButton(
                    onClick = { actions.connectDirectWifi(directSsid.trim(), directPassphrase) },
                    enabled = directSsid.isNotBlank() && directPassphrase.length >= 8,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, CinemaColors.Border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = CinemaColors.Inset,
                        contentColor = CinemaColors.Sky,
                        disabledContentColor = CinemaColors.Muted,
                    ),
                ) {
                    Text(
                        text = "Connect Direct Wi-Fi",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // Manual Pairing Form
        item(key = "manual_pair_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Manual Pairing",
                    color = CinemaColors.Text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CinemaTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it },
                        label = "LAN IP / .local",
                        modifier = Modifier.weight(2f),
                    )
                    CinemaTextField(
                        value = manualPort,
                        onValueChange = { manualPort = it },
                        label = "Port",
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
                }
                CinemaTextField(
                    value = manualToken,
                    onValueChange = { manualToken = it },
                    label = "One-Time Token",
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CinemaTextField(
                        value = manualSas,
                        onValueChange = { manualSas = it },
                        label = "6-Digit SAS",
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
                    CinemaTextField(
                        value = manualDeviceName,
                        onValueChange = { manualDeviceName = it },
                        label = "Phone Name",
                        modifier = Modifier.weight(1f),
                    )
                }
                CinemaTextField(
                    value = manualFingerprint,
                    onValueChange = { manualFingerprint = it },
                    label = "TLS SHA-256 Fingerprint (64 hex)",
                )
                OutlinedButton(
                    onClick = {
                        actions.pairManually(
                            host = manualHost.trim(),
                            port = manualPort.trim().toIntOrNull() ?: DEFAULT_HTTPS_PORT,
                            token = manualToken.trim(),
                            sasCode = manualSas.trim(),
                            fingerprintSha256 = manualFingerprint.trim(),
                            deviceName = manualDeviceName.trim().ifBlank { "Android Phone" },
                        )
                    },
                    enabled = !uiState.pairingBusy &&
                        manualHost.isNotBlank() &&
                        manualToken.isNotBlank() &&
                        manualSas.length == 6 &&
                        manualFingerprint.isNotBlank(),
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
                        text = "Pair Manually",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // Paired PCs List
        item(key = "paired_header") {
            Text(
                text = "PAIRED PCs (${uiState.hosts.size})",
                color = CinemaColors.Muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.7.sp,
            )
        }

        if (uiState.hosts.isEmpty()) {
            item(key = "paired_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                ) {
                    Text(
                        text = "No paired PCs yet.",
                        color = CinemaColors.Muted,
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            items(
                items = uiState.hosts,
                key = { it.hostId },
            ) { host ->
                PairedHostRow(
                    host = host,
                    isActive = host.hostId == uiState.activeHost?.hostId,
                    onSwitch = { actions.switchHost(host.hostId) },
                    onRemove = { actions.removeHost(host.hostId) },
                )
            }
        }

        // Remote Access & Mobile Data Card
        item(key = "remote_data_card") {
            val relay = uiState.activeHost?.relay
            var warnEnabled by rememberSaveable(uiState.warnOnCellular) {
                mutableStateOf(uiState.warnOnCellular)
            }
            var warnMbText by rememberSaveable(uiState.largeVideoWarnMb) {
                mutableStateOf(uiState.largeVideoWarnMb.toString())
            }
            var dailyCapText by rememberSaveable(uiState.dailyCapMb) {
                mutableStateOf(uiState.dailyCapMb.toString())
            }
            var monthlyCapText by rememberSaveable(uiState.monthlyCapMb) {
                mutableStateOf(uiState.monthlyCapMb.toString())
            }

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
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Public,
                        contentDescription = null,
                        tint = CinemaColors.Gold,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Remote Access & Mobile Data",
                        color = CinemaColors.Text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(CinemaColors.Inset)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                        .padding(10.dp),
                ) {
                    Text(
                        text = if (relay != null) {
                            "Configured: ${relay.host}:${relay.port} (blind encrypted relay)"
                        } else {
                            "Not configured on PC"
                        },
                        color = if (relay != null) CinemaColors.Emerald else CinemaColors.Muted,
                        fontSize = 11.sp,
                        style = TabularMono,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(CinemaColors.Inset)
                            .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Remote Today",
                            color = CinemaColors.Muted,
                            fontSize = 10.sp,
                        )
                        Text(
                            text = formatBytes(uiState.remoteTodayBytes),
                            color = CinemaColors.Text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TabularMono,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(CinemaColors.Inset)
                            .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "This Month",
                            color = CinemaColors.Muted,
                            fontSize = 10.sp,
                        )
                        Text(
                            text = formatBytes(uiState.remoteMonthBytes),
                            color = CinemaColors.Text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TabularMono,
                        )
                    }
                }

                Text(
                    text = "Optional mobile-data safeguards (disabled by default). Never restricts local Wi-Fi.",
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Warn on large cellular videos",
                        color = CinemaColors.Text,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = warnEnabled,
                        onCheckedChange = { warnEnabled = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = CinemaColors.GoldInk,
                            checkedTrackColor = CinemaColors.Gold,
                            uncheckedThumbColor = CinemaColors.Muted,
                            uncheckedTrackColor = CinemaColors.Inset,
                        ),
                    )
                }

                CinemaTextField(
                    value = warnMbText,
                    onValueChange = { warnMbText = it },
                    label = "Warn threshold (MB, default 100)",
                    keyboardType = KeyboardType.Number,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CinemaTextField(
                        value = dailyCapText,
                        onValueChange = { dailyCapText = it },
                        label = "Daily cap MB (0 = off)",
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
                    CinemaTextField(
                        value = monthlyCapText,
                        onValueChange = { monthlyCapText = it },
                        label = "Monthly cap MB (0 = off)",
                        keyboardType = KeyboardType.Number,
                        modifier = Modifier.weight(1f),
                    )
                }

                OutlinedButton(
                    onClick = {
                        actions.updateCellularSafeguards(
                            warnOnCellular = warnEnabled,
                            largeVideoWarnMb = warnMbText.trim().toIntOrNull() ?: 100,
                            dailyCapMb = dailyCapText.trim().toIntOrNull() ?: 0,
                            monthlyCapMb = monthlyCapText.trim().toIntOrNull() ?: 0,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, CinemaColors.Border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = CinemaColors.Inset,
                        contentColor = CinemaColors.Gold,
                    ),
                ) {
                    Text(
                        text = "Save",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // Active Host Outside Home / Away Address Card
        uiState.activeHost?.let { activeHost ->
            item(key = "away_endpoint_card") {
                var awayAddress by rememberSaveable(activeHost.hostId, activeHost.awayAddress) {
                    mutableStateOf(activeHost.awayAddress.orEmpty())
                }
                var awayPort by rememberSaveable(activeHost.hostId, activeHost.awayPort) {
                    mutableStateOf(activeHost.awayPort.toString())
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CinemaColors.Card)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Public,
                            contentDescription = null,
                            tint = CinemaColors.Gold,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Outside Home / Away Address",
                            color = CinemaColors.Text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = "Used when Outside Home mode is enabled (e.g. Tailscale/WireGuard IP like 100.119.5.27 or hostname).",
                        color = CinemaColors.Muted,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CinemaTextField(
                            value = awayAddress,
                            onValueChange = { awayAddress = it },
                            label = "Away IP / Hostname",
                            modifier = Modifier.weight(2f),
                        )
                        CinemaTextField(
                            value = awayPort,
                            onValueChange = { awayPort = it },
                            label = "Port",
                            keyboardType = KeyboardType.Number,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            actions.updateHostAwayEndpoint(
                                hostId = activeHost.hostId,
                                awayAddress = awayAddress.trim().ifBlank { null },
                                awayPort = awayPort.trim().toIntOrNull() ?: DEFAULT_HTTPS_PORT,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, CinemaColors.Border),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = CinemaColors.Inset,
                            contentColor = CinemaColors.Gold,
                        ),
                    ) {
                        Text(
                            text = "Save Away Address",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        // App Lock Card (never shown inside the decoy app)
        if (uiState.appLockState != AppLockState.UNLOCKED_DECOY) item(key = "app_lock_card") {
            var mainPassword by rememberSaveable { mutableStateOf("") }
            var decoyPassword by rememberSaveable { mutableStateOf("") }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = CinemaColors.Gold,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "App Lock",
                            color = CinemaColors.Text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (uiState.appLockEnabled) {
                        Text(
                            text = if (uiState.appLockHasDecoy) "Enabled · Decoy set" else "Enabled",
                            color = CinemaColors.Emerald,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(CinemaColors.EmeraldBg)
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }
                Text(
                    text = "Require a password to open Spool. Any other wrong password stays on the lock screen and shows Incorrect password.",
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
                CinemaTextField(
                    value = mainPassword,
                    onValueChange = { mainPassword = it },
                    label = if (uiState.appLockEnabled) "New Main Password" else "Main Password (min 4 chars)",
                    isPassword = true,
                    keyboardType = KeyboardType.Password,
                )
                CinemaTextField(
                    value = decoyPassword,
                    onValueChange = { decoyPassword = it },
                    label = "Decoy Password (opens empty app, optional)",
                    isPassword = true,
                    keyboardType = KeyboardType.Password,
                )
                if (!uiState.appLockError.isNullOrBlank()) {
                    Text(
                        text = uiState.appLockError,
                        color = Color(0xFFFDA4AF),
                        fontSize = 11.sp,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            actions.configureAppLock(
                                mainPassword = mainPassword,
                                decoyPassword = decoyPassword.ifBlank { null },
                            )
                            mainPassword = ""
                            decoyPassword = ""
                        },
                        enabled = mainPassword.length >= 4,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CinemaColors.Gold,
                            contentColor = CinemaColors.GoldInk,
                            disabledContainerColor = CinemaColors.Inset,
                            disabledContentColor = CinemaColors.Muted,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (uiState.appLockEnabled) "Update Lock" else "Enable Lock",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (uiState.appLockEnabled) {
                        OutlinedButton(
                            onClick = {
                                actions.disableAppLock()
                                mainPassword = ""
                                decoyPassword = ""
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, CinemaColors.Border),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = CinemaColors.Inset,
                                contentColor = CinemaColors.Rose,
                            ),
                        ) {
                            Text(
                                text = "Disable Lock",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }

        // App Updates Card (user-initiated, SHA-256 verified)
        item(key = "app_updates_card") {
            val update = uiState.appUpdate
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(CinemaColors.Card)
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SystemUpdate,
                            contentDescription = null,
                            tint = CinemaColors.Gold,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "App Updates",
                            color = CinemaColors.Text,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = "v${update.currentVersion}",
                        color = CinemaColors.Muted,
                        fontSize = 11.sp,
                        style = TabularMono,
                    )
                }

                Text(
                    text = "Updates are only checked when you tap below and verified against SHA-256 before installing.",
                    color = CinemaColors.Muted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )

                OutlinedButton(
                    onClick = actions::checkForAppUpdates,
                    enabled = !update.checking && !update.downloading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, CinemaColors.Border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = CinemaColors.Inset,
                        contentColor = CinemaColors.Text,
                        disabledContentColor = CinemaColors.Muted,
                    ),
                ) {
                    if (update.checking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            color = CinemaColors.Gold,
                            strokeWidth = 2.dp,
                        )
                    }
                    Text(
                        text = if (update.checking) "  Checking…" else "Check for Updates",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                if (!update.statusText.isNullOrBlank()) {
                    Text(
                        text = update.statusText,
                        color = if (update.availableVersion != null) CinemaColors.Gold else CinemaColors.Emerald,
                        fontSize = 11.sp,
                    )
                }

                if (!update.error.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(CinemaColors.RoseBg)
                            .border(1.dp, CinemaColors.Rose.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                            .padding(10.dp),
                    ) {
                        Text(
                            text = update.error,
                            color = Color(0xFFFDA4AF),
                            fontSize = 11.sp,
                        )
                    }
                }

                if (update.availableVersion != null) {
                    if (!update.notes.isNullOrBlank()) {
                        Text(
                            text = update.notes,
                            color = CinemaColors.Muted,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(CinemaColors.Inset)
                                .border(1.dp, CinemaColors.Border, RoundedCornerShape(8.dp))
                                .padding(10.dp),
                        )
                    }
                    Button(
                        onClick = actions::downloadAndInstallAppUpdate,
                        enabled = !update.downloading && !update.checking,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CinemaColors.Gold,
                            contentColor = CinemaColors.GoldInk,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (update.downloading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = CinemaColors.GoldInk,
                                strokeWidth = 2.dp,
                            )
                        }
                        Text(
                            text = if (update.downloading) {
                                "  Downloading & Verifying…"
                            } else {
                                "Download & Install v${update.availableVersion}"
                            },
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
        }
    }

    selectedUnpairedHost?.let { target ->
        AlertDialog(
            onDismissRequest = { selectedUnpairedHost = null },
            containerColor = CinemaColors.Card,
            titleContentColor = CinemaColors.Text,
            textContentColor = CinemaColors.Muted,
            shape = RoundedCornerShape(14.dp),
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Pair with ${target.name}",
                        color = CinemaColors.Text,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${target.host}:${target.port}",
                        color = CinemaColors.Muted,
                        fontSize = 11.sp,
                        style = TabularMono,
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Choose how to pair with this PC on your local network.",
                        color = CinemaColors.Muted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                    Button(
                        onClick = {
                            selectedUnpairedHost = null
                            launchQrScanner()
                        },
                        enabled = !uiState.pairingBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CinemaColors.Gold,
                            contentColor = CinemaColors.GoldInk,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "  Scan QR Code",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CinemaTextField(
                            value = pairLinkInput,
                            onValueChange = { pairLinkInput = it },
                            label = "Paste Pairing Link",
                        )
                        OutlinedButton(
                            onClick = {
                                val link = pairLinkInput.trim()
                                selectedUnpairedHost = null
                                pairLinkInput = ""
                                actions.pairWithQr(link)
                            },
                            enabled = !uiState.pairingBusy && pairLinkInput.isNotBlank(),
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
                                text = "Pair from Link",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            manualHost = target.host
                            manualPort = target.port.toString()
                            selectedUnpairedHost = null
                            coroutineScope.launch {
                                listState.animateScrollToItem(manualPairCardIndex)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, CinemaColors.Border),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = CinemaColors.Inset,
                            contentColor = CinemaColors.Gold,
                        ),
                    ) {
                        Text(
                            text = "Fill Manual Form",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { selectedUnpairedHost = null }) {
                    Text(
                        text = "Cancel",
                        color = CinemaColors.Muted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            },
        )
    }
}

private fun findMatchingPairedHost(
    discovered: DiscoveredHost,
    pairedHosts: List<PairedHost>,
): PairedHost? = pairedHosts.firstOrNull { paired ->
    (discovered.fingerprintShort.length >= 8 &&
        paired.certFingerprintSha256.startsWith(discovered.fingerprintShort, ignoreCase = true)) ||
        (paired.address.equals(discovered.host, ignoreCase = true) && paired.port == discovered.port)
}

@Composable
private fun DiscoveredHostRow(
    host: DiscoveredHost,
    isPaired: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Card)
            .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = host.name,
                color = CinemaColors.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "${host.host}:${host.port} · fp ${host.fingerprintShort}",
                color = CinemaColors.Muted,
                fontSize = 10.sp,
                style = TabularMono,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = if (isPaired) "Reconnect" else "Pair",
            color = if (isPaired) CinemaColors.Emerald else CinemaColors.Gold,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(5.dp))
                .background(if (isPaired) CinemaColors.EmeraldBg else CinemaColors.Gold.copy(alpha = 0.14f))
                .border(
                    1.dp,
                    if (isPaired) CinemaColors.EmeraldBorder else CinemaColors.Gold.copy(alpha = 0.35f),
                    RoundedCornerShape(5.dp),
                )
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun PairedHostRow(
    host: PairedHost,
    isActive: Boolean,
    onSwitch: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Card)
            .border(
                1.dp,
                if (isActive) CinemaColors.EmeraldBorder else CinemaColors.Border,
                RoundedCornerShape(10.dp),
            )
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = host.hostName,
                    color = CinemaColors.Text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${host.address}:${host.port} · ${host.certFingerprintSha256.take(12)}…",
                    color = CinemaColors.Muted,
                    fontSize = 10.sp,
                    style = TabularMono,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isActive) {
                Text(
                    text = "Active",
                    color = CinemaColors.Emerald,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(CinemaColors.EmeraldBg)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!isActive) {
                Text(
                    text = "Switch",
                    color = CinemaColors.Gold,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(7.dp))
                        .clickable(onClick = onSwitch)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
            Text(
                text = "Remove",
                color = CinemaColors.Rose,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(7.dp))
                    .clickable(onClick = onRemove)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
private fun CinemaTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    isPassword: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        label = {
            Text(
                text = label,
                color = CinemaColors.Muted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        visualTransformation = if (isPassword) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        shape = RoundedCornerShape(9.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = CinemaColors.Inset,
            unfocusedContainerColor = CinemaColors.Inset,
            focusedBorderColor = CinemaColors.Gold,
            unfocusedBorderColor = CinemaColors.Border,
            focusedTextColor = CinemaColors.Text,
            unfocusedTextColor = CinemaColors.Text,
            cursorColor = CinemaColors.Gold,
        ),
    )
}
