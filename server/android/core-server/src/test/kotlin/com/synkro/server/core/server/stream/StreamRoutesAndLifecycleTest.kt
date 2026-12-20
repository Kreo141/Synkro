package com.synkro.server.core.server.stream

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.PublishedEvent
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.TestEd25519KeyPair
import com.synkro.server.core.server.auth.AuthCrypto
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ErrorEnvelope
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamSessionResponse
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.contract.StreamStateEvent
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.createTestServerHarness
import com.synkro.server.core.server.http.configureSynkroServer
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ktor testApplication suite for Task S-07 REST stream session lifecycle:
 * - POST/GET/PATCH/DELETE /api/v1/stream/sessions and POST .../keyframe
 * - 401 AUTH_REQUIRED, 403 FEATURE_DISABLED_BY_OWNER, 400 VALIDATION_ERROR, 409 STREAM_SESSION_ACTIVE
 * - replace_existing teardown, 202 awaiting_device_consent -> ready token minting, and WS stream.state_changed
 */
class StreamRoutesAndLifecycleTest {
    private val json = SynkroJson.instance

    private class ControllableAdapter(
        override val mode: StreamBackendMode = StreamBackendMode.SHIZUKU_SCRCPY,
        var initialState: StreamSessionState = StreamSessionState.READY,
    ) : StreamBackendAdapter {
        override val supportedFlags: Int = SbspProtocol.FEATURE_H265
        override var inputCapabilities: Int = SbspProtocol.CAP_ALL_SHIZUKU

        var lastCallbacks: StreamBackendCallbacks? = null
        val keyframeCalls = AtomicInteger(0)
        val stoppedIds = CopyOnWriteArrayList<String>()

        override suspend fun prepareSession(
            sessionId: String,
            request: CreateStreamSessionRequest,
            callbacks: StreamBackendCallbacks,
        ): PreparedStreamBackend {
            lastCallbacks = callbacks
            return PreparedStreamBackend(
                initialState = initialState,
                codec = request.codec,
                width = if (initialState == StreamSessionState.AWAITING_DEVICE_CONSENT) 0 else 576,
                height = if (initialState == StreamSessionState.AWAITING_DEVICE_CONSENT) 0 else 1280,
                maxFps = request.maxFps,
                bitrateBps = request.bitrateBps,
                turnScreenOff = request.turnScreenOff,
            )
        }

        override suspend fun startCapture(sessionId: String, frameSink: StreamFrameSink) = Unit

        override suspend fun reconfigure(
            sessionId: String,
            patch: PatchStreamSessionRequest,
        ): ReconfiguredStreamParams = ReconfiguredStreamParams(
            width = 720,
            height = 1600,
            maxFps = patch.maxFps ?: 30,
            bitrateBps = patch.bitrateBps ?: 4_000_000,
            turnScreenOff = patch.turnScreenOff ?: false,
        )

        override suspend fun injectInput(sessionId: String, input: SbspMessage): Int = SbspProtocol.INPUT_ACK_OK

        override suspend fun requestKeyframe(sessionId: String) {
            keyframeCalls.incrementAndGet()
        }

        override suspend fun stopSession(sessionId: String) {
            stoppedIds.add(sessionId)
        }
    }

    @Test
    fun `stream REST lifecycle covers 201, 409, replace_existing, PATCH, keyframe, DELETE, 403 owner switch, and 400 validation`() = testApplication {
        val harness = createTestServerHarness()
        val adapter = ControllableAdapter()
        val streamEnabled = AtomicBoolean(true)
        val policy = object : StreamPolicyProvider {
            override fun isScreenStreamEnabled(): Boolean = streamEnabled.get()
            override fun isScreenInputEnabled(): Boolean = true
        }
        val streamManager = StreamSessionManager(
            eventBus = harness.eventBus,
            backendProvider = { adapter },
            policyProvider = policy,
            clock = harness.clock,
        )

        val publishedEvents = CopyOnWriteArrayList<PublishedEvent>()
        val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        collectScope.launch {
            harness.eventBus.events.collect { publishedEvents.add(it) }
        }

        try {
            application {
                configureSynkroServer(harness.dependencies.copy(streamSessionManager = streamManager))
            }

            // Unauthenticated -> 401 AUTH_REQUIRED
            val unauth = client.post("/api/v1/stream/sessions") {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)
            assertEquals(ErrorCodes.AUTH_REQUIRED, json.decodeFromString<ErrorEnvelope>(unauth.bodyAsText()).error.code)

            // Pair desktop client
            val clientKey = TestEd25519KeyPair()
            val window = harness.pairingService.openPairingWindow()
            val paired = harness.pairingService.completePairing(
                PairRequest(window.pairingCode, "ako-thinkpad", ClientOs.LINUX, clientKey.publicKeyB64Url),
            )

            // Owner disabled screen streaming -> 403 FEATURE_DISABLED_BY_OWNER
            streamEnabled.set(false)
            val disabledResp = client.post("/api/v1/stream/sessions") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateStreamSessionRequest()))
            }
            assertEquals(HttpStatusCode.Forbidden, disabledResp.status)
            assertEquals(
                ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                json.decodeFromString<ErrorEnvelope>(disabledResp.bodyAsText()).error.code,
            )
            streamEnabled.set(true)

            // Invalid numeric bounds -> 400 VALIDATION_ERROR
            val invalidResp = client.post("/api/v1/stream/sessions") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateStreamSessionRequest(maxFps = 240)))
            }
            assertEquals(HttpStatusCode.BadRequest, invalidResp.status)
            assertEquals(
                ErrorCodes.VALIDATION_ERROR,
                json.decodeFromString<ErrorEnvelope>(invalidResp.bodyAsText()).error.code,
            )

            // Create session -> 201 Created with valid 43-char token
            val create1 = client.post("/api/v1/stream/sessions") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateStreamSessionRequest(maxFps = 60, bitrateBps = 6_000_000)))
            }
            assertEquals(HttpStatusCode.Created, create1.status)
            val session1 = json.decodeFromString<StreamSessionResponse>(create1.bodyAsText())
            assertEquals(emptyList<String>(), session1.validate())
            assertEquals(StreamSessionState.READY, session1.state)
            assertNotNull(session1.streamToken)
            assertNotNull(session1.streamTokenExpiresAt)

            // Duplicate create with replace_existing=false -> 409 STREAM_SESSION_ACTIVE
            val conflict = client.post("/api/v1/stream/sessions") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateStreamSessionRequest(replaceExisting = false)))
            }
            assertEquals(HttpStatusCode.Conflict, conflict.status)
            assertEquals(
                ErrorCodes.STREAM_SESSION_ACTIVE,
                json.decodeFromString<ErrorEnvelope>(conflict.bodyAsText()).error.code,
            )

            // Replace existing -> 201 Created, old session stopped
            val create2 = client.post("/api/v1/stream/sessions") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateStreamSessionRequest(replaceExisting = true)))
            }
            assertEquals(HttpStatusCode.Created, create2.status)
            val session2 = json.decodeFromString<StreamSessionResponse>(create2.bodyAsText())
            assertNotEquals(session1.sessionId, session2.sessionId)
            assertTrue(adapter.stoppedIds.contains(session1.sessionId))

            // PATCH session -> 200 OK
            val patchedResp = client.patch("/api/v1/stream/sessions/${session2.sessionId}") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(PatchStreamSessionRequest(maxFps = 45, bitrateBps = 5_000_000, turnScreenOff = true)))
            }
            assertEquals(HttpStatusCode.OK, patchedResp.status)
            val patched = json.decodeFromString<StreamSessionResponse>(patchedResp.bodyAsText())
            assertEquals(45, patched.maxFps)
            assertEquals(5_000_000, patched.bitrateBps)
            assertTrue(patched.turnScreenOff)

            // POST keyframe -> 202 Accepted
            val kfResp = client.post("/api/v1/stream/sessions/${session2.sessionId}/keyframe") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
            }
            assertEquals(HttpStatusCode.Accepted, kfResp.status)
            assertEquals(1, adapter.keyframeCalls.get())

            // DELETE session -> 204 No Content, subsequent GET -> 404 RESOURCE_NOT_FOUND
            val delResp = client.delete("/api/v1/stream/sessions/${session2.sessionId}") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
            }
            assertEquals(HttpStatusCode.NoContent, delResp.status)
            assertTrue(adapter.stoppedIds.contains(session2.sessionId))

            val afterDel = client.get("/api/v1/stream/sessions/${session2.sessionId}") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
            }
            assertEquals(HttpStatusCode.NotFound, afterDel.status)
            assertEquals(
                ErrorCodes.RESOURCE_NOT_FOUND,
                json.decodeFromString<ErrorEnvelope>(afterDel.bodyAsText()).error.code,
            )

            // Verify stream.state_changed WS events were published on topic "stream"
            val streamEvents = publishedEvents.filter { it.envelope.type == WsEventTypes.STREAM_STATE_CHANGED }
            assertTrue(streamEvents.isNotEmpty())
            assertTrue(streamEvents.all { it.topic == WsTopic.STREAM })
        } finally {
            collectScope.cancel()
        }
    }

    @Test
    fun `fallback 202 awaiting_device_consent transitions to ready and exposes single-use token via GET until consumed`() = testApplication {
        val harness = createTestServerHarness()
        val adapter = ControllableAdapter(
            mode = StreamBackendMode.MEDIA_PROJECTION,
            initialState = StreamSessionState.AWAITING_DEVICE_CONSENT,
        )
        val streamManager = StreamSessionManager(
            eventBus = harness.eventBus,
            backendProvider = { adapter },
            clock = harness.clock,
        )

        val stateEvents = CopyOnWriteArrayList<StreamStateEvent>()
        val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        collectScope.launch {
            harness.eventBus.events.collect { published ->
                if (published.envelope.type == WsEventTypes.STREAM_STATE_CHANGED) {
                    stateEvents.add(json.decodeFromJsonElement<StreamStateEvent>(published.envelope.payload))
                }
            }
        }

        try {
            application {
                configureSynkroServer(harness.dependencies.copy(streamSessionManager = streamManager))
            }

            val clientKey = TestEd25519KeyPair()
            val window = harness.pairingService.openPairingWindow()
            val paired = harness.pairingService.completePairing(
                PairRequest(window.pairingCode, "ako-thinkpad", ClientOs.LINUX, clientKey.publicKeyB64Url),
            )

            // POST returns 202 Accepted with stream_token = null
            val createResp = client.post("/api/v1/stream/sessions") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateStreamSessionRequest()))
            }
            assertEquals(HttpStatusCode.Accepted, createResp.status)
            val pending = json.decodeFromString<StreamSessionResponse>(createResp.bodyAsText())
            assertEquals(emptyList<String>(), pending.validate())
            assertEquals(StreamSessionState.AWAITING_DEVICE_CONSENT, pending.state)
            assertNull(pending.streamToken)

            // Owner approves MediaProjection consent -> transitions to READY and mints fresh 43-char token
            adapter.lastCallbacks!!.onConsentApproved(pending.sessionId, width = 720, height = 1600, rotation = 0)

            // Stream events include the session ID. It must never suffice to obtain another
            // client's token or to modify its approved session.
            val other = harness.pairingService.completePairing(
                PairRequest(harness.pairingService.openPairingWindow().pairingCode, "other", ClientOs.LINUX,
                    TestEd25519KeyPair().publicKeyB64Url),
            )
            val path = "/api/v1/stream/sessions/${pending.sessionId}"
            val otherAuth = "Bearer ${other.accessToken}"
            assertEquals(HttpStatusCode.NotFound, client.get(path) { header(HttpHeaders.Authorization, otherAuth) }.status)
            assertEquals(HttpStatusCode.NotFound, client.patch(path) {
                header(HttpHeaders.Authorization, otherAuth)
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(PatchStreamSessionRequest(maxFps = 15)))
            }.status)
            assertEquals(HttpStatusCode.NotFound, client.post("$path/keyframe") { header(HttpHeaders.Authorization, otherAuth) }.status)
            assertEquals(HttpStatusCode.NotFound, client.delete(path) { header(HttpHeaders.Authorization, otherAuth) }.status)

            val getReady = client.get("/api/v1/stream/sessions/${pending.sessionId}") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
            }
            assertEquals(HttpStatusCode.OK, getReady.status)
            val ready = json.decodeFromString<StreamSessionResponse>(getReady.bodyAsText())
            assertEquals(emptyList<String>(), ready.validate())
            assertEquals(StreamSessionState.READY, ready.state)
            assertEquals(720, ready.width)
            assertEquals(1600, ready.height)
            assertNotNull(ready.streamToken)

            // Claim token via SBSP/1 handshake -> subsequent GET returns stream_token = null & state = streaming
            val claimResult = streamManager.claimStreamToken(AuthCrypto.decodeBase64Url(ready.streamToken!!)!!)
            assertTrue(claimResult is TokenClaimResult.Claimed)

            val getStreaming = client.get("/api/v1/stream/sessions/${pending.sessionId}") {
                header(HttpHeaders.Authorization, "Bearer ${paired.accessToken}")
            }
            assertEquals(HttpStatusCode.OK, getStreaming.status)
            val streaming = json.decodeFromString<StreamSessionResponse>(getStreaming.bodyAsText())
            assertEquals(StreamSessionState.STREAMING, streaming.state)
            assertNull(streaming.streamToken)

            assertTrue(stateEvents.any { it.state == StreamSessionState.AWAITING_DEVICE_CONSENT })
            assertTrue(stateEvents.any { it.state == StreamSessionState.READY })
            assertTrue(stateEvents.any { it.state == StreamSessionState.STREAMING })
        } finally {
            collectScope.cancel()
        }
    }

    @Test
    fun `fallback denial timeout and abandoned grants release only their own resources`() = runTest {
        val bus = InMemorySynkroEventBus()
        val adapter = ControllableAdapter(StreamBackendMode.MEDIA_PROJECTION, StreamSessionState.AWAITING_DEVICE_CONSENT)
        val manager = StreamSessionManager(bus, { adapter }, timerScope = this)
        val events = mutableListOf<StreamStateEvent>()
        backgroundScope.launch {
            bus.events.collect { events += json.decodeFromJsonElement<StreamStateEvent>(it.envelope.payload) }
        }
        suspend fun create() = manager.createSession("owner", CreateStreamSessionRequest()).response.sessionId
        val timeout = create()
        delay(59_999)
        assertTrue(adapter.stoppedIds.isEmpty())
        delay(2)
        assertEquals(listOf(timeout), adapter.stoppedIds)
        assertEquals(ErrorCodes.STREAM_CONSENT_TIMEOUT, events.last().reason)
        val denied = create()
        val callbacks = checkNotNull(adapter.lastCallbacks)
        callbacks.onConsentDenied(denied, ErrorCodes.STREAM_CONSENT_DENIED)
        val abandoned = create()
        callbacks.onConsentApproved(timeout, 720, 1280)
        callbacks.onConsentApproved(denied, 720, 1280)
        assertNull(manager.getSession(abandoned, "owner").streamToken)
        delay(59_000)
        callbacks.onConsentApproved(abandoned, 720, 1280)
        delay(2_000)
        assertNotNull(manager.getSession(abandoned, "owner").streamToken)
        delay(28_001)
        assertEquals(listOf(timeout, denied, abandoned), adapter.stoppedIds)
        assertEquals(listOf(ErrorCodes.STREAM_CONSENT_TIMEOUT, ErrorCodes.STREAM_CONSENT_DENIED, "stream_token_expired"),
            events.filter { it.state == StreamSessionState.FAILED }.map { it.reason })
    }

    @Test
    fun `claimed fallback survives deadlines and late denial until its own client is revoked`() = runTest {
        val adapter = ControllableAdapter(StreamBackendMode.MEDIA_PROJECTION, StreamSessionState.AWAITING_DEVICE_CONSENT)
        adapter.inputCapabilities = 0
        val manager = StreamSessionManager(InMemorySynkroEventBus(), { adapter }, timerScope = this)
        val pending = manager.createSession("owner", CreateStreamSessionRequest()).response
        assertEquals(false, pending.inputEnabled)
        val id = pending.sessionId
        adapter.inputCapabilities = SbspProtocol.CAP_TOUCH
        adapter.lastCallbacks!!.onConsentApproved(id, 720, 1280)
        val ready = manager.getSession(id, "owner")
        assertTrue(ready.inputEnabled)
        val token = AuthCrypto.decodeBase64Url(ready.streamToken!!)!!
        assertTrue(manager.claimStreamToken(token) is TokenClaimResult.Claimed)
        adapter.lastCallbacks!!.onConsentDenied(id, ErrorCodes.STREAM_CONSENT_DENIED)
        manager.onClientRevoked("other")
        delay(61_000)
        assertEquals(StreamSessionState.STREAMING, manager.getSession(id, "owner").state)
        manager.onClientRevoked("owner")
        manager.onClientRevoked("owner")
        assertEquals(listOf(id), adapter.stoppedIds)
    }

    @Test
    fun `failed replacement cannot leave an abandoned projection running`() = runTest {
        val adapter = ControllableAdapter(StreamBackendMode.MEDIA_PROJECTION, StreamSessionState.AWAITING_DEVICE_CONSENT)
        var available = true
        val manager = StreamSessionManager(InMemorySynkroEventBus(), { check(available); adapter }, timerScope = this)
        val id = manager.createSession("owner", CreateStreamSessionRequest()).response.sessionId
        available = false
        val result = runCatching { manager.createSession("owner", CreateStreamSessionRequest(replaceExisting = true)) }
        assertTrue(result.isFailure)
        assertEquals(listOf(id), adapter.stoppedIds)
    }
}
