package com.synkro.server.feature.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.synkro.server.core.privileges.NotificationListenerBinding
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.NotificationItem
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-wide hub bridging the OS-instantiated [SynkroNotificationListenerService]
 * with the Hilt-managed [NotificationMirrorEngine] singleton.
 */
object NotificationMirrorHub {
    private val engineRef = AtomicReference<NotificationMirrorEngine?>(null)
    private val bridgeRef = AtomicReference<NotificationPlatformBridge?>(null)

    fun attachEngine(engine: NotificationMirrorEngine) {
        engineRef.set(engine)
        bridgeRef.get()?.let { bridge ->
            runCatching { engine.syncSnapshot(bridge.snapshotActiveNotifications()) }
        }
    }

    fun engine(): NotificationMirrorEngine? = engineRef.get()

    fun attachBridge(bridge: NotificationPlatformBridge) {
        bridgeRef.set(bridge)
    }

    fun detachBridge(bridge: NotificationPlatformBridge) {
        bridgeRef.compareAndSet(bridge, null)
    }

    fun bridge(): NotificationPlatformBridge? = bridgeRef.get()
}

/**
 * Android [NotificationListenerService] declared in AndroidManifest.xml with
 * `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` so Synkro appears in
 * Android Settings -> Notification Access (Task S-12).
 */
class SynkroNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val actionRegistry = ConcurrentHashMap<String, Map<String, Notification.Action>>()

    private val bridge = object : NotificationPlatformBridge {
        override fun snapshotActiveNotifications(): List<NotificationItem> {
            val snapshot = runCatching { activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
            return snapshot.map { sbn ->
                registerActions(sbn)
                NotificationMapper.toNotificationItem(sbn, packageManager)
            }
        }

        override fun cancelNotification(key: String) {
            this@SynkroNotificationListenerService.cancelNotification(key)
        }

        override fun cancelAllClearable(keys: List<String>) {
            keys.forEach { key ->
                runCatching { this@SynkroNotificationListenerService.cancelNotification(key) }
            }
        }

        override fun invokeAction(key: String, actionId: String, replyText: String?) {
            val action = actionRegistry[key]?.get(actionId)
                ?: throw SynkroApiException(
                    httpStatus = HttpStatusCode.NotFound,
                    code = ErrorCodes.RESOURCE_NOT_FOUND,
                    category = ErrorCategory.NOT_FOUND,
                    message = "Action '$actionId' is no longer available for notification '$key'.",
                    retryable = false,
                )

            val pendingIntent = action.actionIntent
                ?: throw SynkroApiException(
                    httpStatus = HttpStatusCode.UnprocessableEntity,
                    code = ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED,
                    category = ErrorCategory.VALIDATION,
                    message = "Notification action '$actionId' has no executable PendingIntent.",
                    retryable = false,
                )

            try {
                val remoteInputs = action.remoteInputs
                if (!remoteInputs.isNullOrEmpty() && replyText != null) {
                    val fillInIntent = Intent()
                    val results = Bundle()
                    remoteInputs.forEach { input ->
                        results.putCharSequence(input.resultKey, replyText)
                    }
                    RemoteInput.addResultsToIntent(remoteInputs, fillInIntent, results)
                    pendingIntent.send(applicationContext, 0, fillInIntent)
                } else {
                    pendingIntent.send()
                }
            } catch (ex: PendingIntent.CanceledException) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.UnprocessableEntity,
                    code = ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED,
                    category = ErrorCategory.VALIDATION,
                    message = "Notification action '$actionId' PendingIntent has expired.",
                    retryable = false,
                    cause = ex,
                )
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationListenerBinding.connected(this)
        NotificationMirrorHub.attachBridge(bridge)

        val snapshot = runCatching { activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        actionRegistry.clear()
        val mapped = snapshot.map { sbn ->
            registerActions(sbn)
            NotificationMapper.toNotificationItem(sbn, packageManager)
        }
        NotificationMirrorHub.engine()?.syncSnapshot(mapped)
        Log.i(TAG, "NotificationListenerService connected with ${mapped.size} active notifications.")
    }

    override fun onListenerDisconnected() {
        NotificationListenerBinding.disconnected(this)
        NotificationMirrorHub.detachBridge(bridge)
        actionRegistry.clear()
        NotificationMirrorHub.engine()?.clearSnapshot()
        Log.w(TAG, "NotificationListenerService disconnected.")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        NotificationListenerBinding.disconnected(this)
        NotificationMirrorHub.detachBridge(bridge)
        actionRegistry.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        registerActions(sbn)
        val item = NotificationMapper.toNotificationItem(sbn, packageManager)
        val engine = NotificationMirrorHub.engine() ?: return
        serviceScope.launch {
            runCatching { engine.onNotificationPosted(item) }
                .onFailure { ex -> Log.w(TAG, "Failed to mirror posted notification ${sbn.key}", ex) }
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int,
    ) {
        if (sbn == null) return
        actionRegistry.remove(sbn.key)
        val mappedReason = NotificationMapper.mapRemovalReason(reason)
        val engine = NotificationMirrorHub.engine() ?: return
        serviceScope.launch {
            runCatching { engine.onNotificationRemoved(sbn.key, mappedReason) }
                .onFailure { ex -> Log.w(TAG, "Failed to mirror removed notification ${sbn.key}", ex) }
        }
    }

    private fun registerActions(sbn: StatusBarNotification) {
        val rawActions = sbn.notification.actions
        if (rawActions.isNullOrEmpty()) {
            actionRegistry.remove(sbn.key)
            return
        }
        val map = buildMap<String, Notification.Action> {
            rawActions.forEachIndexed { index, action ->
                val supportsReply = !action.remoteInputs.isNullOrEmpty()
                put(NotificationMapper.buildActionId(index, supportsReply), action)
            }
        }
        actionRegistry[sbn.key] = map
    }

    companion object {
        private const val TAG: String = "SynkroNotifListener"
    }
}
