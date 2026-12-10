package com.synkro.server.core.events.contract

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Contract verification tests for WebSocket envelope and control payload DTOs against
 * immutable contracts-v1.0.0 golden fixtures (shared/fixtures/json/).
 */
class WsContractFixturesTest {
    private val json = WsJson.instance

    private fun readFixture(relativePath: String): String {
        val candidates = buildList {
            System.getProperty("synkro.fixtures.dir")?.let { add(File(it)) }
            add(File("../../../shared/fixtures/json"))
            add(File("../../shared/fixtures/json"))
        }
        val baseDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate shared/fixtures/json from candidates: $candidates")
        val file = File(baseDir, relativePath)
        require(file.isFile) { "Missing golden fixture: ${file.canonicalPath}" }
        return file.readText()
    }

    @Test
    fun `ws-envelope-auth fixture deserializes, validates, and round-trips`() {
        val raw = readFixture("valid/ws-envelope-auth.json")
        val envelope = json.decodeFromString<WsEnvelope>(raw)

        assertEquals(emptyList<String>(), envelope.validate())
        assertEquals("msg_01j9x7k0a1b2c3d4e5f6g7h8j9", envelope.id)
        assertEquals(WsEventTypes.AUTH, envelope.type)
        assertNull(envelope.seq)
        assertNull(envelope.correlationId)

        val authPayload = json.decodeFromJsonElement<WsAuthPayload>(envelope.payload)
        assertEquals(emptyList<String>(), authPayload.validate())
        assertEquals("1.0.0", authPayload.protocolVersion)
        assertEquals(1042L, authPayload.resumeFromSeq)
        assertEquals(8, authPayload.subscriptions?.size)

        val reencoded = json.encodeToString(envelope)
        assertEquals(envelope, json.decodeFromString<WsEnvelope>(reencoded))
    }

    @Test
    fun `ws-auth-payload fixture deserializes and round-trips`() {
        val raw = readFixture("valid/ws-auth-payload.json")
        val dto = json.decodeFromString<WsAuthPayload>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals("0.1.0", dto.clientVersion)
        assertEquals(1042L, dto.resumeFromSeq)
        assertTrue(dto.subscriptions!!.contains(WsTopic.CAPABILITIES))
        assertEquals(dto, json.decodeFromString<WsAuthPayload>(json.encodeToString(dto)))
    }

    @Test
    fun `ws-auth-ok-payload fixture deserializes and round-trips`() {
        val raw = readFixture("valid/ws-auth-ok-payload.json")
        val dto = json.decodeFromString<WsAuthOkPayload>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals("1.0.0", dto.contractVersion)
        assertEquals(15000, dto.heartbeatIntervalMs)
        assertEquals(WsReplayStatus.REPLAYED, dto.replayStatus)
        assertEquals(3, dto.replayedCount)
        assertEquals(dto, json.decodeFromString<WsAuthOkPayload>(json.encodeToString(dto)))
    }

    @Test
    fun `ws-sync-required fixture deserializes and round-trips`() {
        val raw = readFixture("valid/ws-sync-required.json")
        val dto = json.decodeFromString<WsSyncRequiredPayload>(raw)

        assertEquals(WsSyncRequiredReason.BUFFER_OVERFLOW, dto.reason)
        assertEquals(
            listOf(
                WsTopic.NOTIFICATIONS,
                WsTopic.SMS,
                WsTopic.BATTERY,
                WsTopic.CONNECTIVITY,
                WsTopic.CAPABILITIES,
            ),
            dto.domains,
        )
        assertEquals(dto, json.decodeFromString<WsSyncRequiredPayload>(json.encodeToString(dto)))
    }

    @Test
    fun `ws-server-shutting-down fixture deserializes and round-trips`() {
        val raw = readFixture("valid/ws-server-shutting-down.json")
        val dto = json.decodeFromString<WsServerShuttingDownPayload>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals(WsShutdownReason.OWNER_KILL_SWITCH, dto.reason)
        assertNull(dto.reconnectAfterMs)
        assertEquals(
            dto,
            json.decodeFromString<WsServerShuttingDownPayload>(json.encodeToString(dto)),
        )
    }

    @Test
    fun `invalid ws-envelope-bad-type fixture is flagged by validator`() {
        val raw = readFixture("invalid/ws-envelope-bad-type.json")
        val envelope = json.decodeFromString<WsEnvelope>(raw)

        val violations = envelope.validate()
        assertFalse(violations.isEmpty(), "Expected validation errors for BadEvent! type")
        assertTrue(violations.any { it.contains("BadEvent!") })
    }

    @Test
    fun `unknown JSON fields are ignored per Postel's Law`() {
        val rawWithUnknownFields = """
            {
              "id": "evt_future_01",
              "type": "ping",
              "seq": 42,
              "timestamp": "2026-12-10T10:20:00.000Z",
              "future_minor_field": "ignored_safely",
              "payload": { "client_time_ms": 1765361730000, "extra_metric": 99 }
            }
        """.trimIndent()

        val envelope = json.decodeFromString<WsEnvelope>(rawWithUnknownFields)
        assertEquals(emptyList<String>(), envelope.validate())
        assertEquals("evt_future_01", envelope.id)
        assertEquals(42L, envelope.seq)

        val ping = json.decodeFromJsonElement<WsPingPayload>(envelope.payload)
        assertEquals(1765361730000L, ping.clientTimeMs)
        assertEquals(JsonObject(mapOf("client_time_ms" to JsonPrimitive(1765361730000L), "extra_metric" to JsonPrimitive(99))), envelope.payload)
    }
}
