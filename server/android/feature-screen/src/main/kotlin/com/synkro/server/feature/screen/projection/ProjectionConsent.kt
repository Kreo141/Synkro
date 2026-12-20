package com.synkro.server.feature.screen.projection

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.synkro.server.core.privileges.ProjectionEncoders
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import java.util.concurrent.ConcurrentHashMap

private const val CONSENT_CHANNEL = "screen_consent"
private const val CAPTURE_CHANNEL = "screen_capture"
private const val CONSENT_ID = 4101
private const val CAPTURE_ID = 4102
private const val RESULT_DATA = "projection_result"
private const val ACTION_DENY = "deny"
private const val ACTION_STOP = "stop"
private const val ONE_SHOT = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE

/** Only the waiting adapter is stored. Process death and cancelled requests invalidate all grants. */
internal object ProjectionConsent {
    private val waiting = ConcurrentHashMap<String, MediaProjectionAdapter>()

    fun pending(id: String) = waiting.containsKey(id)
    fun take(id: String) = waiting.remove(id)

    fun cancel(context: Context, id: String) {
        waiting.remove(id)
        context.getSystemService(NotificationManager::class.java)?.cancel(id, CONSENT_ID)
    }

    @SuppressLint("MissingPermission") // canNotify checks POST_NOTIFICATIONS and the channel.
    fun request(context: Context, id: String, adapter: MediaProjectionAdapter, input: Boolean) {
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(
            NotificationChannel(CONSENT_CHANNEL, "Screen sharing requests", NotificationManager.IMPORTANCE_HIGH),
        )
        if (!ProjectionEncoders.canNotify(context)) throw notificationError()
        fun action(name: String) = PendingIntent.getActivity(
            context, 0, Intent(context, ConsentActivity::class.java).setIdentifier(id).setAction(name), ONE_SHOT,
        )
        val notification = Notification.Builder(context, CONSENT_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(if (input) "Allow screen sharing and remote input?" else "Allow screen sharing?")
            .setContentText("A paired desktop is requesting access. Tap to review.")
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(action("review"))
            .addAction(Notification.Action.Builder(null, "Decline", action(ACTION_DENY)).build())
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            .build()
        waiting[id] = adapter
        try {
            manager.notify(id, CONSENT_ID, notification)
        } catch (e: RuntimeException) {
            waiting.remove(id)
            throw notificationError()
        }
    }

    private fun notificationError() = SynkroApiException(
        HttpStatusCode.Forbidden, ErrorCodes.PERMISSION_DENIED, ErrorCategory.PERMISSION,
        "Synkro cannot show a screen sharing request.",
        remediation = "Enable Synkro notifications and the Screen sharing requests channel on the phone.",
    )
}

/** Only a physical notification tap opens the system picker, never a background activity launch. */
class ConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.identifier ?: return finish()
        if (!ProjectionConsent.pending(id)) return finish()
        if (intent.action == ACTION_DENY) {
            ProjectionConsent.take(id)?.denied()
            return finish()
        }
        if (savedInstanceState != null) return
        try {
            val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java))
            // Accessibility coordinates refer to the entire default display.
            val picker = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            }
            startActivityForResult(picker, CONSENT_ID)
        } catch (e: RuntimeException) {
            ProjectionConsent.take(id)?.projectionStopped()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val id = intent.identifier ?: return finish()
        if (requestCode != CONSENT_ID || !ProjectionConsent.pending(id)) return finish()
        try {
            if (resultCode == RESULT_OK && data != null) {
                startForegroundService(
                    Intent(this, ScreenCaptureForegroundService::class.java)
                        .setIdentifier(id).putExtra(RESULT_DATA, data),
                )
            } else {
                ProjectionConsent.take(id)?.denied()
            }
        } catch (e: RuntimeException) {
            ProjectionConsent.take(id)?.projectionStopped()
        } finally {
            finish()
        }
    }
}

/** Foreground promotion must precede getMediaProjection. A grant is consumed exactly once. */
class ScreenCaptureForegroundService : Service() {
    private var owner: MediaProjectionAdapter? = null
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.identifier
        if (id != null && intent.action == ACTION_STOP) {
            if (owner?.sessionId == id) release()?.projectionStopped()
        } else if (id != null) {
            ProjectionConsent.take(id)?.let { adapter ->
                release()?.projectionStopped()
                owner = adapter
                try {
                    startForeground(CAPTURE_ID, captureNotification(id), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    @Suppress("DEPRECATION")
                    val result = checkNotNull(intent.getParcelableExtra<Intent>(RESULT_DATA))
                    val manager = checkNotNull(getSystemService(MediaProjectionManager::class.java))
                    val grant = checkNotNull(manager.getMediaProjection(Activity.RESULT_OK, result))
                    projection = grant
                    val events = object : MediaProjection.Callback() {
                        override fun onStop() {
                            if (owner === adapter) {
                                finishCapture(adapter)
                                adapter.projectionStopped()
                            }
                        }

                        override fun onCapturedContentResize(width: Int, height: Int) {
                            if (owner === adapter) adapter.contentResized(width, height)
                        }
                    }
                    callback = events
                    grant.registerCallback(events, Handler(Looper.getMainLooper()))
                    adapter.granted(this, grant)
                } catch (e: Exception) {
                    release()?.projectionStopped()
                }
            }
        }
        if (owner == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    private fun captureNotification(id: String): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CAPTURE_CHANNEL, "Active screen sharing", NotificationManager.IMPORTANCE_LOW),
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, javaClass).setIdentifier(id).setAction(ACTION_STOP), ONE_SHOT,
        )
        return Notification.Builder(this, CAPTURE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Sharing screen with a paired desktop")
            .setContentText("Tap to stop sharing")
            .setContentIntent(stop)
            .setOngoing(true)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .build()
    }

    internal fun finishCapture(adapter: MediaProjectionAdapter) {
        if (owner !== adapter) return
        release()
        stopSelf()
    }

    private fun release(): MediaProjectionAdapter? {
        val previous = owner ?: return null
        owner = null
        callback?.let { runCatching { projection?.unregisterCallback(it) } }
        callback = null
        runCatching { projection?.stop() }
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        return previous
    }

    override fun onDestroy() {
        release()?.projectionStopped()
        super.onDestroy()
    }
}
