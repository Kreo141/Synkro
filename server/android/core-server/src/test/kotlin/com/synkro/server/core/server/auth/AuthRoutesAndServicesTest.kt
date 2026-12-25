package com.synkro.server.core.server.auth

import com.synkro.server.core.server.TestEd25519KeyPair
import com.synkro.server.core.server.contract.ChallengeRequest
import com.synkro.server.core.server.contract.ChallengeResponse
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ErrorEnvelope
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.PairResponse
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.TokenRefreshRequest
import com.synkro.server.core.server.contract.TokenRefreshResponse
import com.synkro.server.core.server.contract.VerifyChallengeRequest
import com.synkro.server.core.server.createTestServerHarness
import com.synkro.server.core.server.http.configureSynkroServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit & Ktor route test suite for Task S-04:
 * - Opt-in pairing, lockout after 5 failures, owner deny (403) & timeout (408)
 * - Rotating refresh tokens + reuse family revocation
 * - Ed25519 challenge-response re-authentication
 * - Bearer auth middleware + self-revoking POST /api/v1/auth/revoke (no body -> 204)
 * - Audit log sensitive-field redaction
 */
class AuthRoutesAndServicesTest {
    private val json = SynkroJson.instance

    @Test
    fun `pairing succeeds when window open and owner approves, then tokens rotate and reuse revokes family`() = testApplication {
        val cleanHarness = createTestServerHarness()
        val protectedDeps = cleanHarness.dependencies.copy(
            additionalApiV1Routes = {
                authenticateBearer(cleanHarness.tokenService) {
                    get("/protected-ping") {
                        call.respondText("ok:${call.authenticatedClient.clientId}")
                    }
                }
            },
        )
        application {
            configureSynkroServer(protectedDeps)
        }

        // Unauthenticated protected route -> 401 AUTH_REQUIRED
        val unauthResp = client.get("/api/v1/protected-ping")
        assertEquals(HttpStatusCode.Unauthorized, unauthResp.status)
        assertEquals(
            ErrorCodes.AUTH_REQUIRED,
            json.decodeFromString<ErrorEnvelope>(unauthResp.bodyAsText()).error.code,
        )

        val clientKey = TestEd25519KeyPair()

        // Pairing while closed -> 403 PAIRING_DISABLED
        val closedPairResp = client.post("/api/v1/auth/pair") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    PairRequest(
                        pairingCode = "ABCD2345",
                        clientName = "ako-thinkpad",
                        clientOs = ClientOs.LINUX,
                        clientPublicKey = clientKey.publicKeyB64Url,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Forbidden, closedPairResp.status)
        assertEquals(
            ErrorCodes.PAIRING_DISABLED,
            json.decodeFromString<ErrorEnvelope>(closedPairResp.bodyAsText()).error.code,
        )

        // Open pairing window & pair -> 201 Created
        val window = cleanHarness.pairingService.openPairingWindow()
        val pairResp = client.post("/api/v1/auth/pair") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    PairRequest(
                        pairingCode = window.pairingCode,
                        clientName = "ako-thinkpad",
                        clientOs = ClientOs.LINUX,
                        clientPublicKey = clientKey.publicKeyB64Url,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Created, pairResp.status)
        val paired = json.decodeFromString<PairResponse>(pairResp.bodyAsText())
        assertEquals(emptyList<String>(), paired.validate())
        assertEquals(cleanHarness.tlsProvider.spkiSha256, paired.spkiSha256)

        // Protected route works with minted access_token
        val authPing = client.get("/api/v1/protected-ping") {
            header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
        }
        assertEquals(HttpStatusCode.OK, authPing.status)
        assertEquals("ok:${paired.clientId}", authPing.bodyAsText())

        // Rotate refresh token -> 200 OK with brand-new refresh token
        val refresh1Resp = client.post("/api/v1/auth/token") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    TokenRefreshRequest(
                        clientId = paired.clientId,
                        refreshToken = paired.refreshToken,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, refresh1Resp.status)
        val rotated = json.decodeFromString<TokenRefreshResponse>(refresh1Resp.bodyAsText())
        assertNotEquals(paired.refreshToken, rotated.refreshToken)

        // Reuse the OLD refresh token -> 401 REFRESH_TOKEN_REVOKED and revokes ENTIRE family!
        val reuseResp = client.post("/api/v1/auth/token") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    TokenRefreshRequest(
                        clientId = paired.clientId,
                        refreshToken = paired.refreshToken,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, reuseResp.status)
        assertEquals(
            ErrorCodes.REFRESH_TOKEN_REVOKED,
            json.decodeFromString<ErrorEnvelope>(reuseResp.bodyAsText()).error.code,
        )

        // Even the newly rotated token in that family is now rejected!
        val postReuseResp = client.post("/api/v1/auth/token") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    TokenRefreshRequest(
                        clientId = paired.clientId,
                        refreshToken = rotated.refreshToken,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, postReuseResp.status)
        assertEquals(
            ErrorCodes.REFRESH_TOKEN_REVOKED,
            json.decodeFromString<ErrorEnvelope>(postReuseResp.bodyAsText()).error.code,
        )

        // Ed25519 challenge-response re-authenticates the still-paired client!
        val challengeResp = client.post("/api/v1/auth/challenge") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ChallengeRequest(clientId = paired.clientId)))
        }
        assertEquals(HttpStatusCode.OK, challengeResp.status)
        val challenge = json.decodeFromString<ChallengeResponse>(challengeResp.bodyAsText())
        val rawNonce = AuthCrypto.decodeBase64Url(challenge.nonceB64Url)!!
        assertEquals(32, rawNonce.size)

        val verifyResp = client.post("/api/v1/auth/verify") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    VerifyChallengeRequest(
                        clientId = paired.clientId,
                        challengeId = challenge.challengeId,
                        signatureB64Url = clientKey.signB64Url(rawNonce),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, verifyResp.status)
        val recoveredTokens = json.decodeFromString<TokenRefreshResponse>(verifyResp.bodyAsText())

        // Self-revoking POST /api/v1/auth/revoke (NO request body) -> 204 No Content
        val revokeResp = client.post("/api/v1/auth/revoke") {
            header(HttpHeaders.Authorization, "Bearer ${recoveredTokens.accessToken}")
        }
        assertEquals(HttpStatusCode.NoContent, revokeResp.status)

        // Subsequent protected route call with revoked client's JWT -> 403 CLIENT_REVOKED
        val afterRevoke = client.get("/api/v1/protected-ping") {
            header(HttpHeaders.Authorization, "Bearer ${recoveredTokens.accessToken}")
        }
        assertEquals(HttpStatusCode.Forbidden, afterRevoke.status)
        assertEquals(
            ErrorCodes.CLIENT_REVOKED,
            json.decodeFromString<ErrorEnvelope>(afterRevoke.bodyAsText()).error.code,
        )
    }

    @Test
    fun `pairing locks out with 429 PAIRING_LOCKED after 5 failed attempts`() = testApplication {
        val harness = createTestServerHarness()
        application { configureSynkroServer(harness.dependencies) }

        val clientKey = TestEd25519KeyPair()
        harness.pairingService.openPairingWindow()

        repeat(4) {
            val resp = client.post("/api/v1/auth/pair") {
                contentType(ContentType.Application.Json)
                setBody(
                    json.encodeToString(
                        PairRequest("WRONG123", "attacker", ClientOs.LINUX, clientKey.publicKeyB64Url),
                    ),
                )
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
            assertEquals(ErrorCodes.PAIRING_CODE_INVALID, json.decodeFromString<ErrorEnvelope>(resp.bodyAsText()).error.code)
        }

        // 5th failed attempt triggers 429 PAIRING_LOCKED
        val fifth = client.post("/api/v1/auth/pair") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    PairRequest("WRONG123", "attacker", ClientOs.LINUX, clientKey.publicKeyB64Url),
                ),
            )
        }
        assertEquals(HttpStatusCode.TooManyRequests, fifth.status)
        val err = json.decodeFromString<ErrorEnvelope>(fifth.bodyAsText()).error
        assertEquals(ErrorCodes.PAIRING_LOCKED, err.code)
        assertTrue(err.retryable)
        assertTrue((err.retryAfterMs ?: 0L) > 0L)
    }

    @Test
    fun `pairing returns 403 PAIRING_REJECTED on owner deny and 408 PAIRING_TIMEOUT on timeout`() = testApplication {
        val deniedHarness = createTestServerHarness(
            approvalHandler = { PairingApprovalDecision.DENIED },
        )
        application { configureSynkroServer(deniedHarness.dependencies) }

        val clientKey = TestEd25519KeyPair()
        val window = deniedHarness.pairingService.openPairingWindow()
        val deniedResp = client.post("/api/v1/auth/pair") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    PairRequest(window.pairingCode, "laptop", ClientOs.WINDOWS, clientKey.publicKeyB64Url),
                ),
            )
        }
        assertEquals(HttpStatusCode.Forbidden, deniedResp.status)
        assertEquals(ErrorCodes.PAIRING_REJECTED, json.decodeFromString<ErrorEnvelope>(deniedResp.bodyAsText()).error.code)
    }

    @Test
    fun `pairing returns 408 PAIRING_TIMEOUT when owner does not respond in time`() = testApplication {
        val timeoutHarness = createTestServerHarness(
            approvalHandler = {
                delay(500)
                PairingApprovalDecision.APPROVED
            },
            approvalTimeoutMs = 50L,
        )
        application { configureSynkroServer(timeoutHarness.dependencies) }

        val clientKey = TestEd25519KeyPair()
        val window = timeoutHarness.pairingService.openPairingWindow()
        val timeoutResp = client.post("/api/v1/auth/pair") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    PairRequest(window.pairingCode, "laptop", ClientOs.LINUX, clientKey.publicKeyB64Url),
                ),
            )
        }
        assertEquals(HttpStatusCode.RequestTimeout, timeoutResp.status)
        val err = json.decodeFromString<ErrorEnvelope>(timeoutResp.bodyAsText()).error
        assertEquals(ErrorCodes.PAIRING_TIMEOUT, err.code)
        assertTrue(err.retryable)
    }

    @Test
    fun `expired JWT returns 401 TOKEN_EXPIRED and audit redactor strips secrets`() = testApplication {
        val harness = createTestServerHarness()
        val deps = harness.dependencies.copy(
            additionalApiV1Routes = {
                authenticateBearer(harness.tokenService) {
                    get("/check") { call.respondText("ok") }
                }
            },
        )
        application { configureSynkroServer(deps) }

        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "ako-pc", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )

        // Advance clock past 1-hour JWT TTL
        harness.clock.advanceSeconds(3601L)

        val expiredResp = client.get("/api/v1/check") {
            header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
        }
        assertEquals(HttpStatusCode.Unauthorized, expiredResp.status)
        val err = json.decodeFromString<ErrorEnvelope>(expiredResp.bodyAsText()).error
        assertEquals(ErrorCodes.TOKEN_EXPIRED, err.code)
        assertTrue(err.retryable)

        // Verify AuditLogRedactor strips secrets
        val sanitized = AuditLogRedactor.sanitize("sms_body=\"Your OTP is 123456\" access_token=eyJ.abc.def ok=true")
        assertFalse(sanitized.contains("123456"))
        assertFalse(sanitized.contains("eyJ.abc.def"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun `concurrent refresh token rotation allows only one winner and revokes family on replay`() = testApplication {
        val harness = createTestServerHarness()
        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "ako-pc", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )

        val req = TokenRefreshRequest(clientId = paired.clientId, refreshToken = paired.refreshToken)
        val outcomes = kotlinx.coroutines.coroutineScope {
            listOf(
                kotlinx.coroutines.async(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { harness.tokenService.rotateRefreshToken(req) }
                },
                kotlinx.coroutines.async(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { harness.tokenService.rotateRefreshToken(req) }
                },
            ).let { listOf(it[0].await(), it[1].await()) }
        }

        assertEquals(1, outcomes.count { it.isSuccess })
        val loser = outcomes.single { it.isFailure }.exceptionOrNull()
            as com.synkro.server.core.server.http.SynkroApiException
        assertEquals(HttpStatusCode.Unauthorized, loser.httpStatus)
        assertEquals(ErrorCodes.REFRESH_TOKEN_REVOKED, loser.code)

        // Family was revoked by the concurrent replay, so even the winner's new refresh token is rejected.
        val winner = outcomes.single { it.isSuccess }.getOrThrow()
        val postReplay = runCatching {
            harness.tokenService.rotateRefreshToken(
                TokenRefreshRequest(clientId = paired.clientId, refreshToken = winner.refreshToken),
            )
        }
        assertTrue(postReplay.isFailure)
        val postErr = postReplay.exceptionOrNull() as com.synkro.server.core.server.http.SynkroApiException
        assertEquals(ErrorCodes.REFRESH_TOKEN_REVOKED, postErr.code)
    }
}
