package com.synkro.server.core.server.e2e

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsShutdownReason
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.InMemoryAuditLogRepository
import com.synkro.server.core.server.InMemoryPairedClientRepository
import com.synkro.server.core.server.InMemoryRefreshTokenRepository
import com.synkro.server.core.server.auth.ChallengeService
import com.synkro.server.core.server.auth.JvmEphemeralJwtKeyProvider
import com.synkro.server.core.server.auth.PairingApprovalDecision
import com.synkro.server.core.server.auth.PairingApprovalHandler
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.CapabilityEntry
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.DeviceStatus
import com.synkro.server.core.server.contract.DisplayMetrics
import com.synkro.server.core.server.contract.FeatureCapabilities
import com.synkro.server.core.server.contract.FeatureStatus
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.CapabilitiesProvider
import com.synkro.server.core.server.http.DeviceStatusProvider
import com.synkro.server.core.server.http.SynkroHttpServer
import com.synkro.server.core.server.http.SynkroServerConfig
import com.synkro.server.core.server.http.SynkroServerDependencies
import com.synkro.server.core.server.tls.JvmEphemeralTlsProvider
import com.synkro.server.core.server.ws.WsEndpointConfig
import com.synkro.server.core.server.ws.WsSessionRegistry
import io.ktor.websocket.CloseReason
import com.synkro.server.core.server.contract.StreamBackendPreference
import com.synkro.server.core.server.stream.SbspStreamServer
import com.synkro.server.core.server.stream.StreamSessionManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Test-only live TLS 1.3 + Ktor CIO server harness for Milestone 1 Integration Gate (IG-1 / I-01).
 * Lives strictly under `core-server/src/test/kotlin` so ZERO harness code enters the production APK.
 */
class M1IntegrationServerHarness(
    private val readyFile: Path,
    private val requestedTlsPort: Int = 0,
    private val requestedControlPort: Int = 0,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val json = SynkroJson.instance
    private val shutdownLatch = CountDownLatch(1)
    private val stopped = AtomicBoolean(false)

    private val approvalDecision = AtomicReference(PairingApprovalDecision.APPROVED)
    private val shizukuActive = AtomicBoolean(true)
    private val startedAtMillis = clock.millis()

    private val tlsProvider = JvmEphemeralTlsProvider(commonName = DEVICE_NAME)
    private val jwtKeyProvider = JvmEphemeralJwtKeyProvider()
    private val pairedClients = InMemoryPairedClientRepository()
    private val refreshTokens = InMemoryRefreshTokenRepository()
    private val auditLogs = InMemoryAuditLogRepository()
    private val eventBus = InMemorySynkroEventBus(capacity = 500, clock = clock)
    private val wsSessionRegistry = WsSessionRegistry(clock = clock)

    private val screen = AtomicReference<LoopbackScreen>()
    private var streamPort = 0
    private val streams = StreamSessionManager(
        eventBus = eventBus,
        backendProvider = { LoopbackScreen(it == StreamBackendPreference.MEDIA_PROJECTION).also(screen::set) },
        streamPortProvider = { streamPort },
    )
    private val sbsp = SbspStreamServer(tlsProvider, streams, bindHost = LOOPBACK_HOST, port = 0)

    private val serverConfig = SynkroServerConfig(
        deviceId = DEVICE_ID,
        deviceName = DEVICE_NAME,
        serverVersion = SERVER_VERSION,
        bindHost = LOOPBACK_HOST,
        port = requestedTlsPort,
        clock = clock,
    )

    private val tokenService = TokenService(
        deviceId = serverConfig.deviceId,
        signingKeyProvider = jwtKeyProvider,
        pairedClientRepository = pairedClients,
        refreshTokenRepository = refreshTokens,
        auditLogRepository = auditLogs,
        revocationListener = wsSessionRegistry,
        clock = clock,
    )

    private val pairingService = PairingService(
        deviceId = serverConfig.deviceId,
        deviceName = serverConfig.deviceName,
        spkiSha256Provider = { tlsProvider.spkiSha256 },
        pairedClientRepository = pairedClients,
        tokenService = tokenService,
        auditLogRepository = auditLogs,
        approvalHandler = PairingApprovalHandler { approvalDecision.get() },
        clock = clock,
    )

    private val challengeService = ChallengeService(
        pairedClientRepository = pairedClients,
        tokenService = tokenService,
        auditLogRepository = auditLogs,
        clock = clock,
    )

    private val m3ToM5 = M3ToM5E2eControllers(
        eventBus = eventBus,
        clock = clock,
    )

    private val dependencies = SynkroServerDependencies(
        config = serverConfig,
        streamSessionManager = streams,
        pairingService = pairingService,
        tokenService = tokenService,
        challengeService = challengeService,
        eventBus = eventBus,
        wsSessionRegistry = wsSessionRegistry,
        deviceStatusProvider = DeviceStatusProvider { buildDeviceStatus() },
        capabilitiesProvider = CapabilitiesProvider { buildCapabilitiesSnapshot() },
        notificationsController = m3ToM5.notifications,
        batteryController = m3ToM5.battery,
        connectivityController = m3ToM5.connectivity,
        smsController = m3ToM5.sms,
        locationController = m3ToM5.location,
        filesController = m3ToM5.files,
        commandsController = m3ToM5.commands,
        wsEndpointConfig = WsEndpointConfig(heartbeatIntervalMs = E2E_HEARTBEAT_INTERVAL_MS),
    )

    private val httpServer = SynkroHttpServer(
        dependencies = dependencies,
        tlsProvider = tlsProvider,
    )

    private var controlServer: HttpServer? = null
    private var controlExecutor: ExecutorService? = null

    @Volatile
    var boundTlsPort: Int = -1
        private set

    @Volatile
    var boundControlPort: Int = -1
        private set

    suspend fun start() {
        streamPort = sbsp.start()
        boundTlsPort = httpServer.start()

        val executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "synkro-e2e-control").apply { isDaemon = true }
        }
        controlExecutor = executor

        val sidecar = HttpServer.create(InetSocketAddress(LOOPBACK_HOST, requestedControlPort), 0)
        sidecar.executor = executor
        registerControlEndpoints(sidecar)
        sidecar.start()
        controlServer = sidecar
        boundControlPort = sidecar.address.port

        val initialWindow = pairingService.openPairingWindow()
        val readyJson = buildJsonObject {
            put("host", LOOPBACK_HOST)
            put("port", boundTlsPort)
            put("control_port", boundControlPort)
            put("device_id", DEVICE_ID)
            put("device_name", DEVICE_NAME)
            put("spki_sha256", tlsProvider.spkiSha256)
            put("pairing_code", initialWindow.pairingCode)
            put("qr_uri", buildQrUri(boundTlsPort, initialWindow.pairingCode))
        }
        writeReadyFileAtomically(json.encodeToString(readyJson))
    }

    fun awaitShutdown() {
        shutdownLatch.await()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) {
            return
        }
        shutdownLatch.countDown()
        runCatching { controlServer?.stop(0) }
        controlServer = null
        runCatching { controlExecutor?.shutdownNow() }
        controlExecutor = null
        sbsp.stop()
        runCatching { httpServer.stop(gracePeriodMillis = 250L, timeoutMillis = 1_000L) }
        runCatching { m3ToM5.close() }
    }

    private fun registerControlEndpoints(sidecar: HttpServer) {
        sidecar.createContext("/control/approve-screen") { exchange ->
            handlePost(exchange) {
                runBlocking { screen.get().approve() }
                respondJson(exchange, 200, "{}")
            }
        }
        sidecar.createContext("/control/open-pairing") { exchange ->
            handlePost(exchange) {
                val window = pairingService.openPairingWindow()
                val body = buildJsonObject {
                    put("pairing_code", window.pairingCode)
                    put("qr_uri", buildQrUri(boundTlsPort, window.pairingCode))
                }
                respondJson(exchange, 200, json.encodeToString(body))
            }
        }

        sidecar.createContext("/control/set-approval") { exchange ->
            handlePost(exchange) {
                val query = parseQueryParams(exchange.requestURI.rawQuery)
                val rawDecision = query["decision"]?.lowercase()
                val parsed = when (rawDecision) {
                    "approved" -> PairingApprovalDecision.APPROVED
                    "denied" -> PairingApprovalDecision.DENIED
                    else -> null
                }
                if (parsed == null) {
                    val err = buildJsonObject { put("error", "decision must be 'approved' or 'denied'") }
                    respondJson(exchange, 400, json.encodeToString(err))
                    return@handlePost
                }
                approvalDecision.set(parsed)
                val body = buildJsonObject { put("decision", rawDecision) }
                respondJson(exchange, 200, json.encodeToString(body))
            }
        }

        sidecar.createContext("/control/emit-capability-changed") { exchange ->
            handlePost(exchange) {
                val query = parseQueryParams(exchange.requestURI.rawQuery)
                val active = when (query["shizuku_active"]?.lowercase()) {
                    "true" -> true
                    "false" -> false
                    else -> {
                        val err = buildJsonObject { put("error", "shizuku_active must be 'true' or 'false'") }
                        respondJson(exchange, 400, json.encodeToString(err))
                        return@handlePost
                    }
                }
                shizukuActive.set(active)
                val snapshot = buildCapabilitiesSnapshot()
                val payload = json.encodeToJsonElement(snapshot).jsonObject
                val published = runBlocking {
                    eventBus.publish(
                        type = WsEventTypes.CAPABILITY_CHANGED,
                        topic = WsTopic.CAPABILITIES,
                        payload = payload,
                    )
                }
                val body = buildJsonObject {
                    put("seq", published.seq ?: 0L)
                    put("shizuku_active", active)
                }
                respondJson(exchange, 200, json.encodeToString(body))
            }
        }

        sidecar.createContext("/control/emit-burst") { exchange ->
            handlePost(exchange) {
                val query = parseQueryParams(exchange.requestURI.rawQuery)
                val count = query["count"]?.toIntOrNull()
                if (count == null || count < 0 || count > 10_000) {
                    val err = buildJsonObject { put("error", "count must be an integer in 0..10000") }
                    respondJson(exchange, 400, json.encodeToString(err))
                    return@handlePost
                }

                var firstSeq = 0L
                var lastSeq = 0L
                runBlocking {
                    repeat(count) { index ->
                        val level = (100 - (index % 100)).coerceIn(1, 100)
                        val batteryPayload = buildJsonObject {
                            put("level_percent", level)
                            put("is_charging", false)
                            put("plug_source", "none")
                            put("health", "good")
                            put("temperature_c", 31.4)
                            put("voltage_mv", 4120)
                            put("power_save_mode", false)
                            put("updated_at", nowIso())
                        }
                        val env = eventBus.publish(
                            type = WsEventTypes.BATTERY_CHANGED,
                            topic = WsTopic.BATTERY,
                            payload = batteryPayload,
                        )
                        val seq = env.seq ?: 0L
                        if (index == 0) firstSeq = seq
                        lastSeq = seq
                    }
                }

                val body = buildJsonObject {
                    put("first_seq", firstSeq)
                    put("last_seq", lastSeq)
                    put("count", count)
                }
                respondJson(exchange, 200, json.encodeToString(body))
            }
        }

        sidecar.createContext("/control/drop-ws") { exchange ->
            handlePost(exchange) {
                val dropped = runBlocking {
                    wsSessionRegistry.disconnectAll(
                        closeCode = CloseReason.Codes.INTERNAL_ERROR.code,
                        reason = "SIMULATED_DROP",
                    )
                }
                val body = buildJsonObject { put("dropped", dropped) }
                respondJson(exchange, 200, json.encodeToString(body))
            }
        }

        sidecar.createContext("/control/kill-switch") { exchange ->
            handlePost(exchange) {
                runBlocking {
                    wsSessionRegistry.shutdownAll(
                        reason = WsShutdownReason.OWNER_KILL_SWITCH,
                        reconnectAfterMs = null,
                    )
                }
                val body = buildJsonObject { put("status", "ok") }
                respondJson(exchange, 200, json.encodeToString(body))
            }
        }

        sidecar.createContext("/control/shutdown") { exchange ->
            handlePost(exchange) {
                val body = buildJsonObject { put("status", "shutting_down") }
                respondJson(exchange, 200, json.encodeToString(body))
                shutdownLatch.countDown()
            }
        }
    }

    private fun handlePost(exchange: HttpExchange, block: () -> Unit) {
        try {
            if (!exchange.requestMethod.equals("POST", ignoreCase = true)) {
                val err = buildJsonObject { put("error", "method_not_allowed") }
                respondJson(exchange, 405, json.encodeToString(err))
                return
            }
            block()
        } catch (ex: Throwable) {
            val err = buildJsonObject { put("error", ex.message ?: "internal_error") }
            runCatching { respondJson(exchange, 500, json.encodeToString(err)) }
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun respondJson(exchange: HttpExchange, statusCode: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
        exchange.responseBody.use { out ->
            out.write(bytes)
            out.flush()
        }
    }

    private fun buildDeviceStatus(): DeviceStatus {
        val uptimeSeconds = ((clock.millis() - startedAtMillis) / 1000L).coerceAtLeast(0L)
        return DeviceStatus(
            deviceId = DEVICE_ID,
            deviceName = DEVICE_NAME,
            manufacturer = "Google",
            model = "Pixel 9 Pro",
            androidRelease = "15",
            apiLevel = 35,
            display = DisplayMetrics(
                widthPx = 1080,
                heightPx = 2400,
                densityDpi = 420,
                refreshRateHz = 120.0,
                rotationDeg = 0,
            ),
            uptimeSeconds = uptimeSeconds,
            serverVersion = SERVER_VERSION,
            contractVersion = ContractConstants.CONTRACT_VERSION,
            timestamp = nowIso(),
        )
    }

    private fun buildCapabilitiesSnapshot(): CapabilitiesSnapshot {
        val active = shizukuActive.get()
        val screenStream = if (active) {
            CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = false,
                details = buildJsonObject {
                    put("backend", "shizuku_scrcpy")
                    put(
                        "supported_codecs",
                        buildJsonArray {
                            add(JsonPrimitive("h264"))
                            add(JsonPrimitive("h265"))
                        },
                    )
                },
                remediation = null,
            )
        } else {
            CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = true,
                details = buildJsonObject {
                    put("backend", "media_projection")
                    put("supported_codecs", buildJsonArray { add(JsonPrimitive("h264")) })
                    put("requires_consent_each_session", true)
                },
                remediation = "Start and authorize Shizuku for unattended low-latency streaming.",
            )
        }

        val screenInput = if (active) {
            CapabilityEntry(
                status = FeatureStatus.AVAILABLE,
                degraded = false,
                details = buildJsonObject {
                    put("can_inject_keycodes", true)
                    put("can_inject_touch", true)
                    put("backend", "shizuku_scrcpy")
                },
                remediation = null,
            )
        } else {
            CapabilityEntry(
                status = FeatureStatus.PERMISSION_REQUIRED,
                degraded = true,
                details = buildJsonObject {
                    put("can_inject_keycodes", false)
                    put("can_inject_touch", false)
                },
                remediation = "Authorize Shizuku or enable Synkro Accessibility Service.",
            )
        }

        val commands = CapabilityEntry(
            status = if (active) FeatureStatus.AVAILABLE else FeatureStatus.PRIVILEGE_REQUIRED,
            degraded = false,
            details = buildJsonObject {
                put("readonly_enabled", true)
                put("mutating_enabled", false)
                put("arbitrary_shell_enabled", false)
            },
            remediation = if (active) null else "Start Shizuku via Wireless Debugging to enable remote diagnostic commands.",
        )

        return CapabilitiesSnapshot(
            updatedAt = nowIso(),
            shizukuActive = active,
            shizukuAuthorized = active,
            features = FeatureCapabilities(
                screenStream = screenStream,
                screenInput = screenInput,
                notifications = CapabilityEntry(
                    status = FeatureStatus.AVAILABLE,
                    degraded = false,
                    details = buildJsonObject {
                        put("can_dismiss", true)
                        put("can_reply", true)
                    },
                    remediation = null,
                ),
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
                commands = commands,
                location = CapabilityEntry(
                    status = FeatureStatus.AVAILABLE,
                    degraded = false,
                    details = buildJsonObject {
                        put("engine", "framework_location_manager")
                        put("background_granted", true)
                    },
                    remediation = null,
                ),
                files = CapabilityEntry(
                    status = FeatureStatus.AVAILABLE,
                    degraded = false,
                    details = buildJsonObject {
                        put("access_mode", "all_files")
                        put(
                            "restricted_paths",
                            buildJsonArray {
                                add(JsonPrimitive("/Android/data"))
                                add(JsonPrimitive("/Android/obb"))
                            },
                        )
                    },
                    remediation = null,
                ),
                connectivity = CapabilityEntry(
                    status = FeatureStatus.AVAILABLE,
                    degraded = false,
                    details = buildJsonObject {
                        put("radio_toggle_enabled", false)
                    },
                    remediation = null,
                ),
                battery = CapabilityEntry(
                    status = FeatureStatus.AVAILABLE,
                    degraded = false,
                    details = buildJsonObject {
                        put("alerts_supported", true)
                    },
                    remediation = null,
                ),
            ),
        )
    }

    private fun buildQrUri(port: Int, pairingCode: String): String = buildString {
        append("synkro://pair?v=1")
        append("&host=").append(encodeQueryParam(LOOPBACK_HOST))
        append("&port=").append(port)
        append("&code=").append(encodeQueryParam(pairingCode))
        append("&spki=").append(encodeQueryParam(tlsProvider.spkiSha256))
        append("&name=").append(encodeQueryParam(DEVICE_NAME))
    }

    private fun writeReadyFileAtomically(content: String) {
        val parent = readyFile.parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        val tmpPath = readyFile.resolveSibling("${readyFile.fileName}.tmp")
        Files.writeString(tmpPath, content, StandardCharsets.UTF_8)
        try {
            Files.move(
                tmpPath,
                readyFile,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmpPath, readyFile, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name())
            val value = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
            result[key] = value
        }
        return result
    }

    private fun encodeQueryParam(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun nowIso(): String = DateTimeFormatter.ISO_INSTANT.format(clock.instant())

    companion object {
        const val LOOPBACK_HOST: String = "127.0.0.1"
        const val DEVICE_ID: String = "dev_e2e_m1_01"
        const val DEVICE_NAME: String = "Synkro E2E Pixel"
        const val SERVER_VERSION: String = "0.1.0"
        const val E2E_HEARTBEAT_INTERVAL_MS: Int = 1_000
    }
}

fun main() {
    val readyFilePath = System.getenv("SYNKRO_E2E_READY_FILE")?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: error("SYNKRO_E2E_READY_FILE environment variable is required")

    val tlsPort = System.getenv("SYNKRO_E2E_PORT")?.trim()?.toIntOrNull() ?: 0
    val controlPort = System.getenv("SYNKRO_E2E_CONTROL_PORT")?.trim()?.toIntOrNull() ?: 0

    val harness = M1IntegrationServerHarness(
        readyFile = Path.of(readyFilePath),
        requestedTlsPort = tlsPort,
        requestedControlPort = controlPort,
    )

    Runtime.getRuntime().addShutdownHook(
        Thread {
            harness.stop()
        },
    )

    runBlocking {
        harness.start()
    }

    try {
        harness.awaitShutdown()
    } finally {
        harness.stop()
    }
    exitProcess(0)
}
