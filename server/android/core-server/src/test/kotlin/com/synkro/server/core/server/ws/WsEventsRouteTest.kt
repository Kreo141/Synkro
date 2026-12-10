package com.synkro.server.core.server.ws

import com.synkro.server.core.events.contract.WsAuthOkPayload
import com.synkro.server.core.events.contract.WsAuthPayload
import com.synkro.server.core.events.contract.WsCloseCodes
import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsJson
import com.synkro.server.core.events.contract.WsPingPayload
import com.synkro.server.core.events.contract.WsPongPayload
import com.synkro.server.core.events.contract.WsReplayStatus
import com.synkro.server.core.events.contract.WsShutdownReason
import com.synkro.server.core.events.contract.WsSyncRequiredPayload
import com.synkro.server.core.events.contract.WsSyncRequiredReason
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.TestEd25519KeyPair
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.ErrorBody
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.createTestServerHarness
import com.synkro.server.core.server.http.configureSynkroServer
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Ktor WebSocket integration tests for Task S-05:
 * - Unauthenticated timeout closes with 4001 and emits ErrorBody directly in payload
 * - Query-string token rejection (4001)
 * - auth.ok + resume_from_seq exact-order replay + sync.required on gap
 * - ping -> pong, in-place JWT refresh, and server.shutting_down on Kill Switch
 */
class WsEventsRouteTest {
    private val json = WsJson.instance

    @Test
    fun `unauthenticated WebSocket closes with 4001 after auth timeout and sends ErrorBody directly in payload`() = testApplication {
        val harness = createTestServerHarness(
            wsEndpointConfig = WsEndpointConfig(authTimeoutMs = 150L),
        )
        application { configureSynkroServer(harness.dependencies) }

        val wsClient = createClient { install(WebSockets) }
        wsClient.webSocket("/ws/v1/events") {
            val frame = incoming.receive() as Frame.Text
            val envelope = json.decodeFromString<WsEnvelope>(frame.readText())
            assertEquals(WsEventTypes.ERROR, envelope.type)
            assertNull(envelope.seq)
            // Contract guarantee: ErrorBody placed directly in payload (NO outer "error" wrapper)
            assertFalse(envelope.payload.containsKey("error"))
            val errorBody = json.decodeFromJsonElement<ErrorBody>(envelope.payload)
            assertEquals(ErrorCodes.AUTH_REQUIRED, errorBody.code)

            val closeReason = closeReason.await()
            assertNotNull(closeReason)
            assertEquals(WsCloseCodes.AUTH_REQUIRED, closeReason!!.code)
        }
    }

    @Test
    fun `query-string token is rejected immediately with 4001`() = testApplication {
        val harness = createTestServerHarness()
        application { configureSynkroServer(harness.dependencies) }

        val wsClient = createClient { install(WebSockets) }
        wsClient.webSocket("/ws/v1/events?token=secret_should_fail") {
            val frame = incoming.receive() as Frame.Text
            val envelope = json.decodeFromString<WsEnvelope>(frame.readText())
            assertEquals(WsEventTypes.ERROR, envelope.type)
            assertEquals(ErrorCodes.AUTH_REQUIRED, json.decodeFromJsonElement<ErrorBody>(envelope.payload).code)
            assertEquals(WsCloseCodes.AUTH_REQUIRED, closeReason.await()?.code)
        }
    }

    @Test
    fun `auth handshake replays missed events, answers ping with pong, and supports in-place JWT refresh`() = testApplication {
        val harness = createTestServerHarness()
        application { configureSynkroServer(harness.dependencies) }

        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "ako-thinkpad", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )

        // Publish 4 events prior to reconnect
        repeat(4) { i ->
            harness.eventBus.publish(
                type = WsEventTypes.BATTERY_CHANGED,
                topic = WsTopic.BATTERY,
                payload = buildJsonObject { put("level_percent", 80 - i) },
            )
        }

        val wsClient = createClient { install(WebSockets) }
        wsClient.webSocket("/ws/v1/events") {
            // Send auth with resume_from_seq = 1 -> expects seq 2, 3, 4 replayed in exact order
            val authEnvelope = WsEnvelope(
                id = "msg_auth_1",
                type = WsEventTypes.AUTH,
                seq = null,
                timestamp = "2026-12-10T10:20:00Z",
                payload = json.encodeToJsonElement(
                    WsAuthPayload(
                        accessToken = paired.accessToken,
                        clientVersion = "0.1.0",
                        protocolVersion = "1.0.0",
                        resumeFromSeq = 1L,
                        subscriptions = listOf(WsTopic.BATTERY),
                    ),
                ).jsonObject,
            )
            send(Frame.Text(json.encodeToString(authEnvelope)))

            val okEnv = json.decodeFromString<WsEnvelope>((incoming.receive() as Frame.Text).readText())
            assertEquals(WsEventTypes.AUTH_OK, okEnv.type)
            val okPayload = json.decodeFromJsonElement<WsAuthOkPayload>(okEnv.payload)
            assertEquals(WsReplayStatus.REPLAYED, okPayload.replayStatus)
            assertEquals(3, okPayload.replayedCount)

            val replayedSeqs = (1..3).map {
                val ev = json.decodeFromString<WsEnvelope>((incoming.receive() as Frame.Text).readText())
                assertEquals(WsEventTypes.BATTERY_CHANGED, ev.type)
                ev.seq!!
            }
            assertEquals(listOf(2L, 3L, 4L), replayedSeqs)

            // Send ping -> expect pong with matching client_time_ms
            val pingEnv = WsEnvelope(
                id = "msg_ping_1",
                type = WsEventTypes.PING,
                seq = null,
                timestamp = "2026-12-10T10:20:01Z",
                payload = json.encodeToJsonElement(WsPingPayload(clientTimeMs = 1765361730000L)).jsonObject,
            )
            send(Frame.Text(json.encodeToString(pingEnv)))

            val pongEnv = json.decodeFromString<WsEnvelope>((incoming.receive() as Frame.Text).readText())
            assertEquals(WsEventTypes.PONG, pongEnv.type)
            assertNull(pongEnv.seq)
            val pongPayload = json.decodeFromJsonElement<WsPongPayload>(pongEnv.payload)
            assertEquals(1765361730000L, pongPayload.clientTimeMs)

            // In-place token refresh via subsequent auth frame without dropping socket
            val rotated = harness.tokenService.rotateRefreshToken(
                com.synkro.server.core.server.contract.TokenRefreshRequest(paired.clientId, paired.refreshToken),
            )
            val refreshAuthEnv = WsEnvelope(
                id = "msg_auth_refresh",
                type = WsEventTypes.AUTH,
                seq = null,
                timestamp = "2026-12-10T10:20:02Z",
                payload = json.encodeToJsonElement(
                    WsAuthPayload(
                        accessToken = rotated.accessToken,
                        clientVersion = "0.1.0",
                        protocolVersion = "1.0.0",
                    ),
                ).jsonObject,
            )
            send(Frame.Text(json.encodeToString(refreshAuthEnv)))

            val refreshedOk = json.decodeFromString<WsEnvelope>((incoming.receive() as Frame.Text).readText())
            assertEquals(WsEventTypes.AUTH_OK, refreshedOk.type)

            // Kill switch broadcasts server.shutting_down and closes with 4005
            val shutdownJob = launch {
                harness.wsSessionRegistry.shutdownAll(WsShutdownReason.OWNER_KILL_SWITCH, reconnectAfterMs = null)
            }
            val shutdownEnv = json.decodeFromString<WsEnvelope>((incoming.receive() as Frame.Text).readText())
            assertEquals(WsEventTypes.SERVER_SHUTTING_DOWN, shutdownEnv.type)
            assertEquals(WsCloseCodes.SERVER_STOPPED_BY_OWNER, closeReason.await()?.code)
            shutdownJob.join()
        }
    }

    @Test
    fun `emits sync_required when resume_from_seq falls outside ring buffer`() = testApplication {
        val harness = createTestServerHarness(eventBufferCapacity = 3)
        application { configureSynkroServer(harness.dependencies) }

        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "ako-thinkpad", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )

        repeat(6) {
            harness.eventBus.publish(WsEventTypes.BATTERY_CHANGED, WsTopic.BATTERY, buildJsonObject {})
        }

        val wsClient = createClient { install(WebSockets) }
        wsClient.webSocket("/ws/v1/events") {
            val authEnv = WsEnvelope(
                id = "msg_auth_gap",
                type = WsEventTypes.AUTH,
                seq = null,
                timestamp = "2026-12-10T10:20:00Z",
                payload = json.encodeToJsonElement(
                    WsAuthPayload(
                        accessToken = paired.accessToken,
                        clientVersion = "0.1.0",
                        protocolVersion = "1.0.0",
                        resumeFromSeq = 1L,
                        subscriptions = listOf(WsTopic.BATTERY, WsTopic.NOTIFICATIONS),
                    ),
                ).jsonObject,
            )
            send(Frame.Text(json.encodeToString(authEnv)))

            val okEnv = json.decodeFromString<WsEnvelope>((incoming.receive() as Frame.Text).readText())
            assertEquals(WsEventTypes.AUTH_OK, okEnv.type)
            val okPayload = json.decodeFromJsonElement<WsAuthOkPayload>(okEnv.payload)
            assertEquals(WsReplayStatus.GAP_DETECTED, okPayload.replayStatus)
            assertEquals(0, okPayload.replayedCount)

            val syncEnv = json.decodeFromString<WsEnvelope>((incoming.receive() as Frame.Text).readText())
            assertEquals(WsEventTypes.SYNC_REQUIRED, syncEnv.type)
            val syncPayload = json.decodeFromJsonElement<WsSyncRequiredPayload>(syncEnv.payload)
            assertEquals(WsSyncRequiredReason.BUFFER_OVERFLOW, syncPayload.reason)
            assertEquals(setOf(WsTopic.BATTERY, WsTopic.NOTIFICATIONS), syncPayload.domains.toSet())
        }
    }
}
