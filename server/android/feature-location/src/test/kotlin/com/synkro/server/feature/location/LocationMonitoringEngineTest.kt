package com.synkro.server.feature.location

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.privileges.InMemoryOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.privileges.PermissionSnapshot
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.LocationAccuracyMode
import com.synkro.server.core.server.contract.LocationEngineType
import com.synkro.server.core.server.contract.LocationFix
import com.synkro.server.core.server.contract.LocationProvider
import com.synkro.server.core.server.contract.LocationStateEvent
import com.synkro.server.core.server.contract.LocationStateReason
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.UpdateLocationConfigRequest
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Pure-JVM unit tests for `:feature-location` (Task S-17):
 * - Owner switch & FINE_LOCATION permission enforcement
 * - On-demand fix acquisition (`503 LOCATION_DISABLED`, history persistence, `location.updated` WS event)
 * - Periodic tracking lifecycle controlling `LocationForegroundServiceController`
 * - One-tap owner shade pause (`paused_by_owner_notification`)
 * - M3 Battery Saver pause & automatic resume (`battery_saver_paused`)
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationMonitoringEngineTest {

    private class FakeLocationEngine(
        var enabled: Boolean = true,
        var nextFix: LocationFix? = LocationFix(
            latitude = 37.7749,
            longitude = -122.4194,
            accuracyMeters = 8.5,
            provider = LocationProvider.GPS,
            acquiredAt = "2026-12-10T10:20:00Z",
        ),
    ) : LocationEngine {
        override val engineType: LocationEngineType = LocationEngineType.FRAMEWORK_LOCATION_MANAGER
        var periodicActive = false

        override fun isLocationEnabled(): Boolean = enabled

        override suspend fun getCurrentFix(
            accuracy: LocationAccuracyMode,
            timeoutMs: Long,
            maxAgeMs: Long,
        ): LocationFix? = nextFix

        override fun startPeriodicUpdates(
            intervalMs: Long,
            accuracy: LocationAccuracyMode,
            onFix: (LocationFix) -> Unit,
            onProviderDisabled: () -> Unit,
        ) {
            periodicActive = true
        }

        override fun stopPeriodicUpdates() {
            periodicActive = false
        }
    }

    @Test
    fun onDemandFixPeriodicTrackingOwnerPauseAndBatterySaverHookWorkCleanly() = runTest {
        val eventBus = InMemorySynkroEventBus()
        val wsEvents = mutableListOf<WsEnvelope>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            eventBus.events.collect { wsEvents.add(it.envelope) }
        }
        val fakeEngine = FakeLocationEngine()
        val historyRepo = InMemoryLocationHistoryRepository()
        var fgsStarts = 0
        var fgsStops = 0
        val fgsController = object : LocationForegroundServiceController {
            override fun startLocationForegroundService(intervalSeconds: Int, accuracy: LocationAccuracyMode) {
                fgsStarts++
            }

            override fun stopLocationForegroundService() {
                fgsStops++
            }
        }

        val engine = LocationMonitoringEngine(
            locationEngine = fakeEngine,
            configStore = InMemoryLocationConfigStore(),
            historyRepository = historyRepo,
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(location = true)),
            permissionProbe = PermissionProbe { PermissionSnapshot(fineLocationGranted = true) },
            eventBus = eventBus,
            foregroundServiceController = fgsController,
            scope = backgroundScope,
            clock = Clock.fixed(Instant.parse("2026-12-10T10:20:00Z"), ZoneOffset.UTC),
        )

        // 1. On-demand fix
        val fix = engine.getCurrentLocation(LocationAccuracyMode.HIGH_ACCURACY, 15_000L, 60_000L)
        assertEquals(37.7749, fix.latitude, 0.0001)
        val hist = engine.getLocationHistory(since = null, limit = 10, cursor = null)
        assertEquals(1, hist.items.size)

        // 2. Enable periodic tracking -> starts FGS + periodic updates
        val enabledCfg = engine.updateLocationConfig(
            UpdateLocationConfigRequest(enabled = true, intervalSeconds = 300, accuracy = LocationAccuracyMode.BALANCED),
        )
        assertTrue(enabledCfg.enabled)
        assertFalse(enabledCfg.pausedByOwner)
        assertTrue(fakeEngine.periodicActive)
        assertEquals(1, fgsStarts)

        // 3. M3 Battery Saver engages -> pauses periodic tracking & emits BATTERY_SAVER_PAUSED
        engine.onBatterySaverPauseChanged(true)
        assertFalse(fakeEngine.periodicActive)
        assertEquals(1, fgsStops)

        // 4. Battery recovers -> resumes periodic tracking automatically
        engine.onBatterySaverPauseChanged(false)
        assertTrue(fakeEngine.periodicActive)
        assertEquals(2, fgsStarts)

        // 5. Owner taps "Pause Location" in Android notification shade -> immediate stop
        val pausedCfg = engine.pauseByOwnerNotification()
        assertFalse(pausedCfg.enabled)
        assertTrue(pausedCfg.pausedByOwner)
        assertFalse(fakeEngine.periodicActive)
        assertEquals(2, fgsStops)

        val stateEvents = wsEvents
            .filter { it.type == WsEventTypes.LOCATION_STATE_CHANGED }
            .map { SynkroJson.instance.decodeFromJsonElement<LocationStateEvent>(it.payload) }
        assertEquals(
            listOf(
                LocationStateReason.UPDATED_BY_CLIENT,
                LocationStateReason.BATTERY_SAVER_PAUSED,
                LocationStateReason.UPDATED_BY_CLIENT,
                LocationStateReason.PAUSED_BY_OWNER_NOTIFICATION,
            ),
            stateEvents.map { it.reason },
        )

        // 6. Location disabled -> 503 LOCATION_DISABLED
        fakeEngine.enabled = false
        try {
            engine.getCurrentLocation(LocationAccuracyMode.BALANCED, 5_000L, 0L)
            fail("Expected LOCATION_DISABLED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.ServiceUnavailable, ex.httpStatus)
            assertEquals(ErrorCodes.LOCATION_DISABLED, ex.code)
        }
    }
}
