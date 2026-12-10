package com.synkro.server.core.server.auth

import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.util.AttributeKey

val AuthenticatedClientKey: AttributeKey<AuthenticatedClient> =
    AttributeKey("SynkroAuthenticatedClient")

val ApplicationCall.authenticatedClient: AuthenticatedClient
    get() = attributes[AuthenticatedClientKey]

class BearerAuthConfig {
    lateinit var tokenService: TokenService
}

/**
 * Route-scoped Ktor Bearer authentication plugin (Task S-04).
 * Maps missing/invalid/expired/revoked credentials to canonical SynkroApiException codes:
 * - 401 AUTH_REQUIRED
 * - 401 TOKEN_INVALID
 * - 401 TOKEN_EXPIRED
 * - 403 CLIENT_REVOKED
 */
val SynkroBearerAuth = createRouteScopedPlugin(
    name = "SynkroBearerAuth",
    createConfiguration = ::BearerAuthConfig,
) {
    val tokenService = pluginConfig.tokenService

    onCall { call ->
        val authHeader = call.request.headers[HttpHeaders.Authorization]
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.Unauthorized,
                code = ErrorCodes.AUTH_REQUIRED,
                category = ErrorCategory.AUTH,
                message = "Authorization Bearer token is required.",
                retryable = false,
            )

        val trimmed = authHeader.trim()
        if (!trimmed.startsWith("Bearer ", ignoreCase = true)) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Unauthorized,
                code = ErrorCodes.TOKEN_INVALID,
                category = ErrorCategory.AUTH,
                message = "Authorization header must use Bearer scheme.",
                retryable = false,
            )
        }

        val token = trimmed.substring(7).trim()
        if (token.isEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Unauthorized,
                code = ErrorCodes.AUTH_REQUIRED,
                category = ErrorCategory.AUTH,
                message = "Bearer token must not be empty.",
                retryable = false,
            )
        }

        val authenticated = tokenService.verifyAccessToken(token)
        call.attributes.put(AuthenticatedClientKey, authenticated)
    }
}

fun Route.authenticateBearer(
    tokenService: TokenService,
    build: Route.() -> Unit,
): Route {
    val authenticatedRoute = createChild(object : RouteSelector() {
        override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
            RouteSelectorEvaluation.Transparent
    })
    authenticatedRoute.install(SynkroBearerAuth) {
        this.tokenService = tokenService
    }
    authenticatedRoute.build()
    return authenticatedRoute
}
