package com.synkro.server.core.server.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

private val VALID_ROTATIONS_DEG = setOf(0, 90, 180, 270)

/**
 * Canonical DTOs matching shared/schemas/device.schema.json (contracts-v1.0.0).
 */
@Serializable
enum class FeatureStatus {
    @SerialName("available")
    AVAILABLE,

    @SerialName("permission_required")
    PERMISSION_REQUIRED,

    @SerialName("privilege_required")
    PRIVILEGE_REQUIRED,

    @SerialName("disabled_by_owner")
    DISABLED_BY_OWNER,

    @SerialName("unsupported_on_os")
    UNSUPPORTED_ON_OS,
}

@Serializable
data class CapabilityEntry(
    val status: FeatureStatus,
    val degraded: Boolean,
    val details: JsonObject = JsonObject(emptyMap()),
    val remediation: String? = null,
)

@Serializable
data class DisplayMetrics(
    @SerialName("width_px")
    val widthPx: Int,
    @SerialName("height_px")
    val heightPx: Int,
    @SerialName("density_dpi")
    val densityDpi: Int,
    @SerialName("refresh_rate_hz")
    val refreshRateHz: Double,
    @SerialName("rotation_deg")
    val rotationDeg: Int,
) {
    fun validate(): List<String> = buildList {
        if (widthPx < 1) add("display.width_px must be >= 1")
        if (heightPx < 1) add("display.height_px must be >= 1")
        if (densityDpi < 72) add("display.density_dpi must be >= 72")
        if (refreshRateHz < 1.0) add("display.refresh_rate_hz must be >= 1")
        if (rotationDeg !in VALID_ROTATIONS_DEG) {
            add("display.rotation_deg=$rotationDeg must be one of $VALID_ROTATIONS_DEG")
        }
    }
}

@Serializable
data class DeviceStatus(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("device_name")
    val deviceName: String,
    val manufacturer: String,
    val model: String,
    @SerialName("android_release")
    val androidRelease: String,
    @SerialName("api_level")
    val apiLevel: Int,
    val display: DisplayMetrics,
    @SerialName("uptime_seconds")
    val uptimeSeconds: Long,
    @SerialName("server_version")
    val serverVersion: String,
    @SerialName("contract_version")
    val contractVersion: String,
    val timestamp: String,
) {
    fun validate(): List<String> = buildList {
        if (apiLevel < 29) add("api_level must be >= 29")
        if (uptimeSeconds < 0L) add("uptime_seconds must be >= 0")
        addAll(display.validate())
    }
}

@Serializable
data class FeatureCapabilities(
    @SerialName("screen_stream")
    val screenStream: CapabilityEntry,
    @SerialName("screen_input")
    val screenInput: CapabilityEntry,
    val notifications: CapabilityEntry,
    val sms: CapabilityEntry,
    val commands: CapabilityEntry,
    val location: CapabilityEntry,
    val files: CapabilityEntry,
    val connectivity: CapabilityEntry,
    val battery: CapabilityEntry,
)

@Serializable
data class CapabilitiesSnapshot(
    @SerialName("updated_at")
    val updatedAt: String,
    @SerialName("shizuku_active")
    val shizukuActive: Boolean,
    @SerialName("shizuku_authorized")
    val shizukuAuthorized: Boolean,
    val features: FeatureCapabilities,
)
