package com.synkro.server.feature.notifications

import android.app.Notification
import android.content.pm.PackageManager
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.synkro.server.core.server.contract.NotificationAction
import com.synkro.server.core.server.contract.NotificationItem
import com.synkro.server.core.server.contract.NotificationRemovedReason
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Maps Android [StatusBarNotification] records and removal reason codes into canonical
 * Synkro contract DTOs, including Android 15 (API 35+) sensitive/OTP redaction detection.
 */
object NotificationMapper {

    // Known Android 15+ redacted placeholder phrases emitted by system when OTP/sensitive content is hidden.
    private val REDACTED_TEXT_MARKERS: Set<String> = setOf(
        "sensitive notification content hidden",
        "contents hidden",
    )

    fun toNotificationItem(
        sbn: StatusBarNotification,
        packageManager: PackageManager?,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ): NotificationItem {
        val notification = sbn.notification
        val extras = notification.extras

        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotEmpty() }
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.takeIf { it.isNotEmpty() }
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotEmpty() }
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.takeIf { it.isNotEmpty() }

        val appName = resolveAppName(sbn.packageName, packageManager)
        val actions = extractActions(notification.actions)
        val isRedactedSensitive = detectSensitiveRedaction(
            notification = notification,
            title = title,
            text = text,
            apiLevel = apiLevel,
        )

        return NotificationItem(
            key = sbn.key,
            packageName = sbn.packageName,
            appName = appName,
            title = title,
            text = text,
            bigText = bigText,
            subText = subText,
            groupKey = sbn.groupKey?.takeIf { it.isNotBlank() },
            category = notification.category?.takeIf { it.isNotBlank() },
            postedAt = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(sbn.postTime)),
            isClearable = sbn.isClearable,
            isOngoing = sbn.isOngoing,
            isRedactedSensitive = isRedactedSensitive,
            actions = actions,
        )
    }

    fun extractActions(rawActions: Array<Notification.Action>?): List<NotificationAction> {
        if (rawActions.isNullOrEmpty()) return emptyList()
        return rawActions.mapIndexed { index, action ->
            val remoteInputs = action.remoteInputs
            val supportsReply = !remoteInputs.isNullOrEmpty()
            val actionId = buildActionId(index = index, supportsReply = supportsReply)
            val title = action.title?.toString()?.takeIf { it.isNotBlank() } ?: if (supportsReply) "Reply" else "Action"
            val placeholder = if (supportsReply) {
                remoteInputs.firstOrNull()?.label?.toString()?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            NotificationAction(
                actionId = actionId,
                title = title,
                supportsReply = supportsReply,
                replyPlaceholder = placeholder,
            )
        }
    }

    fun buildActionId(index: Int, supportsReply: Boolean): String =
        if (supportsReply) "reply_$index" else "action_$index"

    /**
     * Detects Android 15 (API 35+) sensitive/OTP notification redaction without depending on
     * hidden/system-only SDK symbols.
     */
    internal fun detectSensitiveRedaction(
        notification: Notification,
        title: String?,
        text: String?,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (apiLevel < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return false
        }
        val extras = notification.extras
        if (extras != null && extras.getBoolean("android.sensitiveContent", false)) {
            return true
        }
        val normalizedText = text?.trim()?.lowercase()
        if (normalizedText != null && normalizedText in REDACTED_TEXT_MARKERS) {
            return true
        }
        if (notification.visibility == Notification.VISIBILITY_SECRET && title == null && text == null) {
            return true
        }
        return false
    }

    fun mapRemovalReason(reason: Int): NotificationRemovedReason = when (reason) {
        NotificationListenerService.REASON_CANCEL,
        NotificationListenerService.REASON_CANCEL_ALL,
        NotificationListenerService.REASON_CLICK,
        -> NotificationRemovedReason.USER_DISMISSED

        NotificationListenerService.REASON_LISTENER_CANCEL,
        NotificationListenerService.REASON_LISTENER_CANCEL_ALL,
        -> NotificationRemovedReason.REMOTE_DISMISSED

        NotificationListenerService.REASON_APP_CANCEL,
        NotificationListenerService.REASON_APP_CANCEL_ALL,
        NotificationListenerService.REASON_PACKAGE_CHANGED,
        NotificationListenerService.REASON_USER_STOPPED,
        NotificationListenerService.REASON_PACKAGE_BANNED,
        NotificationListenerService.REASON_CHANNEL_BANNED,
        NotificationListenerService.REASON_UNAUTOBUNDLED,
        NotificationListenerService.REASON_GROUP_SUMMARY_CANCELED,
        NotificationListenerService.REASON_GROUP_OPTIMIZATION,
        NotificationListenerService.REASON_PACKAGE_SUSPENDED,
        -> NotificationRemovedReason.APP_CANCELED

        NotificationListenerService.REASON_TIMEOUT,
        NotificationListenerService.REASON_SNOOZED,
        -> NotificationRemovedReason.TIMEOUT

        else -> NotificationRemovedReason.OTHER
    }

    private fun resolveAppName(packageName: String, packageManager: PackageManager?): String {
        if (packageManager == null) return packageName
        return runCatching {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() }
        }.getOrNull() ?: packageName
    }
}
