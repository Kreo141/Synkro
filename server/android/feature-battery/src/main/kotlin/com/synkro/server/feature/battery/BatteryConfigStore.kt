package com.synkro.server.feature.battery

import android.content.Context
import android.content.SharedPreferences
import com.synkro.server.core.server.contract.BatteryConfig
import com.synkro.server.core.server.contract.SynkroPowerSaveConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistence abstraction for [BatteryConfig] (Task S-13).
 */
interface BatteryConfigStore {
    fun load(): BatteryConfig
    fun save(config: BatteryConfig)
}

class InMemoryBatteryConfigStore(
    initial: BatteryConfig = BatteryConfig(),
) : BatteryConfigStore {
    @Volatile
    private var current: BatteryConfig = initial

    override fun load(): BatteryConfig = current

    override fun save(config: BatteryConfig) {
        current = config
    }
}

@Singleton
class SharedPrefsBatteryConfigStore @Inject constructor(
    @ApplicationContext context: Context,
) : BatteryConfigStore {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    override fun load(): BatteryConfig {
        val defaults = BatteryConfig()
        val low = prefs.getInt(KEY_LOW_THRESHOLD, defaults.lowThresholdPercent)
        val critical = prefs.getInt(KEY_CRITICAL_THRESHOLD, defaults.criticalThresholdPercent)
        val highTemp = java.lang.Double.longBitsToDouble(
            prefs.getLong(KEY_HIGH_TEMP_BITS, java.lang.Double.doubleToRawLongBits(defaults.highTempCelsius)),
        )
        val localNotif = prefs.getBoolean(KEY_LOCAL_NOTIF, defaults.localNotificationEnabled)
        val powerSave = SynkroPowerSaveConfig(
            enabled = prefs.getBoolean(KEY_PS_ENABLED, defaults.synkroPowerSave.enabled),
            capStreamFps = prefs.getInt(KEY_PS_CAP_FPS, defaults.synkroPowerSave.capStreamFps),
            capStreamMaxDimension = prefs.getInt(KEY_PS_CAP_DIM, defaults.synkroPowerSave.capStreamMaxDimension),
            pausePeriodicLocation = prefs.getBoolean(KEY_PS_PAUSE_LOC, defaults.synkroPowerSave.pausePeriodicLocation),
        )
        val candidate = BatteryConfig(
            lowThresholdPercent = low,
            criticalThresholdPercent = critical,
            highTempCelsius = highTemp,
            localNotificationEnabled = localNotif,
            synkroPowerSave = powerSave,
        )
        return if (candidate.validate().isEmpty()) candidate else defaults
    }

    @Synchronized
    override fun save(config: BatteryConfig) {
        prefs.edit()
            .putInt(KEY_LOW_THRESHOLD, config.lowThresholdPercent)
            .putInt(KEY_CRITICAL_THRESHOLD, config.criticalThresholdPercent)
            .putLong(KEY_HIGH_TEMP_BITS, java.lang.Double.doubleToRawLongBits(config.highTempCelsius))
            .putBoolean(KEY_LOCAL_NOTIF, config.localNotificationEnabled)
            .putBoolean(KEY_PS_ENABLED, config.synkroPowerSave.enabled)
            .putInt(KEY_PS_CAP_FPS, config.synkroPowerSave.capStreamFps)
            .putInt(KEY_PS_CAP_DIM, config.synkroPowerSave.capStreamMaxDimension)
            .putBoolean(KEY_PS_PAUSE_LOC, config.synkroPowerSave.pausePeriodicLocation)
            .apply()
    }

    companion object {
        const val PREFS_NAME: String = "synkro_battery_config"
        private const val KEY_LOW_THRESHOLD = "low_threshold_percent"
        private const val KEY_CRITICAL_THRESHOLD = "critical_threshold_percent"
        private const val KEY_HIGH_TEMP_BITS = "high_temp_celsius_bits"
        private const val KEY_LOCAL_NOTIF = "local_notification_enabled"
        private const val KEY_PS_ENABLED = "ps_enabled"
        private const val KEY_PS_CAP_FPS = "ps_cap_stream_fps"
        private const val KEY_PS_CAP_DIM = "ps_cap_stream_max_dimension"
        private const val KEY_PS_PAUSE_LOC = "ps_pause_periodic_location"
    }
}
