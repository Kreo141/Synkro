package com.synkro.server.feature.battery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.synkro.server.core.server.contract.BatteryHealth
import com.synkro.server.core.server.contract.BatteryPlugSource
import com.synkro.server.core.server.contract.BatteryStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Dynamically registered Android [BroadcastReceiver] monitoring `ACTION_BATTERY_CHANGED`,
 * `ACTION_POWER_CONNECTED`, `ACTION_POWER_DISCONNECTED`, `ACTION_POWER_SAVE_MODE_CHANGED`,
 * and API 29+ `PowerManager.currentThermalStatus` (Task S-13).
 */
class BatteryReceiver(
    private val context: Context,
    private val engine: BatteryMonitorEngine,
    private val clock: Clock = Clock.systemUTC(),
) : BroadcastReceiver() {

    private val registered = AtomicBoolean(false)
    @Volatile
    private var scope: CoroutineScope? = null

    fun start(coroutineScope: CoroutineScope) {
        scope = coroutineScope
        if (!registered.compareAndSet(false, true)) return

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        val stickyIntent = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(this, filter)
            }
        }.onFailure { ex ->
            registered.set(false)
            Log.w(TAG, "Failed to register BatteryReceiver", ex)
        }.getOrNull()

        val initialIntent = stickyIntent ?: readStickyBatteryIntent()
        if (initialIntent != null) {
            dispatchSample(initialIntent)
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        runCatching { context.unregisterReceiver(this) }
        scope = null
    }

    override fun onReceive(ctx: Context?, intent: Intent?) {
        val batteryIntent = if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
            intent
        } else {
            readStickyBatteryIntent()
        } ?: return
        dispatchSample(batteryIntent)
    }

    private fun dispatchSample(batteryIntent: Intent) {
        val activeScope = scope ?: return
        val powerManager = context.getSystemService(PowerManager::class.java)
        val powerSaveMode = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
        val thermalStatus = runCatching {
            powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        val thermalSevere = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE

        val status = parseBatteryIntent(
            intent = batteryIntent,
            powerSaveMode = powerSaveMode,
            updatedAt = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
        )
        activeScope.launch {
            runCatching { engine.onBatterySample(status = status, thermalSevere = thermalSevere) }
                .onFailure { ex -> Log.w(TAG, "Failed to process battery sample", ex) }
        }
    }

    private fun readStickyBatteryIntent(): Intent? = runCatching {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()

    companion object {
        private const val TAG: String = "SynkroBatteryReceiver"

        fun parseBatteryIntent(
            intent: Intent,
            powerSaveMode: Boolean,
            updatedAt: String,
        ): BatteryStatus {
            val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val rawScale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val levelPercent = if (rawLevel >= 0 && rawScale > 0) {
                ((rawLevel.toDouble() / rawScale.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
            } else {
                0
            }

            val statusExtra = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            val isCharging = statusExtra == BatteryManager.BATTERY_STATUS_CHARGING ||
                statusExtra == BatteryManager.BATTERY_STATUS_FULL

            val pluggedExtra = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val plugSource = mapPlugSource(pluggedExtra)

            val healthExtra = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            val health = mapHealth(healthExtra)

            val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250)
            val temperatureC = tempTenths / 10.0

            val voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0).coerceAtLeast(0)

            return BatteryStatus(
                levelPercent = levelPercent,
                isCharging = isCharging,
                plugSource = plugSource,
                health = health,
                temperatureC = temperatureC,
                voltageMv = voltageMv,
                powerSaveMode = powerSaveMode,
                updatedAt = updatedAt,
            )
        }

        internal fun mapPlugSource(plugged: Int): BatteryPlugSource = when {
            plugged == 0 -> BatteryPlugSource.NONE
            (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> BatteryPlugSource.AC
            (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> BatteryPlugSource.USB
            (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> BatteryPlugSource.WIRELESS
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (plugged and BatteryManager.BATTERY_PLUGGED_DOCK) != 0 -> BatteryPlugSource.DOCK
            else -> BatteryPlugSource.UNKNOWN
        }

        internal fun mapHealth(health: Int): BatteryHealth = when (health) {
            BatteryManager.BATTERY_HEALTH_GOOD -> BatteryHealth.GOOD
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> BatteryHealth.OVERHEAT
            BatteryManager.BATTERY_HEALTH_DEAD -> BatteryHealth.DEAD
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> BatteryHealth.OVER_VOLTAGE
            BatteryManager.BATTERY_HEALTH_COLD -> BatteryHealth.COLD
            else -> BatteryHealth.UNKNOWN
        }
    }
}
