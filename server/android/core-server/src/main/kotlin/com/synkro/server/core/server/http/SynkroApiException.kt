package com.synkro.server.core.server.http

import com.synkro.server.core.server.contract.ErrorBody
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorEnvelope
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject

/**
 * Canonical API exception mapped directly to Synkro's ErrorEnvelope (REST) and
 * ErrorBody payload (WebSocket error frames) per shared/contracts/ERROR_HANDLING.md.
 */
class SynkroApiException(
    val httpStatus: HttpStatusCode,
    val code: String,
    val category: ErrorCategory,
    override val message: String,
    val details: JsonObject = JsonObject(emptyMap()),
    val retryable: Boolean = false,
    val retryAfterMs: Long? = null,
    val remediation: String? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {

    fun toErrorBody(requestId: String, timestamp: String): ErrorBody = ErrorBody(
        code = code,
        category = category,
        message = message,
        details = details,
        retryable = retryable,
        retryAfterMs = retryAfterMs,
        remediation = remediation,
        requestId = requestId,
        timestamp = timestamp,
    )

    fun toErrorEnvelope(requestId: String, timestamp: String): ErrorEnvelope =
        ErrorEnvelope(error = toErrorBody(requestId = requestId, timestamp = timestamp))
}
