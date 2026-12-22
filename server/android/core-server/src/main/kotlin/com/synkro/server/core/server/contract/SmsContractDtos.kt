package com.synkro.server.core.server.contract

import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.util.UUID

/**
 * Canonical SMS Management DTOs strictly conforming to
 * `shared/schemas/sms.schema.json` and `shared/contracts/openapi.yaml` (`contracts-v1.0.0`, Tasks S-15 & S-16).
 */
@Serializable
enum class SmsMessageStatus {
    @SerialName("received")
    RECEIVED,

    @SerialName("queued")
    QUEUED,

    @SerialName("sending")
    SENDING,

    @SerialName("sent")
    SENT,

    @SerialName("delivered")
    DELIVERED,

    @SerialName("failed")
    FAILED,
}

@Serializable
enum class SmsDirection {
    @SerialName("inbound")
    INBOUND,

    @SerialName("outbound")
    OUTBOUND,
}

@Serializable
data class SmsSubscription(
    @SerialName("subscription_id")
    val subscriptionId: Int,
    @SerialName("slot_index")
    val slotIndex: Int,
    @SerialName("display_name")
    val displayName: String,
    @SerialName("carrier_name")
    val carrierName: String? = null,
    @SerialName("phone_number")
    val phoneNumber: String? = null,
    @SerialName("is_default")
    val isDefault: Boolean,
)

@Serializable
data class SmsSubscriptionListResponse(
    val items: List<SmsSubscription>,
)

@Serializable
data class SmsConversation(
    @SerialName("thread_id")
    val threadId: String,
    val addresses: List<String>,
    @SerialName("contact_name")
    val contactName: String? = null,
    val snippet: String,
    @SerialName("unread_count")
    val unreadCount: Int,
    @SerialName("message_count")
    val messageCount: Int,
    @SerialName("last_message_at")
    val lastMessageAt: String,
)

@Serializable
data class SmsMessage(
    @SerialName("message_id")
    val messageId: String,
    @SerialName("client_message_id")
    val clientMessageId: String? = null,
    @SerialName("thread_id")
    val threadId: String,
    val direction: SmsDirection,
    val address: String,
    @SerialName("contact_name")
    val contactName: String? = null,
    val body: String,
    val status: SmsMessageStatus,
    val read: Boolean? = null,
    @SerialName("subscription_id")
    val subscriptionId: Int? = null,
    val timestamp: String,
)

@Serializable
data class SmsConversationListResponse(
    val items: List<SmsConversation>,
    @SerialName("next_cursor")
    val nextCursor: String? = null,
    @SerialName("has_more")
    val hasMore: Boolean,
)

@Serializable
data class SmsMessageListResponse(
    val items: List<SmsMessage>,
    @SerialName("next_cursor")
    val nextCursor: String? = null,
    @SerialName("has_more")
    val hasMore: Boolean,
)

@Serializable
data class SendSmsRequest(
    @SerialName("client_message_id")
    val clientMessageId: String,
    val recipient: String,
    val body: String,
    @SerialName("subscription_id")
    val subscriptionId: Int? = null,
) {
    fun validate() {
        val invalidFields = mutableListOf<String>()
        val isValidUuid = runCatching { UUID.fromString(clientMessageId) }.isSuccess
        if (!isValidUuid) {
            invalidFields.add("client_message_id")
        }
        val trimmedRecipient = recipient.trim()
        if (trimmedRecipient.length !in 2..32) {
            invalidFields.add("recipient")
        }
        if (body.isEmpty() || body.length > 4096) {
            invalidFields.add("body")
        }
        if (invalidFields.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Invalid SMS send request: ${invalidFields.joinToString(", ")}.",
                details = buildJsonObject {
                    put(
                        "fields",
                        buildJsonArray { invalidFields.forEach { add(JsonPrimitive(it)) } },
                    )
                },
                retryable = false,
            )
        }
    }
}

@Serializable
data class SendSmsResponse(
    @SerialName("message_id")
    val messageId: String,
    @SerialName("client_message_id")
    val clientMessageId: String,
    val status: SmsMessageStatus,
    @SerialName("parts_count")
    val partsCount: Int,
    @SerialName("accepted_at")
    val acceptedAt: String,
)

@Serializable
data class SmsStatusEvent(
    @SerialName("message_id")
    val messageId: String,
    @SerialName("client_message_id")
    val clientMessageId: String? = null,
    val status: SmsMessageStatus,
    @SerialName("error_code")
    val errorCode: String? = null,
    @SerialName("updated_at")
    val updatedAt: String,
)
