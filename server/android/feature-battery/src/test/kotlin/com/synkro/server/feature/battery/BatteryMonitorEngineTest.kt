package com.synkro.server.feature.battery

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.server.contract.BatteryAlertEvent
import com.synkro.server.core.server.contract.BatteryAlertType
import com.synkro.server.core.server.contract.BatteryConfig
import com.synkro.server.core.server.contract.BatteryHealth
import com.synkro.server.core.server.contract.BatteryPlugSource
import com.synkro.server.core.server.contract.BatteryStatus
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.SynkroPowerSaveConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Pure-JVM unit tests for `:feature-battery` (Task S-13):
 * - Deduplicated `battery.changed` WS event emission
 * - Threshold alert escalation (`low` -> `critical` -> `recovered`) & `high_temperature`
 * - Synkro internal power-saver hooks (stream cap + periodic location pause flag)
 * - Dismissible local warning notification trigger & clear on recovery/disable
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BatteryMonitorEngineTest {

    private fun sampleStatus(
        level: Int,
        charging: Boolean = false,
        tempC: Double = 30.0,
        powerSaveMode: Boolean = false,
    ): BatteryStatus = BatteryStatus(
        levelPercent = level,
        isCharging = charging,
        plugSource = if (charging) BatteryPlugSource.AC else BatteryPlugSource.NONE,
        health = if (tempC >= 45.0) BatteryHealth.OVERHEAT else BatteryHealth.GOOD,
        temperatureC = tempC,
        voltageMv = 3950,
        powerSaveMode = powerSaveMode,
        updatedAt = "2026-12-10T10:20:00Z",
    )

    @Test
    fun lowCriticalRecovered_triggersAlertsPowerSaveHooksAndLocalNotifier() = runTest {
        val eventBus = InMemorySynkroEventBus()
        val collected = mutableListOf<WsEnvelope>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            eventBus.events.collect { collected.add(it.envelope) }
        }
        val appliedCaps = mutableListOf<Pair<Int, Int>>()
        var clearedCaps = 0
        val hooks = object : BatteryPowerSaveHooks {
            override suspend fun applyStreamCap(maxFps: Int, maxDimension: Int) {
                appliedCaps.add(maxFps to maxDimension)
            }

            override suspend fun clearStreamCap() {
                clearedCaps++
            }
        }
        val localAlerts = mutableListOf<BatteryAlertType>()
        var localCleared = 0
        val notifier = object : BatteryLocalNotifier {
            override fun showDismissibleAlert(event: BatteryAlertEvent) {
                localAlerts.add(event.alertType)
            }

            override fun clearAlert() {
                localCleared++
            }
        }

        val engine = BatteryMonitorEngine(
            configStore = InMemoryBatteryConfigStore(
                BatteryConfig(
                    lowThresholdPercent = 20,
                    criticalThresholdPercent = 10,
                    highTempCelsius = 42.0,
                    localNotificationEnabled = true,
                    synkroPowerSave = SynkroPowerSaveConfig(
                        enabled = true,
                        capStreamFps = 15,
                        capStreamMaxDimension = 720,
                        pausePeriodicLocation = true,
                    ),
                ),
            ),
            eventBus = eventBus,
            powerSaveHooks = hooks,
            localNotifier = notifier,
            clock = Clock.fixed(Instant.parse("2026-12-10T10:20:00Z"), ZoneOffset.UTC),
        )

        // Healthy sample -> battery.changed only, no alert
        engine.onBatterySample(sampleStatus(level = 50))
        // Duplicate sample -> suppressed
        engine.onBatterySample(sampleStatus(level = 50))
        assertEquals(1, collected.size)

        // Drop to 18% -> LOW alert + power save applied
        engine.onBatterySample(sampleStatus(level = 18))
        assertTrue(engine.periodicLocationPausedByBatterySaver.value)
        assertEquals(listOf(15 to 720), appliedCaps)
        assertEquals(listOf(BatteryAlertType.LOW), localAlerts)

        // Drop to 9% -> escalates immediately to CRITICAL
        engine.onBatterySample(sampleStatus(level = 9))
        assertEquals(listOf(BatteryAlertType.LOW, BatteryAlertType.CRITICAL), localAlerts)

        // Plug in charger -> RECOVERED + power save cleared + local notification cleared
        engine.onBatterySample(sampleStatus(level = 11, charging = true))
        assertFalse(engine.periodicLocationPausedByBatterySaver.value)
        assertEquals(1, clearedCaps)
        assertEquals(1, localCleared)

        val alertEvents = collected
            .filter { it.type == WsEventTypes.BATTERY_ALERT }
            .map { SynkroJson.instance.decodeFromJsonElement<BatteryAlertEvent>(it.payload) }

        assertEquals(
            listOf(BatteryAlertType.LOW, BatteryAlertType.CRITICAL, BatteryAlertType.RECOVERED),
            alertEvents.map { it.alertType },
        )
        assertTrue(alertEvents[0].powerSaveApplied)
        assertFalse(alertEvents[2].powerSaveApplied)
    }

    @Test
    fun highTemperature_triggersAlertEvenWhileCharging_andConfigToggleClearsPowerSave() = runTest {
        val eventBus = InMemorySynkroEventBus()
        val collected = mutableListOf<WsEnvelope>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            eventBus.events.collect { collected.add(it.envelope) }
        }
        var cleared = 0
        val hooks = object : BatteryPowerSaveHooks {
            override suspend fun applyStreamCap(maxFps: Int, maxDimension: Int) = Unit
            override suspend fun clearStreamCap() {
                cleared++
            }
        }
        val engine = BatteryMonitorEngine(
            configStore = InMemoryBatteryConfigStore(),
            eventBus = eventBus,
            powerSaveHooks = hooks,
            clock = Clock.fixed(Instant.parse("2026-12-10T10:20:00Z"), ZoneOffset.UTC),
        )

        engine.onBatterySample(sampleStatus(level = 85, charging = true, tempC = 44.5))
        assertTrue(engine.periodicLocationPausedByBatterySaver.value)

        val alerts = collected
            .filter { it.type == WsEventTypes.BATTERY_ALERT }
            .map { SynkroJson.instance.decodeFromJsonElement<BatteryAlertEvent>(it.payload) }
        assertEquals(listOf(BatteryAlertType.HIGH_TEMPERATURE), alerts.map { it.alertType })

        // Disabling synkroPowerSave in config clears power-save hook immediately
        engine.updateBatteryConfig(
            engine.getBatteryConfig().copy(
                synkroPowerSave = engine.getBatteryConfig().synkroPowerSave.copy(enabled = false),
            ),
        )
        assertFalse(engine.periodicLocationPausedByBatterySaver.value)
        assertEquals(1, cleared)
    }
}
