package com.synkro.server.core.server.auth

import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.PairResponse
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID

data class PairingWindowState(
    val pairingCode: String,
    val openedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
)

/**
 * Out-of-band pairing manager implementing contracts-v1.0.0 security controls (Task S-04):
 * - Opt-in 5-minute pairing window (disabled by default -> 403 PAIRING_DISABLED)
 * - 8-char Base32 code verified in constant time
 * - Max 5 failed attempts per 15 minutes -> 429 PAIRING_LOCKED
 * - Blocking owner approval (up to 60s) -> 201 PairResponse, 403 PAIRING_REJECTED, 408 PAIRING_TIMEOUT
 */
class PairingService(
    private val deviceId: String,
    private val deviceName: String,
    private val spkiSha256Provider: () -> String,
    private val pairedClientRepository: PairedClientRepository,
    private val tokenService: TokenService,
    private val auditLogRepository: AuditLogRepository,
    private val approvalHandler: PairingApprovalHandler,
    private val clock: Clock = Clock.systemUTC(),
    private val defaultWindowTtlMs: Long = DEFAULT_WINDOW_TTL_MS,
    private val approvalTimeoutMs: Long = DEFAULT_APPROVAL_TIMEOUT_MS,
    private val maxFailedAttempts: Int = DEFAULT_MAX_FAILED_ATTEMPTS,
    private val lockoutDurationMs: Long = DEFAULT_LOCKOUT_DURATION_MS,
) {
    private val stateLock = Any()
    private var activeWindow: PairingWindowState? = null
    private val failedAttemptsEpochMs = ArrayDeque<Long>()
    private var lockedUntilEpochMs: Long = 0L

    fun openPairingWindow(ttlMs: Long = defaultWindowTtlMs): PairingWindowState = synchronized(stateLock) {
        val nowMs = clock.millis()
        val window = PairingWindowState(
            pairingCode = AuthCrypto.randomBase32Code(8),
            openedAtEpochMs = nowMs,
            expiresAtEpochMs = nowMs + ttlMs,
        )
        activeWindow = window
        window
    }

    fun closePairingWindow() = synchronized(stateLock) {
        activeWindow = null
    }

    fun currentWindow(): PairingWindowState? = synchronized(stateLock) {
        val window = activeWindow ?: return@synchronized null
        if (clock.millis() > window.expiresAtEpochMs) null else window
    }

    suspend fun completePairing(
        request: PairRequest,
        sourceIp: String? = null,
    ): PairResponse {
        val violations = request.validate().toMutableList()
        if (!Ed25519Verifier.isValidPublicKey(request.clientPublicKey)) {
            violations.add("client_public_key must be a valid base64url 32-byte Ed25519 public key")
        }
        if (violations.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Pairing request failed schema validation.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { violations.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                },
                retryable = false,
            )
        }

        val nowMs = clock.millis()
        val window = synchronized(stateLock) {
            pruneOldFailuresLocked(nowMs)
            if (lockedUntilEpochMs > nowMs) {
                val retryAfter = lockedUntilEpochMs - nowMs
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.TooManyRequests,
                    code = ErrorCodes.PAIRING_LOCKED,
                    category = ErrorCategory.AUTH,
                    message = "Pairing is temporarily locked due to too many failed attempts.",
                    retryable = true,
                    retryAfterMs = retryAfter,
                    remediation = "Wait for the cooldown window to expire or review recent alerts on the Android device.",
                )
            }
            activeWindow
        }

        if (window == null) {
            recordAudit(
                nowMs = nowMs,
                clientId = null,
                clientName = request.clientName,
                sourceIp = sourceIp,
                action = "auth.pair",
                targetSummary = "pairing window closed",
                outcome = AuditOutcome.DENIED,
            )
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PAIRING_DISABLED,
                category = ErrorCategory.AUTH,
                message = "Pairing window is not currently open on the Android device.",
                retryable = false,
                remediation = "Open Synkro on Android and tap 'Pair New Device' to start a 5-minute pairing window.",
            )
        }

        if (nowMs > window.expiresAtEpochMs) {
            synchronized(stateLock) { activeWindow = null }
            recordAudit(
                nowMs = nowMs,
                clientId = null,
                clientName = request.clientName,
                sourceIp = sourceIp,
                action = "auth.pair",
                targetSummary = "pairing window expired",
                outcome = AuditOutcome.DENIED,
            )
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Gone,
                code = ErrorCodes.PAIRING_CODE_EXPIRED,
                category = ErrorCategory.AUTH,
                message = "The pairing code has expired.",
                retryable = false,
                remediation = "Generate a new pairing code in the Synkro Android app.",
            )
        }

        val codeMatches = AuthCrypto.constantTimeEquals(
            window.pairingCode,
            request.pairingCode.trim(),
        )
        if (!codeMatches) {
            val lockedRetryMs = synchronized(stateLock) {
                pruneOldFailuresLocked(nowMs)
                failedAttemptsEpochMs.addLast(nowMs)
                if (failedAttemptsEpochMs.size >= maxFailedAttempts) {
                    lockedUntilEpochMs = nowMs + lockoutDurationMs
                    activeWindow = null
                    lockoutDurationMs
                } else {
                    null
                }
            }
            recordAudit(
                nowMs = nowMs,
                clientId = null,
                clientName = request.clientName,
                sourceIp = sourceIp,
                action = "auth.pair.invalid_code",
                targetSummary = if (lockedRetryMs != null) "lockout triggered after $maxFailedAttempts failures" else "invalid pairing code",
                outcome = AuditOutcome.DENIED,
            )
            if (lockedRetryMs != null) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.TooManyRequests,
                    code = ErrorCodes.PAIRING_LOCKED,
                    category = ErrorCategory.AUTH,
                    message = "Too many failed pairing attempts; pairing has been temporarily locked.",
                    retryable = true,
                    retryAfterMs = lockedRetryMs,
                    remediation = "Wait 15 minutes before reopening a pairing window on Android.",
                )
            }
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Unauthorized,
                code = ErrorCodes.PAIRING_CODE_INVALID,
                category = ErrorCategory.AUTH,
                message = "Invalid pairing code.",
                retryable = false,
            )
        }

        val pubKeyFingerprint = AuthCrypto.sha256Hex(request.clientPublicKey).take(16)
        val decision = withTimeoutOrNull(approvalTimeoutMs) {
            approvalHandler.requestApproval(
                PendingPairingApproval(
                    clientName = request.clientName,
                    clientOs = request.clientOs,
                    sourceIp = sourceIp,
                    clientPublicKeyFingerprint = pubKeyFingerprint,
                ),
            )
        }

        val decisionTimeMs = clock.millis()
        when (decision) {
            null -> {
                recordAudit(
                    nowMs = decisionTimeMs,
                    clientId = null,
                    clientName = request.clientName,
                    sourceIp = sourceIp,
                    action = "auth.pair.timeout",
                    targetSummary = "owner approval timed out after ${approvalTimeoutMs}ms",
                    outcome = AuditOutcome.FAILED,
                )
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.RequestTimeout,
                    code = ErrorCodes.PAIRING_TIMEOUT,
                    category = ErrorCategory.AUTH,
                    message = "Device owner did not respond to the pairing approval prompt within 60 seconds.",
                    retryable = true,
                    remediation = "Retry pairing and tap 'Approve' on the Android device prompt.",
                )
            }

            PairingApprovalDecision.DENIED -> {
                recordAudit(
                    nowMs = decisionTimeMs,
                    clientId = null,
                    clientName = request.clientName,
                    sourceIp = sourceIp,
                    action = "auth.pair.rejected",
                    targetSummary = "owner denied pairing request",
                    outcome = AuditOutcome.DENIED,
                )
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.Forbidden,
                    code = ErrorCodes.PAIRING_REJECTED,
                    category = ErrorCategory.AUTH,
                    message = "Device owner denied the pairing request.",
                    retryable = false,
                )
            }

            PairingApprovalDecision.APPROVED -> {
                val clientId = "cli_${UUID.randomUUID().toString().replace("-", "")}"
                val record = PairedClientRecord(
                    clientId = clientId,
                    clientName = request.clientName,
                    clientOs = request.clientOs,
                    clientPublicKeyB64Url = request.clientPublicKey,
                    scopes = DEFAULT_CLIENT_SCOPES,
                    createdAtEpochMs = decisionTimeMs,
                    revokedAtEpochMs = null,
                    lastSeenAtEpochMs = decisionTimeMs,
                )
                pairedClientRepository.insert(record)
                val tokens = tokenService.issueInitialTokenPair(record)

                synchronized(stateLock) {
                    activeWindow = null
                    failedAttemptsEpochMs.clear()
                }

                recordAudit(
                    nowMs = decisionTimeMs,
                    clientId = clientId,
                    clientName = request.clientName,
                    sourceIp = sourceIp,
                    action = "auth.pair.approved",
                    targetSummary = "os=${request.clientOs.name.lowercase()} key_fp=$pubKeyFingerprint",
                    outcome = AuditOutcome.ALLOWED,
                )

                return PairResponse(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    clientId = clientId,
                    accessToken = tokens.accessToken,
                    refreshToken = tokens.refreshToken,
                    expiresInSeconds = tokens.expiresInSeconds,
                    spkiSha256 = spkiSha256Provider(),
                )
            }
        }
    }

    private fun pruneOldFailuresLocked(nowMs: Long) {
        val cutoff = nowMs - lockoutDurationMs
        while (failedAttemptsEpochMs.isNotEmpty() && failedAttemptsEpochMs.first() < cutoff) {
            failedAttemptsEpochMs.removeFirst()
        }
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
        const val DEFAULT_WINDOW_TTL_MS: Long = 5L * 60L * 1000L
        const val DEFAULT_APPROVAL_TIMEOUT_MS: Long = 60L * 1000L
        const val DEFAULT_MAX_FAILED_ATTEMPTS: Int = 5
        const val DEFAULT_LOCKOUT_DURATION_MS: Long = 15L * 60L * 1000L

        val DEFAULT_CLIENT_SCOPES: List<String> = listOf(
            "device:read",
            "stream",
            "notifications",
            "sms",
            "commands",
            "location",
            "files",
            "connectivity",
            "battery",
        )
    }
}
