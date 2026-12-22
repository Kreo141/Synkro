package com.synkro.server.feature.location

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.synkro.server.core.server.contract.LocationAccuracyMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-local hub bridging `SynkroLocationService` notification shade actions to
 * `LocationMonitoringEngine` without cyclic Hilt dependencies.
 */
object LocationServiceHub {
    @Volatile
    var onOwnerPauseRequested: (suspend () -> Unit)? = null
}

/**
 * Dynamic `foregroundServiceType="location"` service launched ONLY while periodic location
 * monitoring is active (ADR-005, Task S-17). Displays a transparent persistent notification
 * with a one-tap "Pause Location" action for immediate owner control.
 */
class SynkroLocationService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE_LOCATION) {
            serviceScope.launch {
                runCatching { LocationServiceHub.onOwnerPauseRequested?.invoke() }
                ServiceCompat.stopForeground(this@SynkroLocationService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        val intervalSeconds = intent?.getIntExtra(EXTRA_INTERVAL_SECONDS, 300) ?: 300
        val accuracy = intent?.getStringExtra(EXTRA_ACCURACY) ?: "balanced"
        val notification = buildNotification(intervalSeconds, accuracy)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(intervalSeconds: Int, accuracy: String): Notification {
        val pauseIntent = Intent(this, SynkroLocationService::class.java).apply {
            action = ACTION_PAUSE_LOCATION
        }
        val pausePendingIntent = PendingIntent.getService(
            this,
            101,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val intervalLabel = when (intervalSeconds) {
            60 -> "every 1 min"
            300 -> "every 5 min"
            900 -> "every 15 min"
            3600 -> "every 1 hr"
            else -> "every ${intervalSeconds}s"
        }
        val modeLabel = if (accuracy == "high_accuracy") "High Accuracy" else "Balanced"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Synkro Location Tracking Active")
            .setContentText("Sharing location $intervalLabel ($modeLabel). Tap Pause to stop immediately.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Pause Location",
                pausePendingIntent,
            )
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Synkro Location Monitoring",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Visible indicator while periodic remote location monitoring is active."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID: String = "synkro_location_monitoring_channel"
        const val NOTIFICATION_ID: Int = 4107
        const val ACTION_PAUSE_LOCATION: String = "com.synkro.server.action.PAUSE_LOCATION"
        const val EXTRA_INTERVAL_SECONDS: String = "interval_seconds"
        const val EXTRA_ACCURACY: String = "accuracy"
    }
}

@Singleton
class AndroidLocationForegroundServiceController @Inject constructor(
    @ApplicationContext private val context: Context,
) : LocationForegroundServiceController {

    override fun startLocationForegroundService(
        intervalSeconds: Int,
        accuracy: LocationAccuracyMode,
    ) {
        val intent = Intent(context, SynkroLocationService::class.java).apply {
            putExtra(SynkroLocationService.EXTRA_INTERVAL_SECONDS, intervalSeconds)
            putExtra(
                SynkroLocationService.EXTRA_ACCURACY,
                if (accuracy == LocationAccuracyMode.HIGH_ACCURACY) "high_accuracy" else "balanced",
            )
        }
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }

    override fun stopLocationForegroundService() {
        runCatching {
            context.stopService(Intent(context, SynkroLocationService::class.java))
        }
    }
}
