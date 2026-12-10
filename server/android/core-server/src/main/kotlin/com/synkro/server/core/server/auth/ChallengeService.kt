package com.synkro.server.core.server.auth

import com.synkro.server.core.server.contract.ChallengeRequest
import com.synkro.server.core.server.contract.ChallengeResponse
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.TokenRefreshResponse
import com.synkro.server.core.server.contract.VerifyChallengeRequest
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Ed25519 challenge-response re-authentication service (Task S-04):
 * - POST /api/v1/auth/challenge: issues single-use 32-byte random nonce (60s TTL)
 * - POST /api/v1/auth/verify: verifies client's Ed25519 signature over raw nonce bytes
 */
class ChallengeService(
    private val pairedClientRepository: PairedClientRepository,
    private val tokenService: TokenService,
    private val auditLogRepository: AuditLogRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val challengeTtlMs: Long = DEFAULT_CHALLENGE_TTL_MS,
) {
    private data class PendingChallenge(
        val challengeId: String,
        val clientId: String,
        val nonceBytes: ByteArray,
        val expiresAtEpochMs: Long,
    )

    private val pendingChallenges = ConcurrentHashMap<String, PendingChallenge>()

    suspend fun createChallenge(request: ChallengeRequest): ChallengeResponse {
        val nowMs = clock.millis()
        pruneExpired(nowMs)

        val client = pairedClientRepository.findById(request.clientId)
        if (client == null || client.isRevoked) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.CLIENT_REVOKED,
                category = ErrorCategory.AUTH,
                message = "Client is unknown or has been revoked.",
                retryable = false,
                remediation = "Re-pair this desktop client on the Android device.",
            )
        }

        val challengeId = "chg_${UUID.randomUUID().toString().replace("-", "")}"
        val nonceBytes = AuthCrypto.randomBytes(32)
        val expiresAtMs = nowMs + challengeTtlMs
        pendingChallenges[challengeId] = PendingChallenge(
            challengeId = challengeId,
            clientId = client.clientId,
            nonceBytes = nonceBytes,
            expiresAtEpochMs = expiresAtMs,
        )

        return ChallengeResponse(
            challengeId = challengeId,
            nonceB64Url = AuthCrypto.encodeBase64Url(nonceBytes),
            expiresAt = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(expiresAtMs)),
        )
    }

    suspend fun verifyChallenge(
        request: VerifyChallengeRequest,
        sourceIp: String? = null,
    ): TokenRefreshResponse {
        val nowMs = clock.millis()
        pruneExpired(nowMs)

        // Single-use atomic consumption prevents replay attacks.
        val challenge = pendingChallenges.remove(request.challengeId)
        if (challenge == null || challenge.clientId != request.clientId || nowMs > challenge.expiresAtEpochMs) {
            recordAudit(
                nowMs = nowMs,
                clientId = request.clientId,
                clientName = null,
                sourceIp = sourceIp,
                action = "auth.challenge.verify",
                targetSummary = "challenge expired or invalid",
                outcome = AuditOutcome.DENIED,
            )
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Unauthorized,
                code = ErrorCodes.TOKEN_INVALID,
                category = ErrorCategory.AUTH,
                message = "Challenge is invalid or has expired.",
                retryable = false,
            )
        }

        val client = pairedClientRepository.findById(request.clientId)
        if (client == null || client.isRevoked) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.CLIENT_REVOKED,
                category = ErrorCategory.AUTH,
                message = "Client has been revoked.",
                retryable = false,
            )
        }

        val valid = Ed25519Verifier.verify(
            encodedPublicKey = client.clientPublicKeyB64Url,
            messageBytes = challenge.nonceBytes,
            signatureB64Url = request.signatureB64Url,
        )
        if (!valid) {
            recordAudit(
                nowMs = nowMs,
                clientId = client.clientId,
                clientName = client.clientName,
                sourceIp = sourceIp,
                action = "auth.challenge.verify",
                targetSummary = "Ed25519 signature verification failed",
                outcome = AuditOutcome.DENIED,
            )
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Unauthorized,
                code = ErrorCodes.TOKEN_INVALID,
                category = ErrorCategory.AUTH,
                message = "Challenge signature verification failed.",
                retryable = false,
            )
        }

        val tokens = tokenService.issueInitialTokenPair(client)
        pairedClientRepository.updateLastSeen(client.clientId, nowMs)
        recordAudit(
            nowMs = nowMs,
            clientId = client.clientId,
            clientName = client.clientName,
            sourceIp = sourceIp,
            action = "auth.challenge.verify",
            targetSummary = "Ed25519 challenge verified",
            outcome = AuditOutcome.ALLOWED,
        )
        return tokens
    }

    private fun pruneExpired(nowMs: Long) {
        pendingChallenges.entries.removeIf { (_, pending) -> nowMs > pending.expiresAtEpochMs }
    }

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

    companion object {
        const val DEFAULT_CHALLENGE_TTL_MS: Long = 60L * 1000L
    }
}
