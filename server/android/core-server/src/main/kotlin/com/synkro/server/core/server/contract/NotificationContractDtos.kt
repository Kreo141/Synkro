package com.synkro.server.core.server.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Notification contract DTOs matching shared/schemas/notification.schema.json (contracts-v1.0.0).
 */
@Serializable
data class NotificationAction(
    @SerialName("action_id") val actionId: String,
    val title: String,
    @SerialName("supports_reply") val supportsReply: Boolean,
    @SerialName("reply_placeholder") val replyPlaceholder: String? = null,
)

@Serializable
data class NotificationItem(
    val key: String,
    @SerialName("package_name") val packageName: String,
    @SerialName("app_name") val appName: String,
    val title: String? = null,
    val text: String? = null,
    @SerialName("big_text") val bigText: String? = null,
    @SerialName("sub_text") val subText: String? = null,
    @SerialName("group_key") val groupKey: String? = null,
    val category: String? = null,
    @SerialName("posted_at") val postedAt: String,
    @SerialName("is_clearable") val isClearable: Boolean,
    @SerialName("is_ongoing") val isOngoing: Boolean,
    @SerialName("is_redacted_sensitive") val isRedactedSensitive: Boolean = false,
    val actions: List<NotificationAction>,
)

@Serializable
data class NotificationListResponse(
    val items: List<NotificationItem>,
)

@Serializable
data class NotificationActionRequest(
    @SerialName("reply_text") val replyText: String? = null,
) {
    fun validate(): List<String> = buildList {
        if (replyText != null && replyText.length > MAX_REPLY_TEXT_LENGTH) {
            add("reply_text exceeds maxLength $MAX_REPLY_TEXT_LENGTH")
        }
    }

    companion object {
        const val MAX_REPLY_TEXT_LENGTH: Int = 4096
    }
}

@Serializable
enum class NotificationRemovedReason {
    @SerialName("user_dismissed")
    USER_DISMISSED,

    @SerialName("remote_dismissed")
    REMOTE_DISMISSED,

    @SerialName("app_canceled")
    APP_CANCELED,

    @SerialName("timeout")
    TIMEOUT,

    @SerialName("other")
    OTHER,
}

@Serializable
data class NotificationRemovedEvent(
    val key: String,
    val reason: NotificationRemovedReason,
)
