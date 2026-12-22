package com.synkro.server.feature.sms

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.privileges.OwnerMasterSwitchesStore
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.SendSmsRequest
import com.synkro.server.core.server.contract.SendSmsResponse
import com.synkro.server.core.server.contract.SmsConversation
import com.synkro.server.core.server.contract.SmsConversationListResponse
import com.synkro.server.core.server.contract.SmsMessage
import com.synkro.server.core.server.contract.SmsMessageListResponse
import com.synkro.server.core.server.contract.SmsMessageStatus
import com.synkro.server.core.server.contract.SmsStatusEvent
import com.synkro.server.core.server.contract.SmsSubscription
import com.synkro.server.core.server.contract.SmsSubscriptionListResponse
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.CursorCodec
import com.synkro.server.core.server.http.SmsController
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID

data class SmsPage<T>(
    val items: List<T>,
    val hasMore: Boolean,
)

/**
 * Platform storage abstraction for querying Android SMS threads, messages, and SIM subscriptions (Task S-15).
 */
interface SmsRepository {
    suspend fun listConversations(limit: Int, offset: Int): SmsPage<SmsConversation>

    suspend fun listMessages(threadId: String, limit: Int, offset: Int): SmsPage<SmsMessage>

    suspend fun listSubscriptions(): List<SmsSubscription>
}

/**
 * Platform radio abstraction for dispatching single/multipart SMS via `SmsManager` (Task S-16).
 */
interface SmsDispatchAdapter {
    fun calculatePartsCount(body: String, subscriptionId: Int?): Int

    @Throws(Exception::class)
    fun dispatchSms(
        messageId: String,
        clientMessageId: String,
        recipient: String,
        body: String,
        subscriptionId: Int?,
    )
}

/**
 * Pure-JVM SMS management engine implementing `SmsController` (Tasks S-15 & S-16):
 * - Enforces owner master switches (`smsRead`, `smsSend`) and runtime permissions with Android 13+ Restricted Settings hints
 * - Cursor-based pagination for conversations and messages
 * - 24-hour `client_message_id` idempotency cache for `POST /api/v1/sms/send`
 * - Sliding-window rate limiter (default 20 SMS/minute -> `429 RATE_LIMITED`)
 * - Emits live `sms.received` and `sms.status_updated` WS events on topic `sms`
 * - Records privacy-safe audit entries (never logging SMS message body)
 */
class SmsManagerEngine(
    private val repository: SmsRepository,
    private val dispatchAdapter: SmsDispatchAdapter,
    private val ownerSwitches: OwnerMasterSwitchesStore,
    private val permissionProbe: PermissionProbe,
    private val eventBus: SynkroEventBus,
    private val auditLogRepository: AuditLogRepository? = null,
    private val maxSendsPerMinute: Int = DEFAULT_MAX_SENDS_PER_MINUTE,
    private val idempotencyTtl: Duration = DEFAULT_IDEMPOTENCY_TTL,
    private val clock: Clock = Clock.systemUTC(),
) : SmsController {

    private data class IdempotencyRecord(
        val response: SendSmsResponse,
        val expiresAt: Instant,
    )

    private val lock = Any()
    private val idempotencyCache = LinkedHashMap<String, IdempotencyRecord>()
    private val recentSendTimestamps = ArrayDeque<Instant>()

    override suspend fun listConversations(limit: Int, cursor: String?): SmsConversationListResponse {
        requireReadAllowed()
        val offset = CursorCodec.decodeOffset(cursor)
        val page = repository.listConversations(limit = limit, offset = offset)
        val nextCursor = if (page.hasMore) CursorCodec.encodeOffset(offset + page.items.size) else null
        return SmsConversationListResponse(
            items = page.items,
            nextCursor = nextCursor,
            hasMore = page.hasMore,
        )
    }

    override suspend fun listMessages(
        threadId: String,
        limit: Int,
        cursor: String?,
    ): SmsMessageListResponse {
        requireReadAllowed()
        val offset = CursorCodec.decodeOffset(cursor)
        val page = repository.listMessages(threadId = threadId, limit = limit, offset = offset)
        val nextCursor = if (page.hasMore) CursorCodec.encodeOffset(offset + page.items.size) else null
        return SmsMessageListResponse(
            items = page.items,
            nextCursor = nextCursor,
            hasMore = page.hasMore,
        )
    }

    override suspend fun listSubscriptions(): SmsSubscriptionListResponse {
        val switches = ownerSwitches.current()
        if (!switches.smsRead && !switches.smsSend) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "SMS access is disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'SMS Read' or 'SMS Send' in Synkro on Android.",
            )
        }
        return SmsSubscriptionListResponse(items = repository.listSubscriptions())
    }

    override suspend fun sendSms(clientId: String, request: SendSmsRequest): SendSmsResponse {
        request.validate()
        requireSendAllowed()

        val now = clock.instant()
        val cached = synchronized(lock) {
            pruneIdempotencyLocked(now)
            idempotencyCache[request.clientMessageId]?.response
        }
        if (cached != null) {
            return cached
        }

        // Enforce sliding-window rate limit (default 20 SMS/min)
        synchronized(lock) {
            val cutoff = now.minus(Duration.ofMinutes(1))
            while (recentSendTimestamps.isNotEmpty() && recentSendTimestamps.first().isBefore(cutoff)) {
                recentSendTimestamps.removeFirst()
            }
            if (recentSendTimestamps.size >= maxSendsPerMinute) {
                val oldest = recentSendTimestamps.first()
                val retryAfterMs = Duration.between(now, oldest.plus(Duration.ofMinutes(1)))
                    .toMillis()
                    .coerceAtLeast(1_000L)
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.TooManyRequests,
                    code = ErrorCodes.RATE_LIMITED,
                    category = ErrorCategory.RATE_LIMIT,
                    message = "SMS send rate limit exceeded ($maxSendsPerMinute messages/minute).",
                    retryable = true,
                    retryAfterMs = retryAfterMs,
                    remediation = "Wait briefly before sending additional SMS messages.",
                )
            }
            recentSendTimestamps.addLast(now)
        }

        val messageId = "sms_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val partsCount = dispatchAdapter.calculatePartsCount(request.body, request.subscriptionId)
            .coerceAtLeast(1)
        val acceptedAt = DateTimeFormatter.ISO_INSTANT.format(now)

        try {
            dispatchAdapter.dispatchSms(
                messageId = messageId,
                clientMessageId = request.clientMessageId,
                recipient = request.recipient.trim(),
                body = request.body,
                subscriptionId = request.subscriptionId,
            )
        } catch (ex: SynkroApiException) {
            throw ex
        } catch (ex: Exception) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadGateway,
                code = ErrorCodes.SMS_SEND_FAILED,
                category = ErrorCategory.NETWORK,
                message = "Carrier/radio rejected SMS dispatch.",
                details = buildJsonObject {
                    put("radio_error_code", JsonPrimitive(ex.javaClass.simpleName))
                },
                retryable = true,
            )
        }

        val response = SendSmsResponse(
            messageId = messageId,
            clientMessageId = request.clientMessageId,
            status = SmsMessageStatus.QUEUED,
            partsCount = partsCount,
            acceptedAt = acceptedAt,
        )

        synchronized(lock) {
            idempotencyCache[request.clientMessageId] = IdempotencyRecord(
                response = response,
                expiresAt = now.plus(idempotencyTtl),
            )
            while (idempotencyCache.size > MAX_IDEMPOTENCY_ENTRIES) {
                val firstKey = idempotencyCache.keys.firstOrNull() ?: break
                idempotencyCache.remove(firstKey)
            }
        }

        auditLogRepository?.record(
            AuditLogEntry(
                timestampUtc = acceptedAt,
                timestampEpochMs = now.toEpochMilli(),
                clientId = clientId,
                clientName = null,
                sourceIp = null,
                category = "sms",
                action = "sms.send",
                targetSummary = com.synkro.server.core.server.auth.AuditLogRedactor.sanitize(
                    "parts=$partsCount recipient_tail=${maskRecipient(request.recipient)}",
                ),
                outcome = com.synkro.server.core.server.auth.AuditOutcome.ALLOWED,
            ),
        )

        return response
    }

    /**
     * Called by `SmsBroadcastReceiver` when Android receives an incoming SMS (`SMS_RECEIVED`).
     */
    suspend fun onIncomingSms(message: SmsMessage) {
        if (!ownerSwitches.current().smsRead) return
        val payload = SynkroJson.instance.encodeToJsonElement(message).jsonObject
        eventBus.publish(
            type = WsEventTypes.SMS_RECEIVED,
            topic = WsTopic.SMS,
            payload = payload,
        )
    }

    /**
     * Called by `SmsBroadcastReceiver` when carrier `SENT` or `DELIVERED` broadcast arrives.
     */
    suspend fun onDeliveryStatusUpdate(
        messageId: String,
        clientMessageId: String?,
        status: SmsMessageStatus,
        errorCode: String? = null,
    ) {
        val now = clock.instant()
        if (clientMessageId != null) {
            synchronized(lock) {
                idempotencyCache[clientMessageId]?.let { existing ->
                    idempotencyCache[clientMessageId] = existing.copy(
                        response = existing.response.copy(status = status),
                    )
                }
            }
        }
        val event = SmsStatusEvent(
            messageId = messageId,
            clientMessageId = clientMessageId,
            status = status,
            errorCode = errorCode,
            updatedAt = DateTimeFormatter.ISO_INSTANT.format(now),
        )
        val payload = SynkroJson.instance.encodeToJsonElement(event).jsonObject
        eventBus.publish(
            type = WsEventTypes.SMS_STATUS_UPDATED,
            topic = WsTopic.SMS,
            payload = payload,
        )
    }

    private fun requireReadAllowed() {
        if (!ownerSwitches.current().smsRead) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "SMS reading is disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'SMS Read' in Synkro on Android.",
            )
        }
        val perms = permissionProbe.probe()
        if (!perms.smsReadGranted) {
            val restrictedHint = if (perms.isAndroid13OrHigher) {
                " On Android 13+ sideloaded builds, unlock 'Allow restricted settings' in App Info first."
            } else {
                ""
            }
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PERMISSION_DENIED,
                category = ErrorCategory.PERMISSION,
                message = "READ_SMS permission has not been granted on the Android device.",
                details = buildJsonObject {
                    put("permission", JsonPrimitive("android.permission.READ_SMS"))
                    put("restricted_setting_hint", JsonPrimitive(perms.isAndroid13OrHigher))
                },
                retryable = false,
                remediation = "Grant READ_SMS permission in Synkro on Android.$restrictedHint",
            )
        }
    }

    private fun requireSendAllowed() {
        if (!ownerSwitches.current().smsSend) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "SMS sending is disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'SMS Send' in Synkro on Android.",
            )
        }
        val perms = permissionProbe.probe()
        if (!perms.smsSendGranted) {
            val restrictedHint = if (perms.isAndroid13OrHigher) {
                " On Android 13+ sideloaded builds, unlock 'Allow restricted settings' in App Info first."
            } else {
                ""
            }
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.PERMISSION_DENIED,
                category = ErrorCategory.PERMISSION,
                message = "SEND_SMS permission has not been granted on the Android device.",
                details = buildJsonObject {
                    put("permission", JsonPrimitive("android.permission.SEND_SMS"))
                    put("restricted_setting_hint", JsonPrimitive(perms.isAndroid13OrHigher))
                },
                retryable = false,
                remediation = "Grant SEND_SMS permission in Synkro on Android.$restrictedHint",
            )
        }
    }

    private fun pruneIdempotencyLocked(now: Instant) {
        val iterator = idempotencyCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.expiresAt.isBefore(now)) {
                iterator.remove()
            }
        }
    }

    private fun maskRecipient(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.length <= 4) "***" else "***${trimmed.takeLast(4)}"
    }

    companion object {
        const val DEFAULT_MAX_SENDS_PER_MINUTE: Int = 20
        val DEFAULT_IDEMPOTENCY_TTL: Duration = Duration.ofHours(24)
        private const val MAX_IDEMPOTENCY_ENTRIES: Int = 2048
    }
}
