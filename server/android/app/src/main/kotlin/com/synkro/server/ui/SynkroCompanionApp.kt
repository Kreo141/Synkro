package com.synkro.server.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.server.auth.PendingPairingApproval
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.CapabilityEntry
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.ui.pairing.QrCodeBitmapGenerator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SynkroCompanionApp(
    viewModel: CompanionViewModel,
    onRequestPostNotifications: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("Dashboard", "Pairing", "Clients", "Setup")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Synkro Server", style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = "Contract v${ContractConstants.CONTRACT_VERSION} · TLS 1.3",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = {
                            selectedTab = index
                            viewModel.refreshAll()
                        },
                        text = {
                            Text(
                                text = title,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }

            state.statusBanner?.let { banner ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                ) {
                    Text(
                        text = banner,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            when (selectedTab) {
                0 -> DashboardTab(
                    state = state,
                    onStartServer = viewModel::startServer,
                    onKillSwitch = viewModel::stopServerKillSwitch,
                    onToggleAutoStart = viewModel::setAutoStartOnBoot,
                    onRequestShizuku = viewModel::requestShizukuPermission,
                    onRefreshCapabilities = { viewModel.refreshCapabilities(showConfirmation = true) },
                    onUpdateSwitches = viewModel::updateOwnerSwitches,
                )

                1 -> PairingTab(
                    state = state,
                    onOpenPairing = viewModel::openPairingWindow,
                    onClosePairing = viewModel::closePairingWindow,
                )

                2 -> ClientsAndAuditTab(
                    state = state,
                    onRevokeClient = viewModel::revokeClient,
                    onRefresh = viewModel::refreshAll,
                )

                3 -> RestrictedSettingsWizardTab(
                    onRequestPostNotifications = onRequestPostNotifications,
                    onRefreshPermissions = { viewModel.refreshCapabilities(showConfirmation = true) },
                )
            }
        }
    }

    state.pendingApproval?.let { pending ->
        IncomingPairingDialog(
            pending = pending,
            onApprove = viewModel::approvePendingPairing,
            onDeny = viewModel::denyPendingPairing,
        )
    }
}

@Composable
private fun IncomingPairingDialog(
    pending: PendingPairingApproval,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDeny,
        title = { Text("Approve Pairing Request?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Desktop client wants to pair with this Android device:")
                Text("Name: ${pending.clientName}", fontWeight = FontWeight.SemiBold)
                Text("OS: ${pending.clientOs.name.lowercase()}")
                pending.sourceIp?.let { Text("Source IP: $it") }
                Text("Key ID: ${pending.clientPublicKeyFingerprint}", fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = {
            Button(onClick = onApprove) {
                Text("Approve")
            }
        },
        dismissButton = {
            TextButton(onClick = onDeny) {
                Text("Deny")
            }
        },
    )
}

@Composable
private fun DashboardTab(
    state: CompanionUiState,
    onStartServer: () -> Unit,
    onKillSwitch: () -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
    onRequestShizuku: () -> Unit,
    onRefreshCapabilities: () -> Unit,
    onUpdateSwitches: ((OwnerSwitchesSnapshot) -> OwnerSwitchesSnapshot) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Server Status & Kill Switch", style = MaterialTheme.typography.titleMedium)
                    Text("State: ${if (state.serverRunning) "Running" else "Stopped"}")
                    Text("Address: https://${state.hostAddress}:${state.serverPort}", fontFamily = FontFamily.Monospace)
                    Text("Connected desktops: ${state.connectedClientsCount}")

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onStartServer,
                            enabled = !state.serverRunning,
                        ) {
                            Text("Start Server")
                        }
                        Button(
                            onClick = onKillSwitch,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                        ) {
                            Text("Kill Switch (Stop)")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Auto-start server on boot (opt-in)")
                        Switch(
                            checked = state.autoStartOnBoot,
                            onCheckedChange = onToggleAutoStart,
                        )
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Shizuku Privilege Status", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = when {
                            state.shizukuState.binderActive && state.shizukuState.authorized ->
                                "Active & Authorized (uid=${state.shizukuState.uid ?: 2000}, v${state.shizukuState.version ?: 13})"
                            state.shizukuState.binderActive ->
                                "Running — Permission Not Granted"
                            else ->
                                "Inactive (Fallback Mode)"
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onRequestShizuku) {
                            Text("Request Shizuku")
                        }
                        OutlinedButton(onClick = onRefreshCapabilities) {
                            Text("Refresh")
                        }
                    }
                }
            }
        }

        state.capabilities?.let { caps ->
            item {
                CapabilitiesCard(capabilities = caps)
            }
        }

        item {
            OwnerSwitchesCard(
                switches = state.ownerSwitches,
                onUpdate = onUpdateSwitches,
            )
        }
    }
}

@Composable
private fun CapabilitiesCard(capabilities: CapabilitiesSnapshot) {
    val entries = listOf(
        "Screen Stream" to capabilities.features.screenStream,
        "Screen Input" to capabilities.features.screenInput,
        "Notifications" to capabilities.features.notifications,
        "SMS" to capabilities.features.sms,
        "Commands" to capabilities.features.commands,
        "Location" to capabilities.features.location,
        "Files" to capabilities.features.files,
        "Connectivity" to capabilities.features.connectivity,
        "Battery" to capabilities.features.battery,
    )

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Runtime Capabilities", style = MaterialTheme.typography.titleMedium)
            entries.forEach { (label, entry) ->
                CapabilityRow(label = label, entry = entry)
            }
        }
    }
}

@Composable
private fun CapabilityRow(label: String, entry: CapabilityEntry) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, fontWeight = FontWeight.Medium)
            val suffix = if (entry.degraded) " (degraded)" else ""
            Text("${entry.status.name.lowercase()}$suffix", style = MaterialTheme.typography.bodySmall)
        }
        entry.remediation?.let { hint ->
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun OwnerSwitchesCard(
    switches: OwnerSwitchesSnapshot,
    onUpdate: ((OwnerSwitchesSnapshot) -> OwnerSwitchesSnapshot) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Owner Master Switches", style = MaterialTheme.typography.titleMedium)
            SwitchRow("Screen Streaming", switches.screenStream) { v -> onUpdate { it.copy(screenStream = v) } }
            SwitchRow("Remote Input (uncheck for View-Only)", switches.screenInput) { v -> onUpdate { it.copy(screenInput = v) } }
            SwitchRow("Clipboard Sync (Screen Stream)", switches.clipboardSync) { v -> onUpdate { it.copy(clipboardSync = v) } }
            SwitchRow("Notifications", switches.notifications) { v -> onUpdate { it.copy(notifications = v) } }
            SwitchRow("SMS Read", switches.smsRead) { v -> onUpdate { it.copy(smsRead = v) } }
            SwitchRow("SMS Send", switches.smsSend) { v -> onUpdate { it.copy(smsSend = v) } }
            SwitchRow("Files Read", switches.filesRead) { v -> onUpdate { it.copy(filesRead = v) } }
            SwitchRow("Files Write", switches.filesWrite) { v -> onUpdate { it.copy(filesWrite = v) } }
            SwitchRow("Location Monitoring", switches.location) { v -> onUpdate { it.copy(location = v) } }
            SwitchRow("Commands: Read-Only", switches.commandsReadonly) { v -> onUpdate { it.copy(commandsReadonly = v) } }
            SwitchRow("Commands: Mutating (High-Risk)", switches.commandsMutating) { v -> onUpdate { it.copy(commandsMutating = v) } }
            SwitchRow("Commands: Arbitrary Shell (High-Risk)", switches.commandsArbitraryShell) { v -> onUpdate { it.copy(commandsArbitraryShell = v) } }
            SwitchRow("Radio Toggle via Shizuku (High-Risk)", switches.connectivityRadioToggle) { v -> onUpdate { it.copy(connectivityRadioToggle = v) } }
        }
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PairingTab(
    state: CompanionUiState,
    onOpenPairing: () -> Unit,
    onClosePairing: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Pair New Desktop Client", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Pairing is opt-in, expires in 5 minutes, locks after 5 wrong attempts, and requires on-device approval.",
                        style = MaterialTheme.typography.bodySmall,
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onOpenPairing) {
                            Text("Open Pairing Window (5m)")
                        }
                        if (state.activePairingWindow != null) {
                            OutlinedButton(onClick = onClosePairing) {
                                Text("Close")
                            }
                        }
                    }

                    state.activePairingWindow?.let { window ->
                        val minutes = state.pairingRemainingSeconds / 60L
                        val seconds = state.pairingRemainingSeconds % 60L
                        Text(
                            text = "Expires in %02d:%02d".format(minutes, seconds),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )

                        state.pairingQrUri?.let { uri ->
                            val bitmap = remember(uri) { QrCodeBitmapGenerator.generate(uri, sizePx = 512) }
                            if (bitmap != null) {
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "Synkro Pairing QR Code",
                                    modifier = Modifier.size(220.dp),
                                )
                            }
                        }

                        Text("8-Character Pairing Code:", style = MaterialTheme.typography.labelMedium)
                        SelectionContainer {
                            Text(
                                text = window.pairingCode,
                                style = MaterialTheme.typography.headlineMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }

                    HorizontalDivider()
                    Text("TLS 1.3 SPKI Pin Fingerprint:", style = MaterialTheme.typography.labelMedium)
                    SelectionContainer {
                        Text(
                            text = state.spkiSha256.ifBlank { "(Unavailable)" },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(
                        text = "Target: ${state.hostAddress}:${state.serverPort}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@Composable
private fun ClientsAndAuditTab(
    state: CompanionUiState,
    onRevokeClient: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Paired Clients (${state.pairedClients.size})", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = onRefresh) {
                    Text("Refresh")
                }
            }
        }

        if (state.pairedClients.isEmpty()) {
            item {
                Text("No active paired desktop clients.", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            items(state.pairedClients, key = { it.clientId }) { client ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(client.clientName, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${client.clientOs.name.lowercase()} · ${client.clientId}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { onRevokeClient(client.clientId) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                        ) {
                            Text("Revoke")
                        }
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(8.dp))
            Text("Recent Audit Log (Redacted)", style = MaterialTheme.typography.titleMedium)
        }

        if (state.auditLogs.isEmpty()) {
            item {
                Text("No audit entries recorded yet.", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            items(state.auditLogs, key = { it.id }) { entry ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "${entry.action} [${entry.outcome.wireValue}]",
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "${entry.timestampUtc} · ${entry.clientName ?: entry.clientId ?: "unauthenticated"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = entry.targetSummary,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RestrictedSettingsWizardTab(
    onRequestPostNotifications: () -> Unit,
    onRefreshPermissions: () -> Unit,
) {
    val context = LocalContext.current

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Android 13+ Restricted Settings Guide",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Because Synkro is distributed as a sideloaded FOSS APK, Android 13+ blocks Notification Access, Accessibility, and SMS permissions until you unlock Restricted Settings:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text("1. Tap 'Open App Info' below.", style = MaterialTheme.typography.bodyMedium)
                    Text("2. Tap the top-right overflow menu (⋮) -> 'Allow restricted settings'.", style = MaterialTheme.typography.bodyMedium)
                    Text("3. Return here and enable Notification Access, Accessibility, or SMS permissions.", style = MaterialTheme.typography.bodyMedium)

                    Button(
                        onClick = { openAppInfoSettings(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("1. Open App Info (Unlock Restricted Settings)")
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Permission Deep-Links", style = MaterialTheme.typography.titleMedium)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        OutlinedButton(
                            onClick = onRequestPostNotifications,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Grant Notification Permission (Android 13+)")
                        }
                    }

                    OutlinedButton(
                        onClick = { launchSetting(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open Notification Access Settings")
                    }

                    Text(
                        text = "For screen sharing without Shizuku, allow Synkro notifications and tap the " +
                            "request on this phone each session. To let your paired desktop control the " +
                            "screen, also enable Synkro Remote Input in Accessibility. This allows gestures, " +
                            "navigation, volume changes and access to focused fields for text insertion. " +
                            "Leave it off to share video only.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = { launchSetting(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open Accessibility Settings")
                    }

                    OutlinedButton(
                        onClick = { openAllFilesAccessSettings(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open All Files Access Settings")
                    }

                    OutlinedButton(
                        onClick = { openBatteryOptimizationSettings(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Exempt from Battery Optimization (Unrestricted)")
                    }

                    Button(
                        onClick = onRefreshPermissions,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Re-Check Permissions & Broadcast Capabilities")
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "OEM Background Freezer Guidance",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Aggressive OEM task killers can freeze background servers even with battery optimization disabled. To keep Synkro reachable reliably:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "• Lock Synkro in Recent Apps (Recents -> App menu -> Lock).",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "• Enable Auto-start Management / Allow background running in your OEM manager:",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "  - Infinix / Transsion (XOS/HiOS): Phone Master -> App Management -> Auto-start Management & Battery Lab -> Unrestricted.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "  - Xiaomi / Redmi / POCO (HyperOS/MIUI): App Info -> Autostart -> Enable, Battery saver -> No restrictions.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "  - Samsung (One UI): Battery -> Background usage limits -> Never sleeping apps -> Add Synkro.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "  - OPPO / Vivo / OnePlus / Realme: App Info -> Battery usage -> Allow background activity & auto-launch.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

private fun openAppInfoSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    launchSetting(context, intent)
}

private fun openAllFilesAccessSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        )
    } else {
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
    }
    launchSetting(context, intent) { openAppInfoSettings(context) }
}

private fun openBatteryOptimizationSettings(context: Context) {
    val requestIntent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    )
    launchSetting(context, requestIntent) {
        launchSetting(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

private fun launchSetting(
    context: Context,
    intent: Intent,
    fallback: (() -> Unit)? = null,
) {
    val launched = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
    if (!launched) {
        fallback?.invoke()
    }
}
