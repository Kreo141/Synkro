package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.contract.ConnectivityStatus
import com.synkro.server.core.server.contract.RadioToggleRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/**
 * Pure-JVM controller abstraction for `/api/v1/connectivity*` routes (Task S-14).
 */
interface ConnectivityController {
    suspend fun getConnectivity(): ConnectivityStatus
    suspend fun toggleRadio(request: RadioToggleRequest): ConnectivityStatus
}

/**
 * Bearer-protected connectivity telemetry and guarded Shizuku radio toggle routes under
 * `/api/v1/connectivity` conforming strictly to shared/contracts/openapi.yaml and
 * shared/schemas/connectivity.schema.json.
 */
fun Route.configureConnectivityRoutes(
    tokenService: TokenService,
    controller: ConnectivityController,
) {
    authenticateBearer(tokenService) {
        route("/connectivity") {
            get {
                call.respond(HttpStatusCode.OK, controller.getConnectivity())
            }

            post("/radio") {
                val request = call.receive<RadioToggleRequest>()
                call.respond(HttpStatusCode.OK, controller.toggleRadio(request))
            }
        }
    }
}
