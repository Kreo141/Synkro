package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.LocationAccuracyMode
import com.synkro.server.core.server.contract.LocationConfig
import com.synkro.server.core.server.contract.LocationFix
import com.synkro.server.core.server.contract.LocationHistoryResponse
import com.synkro.server.core.server.contract.UpdateLocationConfigRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.time.Instant

/**
 * Pure-JVM controller interface for `/api/v1/location*` routes (Task S-17).
 */
interface LocationController {
    suspend fun getCurrentLocation(
        accuracy: LocationAccuracyMode,
        timeoutMs: Long,
        maxAgeMs: Long,
    ): LocationFix

    suspend fun getLocationConfig(): LocationConfig

    suspend fun updateLocationConfig(request: UpdateLocationConfigRequest): LocationConfig

    suspend fun getLocationHistory(
        since: Instant?,
        limit: Int,
        cursor: String?,
    ): LocationHistoryResponse
}

fun Route.configureLocationRoutes(
    tokenService: TokenService,
    locationController: LocationController,
) {
    authenticateBearer(tokenService) {
        route("/location") {
            get("/current") {
                val accuracyRaw = call.request.queryParameters["accuracy"]?.trim()
                val accuracy = when (accuracyRaw) {
                    null, "", "balanced" -> LocationAccuracyMode.BALANCED
                    "high_accuracy" -> LocationAccuracyMode.HIGH_ACCURACY
                    else -> throw SynkroApiException(
                        httpStatus = HttpStatusCode.BadRequest,
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Query parameter 'accuracy' must be 'balanced' or 'high_accuracy'.",
                        details = buildJsonObject {
                            put("fields", buildJsonArray { add(JsonPrimitive("accuracy")) })
                        },
                        retryable = false,
                    )
                }

                val timeoutRaw = call.request.queryParameters["timeout_ms"]?.trim()
                val timeoutMs = if (timeoutRaw.isNullOrEmpty()) {
                    15_000L
                } else {
                    timeoutRaw.toLongOrNull()?.takeIf { it in 1_000L..60_000L }
                        ?: throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Query parameter 'timeout_ms' must be between 1000 and 60000.",
                            details = buildJsonObject {
                                put("fields", buildJsonArray { add(JsonPrimitive("timeout_ms")) })
                            },
                            retryable = false,
                        )
                }

                val maxAgeRaw = call.request.queryParameters["max_age_ms"]?.trim()
                val maxAgeMs = if (maxAgeRaw.isNullOrEmpty()) {
                    60_000L
                } else {
                    maxAgeRaw.toLongOrNull()?.takeIf { it >= 0L }
                        ?: throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Query parameter 'max_age_ms' must be >= 0.",
                            details = buildJsonObject {
                                put("fields", buildJsonArray { add(JsonPrimitive("max_age_ms")) })
                            },
                            retryable = false,
                        )
                }

                call.respond(
                    HttpStatusCode.OK,
                    locationController.getCurrentLocation(
                        accuracy = accuracy,
                        timeoutMs = timeoutMs,
                        maxAgeMs = maxAgeMs,
                    ),
                )
            }

            get("/config") {
                call.respond(HttpStatusCode.OK, locationController.getLocationConfig())
            }

            put("/config") {
                val request = call.receive<UpdateLocationConfigRequest>()
                request.validate()
                call.respond(HttpStatusCode.OK, locationController.updateLocationConfig(request))
            }

            get("/history") {
                val sinceRaw = call.request.queryParameters["since"]?.trim()?.takeIf { it.isNotEmpty() }
                val since = sinceRaw?.let { raw ->
                    runCatching { Instant.parse(raw) }.getOrElse {
                        throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Query parameter 'since' must be a valid RFC 3339 timestamp.",
                            details = buildJsonObject {
                                put("fields", buildJsonArray { add(JsonPrimitive("since")) })
                            },
                            retryable = false,
                        )
                    }
                }
                val limit = CursorCodec.parseLimit(call.request.queryParameters["limit"], defaultLimit = 50)
                val cursor = call.request.queryParameters["cursor"]
                call.respond(
                    HttpStatusCode.OK,
                    locationController.getLocationHistory(since = since, limit = limit, cursor = cursor),
                )
            }
        }
    }
}
