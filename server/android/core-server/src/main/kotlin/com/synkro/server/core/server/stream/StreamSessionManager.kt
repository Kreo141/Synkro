package com.synkro.server.core.server.stream

import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.auth.AuthCrypto
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.contract.StreamSessionResponse
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.contract.StreamStateEvent
import com.synkro.server.core.server.contract.StreamStats
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Live active stream session state shared between REST lifecycle routes (`:8443`) and
 * the `SBSP/1` binary TLS server (`:8444`).
 */
class ActiveStreamSession internal constructor(
    val sessionId: String,
    val clientId: String,
    val adapter: StreamBackendAdapter,
    val streamPort: Int,
    @Volatile var state: StreamSessionState,
    val codec: StreamCodec,
    @Volatile var width: Int,
    @Volatile var height: Int,
    @Volatile var rotation: Int,
    @Volatile var maxFps: Int,
    @Volatile var bitrateBps: Int,
    @Volatile var turnScreenOff: Boolean,
    val requestedInputEnabled: Boolean,
    val createdAtIso: String,
    @Volatile internal var pendingTokenBytes: ByteArray? = null,
    @Volatile internal var pendingTokenEncoded: String? = null,
    @Volatile internal var pendingTokenExpiresAtMs: Long? = null,
    private val policyProvider: StreamPolicyProvider,
) {
    val encodedFrames = AtomicLong(0L)
    val droppedFrames = AtomicLong(0L)
    val currentBitrateBps = AtomicInteger(bitrateBps)
    @Volatile var currentFps: Double = 0.0
    @Volatile internal var activeSink: StreamFrameSink? = null

    val effectiveInputEnabled: Boolean
        get() = requestedInputEnabled && policyProvider.isScreenInputEnabled() && adapter.inputCapabilities != 0

    fun snapshotStats(): StreamStats = StreamStats(
        encodedFrames = encodedFrames.get(),
        droppedFrames = droppedFrames.get(),
        currentFps = currentFps,
        currentBitrateBps = currentBitrateBps.get(),
    )

    fun toResponse(clock: Clock): StreamSessionResponse {
        val nowMs = clock.millis()
        val validToken = pendingTokenEncoded?.takeIf {
            val exp = pendingTokenExpiresAtMs
            exp != null && nowMs < exp
        }
        val validExpiryIso = if (validToken != null) {
            pendingTokenExpiresAtMs?.let { DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(it)) }
        } else {
            null
        }
        return StreamSessionResponse(
            sessionId = sessionId,
            state = state,
            backend = adapter.mode,
            protocol = StreamSessionResponse.PROTOCOL_SBSP_1,
            streamPort = streamPort,
            streamToken = validToken,
            streamTokenExpiresAt = validExpiryIso,
            codec = codec,
            width = width,
            height = height,
            maxFps = maxFps,
            bitrateBps = bitrateBps,
            turnScreenOff = turnScreenOff,
            inputEnabled = effectiveInputEnabled,
            stats = snapshotStats(),
            createdAt = createdAtIso,
        )
    }
}

sealed interface TokenClaimResult {
    data class Claimed(val session: ActiveStreamSession) : TokenClaimResult
    data object InvalidToken : TokenClaimResult
    data object Expired : TokenClaimResult
}

data class CreateSessionOutcome(
    val statusCode: HttpStatusCode,
    val response: StreamSessionResponse,
)

/**
 * Active Synkro internal power-saver cap applied by `:feature-battery` (Task S-13).
 */
data class StreamPowerSaveCap(
    val maxFps: Int,
    val maxDimension: Int,
)

/**
 * Coordinates single-active-session screen streaming lifecycle across REST (`:8443`),
 * WebSocket (`stream.state_changed`), and `SBSP/1` TLS (`:8444`) (Task S-07).
 */
class StreamSessionManager(
    private val eventBus: SynkroEventBus,
    private val backendProvider: StreamBackendProvider,
    private val policyProvider: StreamPolicyProvider = AllowAllStreamPolicyProvider,
    private val streamPortProvider: () -> Int = { ContractConstants.DEFAULT_STREAM_PORT },
    private val clock: Clock = Clock.systemUTC(),
    private val tokenTtlMs: Long = DEFAULT_STREAM_TOKEN_TTL_MS,
    private val timerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val creationMutex = Mutex()
    private val mutex = Mutex()
    private var deadline: Job? = null
    private var currentSession: ActiveStreamSession? = null
    @Volatile
    private var powerSaveCap: StreamPowerSaveCap? = null

    fun activePowerSaveCap(): StreamPowerSaveCap? = powerSaveCap

    /**
     * Applies a battery power-saver cap to new stream sessions and immediately reconfigures
     * any active stream session whose FPS or dimension exceeds the cap (Task S-13).
     */
    suspend fun applyPowerSaveCap(maxFps: Int, maxDimension: Int) {
        val cap = StreamPowerSaveCap(
            maxFps = maxFps.coerceIn(5, 60),
            maxDimension = maxDimension.coerceIn(480, 1920),
        )
        powerSaveCap = cap

        val active = mutex.withLock {
            currentSession?.takeIf {
                it.state == StreamSessionState.READY || it.state == StreamSessionState.STREAMING
            }
        } ?: return

        val needsFpsCap = active.maxFps > cap.maxFps
        val needsDimCap = maxOf(active.width, active.height) > cap.maxDimension
        if (!needsFpsCap && !needsDimCap) return

        val patch = PatchStreamSessionRequest(
            maxFps = if (needsFpsCap) cap.maxFps else null,
            maxDimension = if (needsDimCap) cap.maxDimension else null,
        )
        val updated = runCatching { active.adapter.reconfigure(active.sessionId, patch) }.getOrNull() ?: return
        mutex.withLock {
            val current = currentSession?.takeIf { it.sessionId == active.sessionId } ?: return@withLock
            current.width = updated.width
            current.height = updated.height
            current.maxFps = updated.maxFps
            current.bitrateBps = updated.bitrateBps
            current.currentBitrateBps.set(updated.bitrateBps)
            current.turnScreenOff = updated.turnScreenOff
        }
    }

    /**
     * Clears any active battery power-saver cap so future stream sessions/patches can use full settings.
     */
    fun clearPowerSaveCap() {
        powerSaveCap = null
    }

    private val backendCallbacks = object : StreamBackendCallbacks {
        override suspend fun onConsentApproved(sessionId: String, width: Int, height: Int, rotation: Int) {
            mutex.withLock {
                val session = currentSession ?: return
                if (session.sessionId != sessionId || session.state != StreamSessionState.AWAITING_DEVICE_CONSENT) return
                session.width = width
                session.height = height
                session.rotation = rotation
                session.state = StreamSessionState.READY
                mintSingleUseToken(session)
                publishStateChanged(StreamStateEvent(sessionId, session.state, session.adapter.mode))
            }
        }

        override suspend fun onConsentDenied(sessionId: String, reason: String) {
            finish(sessionId, reason, failed = true, expected = StreamSessionState.AWAITING_DEVICE_CONSENT)
        }

        override suspend fun onFatalError(sessionId: String, sbspErrorCode: Int, reason: String) {
            finish(sessionId, reason, sbspErrorCode, failed = true)
        }
    }

    // Bind the deadline to both the session and the phase. A late timer cannot tear
    // down an approved, claimed or replacement stream.
    private fun scheduleDeadline(session: ActiveStreamSession, timeoutMs: Long, reason: String) {
        deadline?.cancel()
        val phase = session.state
        deadline = timerScope.launch {
            delay(timeoutMs)
            finish(session.sessionId, reason, failed = true, expected = phase)
        }
    }

    suspend fun createSession(
        clientId: String,
        request: CreateStreamSessionRequest,
    ): CreateSessionOutcome {
        if (!policyProvider.isScreenStreamEnabled()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.Forbidden,
                code = ErrorCodes.FEATURE_DISABLED_BY_OWNER,
                category = ErrorCategory.PERMISSION,
                message = "Screen streaming is disabled by the device owner.",
                retryable = false,
                remediation = "Enable 'Screen Streaming' in the Synkro Android companion app.",
            )
        }

        val violations = request.validate()
        if (violations.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Stream session request failed schema validation.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { violations.forEach { add(JsonPrimitive(it)) } })
                },
                retryable = false,
            )
        }

        return creationMutex.withLock { createValidatedSession(clientId, request) }
    }

    private suspend fun createValidatedSession(
        clientId: String,
        request: CreateStreamSessionRequest,
    ): CreateSessionOutcome {
        val replacedId = mutex.withLock {
            val existing = currentSession
            if (existing != null && existing.state != StreamSessionState.STOPPED && existing.state != StreamSessionState.FAILED) {
                if (!request.replaceExisting) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.Conflict,
                        code = ErrorCodes.STREAM_SESSION_ACTIVE,
                        category = ErrorCategory.CONFLICT,
                        message = "Another screen stream session (${existing.sessionId}) is already active.",
                        details = buildJsonObject { put("active_session_id", JsonPrimitive(existing.sessionId)) },
                        retryable = false,
                        remediation = "Stop the active session first or retry with replace_existing: true.",
                    )
                }
            }
            existing?.sessionId
        }
        // Release the previous display even if selecting/preparing its successor fails.
        if (replacedId != null) {
            finish(replacedId, "session_replaced", SbspProtocol.ERR_SESSION_REPLACED)
        }
        return mutex.withLock {
            val cap = powerSaveCap
            val effectiveRequest = if (cap != null) {
                request.copy(
                    maxFps = minOf(request.maxFps, cap.maxFps),
                    maxDimension = minOf(request.maxDimension, cap.maxDimension),
                )
            } else {
                request
            }
            val adapter = backendProvider.selectBackend(effectiveRequest.preferredBackend)
            val sessionId = "str_${UUID.randomUUID().toString().replace("-", "").take(24)}"
            val prepared = try {
                adapter.prepareSession(sessionId, effectiveRequest, backendCallbacks)
            } catch (failure: Throwable) {
                withContext(NonCancellable) { runCatching { adapter.stopSession(sessionId) } }
                throw failure
            }
            val port = streamPortProvider().coerceIn(1, 65535)
            val createdAtIso = DateTimeFormatter.ISO_INSTANT.format(clock.instant())

            val created = ActiveStreamSession(
                sessionId = sessionId,
                clientId = clientId,
                adapter = adapter,
                streamPort = port,
                state = prepared.initialState,
                codec = prepared.codec,
                width = prepared.width,
                height = prepared.height,
                rotation = prepared.rotation,
                maxFps = prepared.maxFps,
                bitrateBps = prepared.bitrateBps,
                turnScreenOff = prepared.turnScreenOff,
                requestedInputEnabled = request.inputEnabled,
                createdAtIso = createdAtIso,
                policyProvider = policyProvider,
            )

            currentSession = created
            val awaiting = created.state == StreamSessionState.AWAITING_DEVICE_CONSENT
            if (awaiting) {
                scheduleDeadline(created, CONSENT_TIMEOUT_MS, ErrorCodes.STREAM_CONSENT_TIMEOUT)
            } else {
                mintSingleUseToken(created)
            }
            publishStateChanged(StreamStateEvent(sessionId, created.state, adapter.mode))
            CreateSessionOutcome(
                statusCode = if (awaiting) HttpStatusCode.Accepted else HttpStatusCode.Created,
                response = created.toResponse(clock),
            )
        }
    }

    suspend fun getSession(sessionId: String, clientId: String): StreamSessionResponse = mutex.withLock {
        requireActiveSessionLocked(sessionId, clientId).toResponse(clock)
    }

    suspend fun patchSession(
        sessionId: String,
        clientId: String,
        patch: PatchStreamSessionRequest,
    ): StreamSessionResponse {
        val violations = patch.validate()
        if (violations.isNotEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.BadRequest,
                code = ErrorCodes.VALIDATION_ERROR,
                category = ErrorCategory.VALIDATION,
                message = "Stream session patch failed schema validation.",
                details = buildJsonObject {
                    put("fields", buildJsonArray { violations.forEach { add(JsonPrimitive(it)) } })
                },
                retryable = false,
            )
        }

        val cap = powerSaveCap
        val effectivePatch = if (cap != null) {
            patch.copy(
                maxFps = patch.maxFps?.let { minOf(it, cap.maxFps) },
                maxDimension = patch.maxDimension?.let { minOf(it, cap.maxDimension) },
            )
        } else {
            patch
        }

        val session = mutex.withLock { requireActiveSessionLocked(sessionId, clientId) }
        val updated = session.adapter.reconfigure(sessionId, effectivePatch)
        return mutex.withLock {
            val active = requireActiveSessionLocked(sessionId, clientId)
            active.width = updated.width
            active.height = updated.height
            active.maxFps = updated.maxFps
            active.bitrateBps = updated.bitrateBps
            active.currentBitrateBps.set(updated.bitrateBps)
            active.turnScreenOff = updated.turnScreenOff
            active.toResponse(clock)
        }
    }

    suspend fun requestKeyframe(sessionId: String, clientId: String) {
        val session = mutex.withLock { requireActiveSessionLocked(sessionId, clientId) }
        session.adapter.requestKeyframe(sessionId)
    }

    suspend fun deleteSession(sessionId: String, clientId: String) {
        finish(sessionId, "stopped_by_client", SbspProtocol.ERR_OWNER_STOPPED, clientId = clientId)
    }

    suspend fun stopAllActiveSessions(
        sbspErrorCode: Int = SbspProtocol.ERR_OWNER_STOPPED,
        reason: String = "owner_kill_switch",
    ) {
        val activeId = mutex.withLock { currentSession?.sessionId } ?: return
        finish(activeId, reason, sbspErrorCode)
    }

    suspend fun onClientRevoked(clientId: String) {
        val id = mutex.withLock { currentSession?.takeIf { it.clientId == clientId }?.sessionId } ?: return
        finish(id, "client_revoked", SbspProtocol.ERR_OWNER_STOPPED)
    }

    // Detach exactly once. Never hold the state mutex across socket or service teardown.
    private suspend fun finish(
        sessionId: String,
        reason: String,
        sbspErrorCode: Int? = null,
        failed: Boolean = false,
        expected: StreamSessionState? = null,
        clientId: String? = null,
    ) = withContext(NonCancellable) {
        val (session, sink) = mutex.withLock {
            val active = if (clientId != null) requireActiveSessionLocked(sessionId, clientId)
                else currentSession?.takeIf { it.sessionId == sessionId } ?: return@withContext
            if (expected != null && expected != active.state) return@withContext
            val sink = active.activeSink
            active.activeSink = null
            active.state = if (failed) StreamSessionState.FAILED else StreamSessionState.STOPPED
            clearPendingToken(active)
            currentSession = null
            active to sink
        }
        runCatching { session.adapter.stopSession(sessionId) }
        if (sbspErrorCode != null) runCatching { sink?.sendStreamErrorAndClose(sbspErrorCode, reason) }
        publishStateChanged(StreamStateEvent(sessionId, session.state, session.adapter.mode, reason))
    }

    /**
     * Atomically claims a single-use 32-byte `stream_token` during SBSP/1 ClientHello validation.
     */
    suspend fun claimStreamToken(rawTokenBytes: ByteArray): TokenClaimResult {
        var expiredId: String? = null
        val result: TokenClaimResult = mutex.withLock {
            val session = currentSession ?: return@withLock TokenClaimResult.InvalidToken
            val expected = session.pendingTokenBytes ?: return@withLock TokenClaimResult.InvalidToken
            if (!MessageDigest.isEqual(expected, rawTokenBytes)) {
                return@withLock TokenClaimResult.InvalidToken
            }

            val expiresAt = session.pendingTokenExpiresAtMs ?: 0L
            // Consume immediately on match (single-use regardless of expiration outcome).
            clearPendingToken(session)

            if (clock.millis() >= expiresAt) {
                expiredId = session.sessionId
                return@withLock TokenClaimResult.Expired
            }

            session.state = StreamSessionState.STREAMING
            publishStateChanged(StreamStateEvent(session.sessionId, session.state, session.adapter.mode))
            TokenClaimResult.Claimed(session)
        }
        expiredId?.let { finish(it, "stream_token_expired", failed = true, expected = StreamSessionState.READY) }
        return result
    }

    internal suspend fun attachSink(session: ActiveStreamSession, sink: StreamFrameSink): Boolean =
        mutex.withLock {
            if (currentSession !== session) return@withLock false
            session.activeSink = sink
            true
        }

    internal suspend fun onConnectionClosed(session: ActiveStreamSession) {
        finish(session.sessionId, "connection_closed", expected = StreamSessionState.STREAMING)
    }

    private fun requireActiveSessionLocked(sessionId: String, clientId: String): ActiveStreamSession {
        val active = currentSession
        if (active == null || active.sessionId != sessionId || active.clientId != clientId) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.NotFound,
                code = ErrorCodes.RESOURCE_NOT_FOUND,
                category = ErrorCategory.NOT_FOUND,
                message = "Stream session '$sessionId' does not exist or is no longer active.",
                retryable = false,
            )
        }
        return active
    }

    private fun mintSingleUseToken(session: ActiveStreamSession) {
        val raw = AuthCrypto.randomBytes(SbspProtocol.STREAM_TOKEN_BYTES)
        session.pendingTokenBytes = raw
        session.pendingTokenEncoded = AuthCrypto.encodeBase64Url(raw)
        session.pendingTokenExpiresAtMs = clock.millis() + tokenTtlMs
        scheduleDeadline(session, tokenTtlMs, "stream_token_expired")
    }

    private fun clearPendingToken(session: ActiveStreamSession) {
        deadline?.cancel()
        deadline = null
        session.pendingTokenBytes = null
        session.pendingTokenEncoded = null
        session.pendingTokenExpiresAtMs = null
    }

    private suspend fun publishStateChanged(event: StreamStateEvent) {
        val payload = SynkroJson.instance.encodeToJsonElement(event).jsonObject
        eventBus.publish(
            type = WsEventTypes.STREAM_STATE_CHANGED,
            topic = WsTopic.STREAM,
            payload = payload,
        )
    }

    companion object {
        const val CONSENT_TIMEOUT_MS = 60_000L
        const val DEFAULT_STREAM_TOKEN_TTL_MS: Long = 30_000L
    }
}
