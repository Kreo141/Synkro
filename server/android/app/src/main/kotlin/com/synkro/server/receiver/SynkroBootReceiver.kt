package com.synkro.server.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.synkro.server.data.prefs.SynkroPreferences
import com.synkro.server.service.SynkroCoreService
import com.synkro.server.worker.ServerWatchdogWorker

/**
 * Opt-in BOOT_COMPLETED receiver (Task S-05).
 * Launches ONLY SynkroCoreService (foregroundServiceType="specialUse", permitted on Android 15
 * from BOOT_COMPLETED) and enqueues the WorkManager health watchdog.
 * NEVER attempts to start location or mediaProjection foreground services on boot.
 */
class SynkroBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        val prefs = SynkroPreferences(context.applicationContext)
        if (!prefs.autoStartOnBoot) {
            return
        }

        val startIntent = Intent(context.applicationContext, SynkroCoreService::class.java).apply {
            action = SynkroCoreService.ACTION_START_SERVER
        }
        ContextCompat.startForegroundService(context.applicationContext, startIntent)
        ServerWatchdogWorker.enqueue(context.applicationContext)
    }
}
