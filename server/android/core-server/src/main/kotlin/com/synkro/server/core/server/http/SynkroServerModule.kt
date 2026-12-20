package com.synkro.server.core.server.http

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.server.auth.ChallengeService
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.BatteryConfig
import com.synkro.server.core.server.contract.BatteryStatus
import com.synkro.server.core.server.contract.ConnectivityStatus
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.ErrorBody
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ErrorEnvelope
import com.synkro.server.core.server.contract.HealthResponse
import com.synkro.server.core.server.contract.HealthStatus
import com.synkro.server.core.server.contract.NotificationActionRequest
import com.synkro.server.core.server.contract.NotificationListResponse
import com.synkro.server.core.server.contract.RadioToggleRequest
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.stream.StreamSessionManager
import com.synkro.server.core.server.stream.UnimplementedStreamBackendProvider
import com.synkro.server.core.server.ws.CommandCancelHandler
import com.synkro.server.core.server.ws.WsEndpointConfig
import com.synkro.server.core.server.ws.WsSessionRegistry
import com.synkro.server.core.server.ws.configureWebSocketEvents
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.util.AttributeKey
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.UUID

data class SynkroServerConfig(
    val deviceId: String,
    val deviceName: String,
    val serverVersion: String,
    val bindHost: String = "0.0.0.0",
    val port: Int = ContractConstants.DEFAULT_HTTPS_PORT,
    val clock: Clock = Clock.systemUTC(),
)

data class SynkroServerDependencies(
    val config: SynkroServerConfig,
    val pairingService: PairingService,
    val tokenService: TokenService,
    val challengeService: ChallengeService,
    val eventBus: SynkroEventBus,
    val wsSessionRegistry: WsSessionRegistry,
    val deviceStatusProvider: DeviceStatusProvider = DeviceStatusProvider {
        throw SynkroApiException(
            httpStatus = HttpStatusCode.ServiceUnavailable,
            code = ErrorCodes.INTERNAL_ERROR,
            category = ErrorCategory.INTERNAL,
            message = "Device status provider is not configured.",
            retryable = true,
        )
    },
    val capabilitiesProvider: CapabilitiesProvider = CapabilitiesProvider {
        throw SynkroApiException(
            httpStatus = HttpStatusCode.ServiceUnavailable,
            code = ErrorCodes.INTERNAL_ERROR,
            category = ErrorCategory.INTERNAL,
            message = "Capabilities provider is not configured.",
            retryable = true,
        )
    },
    val streamSessionManager: StreamSessionManager = StreamSessionManager(
        eventBus = eventBus,
        backendProvider = UnimplementedStreamBackendProvider(),
        clock = config.clock,
    ),
    val notificationsController: NotificationsController = UnconfiguredNotificationsController,
    val batteryController: BatteryController = UnconfiguredBatteryController,
    val connectivityController: ConnectivityController = UnconfiguredConnectivityController,
    val wsEndpointConfig: WsEndpointConfig = WsEndpointConfig(),
    val commandCancelHandler: CommandCancelHandler = CommandCancelHandler { _, _ -> },
    val additionalApiV1Routes: Route.() -> Unit = {},
)

private object UnconfiguredNotificationsController : NotificationsController {
    private fun fail(): Nothing = throw SynkroApiException(
        httpStatus = HttpStatusCode.ServiceUnavailable,
        code = ErrorCodes.INTERNAL_ERROR,
        category = ErrorCategory.INTERNAL,
        message = "Notifications controller is not configured.",
        retryable = true,
    )

    override suspend fun listNotifications(includeOngoing: Boolean): NotificationListResponse = fail()
    override suspend fun getAppIcon(packageName: String): NotificationIcon? = fail()
    override suspend fun dismissNotification(notificationKey: String) = fail()
    override suspend fun dismissAllNotifications() = fail()
    override suspend fun invokeAction(
        notificationKey: String,
        actionId: String,
        request: NotificationActionRequest,
    ) = fail()
}

private object UnconfiguredBatteryController : BatteryController {
    private fun fail(): Nothing = throw SynkroApiException(
        httpStatus = HttpStatusCode.ServiceUnavailable,
        code = ErrorCodes.INTERNAL_ERROR,
        category = ErrorCategory.INTERNAL,
        message = "Battery controller is not configured.",
        retryable = true,
    )

    override suspend fun getBatteryStatus(): BatteryStatus = fail()
    override suspend fun getBatteryConfig(): BatteryConfig = fail()
    override suspend fun updateBatteryConfig(config: BatteryConfig): BatteryConfig = fail()
}

private object UnconfiguredConnectivityController : ConnectivityController {
    private fun fail(): Nothing = throw SynkroApiException(
        httpStatus = HttpStatusCode.ServiceUnavailable,
        code = ErrorCodes.INTERNAL_ERROR,
        category = ErrorCategory.INTERNAL,
        message = "Connectivity controller is not configured.",
        retryable = true,
    )

    override suspend fun getConnectivity(): ConnectivityStatus = fail()
    override suspend fun toggleRadio(request: RadioToggleRequest): ConnectivityStatus = fail()
}

private val RequestIdKey: AttributeKey<String> = AttributeKey("SynkroRequestId")
private val logger = LoggerFactory.getLogger("SynkroServer")

fun ApplicationCall.resolveRequestId(): String {
    if (attributes.contains(RequestIdKey)) {
        return attributes[RequestIdKey]
    }
    val incoming = request.headers[ContractConstants.HEADER_REQUEST_ID]
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it.length <= 128 }
    val resolved = incoming ?: "req_${UUID.randomUUID().toString().replace("-", "").take(16)}"
    attributes.put(RequestIdKey, resolved)
    return resolved
}

private class ProtocolHeadersPluginConfig {
    var serverVersion: String = "0.1.0"
}

/**
 * Enforces canonical Synkro headers (X-Request-Id, X-Synkro-Server-Version,
 * X-Synkro-Contract-Version: 1.0.0) and major version negotiation (426 INVALID_PROTOCOL_VERSION).
 */
private val SynkroProtocolHeadersPlugin = createApplicationPlugin(
    name = "SynkroProtocolHeadersPlugin",
    createConfiguration = ::ProtocolHeadersPluginConfig,
) {
    val serverVersion = pluginConfig.serverVersion

    onCall { call ->
        val requestId = call.resolveRequestId()
        call.response.header(ContractConstants.HEADER_REQUEST_ID, requestId)
        call.response.header(ContractConstants.HEADER_SERVER_VERSION, serverVersion)
        call.response.header(ContractConstants.HEADER_CONTRACT_VERSION, ContractConstants.CONTRACT_VERSION)

        val requestedVersion = call.request.headers[ContractConstants.HEADER_PROTOCOL_VERSION]
        if (requestedVersion != null) {
            val major = requestedVersion.trim().substringBefore('.').toIntOrNull()
            if (major == null || major !in ContractConstants.SUPPORTED_MAJOR_VERSIONS) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.UpgradeRequired,
                    code = ErrorCodes.INVALID_PROTOCOL_VERSION,
                    category = ErrorCategory.VALIDATION,
                    message = "Requested protocol version '$requestedVersion' is incompatible with contract major version ${ContractConstants.SUPPORTED_MAJOR_VERSION}.",
                    details = buildJsonObject {
                        put(
                            "supported_major_versions",
                            buildJsonArray {
                                ContractConstants.SUPPORTED_MAJOR_VERSIONS.forEach { add(JsonPrimitive(it)) }
                            },
                        )
                    },
                    retryable = false,
                    remediation = "Upgrade or align your Synkro client to contract major version ${ContractConstants.SUPPORTED_MAJOR_VERSION}.",
                )
            }
        }
    }
}

/**
 * Configures the embedded Synkro Ktor Application module (Tasks S-03, S-04, S-05):
 * - kotlinx.serialization JSON with Postel's Law (ignoreUnknownKeys = true)
 * - WebSockets engine for /ws/v1/events
 * - Standard Synkro request/response headers & 426 version enforcement
 * - Canonical StatusPages mapping exceptions to ErrorEnvelope without stack-trace leaks
 * - Unauthenticated GET /api/v1/health + /api/v1/auth/... + /ws/v1/events
 */
fun Application.configureSynkroServer(deps: SynkroServerDependencies) {
    val clock = deps.config.clock

    install(ContentNegotiation) {
        json(SynkroJson.instance)
    }

    install(WebSockets) {
        maxFrameSize = 1L * 1024L * 1024L
        masking = false
    }

    install(SynkroProtocolHeadersPlugin) {
        serverVersion = deps.config.serverVersion
    }

    install(StatusPages) {
        exception<SynkroApiException> { call, cause ->
            val requestId = ensureStandardHeaders(call, deps.config.serverVersion)
            val timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant())
            call.respond(cause.httpStatus, cause.toErrorEnvelope(requestId, timestamp))
        }

        exception<BadRequestException> { call, _ ->
            val requestId = ensureStandardHeaders(call, deps.config.serverVersion)
            val timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant())
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorEnvelope(
                    error = ErrorBody(
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Request payload is malformed or missing required fields.",
                        retryable = false,
                        requestId = requestId,
                        timestamp = timestamp,
                    ),
                ),
            )
        }

        exception<SerializationException> { call, _ ->
            val requestId = ensureStandardHeaders(call, deps.config.serverVersion)
            val timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant())
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorEnvelope(
                    error = ErrorBody(
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "JSON deserialization failed for request payload.",
                        retryable = false,
                        requestId = requestId,
                        timestamp = timestamp,
                    ),
                ),
            )
        }

        exception<Throwable> { call, cause ->
            val requestId = ensureStandardHeaders(call, deps.config.serverVersion)
            val timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant())
            logger.error("Unhandled server error for request_id={}", requestId, cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorEnvelope(
                    error = ErrorBody(
                        code = ErrorCodes.INTERNAL_ERROR,
                        category = ErrorCategory.INTERNAL,
                        message = "An unexpected internal server error occurred.",
                        retryable = true,
                        requestId = requestId,
                        timestamp = timestamp,
                    ),
                ),
            )
        }
    }

    routing {
        route(ContractConstants.API_V1_PREFIX) {
            // Unauthenticated minimal health check (common.schema.json#/$defs/HealthResponse)
            get("/health") {
                call.respond(
                    HttpStatusCode.OK,
                    HealthResponse(
                        status = HealthStatus.OK,
                        deviceId = deps.config.deviceId,
                        serverVersion = deps.config.serverVersion,
                        contractVersion = ContractConstants.CONTRACT_VERSION,
                        supportedMajorVersions = ContractConstants.SUPPORTED_MAJOR_VERSIONS,
                    ),
                )
            }

            configureAuthRoutes(
                pairingService = deps.pairingService,
                tokenService = deps.tokenService,
                challengeService = deps.challengeService,
            )

            configureDeviceRoutes(
                tokenService = deps.tokenService,
                deviceStatusProvider = deps.deviceStatusProvider,
                capabilitiesProvider = deps.capabilitiesProvider,
            )

            configureStreamRoutes(
                tokenService = deps.tokenService,
                streamSessionManager = deps.streamSessionManager,
            )

            configureNotificationRoutes(
                tokenService = deps.tokenService,
                controller = deps.notificationsController,
            )

            configureBatteryRoutes(
                tokenService = deps.tokenService,
                controller = deps.batteryController,
            )

            configureConnectivityRoutes(
                tokenService = deps.tokenService,
                controller = deps.connectivityController,
            )

            deps.additionalApiV1Routes(this)
        }

        configureWebSocketEvents(
            serverConfig = deps.config,
            tokenService = deps.tokenService,
            eventBus = deps.eventBus,
            sessionRegistry = deps.wsSessionRegistry,
            wsConfig = deps.wsEndpointConfig,
            commandCancelHandler = deps.commandCancelHandler,
        )
    }
}

private fun ensureStandardHeaders(call: ApplicationCall, serverVersion: String): String {
    val requestId = call.resolveRequestId()
    if (call.response.headers[ContractConstants.HEADER_REQUEST_ID] == null) {
        call.response.header(ContractConstants.HEADER_REQUEST_ID, requestId)
    }
    if (call.response.headers[ContractConstants.HEADER_SERVER_VERSION] == null) {
        call.response.header(ContractConstants.HEADER_SERVER_VERSION, serverVersion)
    }
    if (call.response.headers[ContractConstants.HEADER_CONTRACT_VERSION] == null) {
        call.response.header(ContractConstants.HEADER_CONTRACT_VERSION, ContractConstants.CONTRACT_VERSION)
    }
    return requestId
}
