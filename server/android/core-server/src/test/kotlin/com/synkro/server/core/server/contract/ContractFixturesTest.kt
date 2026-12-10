package com.synkro.server.core.server.contract

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Contract verification tests for common.schema.json and device.schema.json DTOs against
 * immutable contracts-v1.0.0 golden fixtures (shared/fixtures/json/).
 */
class ContractFixturesTest {
    private val json = SynkroJson.instance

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
    fun `common-health fixture deserializes, validates, and round-trips`() {
        val raw = readFixture("valid/common-health.json")
        val dto = json.decodeFromString<HealthResponse>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals(HealthStatus.OK, dto.status)
        assertEquals("dev_01j9x7f2k9p2q8r4s6t8v0w2y4", dto.deviceId)
        assertEquals("0.1.0", dto.serverVersion)
        assertEquals("1.0.0", dto.contractVersion)
        assertEquals(listOf(1), dto.supportedMajorVersions)
        assertEquals(dto, json.decodeFromString<HealthResponse>(json.encodeToString(dto)))
    }

    @Test
    fun `common-error-envelope fixture deserializes, validates, and round-trips`() {
        val raw = readFixture("valid/common-error-envelope.json")
        val dto = json.decodeFromString<ErrorEnvelope>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals(ErrorCodes.PERMISSION_DENIED, dto.error.code)
        assertEquals(ErrorCategory.PERMISSION, dto.error.category)
        assertFalse(dto.error.retryable)
        assertNull(dto.error.retryAfterMs)
        assertEquals(true, dto.error.details["restricted_setting_hint"]?.jsonPrimitive?.boolean)
        assertEquals("req_01J9XYZ89ABC", dto.error.requestId)
        assertEquals(dto, json.decodeFromString<ErrorEnvelope>(json.encodeToString(dto)))
    }

    @Test
    fun `common-pair-request fixture deserializes, validates, and round-trips`() {
        val raw = readFixture("valid/common-pair-request.json")
        val dto = json.decodeFromString<PairRequest>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals("K7M9P2XQ", dto.pairingCode)
        assertEquals("ako-thinkpad-linux", dto.clientName)
        assertEquals(ClientOs.LINUX, dto.clientOs)
        assertEquals(dto, json.decodeFromString<PairRequest>(json.encodeToString(dto)))
    }

    @Test
    fun `common-pair-response fixture deserializes, validates, and round-trips`() {
        val raw = readFixture("valid/common-pair-response.json")
        val dto = json.decodeFromString<PairResponse>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals("Pixel 9 Pro", dto.deviceName)
        assertEquals(3600, dto.expiresInSeconds)
        assertTrue(dto.spkiSha256.startsWith("sha256:"))
        assertEquals(dto, json.decodeFromString<PairResponse>(json.encodeToString(dto)))
    }

    @Test
    fun `device-status fixture deserializes, validates, and round-trips`() {
        val raw = readFixture("valid/device-status.json")
        val dto = json.decodeFromString<DeviceStatus>(raw)

        assertEquals(emptyList<String>(), dto.validate())
        assertEquals("Google", dto.manufacturer)
        assertEquals(35, dto.apiLevel)
        assertEquals(1080, dto.display.widthPx)
        assertEquals(2400, dto.display.heightPx)
        assertEquals(120.0, dto.display.refreshRateHz)
        assertEquals(0, dto.display.rotationDeg)
        assertEquals(dto, json.decodeFromString<DeviceStatus>(json.encodeToString(dto)))
    }

    @Test
    fun `device-capabilities fixture deserializes and round-trips`() {
        val raw = readFixture("valid/device-capabilities.json")
        val dto = json.decodeFromString<CapabilitiesSnapshot>(raw)

        assertTrue(dto.shizukuActive)
        assertTrue(dto.shizukuAuthorized)
        assertEquals(FeatureStatus.AVAILABLE, dto.features.screenStream.status)
        assertFalse(dto.features.screenStream.degraded)
        assertTrue(dto.features.sms.degraded)
        assertEquals(
            "Deleting or marking SMS read requires the Default SMS App role.",
            dto.features.sms.remediation,
        )
        assertEquals(dto, json.decodeFromString<CapabilitiesSnapshot>(json.encodeToString(dto)))
    }

    @Test
    fun `invalid common-error-bad-code fixture is flagged by validator`() {
        val raw = readFixture("invalid/common-error-bad-code.json")
        val dto = json.decodeFromString<ErrorEnvelope>(raw)

        val violations = dto.validate()
        assertFalse(violations.isEmpty(), "Expected validation errors for permissionDenied code")
        assertTrue(violations.any { it.contains("permissionDenied") })
    }

    @Test
    fun `invalid device-bad-rotation fixture is flagged by validator`() {
        val raw = readFixture("invalid/device-bad-rotation.json")
        val dto = json.decodeFromString<DeviceStatus>(raw)

        val violations = dto.validate()
        assertFalse(violations.isEmpty(), "Expected validation errors for rotation_deg=45")
        assertTrue(violations.any { it.contains("rotation_deg=45") })
    }

    @Test
    fun `unknown JSON fields are ignored per VERSIONING Postel's Law`() {
        val rawWithUnknownFields = """
            {
              "status": "ok",
              "device_id": "dev_future",
              "server_version": "1.1.0",
              "contract_version": "1.1.0",
              "supported_major_versions": [1],
              "future_additive_property": { "nested": true }
            }
        """.trimIndent()

        val dto = json.decodeFromString<HealthResponse>(rawWithUnknownFields)
        assertEquals(emptyList<String>(), dto.validate())
        assertEquals("dev_future", dto.deviceId)
        assertEquals("1.1.0", dto.contractVersion)
    }
}
