package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.NotificationActionRequest
import com.synkro.server.core.server.contract.NotificationListResponse
import com.synkro.server.core.server.contract.SynkroJson
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

data class NotificationIcon(
    val bytes: ByteArray,
    val etag: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NotificationIcon) return false
        return bytes.contentEquals(other.bytes) && etag == other.etag
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + etag.hashCode()
}

/**
 * Pure-JVM controller abstraction for `/api/v1/notifications*` routes (Task S-12).
 */
interface NotificationsController {
    suspend fun listNotifications(includeOngoing: Boolean): NotificationListResponse
    suspend fun getAppIcon(packageName: String): NotificationIcon?
    suspend fun dismissNotification(notificationKey: String)
    suspend fun dismissAllNotifications()
    suspend fun invokeAction(
        notificationKey: String,
        actionId: String,
        request: NotificationActionRequest,
    )
}

/**
 * Bearer-protected notification mirroring routes under `/api/v1/notifications`
 * conforming strictly to shared/contracts/openapi.yaml and shared/schemas/notification.schema.json.
 */
fun Route.configureNotificationRoutes(
    tokenService: TokenService,
    controller: NotificationsController,
) {
    authenticateBearer(tokenService) {
        route("/notifications") {
            get {
                val includeOngoingParam = call.request.queryParameters["include_ongoing"]
                val includeOngoing = when (includeOngoingParam?.lowercase()) {
                    null, "true" -> true
                    "false" -> false
                    else -> throw SynkroApiException(
                        httpStatus = HttpStatusCode.BadRequest,
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Query parameter 'include_ongoing' must be a boolean ('true' or 'false').",
                        details = buildJsonObject {
                            put("fields", buildJsonArray { add(JsonPrimitive("include_ongoing")) })
                        },
                        retryable = false,
                    )
                }
                call.respond(HttpStatusCode.OK, controller.listNotifications(includeOngoing))
            }

            delete {
                val confirmParam = call.request.queryParameters["confirm"]
                if (confirmParam?.lowercase() != "true") {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.BadRequest,
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Query parameter 'confirm=true' is required to dismiss all notifications.",
                        details = buildJsonObject {
                            put("fields", buildJsonArray { add(JsonPrimitive("confirm")) })
                        },
                        retryable = false,
                    )
                }
                controller.dismissAllNotifications()
                call.respond(HttpStatusCode.NoContent)
            }

            get("/icons/{packageName}") {
                val packageName = call.parameters["packageName"]?.trim().orEmpty()
                if (packageName.isEmpty()) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.BadRequest,
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Path parameter 'packageName' must not be empty.",
                        retryable = false,
                    )
                }
                val icon = controller.getAppIcon(packageName)
                    ?: throw SynkroApiException(
                        httpStatus = HttpStatusCode.NotFound,
                        code = ErrorCodes.RESOURCE_NOT_FOUND,
                        category = ErrorCategory.NOT_FOUND,
                        message = "App icon for package '$packageName' is not available.",
                        details = buildJsonObject { put("package_name", JsonPrimitive(packageName)) },
                        retryable = false,
                    )

                call.response.header(HttpHeaders.CacheControl, ICON_CACHE_CONTROL)
                call.response.header(HttpHeaders.ETag, icon.etag)

                val ifNoneMatch = call.request.headers[HttpHeaders.IfNoneMatch]?.trim()
                if (ifNoneMatch != null && ifNoneMatch == icon.etag) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }

                call.respondBytes(
                    bytes = icon.bytes,
                    contentType = ContentType.Image.PNG,
                    status = HttpStatusCode.OK,
                )
            }

            route("/{notificationKey}") {
                delete {
                    val notificationKey = call.parameters["notificationKey"].orEmpty()
                    if (notificationKey.isEmpty()) {
                        throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Path parameter 'notificationKey' must not be empty.",
                            retryable = false,
                        )
                    }
                    controller.dismissNotification(notificationKey)
                    call.respond(HttpStatusCode.NoContent)
                }

                post("/actions/{actionId}") {
                    val notificationKey = call.parameters["notificationKey"].orEmpty()
                    val actionId = call.parameters["actionId"].orEmpty()
                    if (notificationKey.isEmpty() || actionId.isEmpty()) {
                        throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Path parameters 'notificationKey' and 'actionId' must not be empty.",
                            retryable = false,
                        )
                    }
                    val rawBody = call.receiveText()
                    val request = if (rawBody.isBlank()) {
                        NotificationActionRequest()
                    } else {
                        SynkroJson.instance.decodeFromString<NotificationActionRequest>(rawBody)
                    }
                    val violations = request.validate()
                    if (violations.isNotEmpty()) {
                        throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Notification action request failed schema validation.",
                            details = buildJsonObject {
                                put("fields", buildJsonArray { violations.forEach { add(JsonPrimitive(it)) } })
                            },
                            retryable = false,
                        )
                    }
                    controller.invokeAction(notificationKey, actionId, request)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
    }
}

private const val ICON_CACHE_CONTROL: String = "max-age=86400"
