package com.synkro.server.feature.battery

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.contract.BatteryAlertEvent
import com.synkro.server.core.server.contract.BatteryAlertType
import com.synkro.server.core.server.contract.BatteryConfig
import com.synkro.server.core.server.contract.BatteryHealth
import com.synkro.server.core.server.contract.BatteryPlugSource
import com.synkro.server.core.server.contract.BatteryStatus
import com.synkro.server.core.server.contract.SynkroJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/**
 * Synkro internal power-saver hooks invoked when battery/thermal alerts activate or recover.
 * NEVER locks the phone or blocks emergency calls — only caps Synkro's own streaming & location load.
 */
interface BatteryPowerSaveHooks {
    suspend fun applyStreamCap(maxFps: Int, maxDimension: Int)
    suspend fun clearStreamCap()
}

object NoOpBatteryPowerSaveHooks : BatteryPowerSaveHooks {
    override suspend fun applyStreamCap(maxFps: Int, maxDimension: Int) = Unit
    override suspend fun clearStreamCap() = Unit
}

/**
 * Dismissible local Android warning notification emitter for low-battery / thermal alerts.
 */
interface BatteryLocalNotifier {
    fun showDismissibleAlert(event: BatteryAlertEvent)
    fun clearAlert()
}

object NoOpBatteryLocalNotifier : BatteryLocalNotifier {
    override fun showDismissibleAlert(event: BatteryAlertEvent) = Unit
    override fun clearAlert() = Unit
}

/**
 * Pure-JVM battery telemetry, alert evaluation, and Synkro power-saver engine (Task S-13).
 */
class BatteryMonitorEngine(
    private val configStore: BatteryConfigStore,
    private val eventBus: SynkroEventBus,
    private val powerSaveHooks: BatteryPowerSaveHooks = NoOpBatteryPowerSaveHooks,
    private val localNotifier: BatteryLocalNotifier = NoOpBatteryLocalNotifier,
    private val clock: Clock = Clock.systemUTC(),
    private val alertCooldownMs: Long = DEFAULT_ALERT_COOLDOWN_MS,
) : BatteryFeature {

    private val mutex = Mutex()

    @Volatile
    private var latestStatus: BatteryStatus = BatteryStatus(
        levelPercent = 100,
        isCharging = false,
        plugSource = BatteryPlugSource.NONE,
        health = BatteryHealth.UNKNOWN,
        temperatureC = 25.0,
        voltageMv = 0,
        powerSaveMode = false,
        updatedAt = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
    )

    @Volatile
    private var currentConfig: BatteryConfig = configStore.load()

    private var lastPublishedStatus: BatteryStatus? = null
    private var activeAlertType: BatteryAlertType? = null
    private var lastAlertTimestampMs: Long = 0L
    private var powerSaveApplied: Boolean = false
    private var lastThermalSevere: Boolean = false

    private val _periodicLocationPaused = MutableStateFlow(false)
    override val periodicLocationPausedByBatterySaver: StateFlow<Boolean> =
        _periodicLocationPaused.asStateFlow()

    override suspend fun getBatteryStatus(): BatteryStatus = latestStatus

    override suspend fun getBatteryConfig(): BatteryConfig = currentConfig

    override suspend fun updateBatteryConfig(config: BatteryConfig): BatteryConfig = mutex.withLock {
        configStore.save(config)
        currentConfig = config
        if (!config.localNotificationEnabled) {
            localNotifier.clearAlert()
        }
        evaluateAlertLocked(latestStatus, lastThermalSevere)
        config
    }

    /**
     * Ingests a fresh battery sample from [BatteryReceiver] (or tests), deduplicates
     * `battery.changed` WS broadcasts, and evaluates threshold alerts & power-saver hooks.
     */
    suspend fun onBatterySample(
        status: BatteryStatus,
        thermalSevere: Boolean = false,
    ) = mutex.withLock {
        latestStatus = status
        lastThermalSevere = thermalSevere

        if (shouldPublishStatusChange(lastPublishedStatus, status)) {
            lastPublishedStatus = status
            val payload = SynkroJson.instance.encodeToJsonElement(status).jsonObject
            eventBus.publish(
                type = WsEventTypes.BATTERY_CHANGED,
                topic = WsTopic.BATTERY,
                payload = payload,
            )
        }

        evaluateAlertLocked(status, thermalSevere)
    }

    private suspend fun evaluateAlertLocked(
        status: BatteryStatus,
        thermalSevere: Boolean,
    ) {
        val cfg = currentConfig
        val nowMs = clock.millis()
        val nowIso = DateTimeFormatter.ISO_INSTANT.format(clock.instant())

        val highTempTriggered = status.temperatureC >= cfg.highTempCelsius || thermalSevere
        val criticalTriggered = !status.isCharging && status.levelPercent <= cfg.criticalThresholdPercent
        val lowTriggered = !status.isCharging && status.levelPercent <= cfg.lowThresholdPercent

        val targetAlert: BatteryAlertType? = when {
            highTempTriggered -> BatteryAlertType.HIGH_TEMPERATURE
            criticalTriggered -> BatteryAlertType.CRITICAL
            lowTriggered -> BatteryAlertType.LOW
            else -> null
        }

        if (targetAlert != null) {
            val shouldApplyPowerSave = cfg.synkroPowerSave.enabled
            applyPowerSaveState(shouldApplyPowerSave, cfg)

            val escalated = activeAlertType != targetAlert
            val cooldownElapsed = (nowMs - lastAlertTimestampMs) >= alertCooldownMs
            if (escalated || cooldownElapsed) {
                activeAlertType = targetAlert
                lastAlertTimestampMs = nowMs
                val alertEvent = BatteryAlertEvent(
                    alertType = targetAlert,
                    levelPercent = status.levelPercent,
                    temperatureC = status.temperatureC,
                    powerSaveApplied = powerSaveApplied,
                    triggeredAt = nowIso,
                )
                if (cfg.localNotificationEnabled) {
                    localNotifier.showDismissibleAlert(alertEvent)
                }
                publishAlert(alertEvent)
            }
            return
        }

        // Check hysteresis recovery if an alert was previously active.
        val previousAlert = activeAlertType
        if (previousAlert != null) {
            val batteryRecovered = status.isCharging ||
                status.levelPercent >= (cfg.lowThresholdPercent + RECOVERY_LEVEL_HYSTERESIS_PERCENT).coerceAtMost(100)
            val tempRecovered = !thermalSevere &&
                status.temperatureC <= (cfg.highTempCelsius - RECOVERY_TEMP_HYSTERESIS_C)

            if (batteryRecovered && tempRecovered) {
                activeAlertType = null
                lastAlertTimestampMs = nowMs
                applyPowerSaveState(false, cfg)
                localNotifier.clearAlert()
                publishAlert(
                    BatteryAlertEvent(
                        alertType = BatteryAlertType.RECOVERED,
                        levelPercent = status.levelPercent,
                        temperatureC = status.temperatureC,
                        powerSaveApplied = false,
                        triggeredAt = nowIso,
                    ),
                )
            } else {
                // Still within hysteresis band; respect any live config change to power-saver toggle.
                applyPowerSaveState(cfg.synkroPowerSave.enabled, cfg)
            }
        } else if (powerSaveApplied) {
            applyPowerSaveState(false, cfg)
        }
    }

    private suspend fun applyPowerSaveState(enable: Boolean, cfg: BatteryConfig) {
        if (enable) {
            powerSaveHooks.applyStreamCap(
                maxFps = cfg.synkroPowerSave.capStreamFps,
                maxDimension = cfg.synkroPowerSave.capStreamMaxDimension,
            )
            _periodicLocationPaused.value = cfg.synkroPowerSave.pausePeriodicLocation
            powerSaveApplied = true
        } else if (powerSaveApplied) {
            powerSaveHooks.clearStreamCap()
            _periodicLocationPaused.value = false
            powerSaveApplied = false
        }
    }

    private suspend fun publishAlert(event: BatteryAlertEvent) {
        val payload = SynkroJson.instance.encodeToJsonElement(event).jsonObject
        eventBus.publish(
            type = WsEventTypes.BATTERY_ALERT,
            topic = WsTopic.BATTERY,
            payload = payload,
        )
    }

    private fun shouldPublishStatusChange(previous: BatteryStatus?, next: BatteryStatus): Boolean {
        if (previous == null) return true
        return abs(next.levelPercent - previous.levelPercent) >= 1 ||
            next.isCharging != previous.isCharging ||
            next.plugSource != previous.plugSource ||
            next.health != previous.health ||
            next.powerSaveMode != previous.powerSaveMode ||
            abs(next.temperatureC - previous.temperatureC) >= 0.5
    }

    companion object {
        const val DEFAULT_ALERT_COOLDOWN_MS: Long = 5L * 60L * 1000L
        const val RECOVERY_LEVEL_HYSTERESIS_PERCENT: Int = 2
        const val RECOVERY_TEMP_HYSTERESIS_C: Double = 2.0
    }
}
