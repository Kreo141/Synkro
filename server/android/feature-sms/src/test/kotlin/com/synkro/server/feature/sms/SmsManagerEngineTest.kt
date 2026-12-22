package com.synkro.server.feature.sms

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.privileges.InMemoryOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.privileges.PermissionSnapshot
import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.SendSmsRequest
import com.synkro.server.core.server.contract.SmsConversation
import com.synkro.server.core.server.contract.SmsDirection
import com.synkro.server.core.server.contract.SmsMessage
import com.synkro.server.core.server.contract.SmsMessageStatus
import com.synkro.server.core.server.contract.SmsStatusEvent
import com.synkro.server.core.server.contract.SmsSubscription
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Pure-JVM unit tests for `:feature-sms` (Tasks S-15 & S-16):
 * - Owner master switches & READ_SMS/SEND_SMS permission enforcement
 * - Cursor pagination across conversations and messages
 * - 24-hour `client_message_id` idempotency cache & rate limiting (`429 RATE_LIMITED`)
 * - Live `sms.received` and `sms.status_updated` WS events + redacted audit entries
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SmsManagerEngineTest {

    private class FakeSmsRepo : SmsRepository {
        val conversations = listOf(
            SmsConversation("1", listOf("+15550001"), "Alice", "Hey", 1, 2, "2026-12-10T10:15:00Z"),
            SmsConversation("2", listOf("+15550002"), "Bob", "Bye", 0, 1, "2026-12-10T09:00:00Z"),
        )

        override suspend fun listConversations(limit: Int, offset: Int): SmsPage<SmsConversation> {
            val end = (offset + limit).coerceAtMost(conversations.size)
            val slice = if (offset >= conversations.size) emptyList() else conversations.subList(offset, end)
            return SmsPage(slice, hasMore = end < conversations.size)
        }

        override suspend fun listMessages(threadId: String, limit: Int, offset: Int): SmsPage<SmsMessage> =
            SmsPage(emptyList(), hasMore = false)

        override suspend fun listSubscriptions(): List<SmsSubscription> = listOf(
            SmsSubscription(1, 0, "SIM 1", "Carrier", "+15551112222", true),
        )
    }

    private class FakeAuditRepo : AuditLogRepository {
        val entries = mutableListOf<AuditLogEntry>()
        override suspend fun record(entry: AuditLogEntry) {
            entries.add(entry)
        }

        override suspend fun recent(limit: Int): List<AuditLogEntry> = entries.takeLast(limit)
        override suspend fun pruneOlderThan(cutoffEpochMs: Long): Int = 0
    }

    @Test
    fun ownerSwitchesAndPermissionsEnforce403Errors() = runTest {
        val switches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(smsRead = false, smsSend = false))
        val perms = PermissionProbe { PermissionSnapshot(apiLevel = 35, smsReadGranted = false, smsSendGranted = false) }
        val engine = SmsManagerEngine(
            repository = FakeSmsRepo(),
            dispatchAdapter = object : SmsDispatchAdapter {
                override fun calculatePartsCount(body: String, subscriptionId: Int?) = 1
                override fun dispatchSms(messageId: String, clientMessageId: String, recipient: String, body: String, subscriptionId: Int?) = Unit
            },
            ownerSwitches = switches,
            permissionProbe = perms,
            eventBus = InMemorySynkroEventBus(),
        )

        try {
            engine.listConversations(limit = 10, cursor = null)
            fail("Expected FEATURE_DISABLED_BY_OWNER")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.FEATURE_DISABLED_BY_OWNER, ex.code)
        }

        switches.update { it.copy(smsRead = true) }
        try {
            engine.listConversations(limit = 10, cursor = null)
            fail("Expected PERMISSION_DENIED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.PERMISSION_DENIED, ex.code)
        }
    }

    @Test
    fun paginationIdempotencyRateLimitAndWsEventsWorkCleanly() = runTest {
        val eventBus = InMemorySynkroEventBus()
        val wsEvents = mutableListOf<WsEnvelope>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            eventBus.events.collect { wsEvents.add(it.envelope) }
        }
        val dispatched = mutableListOf<String>()
        val audit = FakeAuditRepo()

        val engine = SmsManagerEngine(
            repository = FakeSmsRepo(),
            dispatchAdapter = object : SmsDispatchAdapter {
                override fun calculatePartsCount(body: String, subscriptionId: Int?) = if (body.length > 160) 2 else 1
                override fun dispatchSms(messageId: String, clientMessageId: String, recipient: String, body: String, subscriptionId: Int?) {
                    dispatched.add("$messageId:$recipient")
                }
            },
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(smsRead = true, smsSend = true)),
            permissionProbe = PermissionProbe { PermissionSnapshot(smsReadGranted = true, smsSendGranted = true) },
            eventBus = eventBus,
            auditLogRepository = audit,
            maxSendsPerMinute = 2,
            clock = Clock.fixed(Instant.parse("2026-12-10T10:20:00Z"), ZoneOffset.UTC),
        )

        // Cursor pagination
        val page1 = engine.listConversations(limit = 1, cursor = null)
        assertEquals(1, page1.items.size)
        assertTrue(page1.hasMore)
        assertNotNull(page1.nextCursor)

        val page2 = engine.listConversations(limit = 1, cursor = page1.nextCursor)
        assertEquals(1, page2.items.size)
        assertFalse(page2.hasMore)
        assertEquals("2", page2.items[0].threadId)

        // Send + 24h idempotency replay
        val req1 = SendSmsRequest(
            clientMessageId = UUID.randomUUID().toString(),
            recipient = "+15550109988",
            body = "Secret body text that must NOT enter audit logs",
            subscriptionId = 1,
        )
        val firstResp = engine.sendSms("cli_desktop", req1)
        val replayResp = engine.sendSms("cli_desktop", req1)
        assertEquals(firstResp.messageId, replayResp.messageId)
        assertEquals(1, dispatched.size)
        assertEquals(1, audit.entries.size)
        assertFalse(audit.entries[0].targetSummary.contains("Secret body"))
        assertTrue(audit.entries[0].targetSummary.contains("9988"))

        // Second unique send succeeds, third hits rate limit (maxSendsPerMinute = 2)
        engine.sendSms("cli_desktop", req1.copy(clientMessageId = UUID.randomUUID().toString()))
        try {
            engine.sendSms("cli_desktop", req1.copy(clientMessageId = UUID.randomUUID().toString()))
            fail("Expected RATE_LIMITED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.TooManyRequests, ex.httpStatus)
            assertEquals(ErrorCodes.RATE_LIMITED, ex.code)
        }

        // Delivery status + incoming SMS WS events
        engine.onDeliveryStatusUpdate(firstResp.messageId, firstResp.clientMessageId, SmsMessageStatus.DELIVERED)
        engine.onIncomingSms(
            SmsMessage(
                messageId = "in_1",
                threadId = "1",
                direction = SmsDirection.INBOUND,
                address = "+15550109988",
                body = "Got it!",
                status = SmsMessageStatus.RECEIVED,
                read = false,
                timestamp = "2026-12-10T10:21:00Z",
            ),
        )

        assertEquals(2, wsEvents.size)
        assertEquals(WsEventTypes.SMS_STATUS_UPDATED, wsEvents[0].type)
        assertEquals(WsEventTypes.SMS_RECEIVED, wsEvents[1].type)
        val decodedStatus = SynkroJson.instance.decodeFromJsonElement<SmsStatusEvent>(wsEvents[0].payload)
        assertEquals(SmsMessageStatus.DELIVERED, decodedStatus.status)
    }
}
