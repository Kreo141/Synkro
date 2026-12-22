package com.synkro.server.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.synkro.server.MainActivity
import com.synkro.server.core.events.contract.WsShutdownReason
import com.synkro.server.core.privileges.CapabilityRegistry
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.ShizukuStateManager
import com.synkro.server.core.server.http.SynkroHttpServer
import com.synkro.server.core.server.http.SynkroServerConfig
import com.synkro.server.core.server.stream.SbspProtocol
import com.synkro.server.core.server.stream.SbspStreamServer
import com.synkro.server.core.server.stream.StreamSessionManager
import com.synkro.server.core.server.ws.WsSessionRegistry
import com.synkro.server.data.prefs.SynkroPreferences
import com.synkro.server.feature.battery.BatteryMonitorEngine
import com.synkro.server.feature.battery.BatteryReceiver
import com.synkro.server.feature.commands.RemoteCommandEngine
import com.synkro.server.feature.connectivity.ConnectivityEngine
import com.synkro.server.feature.connectivity.ConnectivityMonitor
import com.synkro.server.feature.location.LocationMonitoringEngine
import com.synkro.server.feature.sms.SmsEventReceiver
import com.synkro.server.worker.ServerWatchdogWorker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Persistent foreground service (`foregroundServiceType="specialUse"`, NEVER `dataSync`)
 * owning the embedded Ktor CIO TLS 1.3 server, WebSocket event hub, persistent status
 * notification, live connected client count, and one-tap Kill Switch (Task S-05).
 */
@AndroidEntryPoint
class SynkroCoreService : Service() {
    @Inject
    lateinit var httpServer: SynkroHttpServer

    @Inject
    lateinit var sbspStreamServer: SbspStreamServer

    @Inject
    lateinit var streamSessionManager: StreamSessionManager

    @Inject
    lateinit var ownerSwitches: OwnerMasterSwitchesStore

    @Inject
    lateinit var serverConfig: SynkroServerConfig

    @Inject
    lateinit var wsSessionRegistry: WsSessionRegistry

    @Inject
    lateinit var preferences: SynkroPreferences

    @Inject
    lateinit var shizukuStateManager: ShizukuStateManager

    @Inject
    lateinit var capabilityRegistry: CapabilityRegistry

    @Inject
    lateinit var batteryReceiver: BatteryReceiver

    @Inject
    lateinit var batteryMonitorEngine: BatteryMonitorEngine

    @Inject
    lateinit var connectivityMonitor: ConnectivityMonitor

    @Inject
    lateinit var connectivityEngine: ConnectivityEngine

    @Inject
    lateinit var smsEventReceiver: SmsEventReceiver

    @Inject
    lateinit var locationMonitoringEngine: LocationMonitoringEngine

    @Inject
    lateinit var remoteCommandEngine: RemoteCommandEngine

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var notificationObserverStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVER) {
            handleKillSwitch()
            return START_NOT_STICKY
        }

        preferences.serverDesiredRunning = true
        promoteToForeground(connectedClients = wsSessionRegistry.activeSessionCount.value)
        ServerWatchdogWorker.enqueue(applicationContext)
        shizukuStateManager.startMonitoring()
        capabilityRegistry.startObserving(serviceScope)
        batteryReceiver.start(serviceScope)
        smsEventReceiver.start(serviceScope)
        connectivityMonitor.start(serviceScope) { snapshot ->
            connectivityEngine.onConnectivitySnapshot(snapshot)
        }

        if (!notificationObserverStarted) {
            notificationObserverStarted = true
            serviceScope.launch(Dispatchers.IO) {
                ownerSwitches.switches.collect { switches ->
                    if (!switches.screenStream) {
                        streamSessionManager.stopAllActiveSessions(reason = "screen_stream_disabled")
                    }
                    if (!switches.location) {
                        locationMonitoringEngine.onOwnerSwitchOrPermissionRevoked(isPermissionRevoked = false)
                    }
                }
            }
            serviceScope.launch(Dispatchers.IO) {
                batteryMonitorEngine.periodicLocationPausedByBatterySaver.collect { paused ->
                    locationMonitoringEngine.onBatterySaverPauseChanged(paused)
                }
            }
            serviceScope.launch {
                wsSessionRegistry.activeSessionCount.collectLatest { count ->
                    updateNotification(connectedClients = count)
                }
            }
        }

        serviceScope.launch(Dispatchers.IO) {
            if (!httpServer.isRunning) {
                runCatching {
                    httpServer.start()
                    updateNotification(connectedClients = wsSessionRegistry.activeSessionCount.value)
                }.onFailure { ex ->
                    Log.e(TAG, "Failed to start Synkro TLS 1.3 server", ex)
                }
            }
            if (!sbspStreamServer.isRunning) {
                runCatching {
                    sbspStreamServer.start()
                }.onFailure { ex ->
                    Log.e(TAG, "Failed to start Synkro SBSP/1 TLS 1.3 stream server", ex)
                }
            }
        }

        return START_STICKY
    }

    private fun handleKillSwitch() {
        preferences.serverDesiredRunning = false
        serviceScope.launch(Dispatchers.IO) {
            runCatching { batteryReceiver.stop() }
            runCatching { smsEventReceiver.stop() }
            runCatching { locationMonitoringEngine.stopAll() }
            runCatching { remoteCommandEngine.cancelAllActive() }
            runCatching { connectivityMonitor.stop() }
            runCatching {
                streamSessionManager.stopAllActiveSessions(
                    sbspErrorCode = SbspProtocol.ERR_OWNER_STOPPED,
                    reason = "owner_kill_switch",
                )
            }
            runCatching { sbspStreamServer.stop() }
            runCatching {
                wsSessionRegistry.shutdownAll(
                    reason = WsShutdownReason.OWNER_KILL_SWITCH,
                    reconnectAfterMs = null,
                )
            }
            runCatching { httpServer.stop() }
            ServiceCompat.stopForeground(this@SynkroCoreService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        runCatching { batteryReceiver.stop() }
        runCatching { smsEventReceiver.stop() }
        runCatching { locationMonitoringEngine.stopAll() }
        runCatching { remoteCommandEngine.cancelAllActive() }
        runCatching { connectivityMonitor.stop() }
        runCatching { shizukuStateManager.stopMonitoring() }
        runCatching { sbspStreamServer.stop() }
        runCatching { httpServer.stop() }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(connectedClients: Int) {
        val notification = buildNotification(connectedClients)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun updateNotification(connectedClients: Int) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(connectedClients))
    }

    private fun buildNotification(connectedClients: Int): Notification {
        val openUiIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openUiIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, SynkroCoreService::class.java).apply {
            action = ACTION_STOP_SERVER
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val activePort = if (httpServer.boundPort > 0) httpServer.boundPort else serverConfig.port
        val clientLabel = if (connectedClients == 1) "1 desktop connected" else "$connectedClients desktops connected"

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Synkro Server Active (TLS 1.3)")
            .setContentText("Port :$activePort · $clientLabel")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop Server",
                stopPendingIntent,
            )
            .build()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Synkro Core Server",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Persistent status and one-tap Kill Switch for the Synkro remote management server."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG: String = "SynkroCoreService"
        const val ACTION_START_SERVER: String = "com.synkro.server.action.START_SERVER"
        const val ACTION_STOP_SERVER: String = "com.synkro.server.action.STOP_SERVER"
        const val NOTIFICATION_CHANNEL_ID: String = "synkro_core_server_channel"
        const val NOTIFICATION_ID: Int = 1001
    }
}
