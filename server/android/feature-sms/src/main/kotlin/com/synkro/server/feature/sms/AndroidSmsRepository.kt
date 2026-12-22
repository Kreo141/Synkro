package com.synkro.server.feature.sms

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import com.synkro.server.core.server.contract.SmsConversation
import com.synkro.server.core.server.contract.SmsDirection
import com.synkro.server.core.server.contract.SmsMessage
import com.synkro.server.core.server.contract.SmsMessageStatus
import com.synkro.server.core.server.contract.SmsSubscription
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android `ContentResolver` repository reading SMS threads, messages, optional contact names,
 * and dual-SIM subscriptions without requiring the Default SMS App role (Task S-15).
 */
@Singleton
class AndroidSmsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) : SmsRepository {

    override suspend fun listConversations(limit: Int, offset: Int): SmsPage<SmsConversation> =
        withContext(Dispatchers.IO) {
            val threads = LinkedHashMap<String, ThreadAccumulator>()
            val projection = arrayOf(
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.READ,
            )

            runCatching {
                context.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${Telephony.Sms.DATE} DESC",
                )?.use { cursor ->
                    val idxThread = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)
                    val idxAddress = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                    val idxBody = cursor.getColumnIndex(Telephony.Sms.BODY)
                    val idxDate = cursor.getColumnIndex(Telephony.Sms.DATE)
                    val idxRead = cursor.getColumnIndex(Telephony.Sms.READ)

                    while (cursor.moveToNext()) {
                        val threadId = if (idxThread >= 0) cursor.getString(idxThread) ?: continue else continue
                        val address = if (idxAddress >= 0) cursor.getString(idxAddress)?.trim().orEmpty() else ""
                        val body = if (idxBody >= 0) cursor.getString(idxBody).orEmpty() else ""
                        val dateMs = if (idxDate >= 0) cursor.getLong(idxDate) else 0L
                        val isRead = if (idxRead >= 0) cursor.getInt(idxRead) != 0 else true

                        val acc = threads.getOrPut(threadId) {
                            ThreadAccumulator(
                                threadId = threadId,
                                snippet = body.take(160),
                                lastMessageAtMs = dateMs,
                            )
                        }
                        if (address.isNotEmpty()) {
                            acc.addresses.add(address)
                        }
                        acc.messageCount++
                        if (!isRead) acc.unreadCount++
                        if (dateMs > acc.lastMessageAtMs) {
                            acc.lastMessageAtMs = dateMs
                            acc.snippet = body.take(160)
                        }
                    }
                }
            }

            val allSorted = threads.values.sortedByDescending { it.lastMessageAtMs }
            val safeOffset = offset.coerceAtLeast(0).coerceAtMost(allSorted.size)
            val end = (safeOffset + limit).coerceAtMost(allSorted.size)
            val slice = allSorted.subList(safeOffset, end)
            val canReadContacts = hasPermission(Manifest.permission.READ_CONTACTS)

            val items = slice.map { acc ->
                val primaryAddress = acc.addresses.firstOrNull()
                val contactName = if (canReadContacts && primaryAddress != null) {
                    lookupContactName(primaryAddress)
                } else {
                    null
                }
                SmsConversation(
                    threadId = acc.threadId,
                    addresses = acc.addresses.toList(),
                    contactName = contactName,
                    snippet = acc.snippet,
                    unreadCount = acc.unreadCount,
                    messageCount = acc.messageCount,
                    lastMessageAt = DateTimeFormatter.ISO_INSTANT.format(
                        Instant.ofEpochMilli(acc.lastMessageAtMs.coerceAtLeast(0L)),
                    ),
                )
            }
            SmsPage(items = items, hasMore = end < allSorted.size)
        }

    override suspend fun listMessages(
        threadId: String,
        limit: Int,
        offset: Int,
    ): SmsPage<SmsMessage> = withContext(Dispatchers.IO) {
        val collected = mutableListOf<SmsMessage>()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.STATUS,
            Telephony.Sms.SUBSCRIPTION_ID,
        )
        val canReadContacts = hasPermission(Manifest.permission.READ_CONTACTS)
        val contactCache = HashMap<String, String?>()

        runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                "${Telephony.Sms.THREAD_ID} = ?",
                arrayOf(threadId),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val idxId = cursor.getColumnIndex(Telephony.Sms._ID)
                val idxAddress = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val idxBody = cursor.getColumnIndex(Telephony.Sms.BODY)
                val idxDate = cursor.getColumnIndex(Telephony.Sms.DATE)
                val idxType = cursor.getColumnIndex(Telephony.Sms.TYPE)
                val idxRead = cursor.getColumnIndex(Telephony.Sms.READ)
                val idxStatus = cursor.getColumnIndex(Telephony.Sms.STATUS)
                val idxSubId = cursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

                var rowIndex = 0
                val targetEnd = offset + limit + 1 // +1 to detect hasMore
                while (cursor.moveToNext() && rowIndex < targetEnd) {
                    if (rowIndex >= offset) {
                        val id = if (idxId >= 0) cursor.getString(idxId) ?: rowIndex.toString() else rowIndex.toString()
                        val address = if (idxAddress >= 0) cursor.getString(idxAddress)?.trim().orEmpty() else ""
                        val body = if (idxBody >= 0) cursor.getString(idxBody).orEmpty() else ""
                        val dateMs = if (idxDate >= 0) cursor.getLong(idxDate) else 0L
                        val type = if (idxType >= 0) cursor.getInt(idxType) else Telephony.Sms.MESSAGE_TYPE_INBOX
                        val isRead = if (idxRead >= 0) cursor.getInt(idxRead) != 0 else true
                        val statusCode = if (idxStatus >= 0) cursor.getInt(idxStatus) else Telephony.Sms.STATUS_NONE
                        val subId = if (idxSubId >= 0 && !cursor.isNull(idxSubId)) {
                            cursor.getInt(idxSubId).takeIf { it >= 0 }
                        } else {
                            null
                        }

                        val (direction, status) = mapSmsTypeAndStatus(type, statusCode)
                        val contactName = if (canReadContacts && address.isNotEmpty()) {
                            contactCache.getOrPut(address) { lookupContactName(address) }
                        } else {
                            null
                        }

                        collected.add(
                            SmsMessage(
                                messageId = id,
                                clientMessageId = null,
                                threadId = threadId,
                                direction = direction,
                                address = address,
                                contactName = contactName,
                                body = body,
                                status = status,
                                read = isRead,
                                subscriptionId = subId,
                                timestamp = DateTimeFormatter.ISO_INSTANT.format(
                                    Instant.ofEpochMilli(dateMs.coerceAtLeast(0L)),
                                ),
                            ),
                        )
                    }
                    rowIndex++
                }
            }
        }

        val hasMore = collected.size > limit
        val pageItems = if (hasMore) collected.subList(0, limit) else collected
        SmsPage(items = pageItems, hasMore = hasMore)
    }

    @SuppressLint("MissingPermission")
    override suspend fun listSubscriptions(): List<SmsSubscription> = withContext(Dispatchers.IO) {
        val defaultSubId = SubscriptionManager.getDefaultSmsSubscriptionId()
        val manager = context.getSystemService(SubscriptionManager::class.java)
        val activeList = runCatching {
            if (hasPermission(Manifest.permission.READ_PHONE_STATE)) {
                manager?.activeSubscriptionInfoList.orEmpty()
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())

        if (activeList.isNotEmpty()) {
            return@withContext activeList.map { info ->
                val phoneNum = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    runCatching { manager?.getPhoneNumber(info.subscriptionId)?.takeIf { it.isNotBlank() } }.getOrNull()
                } else {
                    @Suppress("DEPRECATION")
                    info.number?.takeIf { it.isNotBlank() }
                }
                SmsSubscription(
                    subscriptionId = info.subscriptionId,
                    slotIndex = info.simSlotIndex.coerceAtLeast(0),
                    displayName = info.displayName?.toString()?.takeIf { it.isNotBlank() }
                        ?: "SIM ${info.simSlotIndex + 1}",
                    carrierName = info.carrierName?.toString()?.takeIf { it.isNotBlank() },
                    phoneNumber = phoneNum,
                    isDefault = info.subscriptionId == defaultSubId || activeList.size == 1,
                )
            }
        }

        // Graceful fallback when READ_PHONE_STATE is not granted: expose the default SMS subscription
        if (defaultSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            listOf(
                SmsSubscription(
                    subscriptionId = defaultSubId,
                    slotIndex = 0,
                    displayName = "Default SIM",
                    carrierName = null,
                    phoneNumber = null,
                    isDefault = true,
                ),
            )
        } else {
            emptyList()
        }
    }

    private fun lookupContactName(phoneNumber: String): String? {
        if (phoneNumber.isBlank()) return null
        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber),
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    private fun hasPermission(permission: String): Boolean =
        runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    private class ThreadAccumulator(
        val threadId: String,
        var snippet: String,
        var lastMessageAtMs: Long,
        val addresses: LinkedHashSet<String> = LinkedHashSet(),
        var unreadCount: Int = 0,
        var messageCount: Int = 0,
    )

    companion object {
        internal fun mapSmsTypeAndStatus(type: Int, deliveryStatus: Int): Pair<SmsDirection, SmsMessageStatus> {
            return when (type) {
                Telephony.Sms.MESSAGE_TYPE_INBOX -> SmsDirection.INBOUND to SmsMessageStatus.RECEIVED
                Telephony.Sms.MESSAGE_TYPE_SENT -> {
                    val status = when (deliveryStatus) {
                        Telephony.Sms.STATUS_COMPLETE -> SmsMessageStatus.DELIVERED
                        Telephony.Sms.STATUS_FAILED -> SmsMessageStatus.FAILED
                        else -> SmsMessageStatus.SENT
                    }
                    SmsDirection.OUTBOUND to status
                }
                Telephony.Sms.MESSAGE_TYPE_OUTBOX -> SmsDirection.OUTBOUND to SmsMessageStatus.SENDING
                Telephony.Sms.MESSAGE_TYPE_QUEUED -> SmsDirection.OUTBOUND to SmsMessageStatus.QUEUED
                Telephony.Sms.MESSAGE_TYPE_FAILED -> SmsDirection.OUTBOUND to SmsMessageStatus.FAILED
                else -> SmsDirection.OUTBOUND to SmsMessageStatus.SENT
            }
        }
    }
}
