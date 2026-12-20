package com.synkro.server.core.server.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Battery monitoring & protection contract DTOs matching
 * shared/schemas/battery.schema.json (contracts-v1.0.0).
 */
@Serializable
enum class BatteryPlugSource {
    @SerialName("none")
    NONE,

    @SerialName("ac")
    AC,

    @SerialName("usb")
    USB,

    @SerialName("wireless")
    WIRELESS,

    @SerialName("dock")
    DOCK,

    @SerialName("unknown")
    UNKNOWN,
}

@Serializable
enum class BatteryHealth {
    @SerialName("good")
    GOOD,

    @SerialName("overheat")
    OVERHEAT,

    @SerialName("dead")
    DEAD,

    @SerialName("over_voltage")
    OVER_VOLTAGE,

    @SerialName("cold")
    COLD,

    @SerialName("unknown")
    UNKNOWN,
}

@Serializable
data class BatteryStatus(
    @SerialName("level_percent") val levelPercent: Int,
    @SerialName("is_charging") val isCharging: Boolean,
    @SerialName("plug_source") val plugSource: BatteryPlugSource,
    val health: BatteryHealth,
    @SerialName("temperature_c") val temperatureC: Double,
    @SerialName("voltage_mv") val voltageMv: Int,
    @SerialName("power_save_mode") val powerSaveMode: Boolean,
    @SerialName("updated_at") val updatedAt: String,
) {
    fun validate(): List<String> = buildList {
        if (levelPercent !in 0..100) {
            add("level_percent=$levelPercent must be in 0..100")
        }
        if (voltageMv < 0) {
            add("voltage_mv=$voltageMv must be >= 0")
        }
        if (temperatureC.isNaN() || temperatureC.isInfinite()) {
            add("temperature_c must be a finite number")
        }
        if (updatedAt.isBlank()) {
            add("updated_at must not be blank")
        }
    }
}

@Serializable
data class SynkroPowerSaveConfig(
    val enabled: Boolean = true,
    @SerialName("cap_stream_fps") val capStreamFps: Int = 15,
    @SerialName("cap_stream_max_dimension") val capStreamMaxDimension: Int = 720,
    @SerialName("pause_periodic_location") val pausePeriodicLocation: Boolean = true,
) {
    fun validate(): List<String> = buildList {
        if (capStreamFps !in 5..60) {
            add("synkro_power_save.cap_stream_fps=$capStreamFps must be in 5..60")
        }
        if (capStreamMaxDimension !in 480..1920) {
            add("synkro_power_save.cap_stream_max_dimension=$capStreamMaxDimension must be in 480..1920")
        }
    }
}

@Serializable
data class BatteryConfig(
    @SerialName("low_threshold_percent") val lowThresholdPercent: Int = 20,
    @SerialName("critical_threshold_percent") val criticalThresholdPercent: Int = 10,
    @SerialName("high_temp_celsius") val highTempCelsius: Double = 42.0,
    @SerialName("local_notification_enabled") val localNotificationEnabled: Boolean = true,
    @SerialName("synkro_power_save") val synkroPowerSave: SynkroPowerSaveConfig = SynkroPowerSaveConfig(),
) {
    fun validate(): List<String> = buildList {
        if (lowThresholdPercent !in 5..50) {
            add("low_threshold_percent=$lowThresholdPercent must be in 5..50")
        }
        if (criticalThresholdPercent !in 1..30) {
            add("critical_threshold_percent=$criticalThresholdPercent must be in 1..30")
        }
        if (criticalThresholdPercent >= lowThresholdPercent) {
            add("critical_threshold_percent=$criticalThresholdPercent must be strictly less than low_threshold_percent=$lowThresholdPercent")
        }
        if (highTempCelsius.isNaN() || highTempCelsius.isInfinite() || highTempCelsius < 35.0 || highTempCelsius > 60.0) {
            add("high_temp_celsius=$highTempCelsius must be in 35.0..60.0")
        }
        addAll(synkroPowerSave.validate())
    }
}

@Serializable
enum class BatteryAlertType {
    @SerialName("low")
    LOW,

    @SerialName("critical")
    CRITICAL,

    @SerialName("high_temperature")
    HIGH_TEMPERATURE,

    @SerialName("recovered")
    RECOVERED,
}

@Serializable
data class BatteryAlertEvent(
    @SerialName("alert_type") val alertType: BatteryAlertType,
    @SerialName("level_percent") val levelPercent: Int,
    @SerialName("temperature_c") val temperatureC: Double,
    @SerialName("power_save_applied") val powerSaveApplied: Boolean,
    @SerialName("triggered_at") val triggeredAt: String,
)
