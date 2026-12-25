package com.synkro.server.core.server

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRedactor
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.auth.AuthCrypto
import com.synkro.server.core.server.auth.ChallengeService
import com.synkro.server.core.server.auth.JvmEphemeralJwtKeyProvider
import com.synkro.server.core.server.auth.PairedClientRecord
import com.synkro.server.core.server.auth.PairedClientRepository
import com.synkro.server.core.server.auth.PairingApprovalDecision
import com.synkro.server.core.server.auth.PairingApprovalHandler
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.RefreshTokenFamilyRecord
import com.synkro.server.core.server.auth.RefreshTokenRepository
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.CapabilityEntry
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.DeviceStatus
import com.synkro.server.core.server.contract.DisplayMetrics
import com.synkro.server.core.server.contract.FeatureCapabilities
import com.synkro.server.core.server.contract.FeatureStatus
import com.synkro.server.core.server.http.CapabilitiesProvider
import com.synkro.server.core.server.http.DeviceStatusProvider
import com.synkro.server.core.server.http.SynkroServerConfig
import com.synkro.server.core.server.http.SynkroServerDependencies
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.format.DateTimeFormatter
import com.synkro.server.core.server.tls.JvmEphemeralTlsProvider
import com.synkro.server.core.server.ws.WsEndpointConfig
import com.synkro.server.core.server.ws.WsSessionRegistry
import io.ktor.server.routing.Route
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class MutableClock(
    initialInstant: Instant = Instant.parse("2026-12-10T10:20:00Z"),
) : Clock() {
    private val currentMillis = AtomicLong(initialInstant.toEpochMilli())

    fun advanceMillis(deltaMs: Long) {
        currentMillis.addAndGet(deltaMs)
    }

    fun advanceSeconds(deltaSeconds: Long) {
        advanceMillis(deltaSeconds * 1000L)
    }

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = Instant.ofEpochMilli(currentMillis.get())
}

class InMemoryPairedClientRepository : PairedClientRepository {
    private val store = ConcurrentHashMap<String, PairedClientRecord>()

    override suspend fun findById(clientId: String): PairedClientRecord? = store[clientId]

    override suspend fun listActive(): List<PairedClientRecord> = store.values.filter { !it.isRevoked }

    override suspend fun insert(record: PairedClientRecord) {
        store[record.clientId] = record
    }

    override suspend fun markRevoked(clientId: String, revokedAtEpochMs: Long) {
        store.computeIfPresent(clientId) { _, existing ->
            existing.copy(revokedAtEpochMs = revokedAtEpochMs)
        }
    }

    override suspend fun updateLastSeen(clientId: String, lastSeenAtEpochMs: Long) {
        store.computeIfPresent(clientId) { _, existing ->
            existing.copy(lastSeenAtEpochMs = lastSeenAtEpochMs)
        }
    }
}

class InMemoryRefreshTokenRepository : RefreshTokenRepository {
    private val families = ConcurrentHashMap<String, RefreshTokenFamilyRecord>()

    override suspend fun findByCurrentHash(tokenHashHex: String): RefreshTokenFamilyRecord? =
        families.values.firstOrNull { it.currentTokenHashHex == tokenHashHex }

    override suspend fun findByPreviousHash(tokenHashHex: String): RefreshTokenFamilyRecord? =
        families.values.firstOrNull { it.previousTokenHashHex == tokenHashHex }

    override suspend fun insert(record: RefreshTokenFamilyRecord) {
        families[record.familyId] = record
    }

    override suspend fun rotate(
        familyId: String,
        newCurrentHashHex: String,
        previousHashHex: String,
        issuedAtEpochMs: Long,
        expiresAtEpochMs: Long,
    ): Boolean {
        var rotated = false
        families.computeIfPresent(familyId) { _, existing ->
            if (!existing.revoked && existing.currentTokenHashHex == previousHashHex) {
                rotated = true
                existing.copy(
                    currentTokenHashHex = newCurrentHashHex,
                    previousTokenHashHex = previousHashHex,
                    issuedAtEpochMs = issuedAtEpochMs,
                    expiresAtEpochMs = expiresAtEpochMs,
                )
            } else {
                existing
            }
        }
        return rotated
    }

    override suspend fun revokeFamily(familyId: String) {
        families.computeIfPresent(familyId) { _, existing -> existing.copy(revoked = true) }
    }

    override suspend fun revokeAllForClient(clientId: String) {
        families.keys.forEach { key ->
            families.computeIfPresent(key) { _, existing ->
                if (existing.clientId == clientId) existing.copy(revoked = true) else existing
            }
        }
    }
}

class InMemoryAuditLogRepository : AuditLogRepository {
    private val idGen = AtomicLong(1L)
    val entries = CopyOnWriteArrayList<AuditLogEntry>()

    override suspend fun record(entry: AuditLogEntry) {
        entries.add(
            entry.copy(
                id = idGen.getAndIncrement(),
                targetSummary = AuditLogRedactor.sanitize(entry.targetSummary),
            ),
        )
    }

    override suspend fun recent(limit: Int): List<AuditLogEntry> =
        entries.sortedByDescending { it.timestampEpochMs }.take(limit)

    override suspend fun pruneOlderThan(cutoffEpochMs: Long): Int {
        val before = entries.size
        entries.removeIf { it.timestampEpochMs < cutoffEpochMs }
        return before - entries.size
    }
}

class TestEd25519KeyPair {
    private val privateKey: Ed25519PrivateKeyParameters
    private val publicKey: Ed25519PublicKeyParameters

    init {
        val generator = Ed25519KeyPairGenerator()
        generator.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = generator.generateKeyPair()
        privateKey = pair.private as Ed25519PrivateKeyParameters
        publicKey = pair.public as Ed25519PublicKeyParameters
    }

    val publicKeyB64Url: String = AuthCrypto.encodeBase64Url(publicKey.encoded)

    fun signB64Url(message: ByteArray): String {
        val signer = Ed25519Signer()
        signer.init(true, privateKey)
        signer.update(message, 0, message.size)
        return AuthCrypto.encodeBase64Url(signer.generateSignature())
    }
}

data class TestServerHarness(
    val clock: MutableClock,
    val tlsProvider: JvmEphemeralTlsProvider,
    val pairedClients: InMemoryPairedClientRepository,
    val refreshTokens: InMemoryRefreshTokenRepository,
    val auditLogs: InMemoryAuditLogRepository,
    val eventBus: InMemorySynkroEventBus,
    val wsSessionRegistry: WsSessionRegistry,
    val tokenService: TokenService,
    val pairingService: PairingService,
    val challengeService: ChallengeService,
    val dependencies: SynkroServerDependencies,
)

fun createTestServerHarness(
    clock: MutableClock = MutableClock(),
    approvalHandler: PairingApprovalHandler = PairingApprovalHandler { PairingApprovalDecision.APPROVED },
    approvalTimeoutMs: Long = 60_000L,
    eventBufferCapacity: Int = 500,
    wsEndpointConfig: WsEndpointConfig = WsEndpointConfig(),
    deviceStatusProvider: DeviceStatusProvider? = null,
    capabilitiesProvider: CapabilitiesProvider? = null,
    additionalApiV1Routes: Route.() -> Unit = {},
): TestServerHarness {
    val tlsProvider = JvmEphemeralTlsProvider()
    val jwtKeyProvider = JvmEphemeralJwtKeyProvider()
    val pairedClients = InMemoryPairedClientRepository()
    val refreshTokens = InMemoryRefreshTokenRepository()
    val auditLogs = InMemoryAuditLogRepository()
    val eventBus = InMemorySynkroEventBus(capacity = eventBufferCapacity, clock = clock)
    val wsSessionRegistry = WsSessionRegistry(clock = clock)

    val config = SynkroServerConfig(
        deviceId = "dev_test_01j9x7f2k9p2q8r4",
        deviceName = "Pixel 9 Pro Test",
        serverVersion = "0.1.0",
        clock = clock,
    )

    val tokenService = TokenService(
        deviceId = config.deviceId,
        signingKeyProvider = jwtKeyProvider,
        pairedClientRepository = pairedClients,
        refreshTokenRepository = refreshTokens,
        auditLogRepository = auditLogs,
        revocationListener = wsSessionRegistry,
        clock = clock,
    )

    val pairingService = PairingService(
        deviceId = config.deviceId,
        deviceName = config.deviceName,
        spkiSha256Provider = { tlsProvider.spkiSha256 },
        pairedClientRepository = pairedClients,
        tokenService = tokenService,
        auditLogRepository = auditLogs,
        approvalHandler = approvalHandler,
        clock = clock,
        approvalTimeoutMs = approvalTimeoutMs,
    )

    val challengeService = ChallengeService(
        pairedClientRepository = pairedClients,
        tokenService = tokenService,
        auditLogRepository = auditLogs,
        clock = clock,
    )

    val defaultDeviceStatusProvider = deviceStatusProvider ?: DeviceStatusProvider {
        DeviceStatus(
            deviceId = config.deviceId,
            deviceName = config.deviceName,
            manufacturer = "Google",
            model = "Pixel 9 Pro Test",
            androidRelease = "15",
            apiLevel = 35,
            display = DisplayMetrics(
                widthPx = 1080,
                heightPx = 2400,
                densityDpi = 420,
                refreshRateHz = 120.0,
                rotationDeg = 0,
            ),
            uptimeSeconds = 3600L,
            serverVersion = config.serverVersion,
            contractVersion = ContractConstants.CONTRACT_VERSION,
            timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
        )
    }

    val defaultCapabilitiesProvider = capabilitiesProvider ?: CapabilitiesProvider {
        val availableEntry = CapabilityEntry(
            status = FeatureStatus.AVAILABLE,
            degraded = false,
            details = buildJsonObject { put("ready", true) },
            remediation = null,
        )
        CapabilitiesSnapshot(
            updatedAt = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
            shizukuActive = true,
            shizukuAuthorized = true,
            features = FeatureCapabilities(
                screenStream = availableEntry,
                screenInput = availableEntry,
                notifications = availableEntry,
                sms = CapabilityEntry(
                    status = FeatureStatus.AVAILABLE,
                    degraded = true,
                    details = buildJsonObject {
                        put("can_read", true)
                        put("can_send", true)
                        put("can_delete", false)
                        put("can_mark_read", false)
                    },
                    remediation = "Deleting or marking SMS read requires the Default SMS App role.",
                ),
                commands = availableEntry,
                location = availableEntry,
                files = availableEntry,
                connectivity = availableEntry,
                battery = availableEntry,
            ),
        )
    }

    val dependencies = SynkroServerDependencies(
        config = config,
        pairingService = pairingService,
        tokenService = tokenService,
        challengeService = challengeService,
        eventBus = eventBus,
        wsSessionRegistry = wsSessionRegistry,
        deviceStatusProvider = defaultDeviceStatusProvider,
        capabilitiesProvider = defaultCapabilitiesProvider,
        wsEndpointConfig = wsEndpointConfig,
        additionalApiV1Routes = additionalApiV1Routes,
    )

    return TestServerHarness(
        clock = clock,
        tlsProvider = tlsProvider,
        pairedClients = pairedClients,
        refreshTokens = refreshTokens,
        auditLogs = auditLogs,
        eventBus = eventBus,
        wsSessionRegistry = wsSessionRegistry,
        tokenService = tokenService,
        pairingService = pairingService,
        challengeService = challengeService,
        dependencies = dependencies,
    )
}
