package com.synkro.server.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synkro.server.core.privileges.CapabilityRegistry
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.privileges.ShizukuState
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.auth.PairedClientRecord
import com.synkro.server.core.server.auth.PairedClientRepository
import com.synkro.server.core.server.auth.PairingApprovalDecision
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.PairingWindowState
import com.synkro.server.core.server.auth.PendingPairingApproval
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.FeatureStatus
import com.synkro.server.core.server.http.SynkroHttpServer
import com.synkro.server.core.server.http.SynkroServerConfig
import com.synkro.server.core.server.tls.TlsCertificateProvider
import com.synkro.server.core.server.ws.WsSessionRegistry
import com.synkro.server.data.prefs.PairingApprovalCoordinator
import com.synkro.server.data.prefs.SynkroPreferences
import com.synkro.server.ui.pairing.QrPairingPayload
import com.synkro.server.ui.pairing.QrPairingUri
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject

data class CompanionUiState(
    val deviceName: String = "",
    val hostAddress: String = "127.0.0.1",
    val serverPort: Int = 8443,
    val serverRunning: Boolean = false,
    val connectedClientsCount: Int = 0,
    val autoStartOnBoot: Boolean = false,
    val spkiSha256: String = "",
    val shizukuState: ShizukuState = ShizukuState(),
    val capabilities: CapabilitiesSnapshot? = null,
    val ownerSwitches: OwnerSwitchesSnapshot = OwnerSwitchesSnapshot(),
    val activePairingWindow: PairingWindowState? = null,
    val pairingRemainingSeconds: Long = 0L,
    val pairingQrUri: String? = null,
    val pendingApproval: PendingPairingApproval? = null,
    val pairedClients: List<PairedClientRecord> = emptyList(),
    val auditLogs: List<AuditLogEntry> = emptyList(),
    val statusBanner: String? = null,
)

/**
 * ViewModel backing the Synkro Android Companion Setup UI (Task S-06):
 * - Server status & one-tap Kill Switch
 * - Shizuku binder state & permission prompt trigger
 * - Live Capabilities & Owner Master Switches
 * - Opt-in 5m QR Pairing window & incoming approval dialog
 * - Paired client revocation & redacted audit log viewer
 */
@HiltViewModel
class CompanionViewModel @Inject constructor(
    private val serverConfig: SynkroServerConfig,
    private val tlsProvider: TlsCertificateProvider,
    private val pairingService: PairingService,
    private val pairingApprovalCoordinator: PairingApprovalCoordinator,
    private val tokenService: TokenService,
    private val pairedClientRepository: PairedClientRepository,
    private val auditLogRepository: AuditLogRepository,
    private val wsSessionRegistry: WsSessionRegistry,
    private val httpServer: SynkroHttpServer,
    private val shizukuStateManager: ShizukuStateManager,
    private val capabilityRegistry: CapabilityRegistry,
    private val ownerSwitchesStore: OwnerMasterSwitchesStore,
    private val preferences: SynkroPreferences,
    private val hostAddressProvider: HostAddressProvider,
    private val serverControlActions: ServerControlActions,
    private val clock: Clock,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        CompanionUiState(
            deviceName = serverConfig.deviceName,
            hostAddress = hostAddressProvider.resolvePreferredHost(),
            serverPort = serverConfig.port,
            serverRunning = httpServer.isRunning,
            connectedClientsCount = wsSessionRegistry.activeSessionCount.value,
            autoStartOnBoot = preferences.autoStartOnBoot,
            spkiSha256 = runCatching { tlsProvider.spkiSha256 }.getOrDefault(""),
            shizukuState = shizukuStateManager.state.value,
            capabilities = capabilityRegistry.capabilities.value,
            ownerSwitches = ownerSwitchesStore.current(),
            pendingApproval = pairingApprovalCoordinator.pendingApproval.value,
        ),
    )
    val uiState: StateFlow<CompanionUiState> = _uiState.asStateFlow()

    private var countdownJob: Job? = null

    init {
        shizukuStateManager.startMonitoring()
        capabilityRegistry.startObserving(viewModelScope)
        observeFlows()
        refreshAll()
    }

    private fun observeFlows() {
        viewModelScope.launch {
            wsSessionRegistry.activeSessionCount.collect { count ->
                _uiState.update { it.copy(connectedClientsCount = count, serverRunning = httpServer.isRunning) }
            }
        }
        viewModelScope.launch {
            shizukuStateManager.state.collect { shizuku ->
                _uiState.update { it.copy(shizukuState = shizuku) }
            }
        }
        viewModelScope.launch {
            capabilityRegistry.capabilities.collect { snapshot ->
                _uiState.update { it.copy(capabilities = snapshot) }
            }
        }
        viewModelScope.launch {
            ownerSwitchesStore.switches.collect { switches ->
                _uiState.update { it.copy(ownerSwitches = switches) }
            }
        }
        viewModelScope.launch {
            pairingApprovalCoordinator.pendingApproval.collect { pending ->
                _uiState.update { it.copy(pendingApproval = pending) }
            }
        }
    }

    fun startServer() {
        serverControlActions.startServer()
        _uiState.update {
            it.copy(
                serverRunning = true,
                hostAddress = hostAddressProvider.resolvePreferredHost(),
                statusBanner = "Synkro TLS 1.3 server starting on :${serverConfig.port}",
            )
        }
    }

    fun stopServerKillSwitch() {
        serverControlActions.stopServerKillSwitch()
        closePairingWindow()
        _uiState.update {
            it.copy(
                serverRunning = false,
                statusBanner = "Kill Switch activated: server stopped and all sessions closed.",
            )
        }
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        preferences.autoStartOnBoot = enabled
        _uiState.update { it.copy(autoStartOnBoot = enabled) }
    }

    fun openPairingWindow() {
        val window = pairingService.openPairingWindow()
        val host = hostAddressProvider.resolvePreferredHost()
        val port = if (httpServer.boundPort > 0) httpServer.boundPort else serverConfig.port
        val spki = runCatching { tlsProvider.spkiSha256 }.getOrDefault(_uiState.value.spkiSha256)
        val qrUri = if (spki.isNotBlank()) {
            QrPairingUri.build(
                QrPairingPayload(
                    host = host,
                    port = port,
                    code = window.pairingCode,
                    spki = spki,
                    name = serverConfig.deviceName,
                ),
            )
        } else {
            null
        }

        _uiState.update {
            it.copy(
                hostAddress = host,
                serverPort = port,
                spkiSha256 = spki,
                activePairingWindow = window,
                pairingRemainingSeconds = ((window.expiresAtEpochMs - clock.millis()) / 1000L).coerceAtLeast(0L),
                pairingQrUri = qrUri,
                statusBanner = "Pairing window opened for 5 minutes.",
            )
        }
        startPairingCountdown(window)
    }

    fun closePairingWindow() {
        countdownJob?.cancel()
        countdownJob = null
        pairingService.closePairingWindow()
        _uiState.update {
            it.copy(
                activePairingWindow = null,
                pairingRemainingSeconds = 0L,
                pairingQrUri = null,
            )
        }
    }

    fun approvePendingPairing() {
        pairingApprovalCoordinator.submitDecision(PairingApprovalDecision.APPROVED)
        _uiState.update { it.copy(statusBanner = "Pairing approved.") }
        viewModelScope.launch {
            delay(150)
            refreshClientsAndAudit()
            if (pairingService.currentWindow() == null) {
                closePairingWindow()
            }
        }
    }

    fun denyPendingPairing() {
        pairingApprovalCoordinator.submitDecision(PairingApprovalDecision.DENIED)
        _uiState.update { it.copy(statusBanner = "Pairing denied.") }
        viewModelScope.launch {
            delay(150)
            refreshClientsAndAudit()
        }
    }

    fun revokeClient(clientId: String) {
        viewModelScope.launch {
            tokenService.revokeClient(clientId = clientId, reason = "owner_revoked_on_device")
            refreshClientsAndAudit()
            _uiState.update { it.copy(statusBanner = "Client $clientId revoked and disconnected.") }
        }
    }

    fun requestShizukuPermission() {
        val requested = shizukuStateManager.requestPermission()
        _uiState.update {
            it.copy(
                statusBanner = if (requested) {
                    "Requested Shizuku authorization."
                } else {
                    "Shizuku binder is not active. Open the Shizuku app and start via Wireless Debugging."
                },
            )
        }
        refreshCapabilities()
    }

    fun updateOwnerSwitches(transform: (OwnerSwitchesSnapshot) -> OwnerSwitchesSnapshot) {
        ownerSwitchesStore.update(transform)
        refreshCapabilities()
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        _uiState.update {
            it.copy(
                statusBanner = if (granted) {
                    "Notification permission granted. Persistent server status and Kill Switch are visible."
                } else {
                    "Notification permission denied. Grant it in App Info to keep the persistent server notification visible."
                },
            )
        }
        refreshCapabilities(showConfirmation = false)
    }

    fun refreshCapabilities(showConfirmation: Boolean = false) {
        viewModelScope.launch {
            shizukuStateManager.refresh()
            val updated = capabilityRegistry.refreshAndNotify()
            val confirmationBanner = if (showConfirmation) {
                buildRefreshConfirmationBanner(updated)
            } else {
                null
            }
            _uiState.update {
                it.copy(
                    capabilities = updated,
                    shizukuState = shizukuStateManager.state.value,
                    hostAddress = hostAddressProvider.resolvePreferredHost(),
                    serverRunning = httpServer.isRunning,
                    statusBanner = confirmationBanner ?: it.statusBanner,
                )
            }
        }
    }

    private fun buildRefreshConfirmationBanner(snapshot: CapabilitiesSnapshot): String {
        val entries = listOf(
            snapshot.features.screenStream,
            snapshot.features.screenInput,
            snapshot.features.notifications,
            snapshot.features.sms,
            snapshot.features.commands,
            snapshot.features.location,
            snapshot.features.files,
            snapshot.features.connectivity,
            snapshot.features.battery,
        )
        val fullAvailableCount = entries.count { it.status == FeatureStatus.AVAILABLE && !it.degraded }
        val degradedCount = entries.count { it.status == FeatureStatus.AVAILABLE && it.degraded }
        val actionNeededCount = entries.count { it.status != FeatureStatus.AVAILABLE }
        val timeUtc = UTC_TIME_FORMATTER.format(clock.instant())
        val summaryParts = buildList {
            add("$fullAvailableCount/${entries.size} available")
            if (degradedCount > 0) add("$degradedCount degraded")
            if (actionNeededCount > 0) add("$actionNeededCount need setup")
            if (degradedCount == 0 && actionNeededCount == 0) add("all ready")
        }
        return "Permissions re-checked at $timeUtc UTC · ${summaryParts.joinToString(" · ")}"
    }

    fun refreshAll() {
        refreshCapabilities(showConfirmation = false)
        viewModelScope.launch {
            refreshClientsAndAudit()
        }
    }

    private suspend fun refreshClientsAndAudit() {
        val clients = pairedClientRepository.listActive()
        val logs = auditLogRepository.recent(limit = 50)
        _uiState.update {
            it.copy(
                pairedClients = clients,
                auditLogs = logs,
                serverRunning = httpServer.isRunning,
            )
        }
    }

    private fun startPairingCountdown(window: PairingWindowState) {
        countdownJob?.cancel()
        countdownJob = viewModelScope.launch {
            while (isActive) {
                val remaining = ((window.expiresAtEpochMs - clock.millis()) / 1000L).coerceAtLeast(0L)
                val stillActive = pairingService.currentWindow() != null && remaining > 0L
                if (!stillActive) {
                    _uiState.update {
                        it.copy(
                            activePairingWindow = null,
                            pairingRemainingSeconds = 0L,
                            pairingQrUri = null,
                        )
                    }
                    break
                }
                _uiState.update { it.copy(pairingRemainingSeconds = remaining) }
                delay(1_000L)
            }
        }
    }

    override fun onCleared() {
        countdownJob?.cancel()
        super.onCleared()
    }

    companion object {
        private val UTC_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC)
    }
}
