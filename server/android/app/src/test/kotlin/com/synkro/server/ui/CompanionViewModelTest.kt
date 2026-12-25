package com.synkro.server.ui

import androidx.lifecycle.viewModelScope
import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.PublishedEvent
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.privileges.DefaultCapabilityRegistry
import com.synkro.server.core.privileges.InMemoryOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.privileges.PermissionSnapshot
import com.synkro.server.core.privileges.ShizukuState
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.auth.JvmEphemeralJwtKeyProvider
import com.synkro.server.core.server.auth.PairedClientRecord
import com.synkro.server.core.server.auth.PairedClientRepository
import com.synkro.server.core.server.auth.PairingApprovalDecision
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.PendingPairingApproval
import com.synkro.server.core.server.auth.RefreshTokenFamilyRecord
import com.synkro.server.core.server.auth.RefreshTokenRepository
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.FeatureStatus
import com.synkro.server.core.server.http.SynkroHttpServer
import com.synkro.server.core.server.http.SynkroServerConfig
import com.synkro.server.core.server.tls.TlsCertificateProvider
import com.synkro.server.core.server.ws.WsSessionRegistry
import com.synkro.server.data.prefs.PairingApprovalCoordinator
import com.synkro.server.data.prefs.SynkroPreferences
import com.synkro.server.ui.pairing.QrPairingUri
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Unit tests for Task S-06 CompanionViewModel actions:
 * - QR pairing window generation
 * - Incoming pairing approval / denial
 * - Paired client revocation
 * - Kill Switch server stop
 * - Owner master switch updates emitting capability.changed
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompanionViewModelTest {

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeShizukuManager : ShizukuStateManager {
        private val _state = MutableStateFlow(ShizukuState(binderActive = true, authorized = true, version = 13, uid = 2000))
        override val state: StateFlow<ShizukuState> = _state.asStateFlow()
        override fun startMonitoring() = Unit
        override fun stopMonitoring() = Unit
        override fun refresh(): ShizukuState = _state.value
        override fun requestPermission(requestCode: Int): Boolean = true
    }

    private class FakePairedClients : PairedClientRepository {
        val store = ConcurrentHashMap<String, PairedClientRecord>()
        override suspend fun findById(clientId: String): PairedClientRecord? = store[clientId]
        override suspend fun listActive(): List<PairedClientRecord> = store.values.filter { !it.isRevoked }
        override suspend fun insert(record: PairedClientRecord) {
            store[record.clientId] = record
        }
        override suspend fun markRevoked(clientId: String, revokedAtEpochMs: Long) {
            store.computeIfPresent(clientId) { _, r -> r.copy(revokedAtEpochMs = revokedAtEpochMs) }
        }
        override suspend fun updateLastSeen(clientId: String, lastSeenAtEpochMs: Long) {
            store.computeIfPresent(clientId) { _, r -> r.copy(lastSeenAtEpochMs = lastSeenAtEpochMs) }
        }
    }

    private class FakeRefreshTokens : RefreshTokenRepository {
        private val map = ConcurrentHashMap<String, RefreshTokenFamilyRecord>()
        override suspend fun findByCurrentHash(tokenHashHex: String) = map.values.firstOrNull { it.currentTokenHashHex == tokenHashHex }
        override suspend fun findByPreviousHash(tokenHashHex: String) = map.values.firstOrNull { it.previousTokenHashHex == tokenHashHex }
        override suspend fun insert(record: RefreshTokenFamilyRecord) { map[record.familyId] = record }
        override suspend fun rotate(familyId: String, newCurrentHashHex: String, previousHashHex: String, issuedAtEpochMs: Long, expiresAtEpochMs: Long): Boolean = true
        override suspend fun revokeFamily(familyId: String) { map.computeIfPresent(familyId) { _, r -> r.copy(revoked = true) } }
        override suspend fun revokeAllForClient(clientId: String) {
            map.keys.forEach { k -> map.computeIfPresent(k) { _, r -> if (r.clientId == clientId) r.copy(revoked = true) else r } }
        }
    }

    private class FakeAuditLogs : AuditLogRepository {
        val entries = CopyOnWriteArrayList<AuditLogEntry>()
        override suspend fun record(entry: AuditLogEntry) {
            entries.add(entry.copy(id = entries.size + 1L))
        }
        override suspend fun recent(limit: Int): List<AuditLogEntry> = entries.takeLast(limit).reversed()
        override suspend fun pruneOlderThan(cutoffEpochMs: Long): Int = 0
    }

    private class FakeServerControl : ServerControlActions {
        var startCalls = 0
        var killSwitchCalls = 0
        override fun startServer() { startCalls++ }
        override fun stopServerKillSwitch() { killSwitchCalls++ }
    }

    @Test
    fun companionActions_coverPairingQr_approval_revocation_killSwitch_andSwitches() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val clock = Clock.fixed(Instant.parse("2026-12-10T10:20:00Z"), ZoneOffset.UTC)
        val spki = "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU"
        val tlsProvider = mockk<TlsCertificateProvider> {
            every { spkiSha256 } returns spki
        }
        val httpServer = mockk<SynkroHttpServer>(relaxed = true) {
            every { isRunning } returns true
            every { boundPort } returns 8443
        }
        val prefs = mockk<SynkroPreferences>(relaxed = true) {
            every { autoStartOnBoot } returns false
        }
        val config = SynkroServerConfig(
            deviceId = "dev_test_01",
            deviceName = "Pixel 9 Pro",
            serverVersion = "0.1.0",
            clock = clock,
        )

        val pairedClients = FakePairedClients()
        val refreshTokens = FakeRefreshTokens()
        val auditLogs = FakeAuditLogs()
        val eventBus = InMemorySynkroEventBus(clock = clock)
        val wsRegistry = WsSessionRegistry(clock = clock)
        val coordinator = PairingApprovalCoordinator()
        val tokenService = TokenService(
            deviceId = config.deviceId,
            signingKeyProvider = JvmEphemeralJwtKeyProvider(),
            pairedClientRepository = pairedClients,
            refreshTokenRepository = refreshTokens,
            auditLogRepository = auditLogs,
            revocationListener = wsRegistry,
            clock = clock,
        )
        val pairingService = PairingService(
            deviceId = config.deviceId,
            deviceName = config.deviceName,
            spkiSha256Provider = { spki },
            pairedClientRepository = pairedClients,
            tokenService = tokenService,
            auditLogRepository = auditLogs,
            approvalHandler = coordinator,
            clock = clock,
        )
        val shizuku = FakeShizukuManager()
        val switches = InMemoryOwnerMasterSwitchesStore()
        val probe = PermissionProbe { PermissionSnapshot(apiLevel = 35, allFilesAccessGranted = true) }
        val capabilityRegistry = DefaultCapabilityRegistry(shizuku, probe, switches, eventBus, clock)
        val serverControl = FakeServerControl()

        // Seed an active paired client for revocation test
        pairedClients.insert(
            PairedClientRecord(
                clientId = "cli_existing_1",
                clientName = "ako-thinkpad",
                clientOs = ClientOs.LINUX,
                clientPublicKeyB64Url = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                scopes = listOf("device:read"),
                createdAtEpochMs = clock.millis(),
            ),
        )

        val publishedEvents = mutableListOf<PublishedEvent>()
        val collectJob = backgroundScope.launch(dispatcher) {
            eventBus.events.collect { publishedEvents.add(it) }
        }

        val viewModel = CompanionViewModel(
            serverConfig = config,
            tlsProvider = tlsProvider,
            pairingService = pairingService,
            pairingApprovalCoordinator = coordinator,
            tokenService = tokenService,
            pairedClientRepository = pairedClients,
            auditLogRepository = auditLogs,
            wsSessionRegistry = wsRegistry,
            httpServer = httpServer,
            shizukuStateManager = shizuku,
            capabilityRegistry = capabilityRegistry,
            ownerSwitchesStore = switches,
            preferences = prefs,
            hostAddressProvider = HostAddressProvider { "100.64.0.10" },
            serverControlActions = serverControl,
            clock = clock,
        )

        try {
            // 1. Open pairing window -> builds canonical synkro://pair URI
            viewModel.openPairingWindow()
            val qrUri = viewModel.uiState.value.pairingQrUri
            assertNotNull(qrUri)
            val parsed = QrPairingUri.parse(qrUri!!)
            assertNotNull(parsed)
            assertEquals("100.64.0.10", parsed!!.host)
            assertEquals(8443, parsed.port)
            assertEquals(spki, parsed.spki)
            assertEquals("Pixel 9 Pro", parsed.name)

            // 2. Incoming pairing approval -> Approve resolves coordinator
            val approvalDeferred = async(dispatcher) {
                coordinator.requestApproval(
                    PendingPairingApproval(
                        clientName = "desktop-new",
                        clientOs = ClientOs.WINDOWS,
                        sourceIp = "100.64.0.20",
                        clientPublicKeyFingerprint = "abcd1234",
                    ),
                )
            }
            assertNotNull(viewModel.uiState.value.pendingApproval)
            viewModel.approvePendingPairing()
            assertEquals(PairingApprovalDecision.APPROVED, approvalDeferred.await())
            assertNull(viewModel.uiState.value.pendingApproval)

            // 3. Revoke client -> removes from active paired clients & logs audit entry
            assertEquals(1, viewModel.uiState.value.pairedClients.size)
            viewModel.revokeClient("cli_existing_1")
            assertTrue(viewModel.uiState.value.pairedClients.isEmpty())
            assertTrue(pairedClients.findById("cli_existing_1")!!.isRevoked)

            // 4. Toggle owner switch -> emits capability.changed event
            viewModel.updateOwnerSwitches { it.copy(screenInput = false) }
            assertEquals(
                FeatureStatus.DISABLED_BY_OWNER,
                viewModel.uiState.value.capabilities!!.features.screenInput.status,
            )
            assertTrue(publishedEvents.any { it.envelope.type == WsEventTypes.CAPABILITY_CHANGED })

            // 4b. Explicit Re-Check Permissions updates statusBanner distinguishing available / degraded / need setup
            viewModel.refreshCapabilities(showConfirmation = true)
            val recheckBanner = viewModel.uiState.value.statusBanner
            assertEquals(
                "Permissions re-checked at 10:20:00 UTC · 5/9 available · 4 need setup",
                recheckBanner,
            )

            // 4c. POST_NOTIFICATIONS permission callback updates statusBanner
            viewModel.onNotificationPermissionResult(granted = true)
            assertTrue(viewModel.uiState.value.statusBanner!!.contains("Notification permission granted"))
            viewModel.onNotificationPermissionResult(granted = false)
            assertTrue(viewModel.uiState.value.statusBanner!!.contains("Notification permission denied"))

            // 5. Kill Switch -> stops server & closes pairing window
            viewModel.stopServerKillSwitch()
            assertEquals(1, serverControl.killSwitchCalls)
            assertFalse(viewModel.uiState.value.serverRunning)
            assertNull(viewModel.uiState.value.activePairingWindow)
        } finally {
            viewModel.viewModelScope.cancel()
            collectJob.cancel()
        }
    }

    @Test
    fun refreshCapabilitiesBanner_reportsDegradedCountAlongsideAvailableAndNeedSetup() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)

        val clock = Clock.fixed(Instant.parse("2026-12-10T10:20:00Z"), ZoneOffset.UTC)
        val spki = "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU"
        val tlsProvider = mockk<TlsCertificateProvider> { every { spkiSha256 } returns spki }
        val httpServer = mockk<SynkroHttpServer>(relaxed = true) {
            every { isRunning } returns true
            every { boundPort } returns 8443
        }
        val prefs = mockk<SynkroPreferences>(relaxed = true) { every { autoStartOnBoot } returns false }
        val config = SynkroServerConfig(
            deviceId = "dev_test_02",
            deviceName = "Pixel 9 Pro",
            serverVersion = "0.1.0",
            clock = clock,
        )
        val pairedClients = FakePairedClients()
        val refreshTokens = FakeRefreshTokens()
        val auditLogs = FakeAuditLogs()
        val eventBus = InMemorySynkroEventBus(clock = clock)
        val wsRegistry = WsSessionRegistry(clock = clock)
        val coordinator = PairingApprovalCoordinator()
        val tokenService = TokenService(
            deviceId = config.deviceId,
            signingKeyProvider = JvmEphemeralJwtKeyProvider(),
            pairedClientRepository = pairedClients,
            refreshTokenRepository = refreshTokens,
            auditLogRepository = auditLogs,
            revocationListener = wsRegistry,
            clock = clock,
        )
        val pairingService = PairingService(
            deviceId = config.deviceId,
            deviceName = config.deviceName,
            spkiSha256Provider = { spki },
            pairedClientRepository = pairedClients,
            tokenService = tokenService,
            auditLogRepository = auditLogs,
            approvalHandler = coordinator,
            clock = clock,
        )
        val shizuku = FakeShizukuManager()
        val switches = InMemoryOwnerMasterSwitchesStore()
        // SMS read/send granted (degraded because not default SMS app), notifications granted on API 35 (degraded OTP note)
        val probe = PermissionProbe {
            PermissionSnapshot(
                apiLevel = 35,
                notificationListenerEnabled = true,
                smsReadGranted = true,
                smsSendGranted = true,
                allFilesAccessGranted = true,
            )
        }
        val capabilityRegistry = DefaultCapabilityRegistry(shizuku, probe, switches, eventBus, clock)
        val viewModel = CompanionViewModel(
            serverConfig = config,
            tlsProvider = tlsProvider,
            pairingService = pairingService,
            pairingApprovalCoordinator = coordinator,
            tokenService = tokenService,
            pairedClientRepository = pairedClients,
            auditLogRepository = auditLogs,
            wsSessionRegistry = wsRegistry,
            httpServer = httpServer,
            shizukuStateManager = shizuku,
            capabilityRegistry = capabilityRegistry,
            ownerSwitchesStore = switches,
            preferences = prefs,
            hostAddressProvider = HostAddressProvider { "100.64.0.10" },
            serverControlActions = FakeServerControl(),
            clock = clock,
        )

        try {
            viewModel.refreshCapabilities(showConfirmation = true)
            assertEquals(
                "Permissions re-checked at 10:20:00 UTC · 6/9 available · 2 degraded · 1 need setup",
                viewModel.uiState.value.statusBanner,
            )
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
