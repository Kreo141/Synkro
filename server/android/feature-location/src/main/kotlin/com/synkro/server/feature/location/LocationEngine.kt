package com.synkro.server.feature.location

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import com.synkro.server.core.server.contract.LocationAccuracyMode
import com.synkro.server.core.server.contract.LocationEngineType
import com.synkro.server.core.server.contract.LocationFix
import com.synkro.server.core.server.contract.LocationProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Location engine abstraction per ADR-009:
 * - Pure-FOSS `FrameworkLocationEngine` (`LocationManager`) baseline
 * - Extension seam for optional `GmsFusedLocationEngine` build flavor
 */
interface LocationEngine {
    val engineType: LocationEngineType

    fun isLocationEnabled(): Boolean

    suspend fun getCurrentFix(
        accuracy: LocationAccuracyMode,
        timeoutMs: Long,
        maxAgeMs: Long,
    ): LocationFix?

    fun startPeriodicUpdates(
        intervalMs: Long,
        accuracy: LocationAccuracyMode,
        onFix: (LocationFix) -> Unit,
        onProviderDisabled: () -> Unit,
    )

    fun stopPeriodicUpdates()
}

data class PersistedLocationConfig(
    val enabled: Boolean = false,
    val intervalSeconds: Int = 300,
    val accuracy: LocationAccuracyMode = LocationAccuracyMode.BALANCED,
    val pausedByOwner: Boolean = false,
)

interface LocationConfigStore {
    fun load(): PersistedLocationConfig
    fun save(config: PersistedLocationConfig)
}

class InMemoryLocationConfigStore(
    initial: PersistedLocationConfig = PersistedLocationConfig(),
) : LocationConfigStore {
    @Volatile
    private var current = initial

    override fun load(): PersistedLocationConfig = current

    override fun save(config: PersistedLocationConfig) {
        current = config
    }
}

@Singleton
class SharedPrefsLocationConfigStore @Inject constructor(
    @ApplicationContext context: Context,
) : LocationConfigStore {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    override fun load(): PersistedLocationConfig {
        val accuracy = when (prefs.getString(KEY_ACCURACY, "balanced")) {
            "high_accuracy" -> LocationAccuracyMode.HIGH_ACCURACY
            else -> LocationAccuracyMode.BALANCED
        }
        val interval = prefs.getInt(KEY_INTERVAL_SECONDS, 300).let {
            if (it in setOf(60, 300, 900, 3600)) it else 300
        }
        return PersistedLocationConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            intervalSeconds = interval,
            accuracy = accuracy,
            pausedByOwner = prefs.getBoolean(KEY_PAUSED_BY_OWNER, false),
        )
    }

    @Synchronized
    override fun save(config: PersistedLocationConfig) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putInt(KEY_INTERVAL_SECONDS, config.intervalSeconds)
            .putString(
                KEY_ACCURACY,
                if (config.accuracy == LocationAccuracyMode.HIGH_ACCURACY) "high_accuracy" else "balanced",
            )
            .putBoolean(KEY_PAUSED_BY_OWNER, config.pausedByOwner)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "synkro_location_config"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_INTERVAL_SECONDS = "interval_seconds"
        private const val KEY_ACCURACY = "accuracy"
        private const val KEY_PAUSED_BY_OWNER = "paused_by_owner"
    }
}

data class LocationHistoryPage(
    val items: List<LocationFix>,
    val hasMore: Boolean,
)

interface LocationHistoryRepository {
    suspend fun saveFix(fix: LocationFix)

    suspend fun listHistory(
        sinceEpochMs: Long?,
        limit: Int,
        offset: Int,
    ): LocationHistoryPage

    suspend fun pruneOlderThan(cutoffEpochMs: Long)
}

class InMemoryLocationHistoryRepository(
    private val maxItems: Int = 2000,
) : LocationHistoryRepository {
    private val lock = Any()
    private val fixes = mutableListOf<Pair<Long, LocationFix>>()

    override suspend fun saveFix(fix: LocationFix) {
        val epochMs = runCatching { Instant.parse(fix.acquiredAt).toEpochMilli() }
            .getOrDefault(System.currentTimeMillis())
        synchronized(lock) {
            fixes.add(0, epochMs to fix)
            if (fixes.size > maxItems) {
                fixes.removeAt(fixes.lastIndex)
            }
        }
    }

    override suspend fun listHistory(
        sinceEpochMs: Long?,
        limit: Int,
        offset: Int,
    ): LocationHistoryPage {
        val filtered = synchronized(lock) {
            fixes.asSequence()
                .filter { (ts, _) -> sinceEpochMs == null || ts >= sinceEpochMs }
                .map { it.second }
                .toList()
        }
        val safeOffset = offset.coerceAtLeast(0).coerceAtMost(filtered.size)
        val end = (safeOffset + limit).coerceAtMost(filtered.size)
        return LocationHistoryPage(
            items = filtered.subList(safeOffset, end),
            hasMore = end < filtered.size,
        )
    }

    override suspend fun pruneOlderThan(cutoffEpochMs: Long) {
        synchronized(lock) {
            fixes.removeAll { (ts, _) -> ts < cutoffEpochMs }
        }
    }
}

/**
 * Pure-FOSS `LocationManager` engine (Android 10-15 / API 29-35, ADR-009).
 */
@Singleton
class FrameworkLocationEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) : LocationEngine {

    override val engineType: LocationEngineType = LocationEngineType.FRAMEWORK_LOCATION_MANAGER

    private val locationManager: LocationManager?
        get() = context.getSystemService(LocationManager::class.java)

    private val activeListener = AtomicReference<LocationListener?>(null)

    override fun isLocationEnabled(): Boolean {
        val manager = locationManager ?: return false
        return runCatching { manager.isLocationEnabled }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override suspend fun getCurrentFix(
        accuracy: LocationAccuracyMode,
        timeoutMs: Long,
        maxAgeMs: Long,
    ): LocationFix? {
        val manager = locationManager ?: return null
        if (!isLocationEnabled()) return null

        val providers = selectProviders(manager, accuracy)
        if (providers.isEmpty()) return null

        // Check recent cached fix within maxAgeMs first
        if (maxAgeMs > 0L) {
            val nowMs = System.currentTimeMillis()
            val bestCached = providers
                .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
                .filter { loc -> (nowMs - loc.time) in 0L..maxAgeMs }
                .minByOrNull { loc -> loc.accuracy }
            if (bestCached != null) {
                return bestCached.toLocationFix()
            }
        }

        val primaryProvider = providers.first()
        val freshLocation = withTimeoutOrNull(timeoutMs) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val signal = CancellationSignal()
                    cont.invokeOnCancellation { signal.cancel() }
                    runCatching {
                        manager.getCurrentLocation(
                            primaryProvider,
                            signal,
                            ContextCompat.getMainExecutor(context),
                        ) { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            } else {
                suspendCancellableCoroutine<Location?> { cont ->
                    val singleListener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            runCatching { manager.removeUpdates(this) }
                            if (cont.isActive) cont.resume(location)
                        }

                        @Deprecated("Deprecated in API 29")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                        override fun onProviderEnabled(provider: String) = Unit
                        override fun onProviderDisabled(provider: String) = Unit
                    }
                    cont.invokeOnCancellation { runCatching { manager.removeUpdates(singleListener) } }
                    runCatching {
                        @Suppress("DEPRECATION")
                        manager.requestSingleUpdate(primaryProvider, singleListener, Looper.getMainLooper())
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }

        return freshLocation?.toLocationFix()
    }

    @SuppressLint("MissingPermission")
    override fun startPeriodicUpdates(
        intervalMs: Long,
        accuracy: LocationAccuracyMode,
        onFix: (LocationFix) -> Unit,
        onProviderDisabled: () -> Unit,
    ) {
        stopPeriodicUpdates()
        val manager = locationManager ?: return
        val providers = selectProviders(manager, accuracy)
        if (providers.isEmpty()) {
            onProviderDisabled()
            return
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                onFix(location.toLocationFix())
            }

            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

            override fun onProviderEnabled(provider: String) = Unit

            override fun onProviderDisabled(provider: String) {
                if (!isLocationEnabled()) {
                    onProviderDisabled()
                }
            }
        }

        activeListener.set(listener)
        val minDistanceMeters = if (accuracy == LocationAccuracyMode.HIGH_ACCURACY) 0f else 10f
        for (provider in providers) {
            runCatching {
                manager.requestLocationUpdates(
                    provider,
                    intervalMs,
                    minDistanceMeters,
                    listener,
                    Looper.getMainLooper(),
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun stopPeriodicUpdates() {
        val listener = activeListener.getAndSet(null) ?: return
        runCatching { locationManager?.removeUpdates(listener) }
    }

    private fun selectProviders(
        manager: LocationManager,
        accuracy: LocationAccuracyMode,
    ): List<String> {
        val preferred = if (accuracy == LocationAccuracyMode.HIGH_ACCURACY) {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        } else {
            listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        }
        return preferred.filter { provider ->
            runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)
        }
    }

    private fun Location.toLocationFix(): LocationFix {
        val mappedProvider = when (provider) {
            LocationManager.GPS_PROVIDER -> LocationProvider.GPS
            LocationManager.NETWORK_PROVIDER -> LocationProvider.NETWORK
            LocationManager.PASSIVE_PROVIDER -> LocationProvider.PASSIVE
            "fused" -> LocationProvider.FUSED
            else -> LocationProvider.UNKNOWN
        }
        val mock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            isMock
        } else {
            @Suppress("DEPRECATION")
            isFromMockProvider
        }
        val tsMs = if (time > 0L) time else System.currentTimeMillis()
        return LocationFix(
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = accuracy.toDouble().coerceAtLeast(0.0),
            altitudeMeters = if (hasAltitude()) altitude else null,
            speedMps = if (hasSpeed()) speed.toDouble().coerceAtLeast(0.0) else null,
            bearingDeg = if (hasBearing()) bearing.toDouble().coerceIn(0.0, 360.0) else null,
            provider = mappedProvider,
            isMock = mock,
            acquiredAt = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(tsMs)),
        )
    }
}
