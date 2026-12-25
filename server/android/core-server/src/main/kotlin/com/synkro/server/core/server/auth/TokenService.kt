package com.synkro.server.core.server.auth

import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.TokenRefreshRequest
import com.synkro.server.core.server.contract.TokenRefreshResponse
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * ES256 JWT access token & rotating opaque refresh token manager (Task S-04).
 * Enforces 1h access JWT TTL, SHA-256 refresh token hashing, strict single-use rotation,
 * and automatic token-family revocation upon refresh token reuse detection.
 */
class TokenService(
    private val deviceId: String,
    private val signingKeyProvider: JwtSigningKeyProvider,
    private val pairedClientRepository: PairedClientRepository,
    private val refreshTokenRepository: RefreshTokenRepository,
    private val auditLogRepository: AuditLogRepository,
    private val revocationListener: SessionRevocationListener = SessionRevocationListener { },
    private val clock: Clock = Clock.systemUTC(),
    private val accessTokenTtlSeconds: Int = DEFAULT_ACCESS_TOKEN_TTL_SECONDS,
    private val refreshTokenTtlMs: Long = DEFAULT_REFRESH_TOKEN_TTL_MS,
) {
    private val json = SynkroJson.instance
    private val rotationMutex = Mutex()

    @Serializable
    private data class JwtHeader(
        val alg: String,
        val typ: String,
    )

    @Serializable
    private data class JwtClaims(
        val sub: String,
        val iss: String,
        val iat: Long,
        val exp: Long,
        val jti: String,
        val scopes: List<String>,
    )

    suspend fun issueInitialTokenPair(client: PairedClientRecord): TokenRefreshResponse {
        val nowMs = clock.millis()
        val accessToken = mintAccessToken(client, nowMs)
        val refreshToken = generateOpaqueRefreshToken()
        val family = RefreshTokenFamilyRecord(
            familyId = "rtf_${UUID.randomUUID().toString().replace("-", "")}",
            clientId = client.clientId,
            currentTokenHashHex = AuthCrypto.sha256Hex(refreshToken),
            previousTokenHashHex = null,
            issuedAtEpochMs = nowMs,
            expiresAtEpochMs = nowMs + refreshTokenTtlMs,
            revoked = false,
        )
        refreshTokenRepository.insert(family)
        return TokenRefreshResponse(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresInSeconds = accessTokenTtlSeconds,
        )
    }

    suspend fun verifyAccessToken(rawToken: String): AuthenticatedClient {
        val parts = rawToken.trim().split('.')
        if (parts.size != 3) {
            throw tokenInvalid("Malformed Bearer JWT.")
        }

        val headerBytes = AuthCrypto.decodeBase64Url(parts[0]) ?: throw tokenInvalid("Invalid JWT header encoding.")
        val payloadBytes = AuthCrypto.decodeBase64Url(parts[1]) ?: throw tokenInvalid("Invalid JWT payload encoding.")
        val sigBytes = AuthCrypto.decodeBase64Url(parts[2]) ?: throw tokenInvalid("Invalid JWT signature encoding.")

        val header = runCatching {
            json.decodeFromString<JwtHeader>(headerBytes.toString(Charsets.UTF_8))
        }.getOrNull() ?: throw tokenInvalid("Malformed JWT header JSON.")

        if (header.alg != JWT_ALG_ES256) {
            throw tokenInvalid("Unsupported JWT signing algorithm.")
        }

        val signingInput = "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII)
        if (!signingKeyProvider.verifyEs256(signingInput, sigBytes)) {
            throw tokenInvalid("JWT signature verification failed.")
        }

        val claims = runCatching {
            json.decodeFromString<JwtClaims>(payloadBytes.toString(Charsets.UTF_8))
        }.getOrNull() ?: throw tokenInvalid("Malformed JWT claims JSON.")

        if (claims.iss != deviceId) {
            throw tokenInvalid("JWT issuer mismatch.")
        }

        val nowEpochSeconds = clock.instant().epochSecond
        if (claims.exp <= nowEpochSeconds) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Unauthorized,
                code = ErrorCodes.TOKEN_EXPIRED,
                category = ErrorCategory.AUTH,
                message = "Access token has expired.",
                retryable = true,
                remediation = "Call POST /api/v1/auth/token with your refresh token to obtain a fresh access token.",
            )
        }

        val client = pairedClientRepository.findById(claims.sub)
        if (client == null || client.isRevoked) {
            throw clientRevoked()
        }

        pairedClientRepository.updateLastSeen(client.clientId, clock.millis())
        return AuthenticatedClient(
            clientId = client.clientId,
            clientName = client.clientName,
            scopes = claims.scopes,
            tokenId = claims.jti,
            expiresAtEpochSeconds = claims.exp,
        )
    }

    suspend fun rotateRefreshToken(
        request: TokenRefreshRequest,
        sourceIp: String? = null,
    ): TokenRefreshResponse = rotationMutex.withLock {
        val nowMs = clock.millis()
        val tokenHash = AuthCrypto.sha256Hex(request.refreshToken)

        // Compromise / replay detection: reuse of a previously rotated refresh token revokes the entire family.
        val reusedFamily = refreshTokenRepository.findByPreviousHash(tokenHash)
        if (reusedFamily != null) {
            refreshTokenRepository.revokeFamily(reusedFamily.familyId)
            recordAudit(
                nowMs = nowMs,
                clientId = reusedFamily.clientId,
                clientName = pairedClientRepository.findById(reusedFamily.clientId)?.clientName,
                sourceIp = sourceIp,
                action = "auth.token.reuse_detected",
                targetSummary = "family=${reusedFamily.familyId} revoked due to refresh token reuse",
                outcome = AuditOutcome.DENIED,
            )
            throw refreshTokenRevoked("Refresh token reuse detected; token family has been revoked.")
        }

        val family = refreshTokenRepository.findByCurrentHash(tokenHash)
        if (family == null || family.clientId != request.clientId) {
            recordAudit(
                nowMs = nowMs,
                clientId = request.clientId,
                clientName = null,
                sourceIp = sourceIp,
                action = "auth.token.refresh",
                targetSummary = "unknown refresh token",
                outcome = AuditOutcome.DENIED,
            )
            throw refreshTokenRevoked("Refresh token is invalid or revoked.")
        }

        val client = pairedClientRepository.findById(family.clientId)
        if (client == null || client.isRevoked) {
            throw clientRevoked()
        }

        if (family.revoked || nowMs >= family.expiresAtEpochMs) {
            recordAudit(
                nowMs = nowMs,
                clientId = client.clientId,
                clientName = client.clientName,
                sourceIp = sourceIp,
                action = "auth.token.refresh",
                targetSummary = "family=${family.familyId} expired_or_revoked",
                outcome = AuditOutcome.DENIED,
            )
            throw refreshTokenRevoked("Refresh token has expired or been revoked.")
        }

        val nextRefreshToken = generateOpaqueRefreshToken()
        val nextHash = AuthCrypto.sha256Hex(nextRefreshToken)
        val rotated = refreshTokenRepository.rotate(
            familyId = family.familyId,
            newCurrentHashHex = nextHash,
            previousHashHex = tokenHash,
            issuedAtEpochMs = nowMs,
            expiresAtEpochMs = nowMs + refreshTokenTtlMs,
        )
        if (!rotated) {
            refreshTokenRepository.revokeFamily(family.familyId)
            recordAudit(
                nowMs = nowMs,
                clientId = client.clientId,
                clientName = client.clientName,
                sourceIp = sourceIp,
                action = "auth.token.reuse_detected",
                targetSummary = "family=${family.familyId} revoked due to concurrent refresh token rotation",
                outcome = AuditOutcome.DENIED,
            )
            throw refreshTokenRevoked("Refresh token reuse detected; token family has been revoked.")
        }

        val nextAccessToken = mintAccessToken(client, nowMs)
        pairedClientRepository.updateLastSeen(client.clientId, nowMs)
        recordAudit(
            nowMs = nowMs,
            clientId = client.clientId,
            clientName = client.clientName,
            sourceIp = sourceIp,
            action = "auth.token.refresh",
            targetSummary = "family=${family.familyId} rotated",
            outcome = AuditOutcome.ALLOWED,
        )

        TokenRefreshResponse(
            accessToken = nextAccessToken,
            refreshToken = nextRefreshToken,
            expiresInSeconds = accessTokenTtlSeconds,
        )
    }

    suspend fun revokeClient(
        clientId: String,
        sourceIp: String? = null,
        reason: String = "self_revoke",
    ) {
        val nowMs = clock.millis()
        val client = pairedClientRepository.findById(clientId)
        pairedClientRepository.markRevoked(clientId, nowMs)
        refreshTokenRepository.revokeAllForClient(clientId)
        recordAudit(
            nowMs = nowMs,
            clientId = clientId,
            clientName = client?.clientName,
            sourceIp = sourceIp,
            action = "auth.revoke",
            targetSummary = "reason=$reason",
            outcome = AuditOutcome.ALLOWED,
        )
        revocationListener.onClientRevoked(clientId)
    }

    private fun mintAccessToken(client: PairedClientRecord, nowMs: Long): String {
        val iat = nowMs / 1000L
        val exp = iat + accessTokenTtlSeconds.toLong()
        val headerJson = json.encodeToString(JwtHeader(alg = JWT_ALG_ES256, typ = "JWT"))
        val claimsJson = json.encodeToString(
            JwtClaims(
                sub = client.clientId,
                iss = deviceId,
                iat = iat,
                exp = exp,
                jti = "jwt_${UUID.randomUUID().toString().replace("-", "")}",
                scopes = client.scopes,
            ),
        )
        val encodedHeader = AuthCrypto.encodeBase64Url(headerJson.toByteArray(Charsets.UTF_8))
        val encodedClaims = AuthCrypto.encodeBase64Url(claimsJson.toByteArray(Charsets.UTF_8))
        val signingInput = "$encodedHeader.$encodedClaims"
        val signature = signingKeyProvider.signEs256(signingInput.toByteArray(Charsets.US_ASCII))
        val encodedSig = AuthCrypto.encodeBase64Url(signature)
        return "$signingInput.$encodedSig"
    }

    private fun generateOpaqueRefreshToken(): String = "rt_${AuthCrypto.randomBase64Url(32)}"

    private suspend fun recordAudit(
        nowMs: Long,
        clientId: String?,
        clientName: String?,
        sourceIp: String?,
        action: String,
        targetSummary: String,
        outcome: AuditOutcome,
    ) {
        auditLogRepository.record(
            AuditLogEntry(
                timestampUtc = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(nowMs)),
                timestampEpochMs = nowMs,
                clientId = clientId,
                clientName = clientName,
                sourceIp = sourceIp,
                category = "auth",
                action = action,
                targetSummary = AuditLogRedactor.sanitize(targetSummary),
                outcome = outcome,
            ),
        )
    }

    private fun tokenInvalid(message: String): SynkroApiException = SynkroApiException(
        httpStatus = HttpStatusCode.Unauthorized,
        code = ErrorCodes.TOKEN_INVALID,
        category = ErrorCategory.AUTH,
        message = message,
        retryable = false,
    )

    private fun refreshTokenRevoked(message: String): SynkroApiException = SynkroApiException(
        httpStatus = HttpStatusCode.Unauthorized,
        code = ErrorCodes.REFRESH_TOKEN_REVOKED,
        category = ErrorCategory.AUTH,
        message = message,
        retryable = false,
        remediation = "Re-authenticate using Ed25519 challenge-response (/api/v1/auth/challenge) or re-pair this client.",
    )

    private fun clientRevoked(): SynkroApiException = SynkroApiException(
        httpStatus = HttpStatusCode.Forbidden,
        code = ErrorCodes.CLIENT_REVOKED,
        category = ErrorCategory.AUTH,
        message = "This client has been revoked on the Android device.",
        retryable = false,
        remediation = "Re-pair this desktop client from the Synkro Android companion app.",
    )

    companion object {
        const val JWT_ALG_ES256: String = "ES256"
        const val DEFAULT_ACCESS_TOKEN_TTL_SECONDS: Int = 3600
        const val DEFAULT_REFRESH_TOKEN_TTL_MS: Long = 30L * 24L * 60L * 60L * 1000L
    }
}
