package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.DeviceStatus
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/**
 * Pure-JVM provider abstraction for `GET /api/v1/device/status` (Task S-06).
 */
fun interface DeviceStatusProvider {
    fun getDeviceStatus(): DeviceStatus
}

/**
 * Pure-JVM provider abstraction for `GET /api/v1/capabilities` (Task S-06).
 */
fun interface CapabilitiesProvider {
    fun getCapabilities(): CapabilitiesSnapshot
}

/**
 * Bearer-protected device telemetry and runtime capability routes under `/api/v1` (Task S-06)
 * conforming strictly to shared/contracts/openapi.yaml and shared/schemas/device.schema.json.
 */
fun Route.configureDeviceRoutes(
    tokenService: TokenService,
    deviceStatusProvider: DeviceStatusProvider,
    capabilitiesProvider: CapabilitiesProvider,
) {
    authenticateBearer(tokenService) {
        get("/device/status") {
            call.respond(HttpStatusCode.OK, deviceStatusProvider.getDeviceStatus())
        }

        get("/capabilities") {
            call.respond(HttpStatusCode.OK, capabilitiesProvider.getCapabilities())
        }
    }
}
