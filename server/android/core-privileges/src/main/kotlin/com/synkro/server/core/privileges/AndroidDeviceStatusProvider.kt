package com.synkro.server.core.privileges

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics as AndroidDisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.DeviceStatus
import com.synkro.server.core.server.contract.DisplayMetrics
import com.synkro.server.core.server.http.DeviceStatusProvider
import com.synkro.server.core.server.http.SynkroServerConfig
import java.time.Clock
import java.time.format.DateTimeFormatter

/**
 * Pure helper mapping Android Surface.ROTATION_* constants strictly into the canonical
 * schema enum {0, 90, 180, 270} (shared/schemas/device.schema.json#/$defs/DisplayMetrics).
 */
object DisplayRotationMapper {
    fun surfaceRotationToDegrees(surfaceRotation: Int): Int = when (surfaceRotation) {
        Surface.ROTATION_0 -> 0
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
}

/**
 * Produces canonical `DeviceStatus` snapshots from Android hardware, OS, display metrics,
 * and runtime uptime across API 29-35 (Task S-06).
 */
class AndroidDeviceStatusProvider(
    private val context: Context,
    private val serverConfig: SynkroServerConfig,
    private val clock: Clock = serverConfig.clock,
) : DeviceStatusProvider {

    override fun getDeviceStatus(): DeviceStatus {
        val display = readDisplayMetrics()
        val uptimeSeconds = runCatching {
            (SystemClock.elapsedRealtime() / 1000L).coerceAtLeast(0L)
        }.getOrDefault(0L)

        return DeviceStatus(
            deviceId = serverConfig.deviceId,
            deviceName = serverConfig.deviceName,
            manufacturer = Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: "Unknown",
            model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android",
            androidRelease = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "10",
            apiLevel = Build.VERSION.SDK_INT.coerceAtLeast(29),
            display = display,
            uptimeSeconds = uptimeSeconds,
            serverVersion = serverConfig.serverVersion,
            contractVersion = ContractConstants.CONTRACT_VERSION,
            timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
        )
    }

    private fun readDisplayMetrics(): DisplayMetrics {
        val windowManager = context.getSystemService(WindowManager::class.java)
        val displayManager = context.getSystemService(DisplayManager::class.java)
        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)

        val (widthPx, heightPx) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && windowManager != null) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val metrics = AndroidDisplayMetrics()
            @Suppress("DEPRECATION")
            defaultDisplay?.getRealMetrics(metrics)
            val fallback = context.resources.displayMetrics
            val w = if (metrics.widthPixels > 0) metrics.widthPixels else fallback.widthPixels
            val h = if (metrics.heightPixels > 0) metrics.heightPixels else fallback.heightPixels
            w.coerceAtLeast(1) to h.coerceAtLeast(1)
        }

        val densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(72)
        val refreshRateHz = (defaultDisplay?.refreshRate?.toDouble() ?: 60.0).coerceAtLeast(1.0)
        val rotationDeg = DisplayRotationMapper.surfaceRotationToDegrees(
            defaultDisplay?.rotation ?: Surface.ROTATION_0,
        )

        return DisplayMetrics(
            widthPx = widthPx,
            heightPx = heightPx,
            densityDpi = densityDpi,
            refreshRateHz = refreshRateHz,
            rotationDeg = rotationDeg,
        )
    }
}
