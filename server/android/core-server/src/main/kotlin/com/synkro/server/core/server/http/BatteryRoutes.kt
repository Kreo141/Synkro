package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.contract.BatteryConfig
import com.synkro.server.core.server.contract.BatteryStatus
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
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

/**
 * Pure-JVM controller abstraction for `/api/v1/battery*` routes (Task S-13).
 */
interface BatteryController {
    suspend fun getBatteryStatus(): BatteryStatus
    suspend fun getBatteryConfig(): BatteryConfig
    suspend fun updateBatteryConfig(config: BatteryConfig): BatteryConfig
}

/**
 * Bearer-protected battery telemetry and power-save policy routes under `/api/v1/battery`
 * conforming strictly to shared/contracts/openapi.yaml and shared/schemas/battery.schema.json.
 */
fun Route.configureBatteryRoutes(
    tokenService: TokenService,
    controller: BatteryController,
) {
    authenticateBearer(tokenService) {
        route("/battery") {
            get {
                call.respond(HttpStatusCode.OK, controller.getBatteryStatus())
            }

            route("/config") {
                get {
                    call.respond(HttpStatusCode.OK, controller.getBatteryConfig())
                }

                put {
                    val config = call.receive<BatteryConfig>()
                    val violations = config.validate()
                    if (violations.isNotEmpty()) {
                        throw SynkroApiException(
                            httpStatus = HttpStatusCode.BadRequest,
                            code = ErrorCodes.VALIDATION_ERROR,
                            category = ErrorCategory.VALIDATION,
                            message = "Battery configuration failed schema validation.",
                            details = buildJsonObject {
                                put("fields", buildJsonArray { violations.forEach { add(JsonPrimitive(it)) } })
                            },
                            retryable = false,
                        )
                    }
                    call.respond(HttpStatusCode.OK, controller.updateBatteryConfig(config))
                }
            }
        }
    }
}
