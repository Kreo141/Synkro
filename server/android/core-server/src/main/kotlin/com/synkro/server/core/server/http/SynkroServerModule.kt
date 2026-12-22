package com.synkro.server.core.server.http

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.server.auth.ChallengeService
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.BatteryConfig
import com.synkro.server.core.server.contract.BatteryStatus
import com.synkro.server.core.server.contract.CommandCatalogResponse
import com.synkro.server.core.server.contract.CommandJob
import com.synkro.server.core.server.contract.CompleteUploadResponse
import com.synkro.server.core.server.contract.ConnectivityStatus
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.ErrorBody
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ErrorEnvelope
import com.synkro.server.core.server.contract.ExecuteCommandRequest
import com.synkro.server.core.server.contract.FileEntry
import com.synkro.server.core.server.contract.FileListResponse
import com.synkro.server.core.server.contract.HealthResponse
import com.synkro.server.core.server.contract.HealthStatus
import com.synkro.server.core.server.contract.InitUploadRequest
import com.synkro.server.core.server.contract.LocationAccuracyMode
import com.synkro.server.core.server.contract.LocationConfig
import com.synkro.server.core.server.contract.LocationFix
import com.synkro.server.core.server.contract.LocationHistoryResponse
import com.synkro.server.core.server.contract.MkdirRequest
import com.synkro.server.core.server.contract.MoveFileRequest
import com.synkro.server.core.server.contract.NotificationActionRequest
import com.synkro.server.core.server.contract.NotificationListResponse
import com.synkro.server.core.server.contract.RadioToggleRequest
import com.synkro.server.core.server.contract.SendSmsRequest
import com.synkro.server.core.server.contract.SendSmsResponse
import com.synkro.server.core.server.contract.SmsConversationListResponse
import com.synkro.server.core.server.contract.SmsMessageListResponse
import com.synkro.server.core.server.contract.SmsSubscriptionListResponse
import com.synkro.server.core.server.contract.StorageRootListResponse
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.UpdateLocationConfigRequest
import com.synkro.server.core.server.contract.UploadSession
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
import java.io.InputStream
import java.time.Clock
import java.time.Instant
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
    val smsController: SmsController = UnconfiguredSmsController,
    val locationController: LocationController = UnconfiguredLocationController,
    val filesController: FilesController = UnconfiguredFilesController,
    val commandsController: CommandsController = UnconfiguredCommandsController,
    val wsEndpointConfig: WsEndpointConfig = WsEndpointConfig(),
    val commandCancelHandler: CommandCancelHandler = CommandCancelHandler { clientId, commandId ->
        commandsController.cancelCommandJob(clientId, commandId)
    },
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

private object UnconfiguredSmsController : SmsController {
    private fun fail(): Nothing = throw SynkroApiException(
        httpStatus = HttpStatusCode.ServiceUnavailable,
        code = ErrorCodes.INTERNAL_ERROR,
        category = ErrorCategory.INTERNAL,
        message = "SMS controller is not configured.",
        retryable = true,
    )

    override suspend fun listConversations(limit: Int, cursor: String?): SmsConversationListResponse = fail()
    override suspend fun listMessages(threadId: String, limit: Int, cursor: String?): SmsMessageListResponse = fail()
    override suspend fun sendSms(clientId: String, request: SendSmsRequest): SendSmsResponse = fail()
    override suspend fun listSubscriptions(): SmsSubscriptionListResponse = fail()
}

private object UnconfiguredLocationController : LocationController {
    private fun fail(): Nothing = throw SynkroApiException(
        httpStatus = HttpStatusCode.ServiceUnavailable,
        code = ErrorCodes.INTERNAL_ERROR,
        category = ErrorCategory.INTERNAL,
        message = "Location controller is not configured.",
        retryable = true,
    )

    override suspend fun getCurrentLocation(
        accuracy: LocationAccuracyMode,
        timeoutMs: Long,
        maxAgeMs: Long,
    ): LocationFix = fail()

    override suspend fun getLocationConfig(): LocationConfig = fail()
    override suspend fun updateLocationConfig(request: UpdateLocationConfigRequest): LocationConfig = fail()
    override suspend fun getLocationHistory(since: Instant?, limit: Int, cursor: String?): LocationHistoryResponse = fail()
}

private object UnconfiguredFilesController : FilesController {
    private fun fail(): Nothing = throw SynkroApiException(
        httpStatus = HttpStatusCode.ServiceUnavailable,
        code = ErrorCodes.INTERNAL_ERROR,
        category = ErrorCategory.INTERNAL,
        message = "Files controller is not configured.",
        retryable = true,
    )

    override suspend fun listRoots(): StorageRootListResponse = fail()
    override suspend fun listFiles(rootId: String, path: String, limit: Int, cursor: String?, sort: String): FileListResponse = fail()
    override suspend fun statFile(rootId: String, path: String, computeSha256: Boolean): FileEntry = fail()
    override suspend fun createDirectory(request: MkdirRequest): FileEntry = fail()
    override suspend fun moveFile(request: MoveFileRequest): FileEntry = fail()
    override suspend fun deleteFile(rootId: String, path: String, recursive: Boolean) = fail()
    override suspend fun openDownload(rootId: String, path: String): FileDownloadHandle = fail()
    override suspend fun initUpload(request: InitUploadRequest): UploadSession = fail()
    override suspend fun getUploadStatus(uploadId: String): UploadSession = fail()
    override suspend fun uploadChunk(uploadId: String, offset: Long, chunkSha256: String?, body: InputStream): UploadSession = fail()
    override suspend fun completeUpload(uploadId: String): CompleteUploadResponse = fail()
    override suspend fun abortUpload(uploadId: String) = fail()
}

private object UnconfiguredCommandsController : CommandsController {
    private fun fail(): Nothing = throw SynkroApiException(
        httpStatus = HttpStatusCode.ServiceUnavailable,
        code = ErrorCodes.INTERNAL_ERROR,
        category = ErrorCategory.INTERNAL,
        message = "Commands controller is not configured.",
        retryable = true,
    )

    override suspend fun getCatalog(): CommandCatalogResponse = fail()
    override suspend fun executeCommand(clientId: String, request: ExecuteCommandRequest): CommandJob = fail()
    override suspend fun getCommandJob(commandId: String): CommandJob = fail()
    override suspend fun cancelCommandJob(clientId: String, commandId: String) = Unit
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

            configureSmsRoutes(
                tokenService = deps.tokenService,
                smsController = deps.smsController,
            )

            configureLocationRoutes(
                tokenService = deps.tokenService,
                locationController = deps.locationController,
            )

            configureFileRoutes(
                tokenService = deps.tokenService,
                filesController = deps.filesController,
            )

            configureCommandRoutes(
                tokenService = deps.tokenService,
                commandsController = deps.commandsController,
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
