package com.synkro.server.core.server.contract

import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Canonical Location Monitoring DTOs strictly conforming to
 * `shared/schemas/location.schema.json` and `shared/contracts/openapi.yaml` (`contracts-v1.0.0`, Task S-17).
 */
@Serializable
enum class LocationAccuracyMode {
    @SerialName("balanced")
    BALANCED,

    @SerialName("high_accuracy")
    HIGH_ACCURACY,
}

@Serializable
enum class LocationProvider {
    @SerialName("gps")
    GPS,

    @SerialName("network")
    NETWORK,

    @SerialName("fused")
    FUSED,

    @SerialName("passive")
    PASSIVE,

    @SerialName("unknown")
    UNKNOWN,
}

@Serializable
enum class LocationEngineType {
    @SerialName("framework_location_manager")
    FRAMEWORK_LOCATION_MANAGER,

    @SerialName("gms_fused")
    GMS_FUSED,
}

@Serializable
enum class LocationStateReason {
    @SerialName("updated_by_client")
    UPDATED_BY_CLIENT,

    @SerialName("paused_by_owner_notification")
    PAUSED_BY_OWNER_NOTIFICATION,

    @SerialName("gps_disabled")
    GPS_DISABLED,

    @SerialName("permission_revoked")
    PERMISSION_REVOKED,

    @SerialName("battery_saver_paused")
    BATTERY_SAVER_PAUSED,
}

@Serializable
data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    @SerialName("accuracy_meters")
    val accuracyMeters: Double,
    @SerialName("altitude_meters")
    val altitudeMeters: Double? = null,
    @SerialName("speed_mps")
    val speedMps: Double? = null,
    @SerialName("bearing_deg")
    val bearingDeg: Double? = null,
    val provider: LocationProvider,
    @SerialName("is_mock")
    val isMock: Boolean = false,
    @SerialName("acquired_at")
    val acquiredAt: String,
) {
    fun validate() {
        val invalidFields = mutableListOf<String>()
        if (latitude !in -90.0..90.0 || latitude.isNaN()) invalidFields.add("latitude")
        if (longitude !in -180.0..180.0 || longitude.isNaN()) invalidFields.add("longitude")
        if (accuracyMeters < 0.0 || accuracyMeters.isNaN()) invalidFields.add("accuracy_meters")
        if (speedMps != null && (speedMps < 0.0 || speedMps.isNaN())) invalidFields.add("speed_mps")
        if (bearingDeg != null && (bearingDeg !in 0.0..360.0 || bearingDeg.isNaN())) invalidFields.add("bearing_deg")
        if (invalidFields.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Invalid location fix: ${invalidFields.joinToString(", ")}.",
                details = buildJsonObject {
                    put(
                        "fields",
                        buildJsonArray { invalidFields.forEach { add(JsonPrimitive(it)) } },
                    )
                },
                retryable = false,
            )
        }
    }
}

@Serializable
data class UpdateLocationConfigRequest(
    val enabled: Boolean,
    @SerialName("interval_seconds")
    val intervalSeconds: Int,
    val accuracy: LocationAccuracyMode,
) {
    fun validate() {
        if (intervalSeconds !in ALLOWED_INTERVAL_SECONDS) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "interval_seconds must be one of 60, 300, 900, or 3600.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { add(JsonPrimitive("interval_seconds")) })
                },
                retryable = false,
            )
        }
    }

    companion object {
        val ALLOWED_INTERVAL_SECONDS: Set<Int> = setOf(60, 300, 900, 3600)
    }
}

@Serializable
data class LocationConfig(
    val enabled: Boolean,
    @SerialName("interval_seconds")
    val intervalSeconds: Int,
    val accuracy: LocationAccuracyMode,
    @SerialName("active_engine")
    val activeEngine: LocationEngineType,
    @SerialName("paused_by_owner")
    val pausedByOwner: Boolean,
)

@Serializable
data class LocationHistoryResponse(
    val items: List<LocationFix>,
    @SerialName("next_cursor")
    val nextCursor: String? = null,
    @SerialName("has_more")
    val hasMore: Boolean,
)

@Serializable
data class LocationStateEvent(
    val enabled: Boolean,
    val reason: LocationStateReason,
)
