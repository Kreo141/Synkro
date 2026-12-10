package com.synkro.server.core.server.http

import com.synkro.server.core.server.TestEd25519KeyPair
import com.synkro.server.core.server.contract.CapabilitiesSnapshot
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.DeviceStatus
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ErrorEnvelope
import com.synkro.server.core.server.contract.FeatureStatus
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.createTestServerHarness
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Ktor testApplication suite for Task S-06 device status and capability endpoints:
 * - Bearer auth enforcement (401 AUTH_REQUIRED, 403 CLIENT_REVOKED)
 * - GET /api/v1/device/status schema validation & headers
 * - GET /api/v1/capabilities schema validation & headers
 */
class DeviceRoutesTest {
    private val json = SynkroJson.instance

    @Test
    fun `unauthenticated device status and capabilities return 401 AUTH_REQUIRED`() = testApplication {
        val harness = createTestServerHarness()
        application { configureSynkroServer(harness.dependencies) }

        val statusResp = client.get("/api/v1/device/status")
        assertEquals(HttpStatusCode.Unauthorized, statusResp.status)
        assertEquals(
            ErrorCodes.AUTH_REQUIRED,
            json.decodeFromString<ErrorEnvelope>(statusResp.bodyAsText()).error.code,
        )

        val capsResp = client.get("/api/v1/capabilities")
        assertEquals(HttpStatusCode.Unauthorized, capsResp.status)
        assertEquals(
            ErrorCodes.AUTH_REQUIRED,
            json.decodeFromString<ErrorEnvelope>(capsResp.bodyAsText()).error.code,
        )
    }

    @Test
    fun `authenticated GET device status and capabilities return valid schema payloads and headers`() = testApplication {
        val harness = createTestServerHarness()
        application { configureSynkroServer(harness.dependencies) }

        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "ako-thinkpad", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )

        val statusResp = client.get("/api/v1/device/status") {
            header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
            header(ContractConstants.HEADER_PROTOCOL_VERSION, "1.0.0")
        }
        assertEquals(HttpStatusCode.OK, statusResp.status)
        assertNotNull(statusResp.headers[ContractConstants.HEADER_REQUEST_ID])
        assertEquals("0.1.0", statusResp.headers[ContractConstants.HEADER_SERVER_VERSION])
        assertEquals("1.0.0", statusResp.headers[ContractConstants.HEADER_CONTRACT_VERSION])

        val deviceStatus = json.decodeFromString<DeviceStatus>(statusResp.bodyAsText())
        assertEquals(emptyList<String>(), deviceStatus.validate())
        assertEquals("1.0.0", deviceStatus.contractVersion)
        assertTrue(deviceStatus.apiLevel >= 29)
        assertTrue(deviceStatus.display.rotationDeg in setOf(0, 90, 180, 270))

        val capsResp = client.get("/api/v1/capabilities") {
            header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
            header(ContractConstants.HEADER_PROTOCOL_VERSION, "1.0.0")
        }
        assertEquals(HttpStatusCode.OK, capsResp.status)
        assertNotNull(capsResp.headers[ContractConstants.HEADER_REQUEST_ID])
        assertEquals("0.1.0", capsResp.headers[ContractConstants.HEADER_SERVER_VERSION])
        assertEquals("1.0.0", capsResp.headers[ContractConstants.HEADER_CONTRACT_VERSION])

        val caps = json.decodeFromString<CapabilitiesSnapshot>(capsResp.bodyAsText())
        assertTrue(caps.shizukuActive)
        assertTrue(caps.shizukuAuthorized)
        assertEquals(FeatureStatus.AVAILABLE, caps.features.screenStream.status)
        assertEquals(FeatureStatus.AVAILABLE, caps.features.sms.status)
        assertTrue(caps.features.sms.degraded)
        assertFalse(caps.features.sms.details["can_delete"]!!.jsonPrimitive.boolean)

        // Revoked client receives 403 CLIENT_REVOKED
        harness.tokenService.revokeClient(paired.clientId, reason = "owner_revoked")
        val revokedResp = client.get("/api/v1/capabilities") {
            header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
        }
        assertEquals(HttpStatusCode.Forbidden, revokedResp.status)
        assertEquals(
            ErrorCodes.CLIENT_REVOKED,
            json.decodeFromString<ErrorEnvelope>(revokedResp.bodyAsText()).error.code,
        )
    }
}
