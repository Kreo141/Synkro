package com.synkro.server.core.server.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

private val ERROR_CODE_REGEX = Regex("^[A-Z0-9_]+$")

/**
 * Canonical DTOs matching shared/schemas/common.schema.json (contracts-v1.0.0).
 */
@Serializable
data class ErrorEnvelope(
    val error: ErrorBody,
) {
    fun validate(): List<String> = error.validate()
}

@Serializable
enum class ErrorCategory {
    @SerialName("auth")
    AUTH,

    @SerialName("permission")
    PERMISSION,

    @SerialName("privilege")
    PRIVILEGE,

    @SerialName("validation")
    VALIDATION,

    @SerialName("not_found")
    NOT_FOUND,

    @SerialName("conflict")
    CONFLICT,

    @SerialName("rate_limit")
    RATE_LIMIT,

    @SerialName("platform_limit")
    PLATFORM_LIMIT,

    @SerialName("network")
    NETWORK,

    @SerialName("internal")
    INTERNAL,
}

@Serializable
data class ErrorBody(
    val code: String,
    val category: ErrorCategory,
    val message: String,
    val details: JsonObject = JsonObject(emptyMap()),
    val retryable: Boolean,
    @SerialName("retry_after_ms")
    val retryAfterMs: Long? = null,
    val remediation: String? = null,
    @SerialName("request_id")
    val requestId: String,
    val timestamp: String,
) {
    fun validate(): List<String> = buildList {
        if (!ERROR_CODE_REGEX.matches(code)) {
            add("error.code '$code' violates pattern ${ERROR_CODE_REGEX.pattern}")
        }
        if (retryAfterMs != null && retryAfterMs < 0L) {
            add("error.retry_after_ms must be >= 0")
        }
        if (requestId.isBlank()) {
            add("error.request_id must not be blank")
        }
        if (timestamp.isBlank()) {
            add("error.timestamp must not be blank")
        }
    }
}

@Serializable
enum class HealthStatus {
    @SerialName("ok")
    OK,

    @SerialName("degraded")
    DEGRADED,
}

@Serializable
data class HealthResponse(
    val status: HealthStatus,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("server_version")
    val serverVersion: String,
    @SerialName("contract_version")
    val contractVersion: String,
    @SerialName("supported_major_versions")
    val supportedMajorVersions: List<Int>,
) {
    fun validate(): List<String> = buildList {
        if (supportedMajorVersions.any { it < 1 }) {
            add("supported_major_versions entries must be >= 1")
        }
    }
}

@Serializable
enum class ClientOs {
    @SerialName("linux")
    LINUX,

    @SerialName("windows")
    WINDOWS,
}

@Serializable
data class PairRequest(
    @SerialName("pairing_code")
    val pairingCode: String,
    @SerialName("client_name")
    val clientName: String,
    @SerialName("client_os")
    val clientOs: ClientOs,
    @SerialName("client_public_key")
    val clientPublicKey: String,
) {
    fun validate(): List<String> = buildList {
        if (pairingCode.length !in 8..64) {
            add("pairing_code length must be in 8..64")
        }
        if (clientName.length !in 1..128) {
            add("client_name length must be in 1..128")
        }
        if (clientPublicKey.isBlank()) {
            add("client_public_key must not be blank")
        }
    }
}

@Serializable
data class PairResponse(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("device_name")
    val deviceName: String,
    @SerialName("client_id")
    val clientId: String,
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("expires_in_seconds")
    val expiresInSeconds: Int,
    @SerialName("spki_sha256")
    val spkiSha256: String,
) {
    fun validate(): List<String> = buildList {
        if (expiresInSeconds < 60) {
            add("expires_in_seconds must be >= 60")
        }
    }
}

@Serializable
data class TokenRefreshRequest(
    @SerialName("client_id")
    val clientId: String,
    @SerialName("refresh_token")
    val refreshToken: String,
)

@Serializable
data class TokenRefreshResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("expires_in_seconds")
    val expiresInSeconds: Int,
) {
    fun validate(): List<String> = buildList {
        if (expiresInSeconds < 60) {
            add("expires_in_seconds must be >= 60")
        }
    }
}

@Serializable
data class ChallengeRequest(
    @SerialName("client_id")
    val clientId: String,
)

@Serializable
data class ChallengeResponse(
    @SerialName("challenge_id")
    val challengeId: String,
    @SerialName("nonce_b64url")
    val nonceB64Url: String,
    @SerialName("expires_at")
    val expiresAt: String,
)

@Serializable
data class VerifyChallengeRequest(
    @SerialName("client_id")
    val clientId: String,
    @SerialName("challenge_id")
    val challengeId: String,
    @SerialName("signature_b64url")
    val signatureB64Url: String,
)
