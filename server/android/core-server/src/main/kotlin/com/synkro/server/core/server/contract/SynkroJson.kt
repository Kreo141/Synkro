package com.synkro.server.core.server.contract

import kotlinx.serialization.json.Json

/**
 * Canonical REST JSON serializer configured per shared/contracts/VERSIONING.md (Postel's Law):
 * - ignoreUnknownKeys = true for forward-compatible minor contract additions
 * - encodeDefaults = true to emit required fields with defaults (e.g., empty details object)
 * - explicitNulls = true to match canonical nullable schema properties and fixtures
 */
object SynkroJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        isLenient = false
    }
}
