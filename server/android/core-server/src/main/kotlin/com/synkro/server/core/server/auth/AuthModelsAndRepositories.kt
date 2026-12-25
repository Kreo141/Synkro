package com.synkro.server.core.server.auth

import com.synkro.server.core.server.contract.ClientOs

data class PairedClientRecord(
    val clientId: String,
    val clientName: String,
    val clientOs: ClientOs,
    val clientPublicKeyB64Url: String,
    val scopes: List<String>,
    val createdAtEpochMs: Long,
    val revokedAtEpochMs: Long? = null,
    val lastSeenAtEpochMs: Long? = null,
) {
    val isRevoked: Boolean
        get() = revokedAtEpochMs != null
}

data class RefreshTokenFamilyRecord(
    val familyId: String,
    val clientId: String,
    val currentTokenHashHex: String,
    val previousTokenHashHex: String? = null,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val revoked: Boolean = false,
)

enum class AuditOutcome(val wireValue: String) {
    ALLOWED("allowed"),
    DENIED("denied"),
    FAILED("failed"),
}

data class AuditLogEntry(
    val id: Long = 0L,
    val timestampUtc: String,
    val timestampEpochMs: Long,
    val clientId: String?,
    val clientName: String?,
    val sourceIp: String?,
    val category: String,
    val action: String,
    val targetSummary: String,
    val outcome: AuditOutcome,
)

/**
 * Redacts sensitive fields (tokens, passwords, SMS bodies, pairing codes, private keys)
 * before persisting audit log entries per docs/SECURITY.md Section 4.2.
 */
object AuditLogRedactor {
    private val SENSITIVE_KEY_PATTERN = Regex(
        pattern = """(?i)(password|passwd|secret|access_token|refresh_token|stream_token|token|authorization|pairing_code|private_key|signature|sms_body|reply_text)\s*([=:])\s*("[^"]*"|'[^']*'|[^\s,;}]+)""",
    )
    private const val MAX_SUMMARY_LENGTH = 512

    fun sanitize(raw: String): String {
        val redacted = SENSITIVE_KEY_PATTERN.replace(raw) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}[REDACTED]"
        }
        return if (redacted.length > MAX_SUMMARY_LENGTH) {
            redacted.take(MAX_SUMMARY_LENGTH) + "..."
        } else {
            redacted
        }
    }
}

interface PairedClientRepository {
    suspend fun findById(clientId: String): PairedClientRecord?
    suspend fun listActive(): List<PairedClientRecord>
    suspend fun insert(record: PairedClientRecord)
    suspend fun markRevoked(clientId: String, revokedAtEpochMs: Long)
    suspend fun updateLastSeen(clientId: String, lastSeenAtEpochMs: Long)
}

interface RefreshTokenRepository {
    suspend fun findByCurrentHash(tokenHashHex: String): RefreshTokenFamilyRecord?
    suspend fun findByPreviousHash(tokenHashHex: String): RefreshTokenFamilyRecord?
    suspend fun insert(record: RefreshTokenFamilyRecord)
    /**
     * Atomically rotates the refresh token family only if [previousHashHex] still matches the
     * current token hash and the family has not been revoked. Returns `true` if rotated, `false`
     * if a concurrent rotation or revocation won the race.
     */
    suspend fun rotate(
        familyId: String,
        newCurrentHashHex: String,
        previousHashHex: String,
        issuedAtEpochMs: Long,
        expiresAtEpochMs: Long,
    ): Boolean
    suspend fun revokeFamily(familyId: String)
    suspend fun revokeAllForClient(clientId: String)
}

interface AuditLogRepository {
    suspend fun record(entry: AuditLogEntry)
    suspend fun recent(limit: Int = 100): List<AuditLogEntry>
    suspend fun pruneOlderThan(cutoffEpochMs: Long): Int
}

/**
 * Callback invoked when a client is revoked (self-revoked via POST /api/v1/auth/revoke or
 * owner-revoked on Android) so active WebSocket / stream sockets terminate immediately.
 */
fun interface SessionRevocationListener {
    suspend fun onClientRevoked(clientId: String)
}

data class PendingPairingApproval(
    val clientName: String,
    val clientOs: ClientOs,
    val sourceIp: String?,
    val clientPublicKeyFingerprint: String,
)

enum class PairingApprovalDecision {
    APPROVED,
    DENIED,
}

/**
 * On-device owner approval hook invoked during POST /api/v1/auth/pair (long-polled up to 60s).
 */
fun interface PairingApprovalHandler {
    suspend fun requestApproval(pending: PendingPairingApproval): PairingApprovalDecision
}

data class AuthenticatedClient(
    val clientId: String,
    val clientName: String,
    val scopes: List<String>,
    val tokenId: String,
    val expiresAtEpochSeconds: Long,
)
