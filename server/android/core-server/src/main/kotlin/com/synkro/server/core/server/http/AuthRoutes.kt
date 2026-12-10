package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.ChallengeService
import com.synkro.server.core.server.auth.PairingService
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.auth.authenticatedClient
import com.synkro.server.core.server.contract.ChallengeRequest
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.TokenRefreshRequest
import com.synkro.server.core.server.contract.VerifyChallengeRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/**
 * Authentication & pairing REST endpoints under `/api/v1/auth/...` (Task S-04)
 * conforming strictly to shared/contracts/openapi.yaml (contracts-v1.0.0).
 */
fun Route.configureAuthRoutes(
    pairingService: PairingService,
    tokenService: TokenService,
    challengeService: ChallengeService,
) {
    route("/auth") {
        // Public (pairing-code authenticated), long-polled up to 60s awaiting owner approval.
        post("/pair") {
            val request = call.receive<PairRequest>()
            val response = pairingService.completePairing(
                request = request,
                sourceIp = call.request.origin.remoteAddress,
            )
            call.respond(HttpStatusCode.Created, response)
        }

        // Public (refresh-token authenticated), rotates refresh token & detects reuse.
        post("/token") {
            val request = call.receive<TokenRefreshRequest>()
            val response = tokenService.rotateRefreshToken(
                request = request,
                sourceIp = call.request.origin.remoteAddress,
            )
            call.respond(HttpStatusCode.OK, response)
        }

        // Public (client_id), mints single-use 32-byte Ed25519 challenge nonce (60s TTL).
        post("/challenge") {
            val request = call.receive<ChallengeRequest>()
            val response = challengeService.createChallenge(request)
            call.respond(HttpStatusCode.OK, response)
        }

        // Public (Ed25519 signature over raw nonce bytes), mints fresh tokens.
        post("/verify") {
            val request = call.receive<VerifyChallengeRequest>()
            val response = challengeService.verifyChallenge(
                request = request,
                sourceIp = call.request.origin.remoteAddress,
            )
            call.respond(HttpStatusCode.OK, response)
        }

        // Bearer-authenticated, strictly self-revoking with NO request body -> 204 No Content.
        authenticateBearer(tokenService) {
            post("/revoke") {
                val client = call.authenticatedClient
                tokenService.revokeClient(
                    clientId = client.clientId,
                    sourceIp = call.request.origin.remoteAddress,
                    reason = "self_revoke",
                )
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
