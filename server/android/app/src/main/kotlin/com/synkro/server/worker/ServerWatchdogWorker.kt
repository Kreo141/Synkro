package com.synkro.server.worker

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.http.SynkroHttpServer
import com.synkro.server.data.db.RoomAuditLogRepository
import com.synkro.server.data.prefs.SynkroPreferences
import com.synkro.server.service.SynkroCoreService
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.time.Clock
import java.util.concurrent.TimeUnit

/**
 * OS-compliant periodic WorkManager watchdog (Task S-05):
 * - Prunes Room audit logs older than 30 days
 * - Restarts SynkroCoreService (specialUse) if the owner expects the server to be running
 *   and the OS reclaimed the process
 */
@HiltWorker
class ServerWatchdogWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val preferences: SynkroPreferences,
    private val httpServer: SynkroHttpServer,
    private val auditLogRepository: AuditLogRepository,
    private val clock: Clock,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        // 1. Prune audit logs older than 30 days
        val cutoffEpochMs = clock.millis() - RoomAuditLogRepository.RETENTION_WINDOW_MS
        if (cutoffEpochMs > 0L) {
            runCatching { auditLogRepository.pruneOlderThan(cutoffEpochMs) }
        }

        // 2. Ensure core daemon is alive if owner opted into running it
        if (preferences.serverDesiredRunning && !httpServer.isRunning) {
            runCatching {
                val startIntent = Intent(appContext, SynkroCoreService::class.java).apply {
                    action = SynkroCoreService.ACTION_START_SERVER
                }
                ContextCompat.startForegroundService(appContext, startIntent)
            }
        }

        return Result.success()
    }

    companion object {
        const val UNIQUE_WORK_NAME: String = "synkro_server_watchdog"
        private const val WATCHDOG_INTERVAL_MINUTES: Long = 15L

        fun enqueue(context: Context) {
            val request = PeriodicWorkRequestBuilder<ServerWatchdogWorker>(
                WATCHDOG_INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            ).build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
