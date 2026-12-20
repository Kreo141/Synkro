package com.synkro.server.feature.notifications

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.NotificationActionRequest
import com.synkro.server.core.server.contract.NotificationItem
import com.synkro.server.core.server.contract.NotificationListResponse
import com.synkro.server.core.server.contract.NotificationRemovedEvent
import com.synkro.server.core.server.contract.NotificationRemovedReason
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.NotificationIcon
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Platform bridge executed by the live [SynkroNotificationListenerService] on Android
 * (and faked in pure-JVM unit tests).
 */
interface NotificationPlatformBridge {
    fun snapshotActiveNotifications(): List<NotificationItem> = emptyList()
    fun cancelNotification(key: String)
    fun cancelAllClearable(keys: List<String>)
    fun invokeAction(key: String, actionId: String, replyText: String?)
}

/**
 * Pure-JVM stateful notification mirror engine (Task S-12).
 *
 * Enforces owner master switches (`FEATURE_DISABLED_BY_OWNER`) and Notification Access
 * permissions (`PERMISSION_DENIED`), maintains the live in-memory snapshot of active
 * notifications, emits canonical `notification.posted`, `notification.updated`, and
 * `notification.removed` WebSocket events, and delegates dismissals & RemoteInput replies
 * to the bound [NotificationPlatformBridge].
 */
class NotificationMirrorEngine(
    private val ownerSwitches: OwnerMasterSwitchesStore,
    private val permissionProbe: PermissionProbe,
    private val eventBus: SynkroEventBus,
    private val iconCache: AppIconCache,
    private val bridgeProvider: () -> NotificationPlatformBridge?,
) : NotificationsFeature {

    private val activeNotifications = ConcurrentHashMap<String, NotificationItem>()
    private val remoteDismissedKeys = ConcurrentHashMap.newKeySet<String>()

    /**
     * Replaces the in-memory snapshot upon initial listener bind without emitting
     * redundant per-item `notification.posted` bursts.
     */
    fun syncSnapshot(items: List<NotificationItem>) {
        activeNotifications.clear()
        remoteDismissedKeys.clear()
        items.forEach { item ->
            activeNotifications[item.key] = item
        }
    }

    /**
     * Clears the in-memory snapshot when the listener disconnects.
     */
    fun clearSnapshot() {
        activeNotifications.clear()
        remoteDismissedKeys.clear()
    }

    /**
     * Called by [SynkroNotificationListenerService.onNotificationPosted].
     * Emits `notification.posted` for a new key or `notification.updated` for an existing key.
     */
    suspend fun onNotificationPosted(item: NotificationItem) {
        val previous = activeNotifications.put(item.key, item)
        if (!ownerSwitches.current().notifications) return
        val eventType = if (previous == null) {
            WsEventTypes.NOTIFICATION_POSTED
        } else {
            WsEventTypes.NOTIFICATION_UPDATED
        }
        val payload = SynkroJson.instance.encodeToJsonElement(item).jsonObject
        eventBus.publish(
            type = eventType,
            topic = WsTopic.NOTIFICATIONS,
            payload = payload,
        )
    }

    /**
     * Called by [SynkroNotificationListenerService.onNotificationRemoved].
     * Overrides reason to `remote_dismissed` if the dismissal originated from Synkro's API.
     */
    suspend fun onNotificationRemoved(key: String, reason: NotificationRemovedReason) {
        activeNotifications.remove(key)
        val effectiveReason = if (remoteDismissedKeys.remove(key)) {
            NotificationRemovedReason.REMOTE_DISMISSED
        } else {
            reason
        }
        if (!ownerSwitches.current().notifications) return
        val event = NotificationRemovedEvent(key = key, reason = effectiveReason)
        val payload = SynkroJson.instance.encodeToJsonElement(event).jsonObject
        eventBus.publish(
            type = WsEventTypes.NOTIFICATION_REMOVED,
            topic = WsTopic.NOTIFICATIONS,
            payload = payload,
        )
    }

    override suspend fun listNotifications(includeOngoing: Boolean): NotificationListResponse {
        enforceAccess()
        val items = activeNotifications.values
            .asSequence()
            .filter { includeOngoing || !it.isOngoing }
            .sortedByDescending { it.postedAt }
            .toList()
        return NotificationListResponse(items = items)
    }

    override suspend fun getAppIcon(packageName: String): NotificationIcon? {
        enforceAccess()
        return iconCache.getOrLoad(packageName)
    }

    override suspend fun dismissNotification(notificationKey: String) {
        enforceAccess()
        val item = activeNotifications[notificationKey]
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Notification '$notificationKey' was not found.",
                details = buildJsonObject { put("key", JsonPrimitive(notificationKey)) },
                retryable = false,
            )
        if (!item.isClearable) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Conflict,
                code = ErrorCodes.NOTIFICATION_NOT_CLEARABLE,
                category = ErrorCategory.CONFLICT,
                message = "Notification '$notificationKey' is ongoing or system-protected and cannot be dismissed.",
                details = buildJsonObject { put("key", JsonPrimitive(notificationKey)) },
                retryable = false,
            )
        }
        val bridge = requireBridge()
        remoteDismissedKeys.add(notificationKey)
        try {
            bridge.cancelNotification(notificationKey)
        } catch (ex: SynkroApiException) {
            remoteDismissedKeys.remove(notificationKey)
            throw ex
        } catch (ex: Throwable) {
            remoteDismissedKeys.remove(notificationKey)
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InternalServerError,
                code = ErrorCodes.INTERNAL_ERROR,
                category = ErrorCategory.INTERNAL,
                message = "Failed to dismiss notification: ${ex.message ?: "unknown error"}",
                retryable = true,
                cause = ex,
            )
        }
    }

    override suspend fun dismissAllNotifications() {
        enforceAccess()
        val bridge = requireBridge()
        val clearableKeys = activeNotifications.values
            .filter { it.isClearable }
            .map { it.key }
        if (clearableKeys.isEmpty()) return
        remoteDismissedKeys.addAll(clearableKeys)
        try {
            bridge.cancelAllClearable(clearableKeys)
        } catch (ex: SynkroApiException) {
            remoteDismissedKeys.removeAll(clearableKeys.toSet())
            throw ex
        } catch (ex: Throwable) {
            remoteDismissedKeys.removeAll(clearableKeys.toSet())
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InternalServerError,
                code = ErrorCodes.INTERNAL_ERROR,
                category = ErrorCategory.INTERNAL,
                message = "Failed to dismiss clearable notifications: ${ex.message ?: "unknown error"}",
                retryable = true,
                cause = ex,
            )
        }
    }

    override suspend fun invokeAction(
        notificationKey: String,
        actionId: String,
        request: NotificationActionRequest,
    ) {
        enforceAccess()
        val item = activeNotifications[notificationKey]
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Notification '$notificationKey' was not found.",
                details = buildJsonObject { put("key", JsonPrimitive(notificationKey)) },
                retryable = false,
            )
        val action = item.actions.firstOrNull { it.actionId == actionId }
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Action '$actionId' was not found on notification '$notificationKey'.",
                details = buildJsonObject {
                    put("key", JsonPrimitive(notificationKey))
                    put("action_id", JsonPrimitive(actionId))
                },
                retryable = false,
            )

        if (action.supportsReply && request.replyText.isNullOrBlank()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.UnprocessableEntity,
                code = ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED,
                category = ErrorCategory.VALIDATION,
                message = "Action '$actionId' requires a non-blank 'reply_text' payload.",
                details = buildJsonObject { put("action_id", JsonPrimitive(actionId)) },
                retryable = false,
            )
        }
        if (!action.supportsReply && request.replyText != null) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.UnprocessableEntity,
                code = ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED,
                category = ErrorCategory.VALIDATION,
                message = "Action '$actionId' does not accept RemoteInput 'reply_text'.",
                details = buildJsonObject { put("action_id", JsonPrimitive(actionId)) },
                retryable = false,
            )
        }

        val bridge = requireBridge()
        try {
            bridge.invokeAction(notificationKey, actionId, request.replyText)
        } catch (ex: SynkroApiException) {
            throw ex
        } catch (ex: Throwable) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.UnprocessableEntity,
                code = ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED,
                category = ErrorCategory.VALIDATION,
                message = "Failed to invoke notification action '$actionId': ${ex.message ?: "PendingIntent unavailable"}",
                details = buildJsonObject { put("action_id", JsonPrimitive(actionId)) },
                retryable = false,
                cause = ex,
            )
        }
    }

    private fun enforceAccess() {
        if (!ownerSwitches.current().notifications) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "Notification mirroring is disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'Notifications' in the Synkro Android companion app.",
            )
        }
        val perms = permissionProbe.probe()
        if (!perms.notificationListenerEnabled) {
            val restrictedHint = if (perms.isAndroid13OrHigher) {
                " On Android 13-15 sideloaded builds, enable 'Allow restricted settings' in App Info first."
            } else {
                ""
            }
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PERMISSION_DENIED,
                category = ErrorCategory.PERMISSION,
                message = "Notification listener access has not been granted on the Android device.",
                details = buildJsonObject {
                    put("permission", JsonPrimitive("BIND_NOTIFICATION_LISTENER_SERVICE"))
                    put("restricted_setting_hint", JsonPrimitive(perms.isAndroid13OrHigher))
                },
                retryable = false,
                remediation = "Open Synkro on Android -> Permissions -> Notification Access.$restrictedHint",
            )
        }
    }

    private fun requireBridge(): NotificationPlatformBridge =
        bridgeProvider() ?: throw SynkroApiException(
            httpStatus = HttpStatusCode.Forbidden,
            code = ErrorCodes.PERMISSION_DENIED,
            category = ErrorCategory.PERMISSION,
            message = "Synkro NotificationListenerService is not currently bound by Android.",
            details = buildJsonObject {
                put("permission", JsonPrimitive("BIND_NOTIFICATION_LISTENER_SERVICE"))
            },
            retryable = true,
            remediation = "Toggle Synkro Notification Access off and back on in Android Settings if the service failed to rebind.",
        )
}
