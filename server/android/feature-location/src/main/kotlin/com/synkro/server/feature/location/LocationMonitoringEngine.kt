package com.synkro.server.feature.location

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.LocationAccuracyMode
import com.synkro.server.core.server.contract.LocationConfig
import com.synkro.server.core.server.contract.LocationFix
import com.synkro.server.core.server.contract.LocationHistoryResponse
import com.synkro.server.core.server.contract.LocationStateEvent
import com.synkro.server.core.server.contract.LocationStateReason
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.UpdateLocationConfigRequest
import com.synkro.server.core.server.http.CursorCodec
import com.synkro.server.core.server.http.LocationController
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Abstraction for starting/stopping Android's visible `SynkroLocationService`
 * (`foregroundServiceType="location"`) whenever periodic location tracking is active.
 */
interface LocationForegroundServiceController {
    fun startLocationForegroundService(intervalSeconds: Int, accuracy: LocationAccuracyMode)
    fun stopLocationForegroundService()
}

object NoOpLocationForegroundServiceController : LocationForegroundServiceController {
    override fun startLocationForegroundService(intervalSeconds: Int, accuracy: LocationAccuracyMode) = Unit
    override fun stopLocationForegroundService() = Unit
}

/**
 * Pure-JVM transparent location monitoring engine implementing `LocationController` (Task S-17):
 * - Enforces owner switch (`location`) and `ACCESS_FINE_LOCATION` permission
 * - Supports on-demand fixes (`GET /api/v1/location/current`) and periodic tracking (`PUT /api/v1/location/config`)
 * - Integrates with Android `SynkroLocationService` one-tap "Pause Location" action (`paused_by_owner_notification`)
 * - Integrates with M3 Battery Saver hook (`battery_saver_paused`)
 * - Persists fixes to `LocationHistoryRepository` (Room in `:app`) with 7-day pruning
 */
class LocationMonitoringEngine(
    private val locationEngine: LocationEngine,
    private val configStore: LocationConfigStore,
    private val historyRepository: LocationHistoryRepository,
    private val ownerSwitches: OwnerMasterSwitchesStore,
    private val permissionProbe: PermissionProbe,
    private val eventBus: SynkroEventBus,
    private val foregroundServiceController: LocationForegroundServiceController = NoOpLocationForegroundServiceController,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clock: Clock = Clock.systemUTC(),
) : LocationController {

    private val lock = Any()
    private var pausedByBatterySaver: Boolean = false
    private var periodicRunning: Boolean = false

    override suspend fun getCurrentLocation(
        accuracy: LocationAccuracyMode,
        timeoutMs: Long,
        maxAgeMs: Long,
    ): LocationFix {
        requireLocationAllowed()
        if (!locationEngine.isLocationEnabled()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.ServiceUnavailable,
                code = ErrorCodes.LOCATION_DISABLED,
                category = ErrorCategory.NETWORK,
                message = "Android system Location / GPS toggle is turned off.",
                retryable = true,
                remediation = "Turn on Location Services in Android Quick Settings.",
            )
        }

        val fix = locationEngine.getCurrentFix(
            accuracy = accuracy,
            timeoutMs = timeoutMs,
            maxAgeMs = maxAgeMs,
        ) ?: throw SynkroApiException(
            httpStatus = HttpStatusCode.ServiceUnavailable,
            code = ErrorCodes.LOCATION_UNAVAILABLE,
            category = ErrorCategory.NETWORK,
            message = "Unable to acquire a location fix within ${timeoutMs}ms.",
            retryable = true,
            remediation = "Ensure the device has GPS or network reception and retry.",
        )

        recordAndPublishFix(fix)
        return fix
    }

    override suspend fun getLocationConfig(): LocationConfig {
        val persisted = configStore.load()
        return persisted.toContractConfig()
    }

    override suspend fun updateLocationConfig(request: UpdateLocationConfigRequest): LocationConfig {
        request.validate()
        if (request.enabled) {
            requireLocationAllowed()
            if (!locationEngine.isLocationEnabled()) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.ServiceUnavailable,
                    code = ErrorCodes.LOCATION_DISABLED,
                    category = ErrorCategory.NETWORK,
                    message = "Cannot enable periodic location tracking while Android Location is turned off.",
                    retryable = true,
                    remediation = "Turn on Location Services in Android Quick Settings.",
                )
            }
        }

        val updated = PersistedLocationConfig(
            enabled = request.enabled,
            intervalSeconds = request.intervalSeconds,
            accuracy = request.accuracy,
            pausedByOwner = if (request.enabled) false else configStore.load().pausedByOwner,
        )
        configStore.save(updated)

        if (updated.enabled && !isPausedByBatterySaver()) {
            startPeriodicInternal(updated)
        } else {
            stopPeriodicInternal()
        }

        publishStateChanged(
            enabled = updated.enabled && !isPausedByBatterySaver(),
            reason = if (updated.enabled && isPausedByBatterySaver()) {
                LocationStateReason.BATTERY_SAVER_PAUSED
            } else {
                LocationStateReason.UPDATED_BY_CLIENT
            },
        )
        return updated.toContractConfig()
    }

    override suspend fun getLocationHistory(
        since: Instant?,
        limit: Int,
        cursor: String?,
    ): LocationHistoryResponse {
        requireLocationAllowed()
        val offset = CursorCodec.decodeOffset(cursor)
        val page = historyRepository.listHistory(
            sinceEpochMs = since?.toEpochMilli(),
            limit = limit,
            offset = offset,
        )
        val nextCursor = if (page.hasMore) CursorCodec.encodeOffset(offset + page.items.size) else null
        return LocationHistoryResponse(
            items = page.items,
            nextCursor = nextCursor,
            hasMore = page.hasMore,
        )
    }

    /**
     * Triggered immediately when the Android device owner taps "Pause Location" on the
     * visible `SynkroLocationService` notification shade action (Task S-17 / IG-4).
     */
    suspend fun pauseByOwnerNotification(): LocationConfig {
        val current = configStore.load()
        val updated = current.copy(enabled = false, pausedByOwner = true)
        configStore.save(updated)
        stopPeriodicInternal()
        publishStateChanged(
            enabled = false,
            reason = LocationStateReason.PAUSED_BY_OWNER_NOTIFICATION,
        )
        return updated.toContractConfig()
    }

    /**
     * Triggered when owner toggles the `location` master switch OFF or revokes location permission.
     */
    suspend fun onOwnerSwitchOrPermissionRevoked(isPermissionRevoked: Boolean) {
        val current = configStore.load()
        if (!current.enabled && !isPeriodicRunning()) return
        val updated = current.copy(enabled = false)
        configStore.save(updated)
        stopPeriodicInternal()
        publishStateChanged(
            enabled = false,
            reason = if (isPermissionRevoked) {
                LocationStateReason.PERMISSION_REVOKED
            } else {
                LocationStateReason.PAUSED_BY_OWNER_NOTIFICATION
            },
        )
    }

    /**
     * Wired to M3 `BatteryMonitorEngine.periodicLocationPausedByBatterySaver`.
     */
    suspend fun onBatterySaverPauseChanged(paused: Boolean) {
        val changed = synchronized(lock) {
            if (pausedByBatterySaver == paused) {
                false
            } else {
                pausedByBatterySaver = paused
                true
            }
        }
        if (!changed) return

        val config = configStore.load()
        if (!config.enabled || config.pausedByOwner) return

        if (paused) {
            stopPeriodicInternal()
            publishStateChanged(enabled = false, reason = LocationStateReason.BATTERY_SAVER_PAUSED)
        } else if (ownerSwitches.current().location && permissionProbe.probe().fineLocationGranted && locationEngine.isLocationEnabled()) {
            startPeriodicInternal(config)
            publishStateChanged(enabled = true, reason = LocationStateReason.UPDATED_BY_CLIENT)
        }
    }

    /**
     * Stops periodic updates and foreground service cleanly (e.g., on Kill Switch or service destroy).
     */
    fun stopAll() {
        stopPeriodicInternal()
    }

    private fun startPeriodicInternal(config: PersistedLocationConfig) {
        synchronized(lock) {
            periodicRunning = true
        }
        foregroundServiceController.startLocationForegroundService(
            intervalSeconds = config.intervalSeconds,
            accuracy = config.accuracy,
        )
        locationEngine.startPeriodicUpdates(
            intervalMs = config.intervalSeconds * 1_000L,
            accuracy = config.accuracy,
            onFix = { fix ->
                scope.launch {
                    recordAndPublishFix(fix)
                }
            },
            onProviderDisabled = {
                scope.launch {
                    stopPeriodicInternal()
                    publishStateChanged(enabled = false, reason = LocationStateReason.GPS_DISABLED)
                }
            },
        )
    }

    private fun stopPeriodicInternal() {
        synchronized(lock) {
            periodicRunning = false
        }
        locationEngine.stopPeriodicUpdates()
        foregroundServiceController.stopLocationForegroundService()
    }

    private fun isPausedByBatterySaver(): Boolean = synchronized(lock) { pausedByBatterySaver }

    private fun isPeriodicRunning(): Boolean = synchronized(lock) { periodicRunning }

    private suspend fun recordAndPublishFix(fix: LocationFix) {
        historyRepository.saveFix(fix)
        val cutoffMs = clock.instant().minus(HISTORY_RETENTION).toEpochMilli()
        runCatching { historyRepository.pruneOlderThan(cutoffMs) }

        val payload = SynkroJson.instance.encodeToJsonElement(fix).jsonObject
        eventBus.publish(
            type = WsEventTypes.LOCATION_UPDATED,
            topic = WsTopic.LOCATION,
            payload = payload,
        )
    }

    private suspend fun publishStateChanged(enabled: Boolean, reason: LocationStateReason) {
        val event = LocationStateEvent(enabled = enabled, reason = reason)
        val payload = SynkroJson.instance.encodeToJsonElement(event).jsonObject
        eventBus.publish(
            type = WsEventTypes.LOCATION_STATE_CHANGED,
            topic = WsTopic.LOCATION,
            payload = payload,
        )
    }

    private fun requireLocationAllowed() {
        if (!ownerSwitches.current().location) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "Location monitoring is disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'Location Monitoring' in Synkro on Android.",
            )
        }
        val perms = permissionProbe.probe()
        if (!perms.fineLocationGranted) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PERMISSION_DENIED,
                category = ErrorCategory.PERMISSION,
                message = "ACCESS_FINE_LOCATION permission has not been granted on the Android device.",
                details = buildJsonObject {
                    put("permission", JsonPrimitive("android.permission.ACCESS_FINE_LOCATION"))
                },
                retryable = false,
                remediation = "Grant Fine Location permission in Synkro on Android.",
            )
        }
    }

    private fun PersistedLocationConfig.toContractConfig(): LocationConfig = LocationConfig(
        enabled = enabled,
        intervalSeconds = intervalSeconds,
        accuracy = accuracy,
        activeEngine = locationEngine.engineType,
        pausedByOwner = pausedByOwner,
    )

    companion object {
        private val HISTORY_RETENTION: Duration = Duration.ofDays(7)
    }
}
