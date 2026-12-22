package com.synkro.server.core.server.http

import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.SynkroJson
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.util.Base64

/**
 * Opaque URL-safe base64url cursor codec (`{"offset": N}`) matching the canonical
 * fixtures in `shared/fixtures/json/valid/sms-conversations.json` (`eyJvZmZzZXQiOjUwfQ`).
 */
object CursorCodec {
    @Serializable
    private data class OffsetCursor(
        val offset: Int,
    )

    fun encodeOffset(offset: Int): String {
        require(offset >= 0) { "Cursor offset must be >= 0" }
        val json = SynkroJson.instance.encodeToString(OffsetCursor(offset))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    fun decodeOffset(cursor: String?): Int {
        if (cursor.isNullOrBlank()) return 0
        return try {
            val bytes = Base64.getUrlDecoder().decode(cursor.trim())
            val parsed = SynkroJson.instance.decodeFromString<OffsetCursor>(String(bytes, Charsets.UTF_8))
            if (parsed.offset < 0) throw IllegalArgumentException("Negative offset")
            parsed.offset
        } catch (_: Exception) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Invalid pagination cursor.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { add(JsonPrimitive("cursor")) })
                },
                retryable = false,
            )
        }
    }

    fun parseLimit(raw: String?, defaultLimit: Int = 50, maxLimit: Int = 500): Int {
        if (raw.isNullOrBlank()) return defaultLimit
        val parsed = raw.toIntOrNull()
        if (parsed == null || parsed !in 1..maxLimit) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Query parameter 'limit' must be an integer between 1 and $maxLimit.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { add(JsonPrimitive("limit")) })
                },
                retryable = false,
            )
        }
        return parsed
    }
}
