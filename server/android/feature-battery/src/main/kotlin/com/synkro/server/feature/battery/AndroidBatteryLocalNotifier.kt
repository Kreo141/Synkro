package com.synkro.server.feature.battery

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.synkro.server.core.server.contract.BatteryAlertEvent
import com.synkro.server.core.server.contract.BatteryAlertType
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Posts strictly dismissible (`setOngoing(false)`, `setAutoCancel(true)`) local Android
 * notifications for low-battery and high-temperature warnings (Task S-13).
 *
 * Safety invariant: NEVER locks the screen, NEVER blocks emergency calls, ALWAYS dismissible.
 */
@Singleton
class AndroidBatteryLocalNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) : BatteryLocalNotifier {

    override fun showDismissibleAlert(event: BatteryAlertEvent) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)

        val (title, body) = when (event.alertType) {
            BatteryAlertType.CRITICAL ->
                "Critical Battery (${event.levelPercent}%)" to
                    buildBody("Battery reached critical level.", event.powerSaveApplied)
            BatteryAlertType.LOW ->
                "Low Battery (${event.levelPercent}%)" to
                    buildBody("Battery dropped below your configured threshold.", event.powerSaveApplied)
            BatteryAlertType.HIGH_TEMPERATURE ->
                "High Battery Temperature (${"%.1f".format(event.temperatureC)}°C)" to
                    buildBody("Device temperature exceeded your configured threshold.", event.powerSaveApplied)
            BatteryAlertType.RECOVERED -> {
                clearAlert()
                return
            }
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    override fun clearAlert() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(NOTIFICATION_ID) }
    }

    private fun buildBody(prefix: String, powerSaveApplied: Boolean): String =
        if (powerSaveApplied) {
            "$prefix Synkro power-saver limits are active."
        } else {
            prefix
        }

    private fun ensureChannel(manager: NotificationManager) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Synkro Battery Alerts",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Dismissible low-battery and high-temperature protection warnings."
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID: String = "synkro_battery_alerts_channel"
        const val NOTIFICATION_ID: Int = 1004
    }
}
