package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.auth.authenticatedClient
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.stream.StreamSessionManager
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/**
 * Bearer-protected screen streaming control-plane routes under `/api/v1/stream/sessions`
 * conforming strictly to shared/contracts/openapi.yaml and shared/schemas/stream.schema.json (Task S-07).
 */
fun Route.configureStreamRoutes(
    tokenService: TokenService,
    streamSessionManager: StreamSessionManager,
) {
    authenticateBearer(tokenService) {
        route("/stream/sessions") {
            post {
                val request = call.receive<CreateStreamSessionRequest>()
                val outcome = streamSessionManager.createSession(
                    clientId = call.authenticatedClient.clientId,
                    request = request,
                )
                call.respond(outcome.statusCode, outcome.response)
            }

            route("/{sessionId}") {
                get {
                    val sessionId = call.parameters["sessionId"] ?: ""
                    call.respond(HttpStatusCode.OK, streamSessionManager.getSession(sessionId, call.authenticatedClient.clientId))
                }

                patch {
                    val sessionId = call.parameters["sessionId"] ?: ""
                    val patch = call.receive<PatchStreamSessionRequest>()
                    call.respond(HttpStatusCode.OK, streamSessionManager.patchSession(sessionId, call.authenticatedClient.clientId, patch))
                }

                delete {
                    val sessionId = call.parameters["sessionId"] ?: ""
                    streamSessionManager.deleteSession(sessionId, call.authenticatedClient.clientId)
                    call.respond(HttpStatusCode.NoContent)
                }

                post("/keyframe") {
                    val sessionId = call.parameters["sessionId"] ?: ""
                    streamSessionManager.requestKeyframe(sessionId, call.authenticatedClient.clientId)
                    call.respond(HttpStatusCode.Accepted)
                }
            }
        }
    }
}
