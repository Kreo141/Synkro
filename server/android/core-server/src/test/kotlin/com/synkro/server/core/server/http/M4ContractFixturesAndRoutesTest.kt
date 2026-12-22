package com.synkro.server.core.server.http

import com.synkro.server.core.server.TestEd25519KeyPair
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.LocationAccuracyMode
import com.synkro.server.core.server.contract.LocationConfig
import com.synkro.server.core.server.contract.LocationEngineType
import com.synkro.server.core.server.contract.LocationFix
import com.synkro.server.core.server.contract.LocationHistoryResponse
import com.synkro.server.core.server.contract.LocationProvider
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.SendSmsRequest
import com.synkro.server.core.server.contract.SendSmsResponse
import com.synkro.server.core.server.contract.SmsConversationListResponse
import com.synkro.server.core.server.contract.SmsDirection
import com.synkro.server.core.server.contract.SmsMessage
import com.synkro.server.core.server.contract.SmsMessageListResponse
import com.synkro.server.core.server.contract.SmsMessageStatus
import com.synkro.server.core.server.contract.SmsStatusEvent
import com.synkro.server.core.server.contract.SmsSubscription
import com.synkro.server.core.server.contract.SmsSubscriptionListResponse
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.UpdateLocationConfigRequest
import com.synkro.server.core.server.createTestServerHarness
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Instant

/**
 * Contract fixture parity & HTTP route tests for Milestone 4 (`S-15`, `S-16`, `S-17`).
 */
class M4ContractFixturesAndRoutesTest {

    private fun readValidFixture(filename: String): String {
        val candidates = buildList {
            System.getProperty("synkro.fixtures.dir")?.let { add(File(it)) }
            add(File("../../../shared/fixtures/json"))
            add(File("../../shared/fixtures/json"))
        }
        val baseDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate shared/fixtures/json")
        return File(baseDir, "valid/$filename").readText()
    }

    @Test
    fun goldenM4FixturesDeserializeAndRoundTripCleanly() {
        val convs = SynkroJson.instance.decodeFromString<SmsConversationListResponse>(
            readValidFixture("sms-conversations.json"),
        )
        assertEquals(1, convs.items.size)
        assertEquals("17", convs.items[0].threadId)
        assertEquals(50, CursorCodec.decodeOffset(convs.nextCursor))
        assertEquals(convs.nextCursor, CursorCodec.encodeOffset(50))

        val sendReq = SynkroJson.instance.decodeFromString<SendSmsRequest>(
            readValidFixture("sms-send-request.json"),
        )
        sendReq.validate()
        assertEquals("+15550109988", sendReq.recipient)

        val statusEvt = SynkroJson.instance.decodeFromString<SmsStatusEvent>(
            readValidFixture("sms-status-event.json"),
        )
        assertEquals(SmsMessageStatus.DELIVERED, statusEvt.status)

        val locFix = SynkroJson.instance.decodeFromString<LocationFix>(
            readValidFixture("location-fix.json"),
        )
        locFix.validate()
        assertEquals(LocationProvider.GPS, locFix.provider)

        val locCfg = SynkroJson.instance.decodeFromString<LocationConfig>(
            readValidFixture("location-config.json"),
        )
        assertEquals(LocationEngineType.FRAMEWORK_LOCATION_MANAGER, locCfg.activeEngine)

        val locUpdate = SynkroJson.instance.decodeFromString<UpdateLocationConfigRequest>(
            readValidFixture("location-update-config.json"),
        )
        locUpdate.validate()

        val locHistory = SynkroJson.instance.decodeFromString<LocationHistoryResponse>(
            readValidFixture("location-history.json"),
        )
        assertTrue(locHistory.items.isNotEmpty())
    }

    @Test
    fun smsAndLocationRoutesEnforceBearerAuthValidationAndStatusCodes() = testApplication {
        val fixtureConvs = SynkroJson.instance.decodeFromString<SmsConversationListResponse>(
            readValidFixture("sms-conversations.json"),
        )
        val fixtureLocFix = SynkroJson.instance.decodeFromString<LocationFix>(
            readValidFixture("location-fix.json"),
        )
        val fixtureLocCfg = SynkroJson.instance.decodeFromString<LocationConfig>(
            readValidFixture("location-config.json"),
        )
        val fixtureLocHistory = SynkroJson.instance.decodeFromString<LocationHistoryResponse>(
            readValidFixture("location-history.json"),
        )

        val smsController = object : SmsController {
            override suspend fun listConversations(limit: Int, cursor: String?) = fixtureConvs
            override suspend fun listMessages(threadId: String, limit: Int, cursor: String?) =
                SmsMessageListResponse(
                    items = listOf(
                        SmsMessage(
                            messageId = "m1",
                            threadId = threadId,
                            direction = SmsDirection.INBOUND,
                            address = "+15550109988",
                            body = "Hello",
                            status = SmsMessageStatus.RECEIVED,
                            read = true,
                            timestamp = "2026-12-10T10:15:00.000Z",
                        ),
                    ),
                    nextCursor = null,
                    hasMore = false,
                )

            override suspend fun sendSms(clientId: String, request: SendSmsRequest) =
                SendSmsResponse(
                    messageId = "sms_01",
                    clientMessageId = request.clientMessageId,
                    status = SmsMessageStatus.QUEUED,
                    partsCount = 1,
                    acceptedAt = "2026-12-10T10:20:00.000Z",
                )

            override suspend fun listSubscriptions() = SmsSubscriptionListResponse(
                items = listOf(
                    SmsSubscription(
                        subscriptionId = 1,
                        slotIndex = 0,
                        displayName = "SIM 1",
                        carrierName = "Carrier",
                        phoneNumber = "+15550001111",
                        isDefault = true,
                    ),
                ),
            )
        }

        val locationController = object : LocationController {
            override suspend fun getCurrentLocation(
                accuracy: LocationAccuracyMode,
                timeoutMs: Long,
                maxAgeMs: Long,
            ) = fixtureLocFix

            override suspend fun getLocationConfig() = fixtureLocCfg

            override suspend fun updateLocationConfig(request: UpdateLocationConfigRequest) =
                fixtureLocCfg.copy(
                    enabled = request.enabled,
                    intervalSeconds = request.intervalSeconds,
                    accuracy = request.accuracy,
                )

            override suspend fun getLocationHistory(since: Instant?, limit: Int, cursor: String?) =
                fixtureLocHistory
        }

        val harness = createTestServerHarness()
        val deps = harness.dependencies.copy(
            smsController = smsController,
            locationController = locationController,
        )

        application {
            configureSynkroServer(deps)
        }

        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "m4-test-desktop", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )
        val token = paired.accessToken

        // Unauthenticated -> 401
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/sms/conversations").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/location/current").status)

        // Authenticated SMS routes
        val convResp = client.get("/api/v1/sms/conversations?limit=25") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, convResp.status)

        val msgsResp = client.get("/api/v1/sms/conversations/17/messages") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, msgsResp.status)
        assertTrue(msgsResp.bodyAsText().contains("\"thread_id\":\"17\""))

        val sendResp = client.post("/api/v1/sms/send") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(readValidFixture("sms-send-request.json"))
        }
        assertEquals(HttpStatusCode.Accepted, sendResp.status)

        // Invalid UUID on /sms/send -> 400 VALIDATION_ERROR
        val badSend = client.post("/api/v1/sms/send") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"client_message_id":"not-a-uuid","recipient":"+15550109988","body":"hi"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badSend.status)

        val subsResp = client.get("/api/v1/sms/subscriptions") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, subsResp.status)

        // Authenticated Location routes
        val curLoc = client.get("/api/v1/location/current?accuracy=high_accuracy&timeout_ms=10000") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, curLoc.status)

        val putLoc = client.put("/api/v1/location/config") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"enabled":true,"interval_seconds":900,"accuracy":"high_accuracy"}""")
        }
        assertEquals(HttpStatusCode.OK, putLoc.status)
        assertTrue(putLoc.bodyAsText().contains("\"interval_seconds\":900"))

        // Invalid interval_seconds -> 400 VALIDATION_ERROR
        val badLoc = client.put("/api/v1/location/config") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"enabled":true,"interval_seconds":42,"accuracy":"balanced"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badLoc.status)

        val histLoc = client.get("/api/v1/location/history?since=2026-12-10T00:00:00Z&limit=10") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, histLoc.status)
        assertFalse(histLoc.bodyAsText().isBlank())
    }
}
