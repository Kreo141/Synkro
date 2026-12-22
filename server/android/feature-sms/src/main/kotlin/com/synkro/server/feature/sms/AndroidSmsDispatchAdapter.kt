package com.synkro.server.feature.sms

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.synkro.server.core.server.contract.SmsDirection
import com.synkro.server.core.server.contract.SmsMessage
import com.synkro.server.core.server.contract.SmsMessageStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android `SmsManager` dispatcher supporting multipart SMS, dual-SIM `subscription_id`,
 * and carrier `SENT` / `DELIVERED` broadcast callbacks (Task S-16).
 */
@Singleton
class AndroidSmsDispatchAdapter @Inject constructor(
    @ApplicationContext private val context: Context,
) : SmsDispatchAdapter {

    private val requestCodeCounter = AtomicInteger(20_000)

    override fun calculatePartsCount(body: String, subscriptionId: Int?): Int {
        val manager = resolveSmsManager(subscriptionId)
        return runCatching { manager.divideMessage(body).size }.getOrDefault(1).coerceAtLeast(1)
    }

    override fun dispatchSms(
        messageId: String,
        clientMessageId: String,
        recipient: String,
        body: String,
        subscriptionId: Int?,
    ) {
        val manager = resolveSmsManager(subscriptionId)
        val parts = manager.divideMessage(body)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        if (parts.size <= 1) {
            val sentIntent = buildStatusPendingIntent(ACTION_SMS_SENT, messageId, clientMessageId, pendingFlags)
            val deliveredIntent = buildStatusPendingIntent(ACTION_SMS_DELIVERED, messageId, clientMessageId, pendingFlags)
            manager.sendTextMessage(recipient, null, body, sentIntent, deliveredIntent)
        } else {
            val sentIntents = ArrayList<PendingIntent>(parts.size)
            val deliveredIntents = ArrayList<PendingIntent>(parts.size)
            for (index in parts.indices) {
                val isLast = index == parts.lastIndex
                sentIntents.add(
                    buildStatusPendingIntent(
                        action = ACTION_SMS_SENT,
                        messageId = messageId,
                        clientMessageId = clientMessageId,
                        flags = pendingFlags,
                        isFinalPart = isLast,
                    ),
                )
                deliveredIntents.add(
                    buildStatusPendingIntent(
                        action = ACTION_SMS_DELIVERED,
                        messageId = messageId,
                        clientMessageId = clientMessageId,
                        flags = pendingFlags,
                        isFinalPart = isLast,
                    ),
                )
            }
            manager.sendMultipartTextMessage(recipient, null, parts, sentIntents, deliveredIntents)
        }
    }

    private fun resolveSmsManager(subscriptionId: Int?): SmsManager {
        val effectiveSubId = subscriptionId ?: SubscriptionManager.getDefaultSmsSubscriptionId()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
                ?: throw IllegalStateException("SmsManager system service unavailable")
            if (effectiveSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                base.createForSubscriptionId(effectiveSubId)
            } else {
                base
            }
        } else {
            @Suppress("DEPRECATION")
            if (effectiveSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                SmsManager.getSmsManagerForSubscriptionId(effectiveSubId)
            } else {
                SmsManager.getDefault()
            }
        }
    }

    private fun buildStatusPendingIntent(
        action: String,
        messageId: String,
        clientMessageId: String,
        flags: Int,
        isFinalPart: Boolean = true,
    ): PendingIntent {
        val intent = Intent(action).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_MESSAGE_ID, messageId)
            putExtra(EXTRA_CLIENT_MESSAGE_ID, clientMessageId)
            putExtra(EXTRA_IS_FINAL_PART, isFinalPart)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeCounter.incrementAndGet(),
            intent,
            flags,
        )
    }

    companion object {
        const val ACTION_SMS_SENT: String = "com.synkro.server.SMS_SENT"
        const val ACTION_SMS_DELIVERED: String = "com.synkro.server.SMS_DELIVERED"
        const val EXTRA_MESSAGE_ID: String = "synkro_message_id"
        const val EXTRA_CLIENT_MESSAGE_ID: String = "synkro_client_message_id"
        const val EXTRA_IS_FINAL_PART: String = "synkro_is_final_part"
    }
}

/**
 * Dynamic lifecycle-scoped receiver managed by `SynkroCoreService` handling:
 * - Carrier `SENT` & `DELIVERED` intents -> `sms.status_updated` WS events
 * - Incoming `Telephony.Sms.Intents.SMS_RECEIVED_ACTION` -> `sms.received` WS events
 */
@Singleton
class SmsEventReceiver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val engine: SmsManagerEngine,
) {
    private var scope: CoroutineScope? = null
    private var statusReceiver: BroadcastReceiver? = null
    private var incomingReceiver: BroadcastReceiver? = null

    @Synchronized
    fun start(coroutineScope: CoroutineScope) {
        if (statusReceiver != null) return
        scope = coroutineScope

        val deliveryReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val messageId = intent.getStringExtra(AndroidSmsDispatchAdapter.EXTRA_MESSAGE_ID) ?: return
                val clientMessageId = intent.getStringExtra(AndroidSmsDispatchAdapter.EXTRA_CLIENT_MESSAGE_ID)
                val isFinalPart = intent.getBooleanExtra(AndroidSmsDispatchAdapter.EXTRA_IS_FINAL_PART, true)
                val code = resultCode

                val (status, errorCode) = when (action) {
                    AndroidSmsDispatchAdapter.ACTION_SMS_SENT -> {
                        if (code == Activity.RESULT_OK) {
                            if (!isFinalPart) return
                            SmsMessageStatus.SENT to null
                        } else {
                            SmsMessageStatus.FAILED to mapSentErrorCode(code)
                        }
                    }
                    AndroidSmsDispatchAdapter.ACTION_SMS_DELIVERED -> {
                        if (code == Activity.RESULT_OK) {
                            if (!isFinalPart) return
                            SmsMessageStatus.DELIVERED to null
                        } else {
                            SmsMessageStatus.FAILED to "DELIVERY_FAILED_$code"
                        }
                    }
                    else -> return
                }

                scope?.launch {
                    engine.onDeliveryStatusUpdate(
                        messageId = messageId,
                        clientMessageId = clientMessageId,
                        status = status,
                        errorCode = errorCode,
                    )
                }
            }
        }

        val statusFilter = IntentFilter().apply {
            addAction(AndroidSmsDispatchAdapter.ACTION_SMS_SENT)
            addAction(AndroidSmsDispatchAdapter.ACTION_SMS_DELIVERED)
        }
        ContextCompat.registerReceiver(
            context,
            deliveryReceiver,
            statusFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        statusReceiver = deliveryReceiver

        val smsIncoming = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
                val pdus = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return
                val first = pdus.first()
                val address = first.displayOriginatingAddress ?: first.originatingAddress ?: "Unknown"
                val combinedBody = pdus.joinToString(separator = "") { it.messageBody.orEmpty() }
                val timestampMs = first.timestampMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
                val subId = intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                    .takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }

                val threadId = runCatching {
                    Telephony.Threads.getOrCreateThreadId(context, address).toString()
                }.getOrElse { address }

                val message = SmsMessage(
                    messageId = "sms_in_${UUID.randomUUID().toString().replace("-", "").take(16)}",
                    clientMessageId = null,
                    threadId = threadId,
                    direction = SmsDirection.INBOUND,
                    address = address,
                    contactName = null,
                    body = combinedBody,
                    status = SmsMessageStatus.RECEIVED,
                    read = false,
                    subscriptionId = subId,
                    timestamp = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(timestampMs)),
                )
                scope?.launch {
                    engine.onIncomingSms(message)
                }
            }
        }

        val incomingFilter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
        ContextCompat.registerReceiver(
            context,
            smsIncoming,
            incomingFilter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        incomingReceiver = smsIncoming
    }

    @Synchronized
    fun stop() {
        statusReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        incomingReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        statusReceiver = null
        incomingReceiver = null
        scope = null
    }

    private fun mapSentErrorCode(resultCode: Int): String = when (resultCode) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "RADIO_GENERIC_FAILURE"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "NO_SERVICE"
        SmsManager.RESULT_ERROR_NULL_PDU -> "NULL_PDU"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "RADIO_OFF"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "CARRIER_LIMIT_EXCEEDED"
        SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED -> "SHORT_CODE_NOT_ALLOWED"
        SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> "SHORT_CODE_NEVER_ALLOWED"
        else -> "SMS_ERROR_$resultCode"
    }
}
