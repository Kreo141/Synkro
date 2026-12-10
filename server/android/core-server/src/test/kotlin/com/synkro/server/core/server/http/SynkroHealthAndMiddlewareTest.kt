package com.synkro.server.core.server.http

import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ErrorEnvelope
import com.synkro.server.core.server.contract.HealthResponse
import com.synkro.server.core.server.contract.HealthStatus
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.createTestServerHarness
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.testing.testApplication
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Ktor testApplication suite for Task S-03:
 * - GET /api/v1/health schema & headers
 * - X-Synkro-Protocol-Version major enforcement (426 INVALID_PROTOCOL_VERSION)
 * - Unhandled exception mapping to canonical ErrorEnvelope without stack trace leaks
 */
class SynkroHealthAndMiddlewareTest {
    private val json = SynkroJson.instance

    @Test
    fun `GET health returns 200 valid HealthResponse and standard headers`() = testApplication {
        val harness = createTestServerHarness()
        application {
            configureSynkroServer(harness.dependencies)
        }

        val response = client.get("/api/v1/health") {
            header(ContractConstants.HEADER_PROTOCOL_VERSION, "1.0.0")
            header(ContractConstants.HEADER_REQUEST_ID, "req_client_echo_01")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("req_client_echo_01", response.headers[ContractConstants.HEADER_REQUEST_ID])
        assertEquals("0.1.0", response.headers[ContractConstants.HEADER_SERVER_VERSION])
        assertEquals("1.0.0", response.headers[ContractConstants.HEADER_CONTRACT_VERSION])

        val body = json.decodeFromString<HealthResponse>(response.bodyAsText())
        assertEquals(emptyList<String>(), body.validate())
        assertEquals(HealthStatus.OK, body.status)
        assertEquals("1.0.0", body.contractVersion)
        assertEquals(listOf(1), body.supportedMajorVersions)
    }

    @Test
    fun `incompatible major protocol version returns 426 INVALID_PROTOCOL_VERSION`() = testApplication {
        val harness = createTestServerHarness()
        application {
            configureSynkroServer(harness.dependencies)
        }

        val response = client.get("/api/v1/health") {
            header(ContractConstants.HEADER_PROTOCOL_VERSION, "2.0.0")
        }

        assertEquals(HttpStatusCode.UpgradeRequired, response.status)
        assertNotNull(response.headers[ContractConstants.HEADER_REQUEST_ID])
        assertEquals("1.0.0", response.headers[ContractConstants.HEADER_CONTRACT_VERSION])

        val envelope = json.decodeFromString<ErrorEnvelope>(response.bodyAsText())
        assertEquals(emptyList<String>(), envelope.validate())
        assertEquals(ErrorCodes.INVALID_PROTOCOL_VERSION, envelope.error.code)
        assertEquals(ErrorCategory.VALIDATION, envelope.error.category)
        assertFalse(envelope.error.retryable)
        val supported = envelope.error.details["supported_major_versions"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertEquals(listOf(1), supported)
    }

    @Test
    fun `unhandled route exceptions map to 500 INTERNAL_ERROR without leaking stack trace`() = testApplication {
        val harness = createTestServerHarness(
            additionalApiV1Routes = {
                get("/test-boom") {
                    throw IllegalStateException("SENSITIVE_DB_SECRET_LEAK_CHECK")
                }
            },
        )
        application {
            configureSynkroServer(harness.dependencies)
        }

        val response = client.get("/api/v1/test-boom")
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertNotNull(response.headers[ContractConstants.HEADER_REQUEST_ID])

        val rawBody = response.bodyAsText()
        assertFalse(rawBody.contains("SENSITIVE_DB_SECRET_LEAK_CHECK"))
        assertFalse(rawBody.contains("IllegalStateException"))

        val envelope = json.decodeFromString<ErrorEnvelope>(rawBody)
        assertEquals(emptyList<String>(), envelope.validate())
        assertEquals(ErrorCodes.INTERNAL_ERROR, envelope.error.code)
        assertEquals(ErrorCategory.INTERNAL, envelope.error.category)
        assertTrue(envelope.error.retryable)
        assertEquals(response.headers[ContractConstants.HEADER_REQUEST_ID], envelope.error.requestId)
    }
}
