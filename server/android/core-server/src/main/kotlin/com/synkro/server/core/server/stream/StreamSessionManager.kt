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
        get() = requestedInputEnabled && policyProvider.isScreenInputEnabled()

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
            exp != null && nowMs <= exp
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
) {
    private val mutex = Mutex()
    private var currentSession: ActiveStreamSession? = null

    private val backendCallbacks = object : StreamBackendCallbacks {
        override suspend fun onConsentApproved(sessionId: String, width: Int, height: Int, rotation: Int) {
            var stateEvent: StreamStateEvent? = null
            mutex.withLock {
                val session = currentSession ?: return
                if (session.sessionId != sessionId || session.state != StreamSessionState.AWAITING_DEVICE_CONSENT) {
                    return
                }
                session.width = width.coerceAtLeast(0)
                session.height = height.coerceAtLeast(0)
                session.rotation = rotation
                mintSingleUseToken(session)
                session.state = StreamSessionState.READY
                stateEvent = StreamStateEvent(
                    sessionId = session.sessionId,
                    state = StreamSessionState.READY,
                    backend = session.adapter.mode,
                    reason = null,
                )
            }
            stateEvent?.let { publishStateChanged(it) }
        }

        override suspend fun onConsentDenied(sessionId: String, reason: String) {
            var stateEvent: StreamStateEvent? = null
            var adapterToStop: StreamBackendAdapter? = null
            mutex.withLock {
                val session = currentSession ?: return
                if (session.sessionId != sessionId) return
                session.state = StreamSessionState.FAILED
                clearPendingToken(session)
                currentSession = null
                adapterToStop = session.adapter
                stateEvent = StreamStateEvent(
                    sessionId = session.sessionId,
                    state = StreamSessionState.FAILED,
                    backend = session.adapter.mode,
                    reason = reason,
                )
            }
            runCatching { adapterToStop?.stopSession(sessionId) }
            stateEvent?.let { publishStateChanged(it) }
        }

        override suspend fun onFatalError(sessionId: String, sbspErrorCode: Int, reason: String) {
            var sinkToClose: StreamFrameSink? = null
            var adapterToStop: StreamBackendAdapter? = null
            var stateEvent: StreamStateEvent? = null
            mutex.withLock {
                val session = currentSession ?: return
                if (session.sessionId != sessionId) return
                session.state = StreamSessionState.FAILED
                clearPendingToken(session)
                sinkToClose = session.activeSink
                session.activeSink = null
                adapterToStop = session.adapter
                currentSession = null
                stateEvent = StreamStateEvent(
                    sessionId = session.sessionId,
                    state = StreamSessionState.FAILED,
                    backend = session.adapter.mode,
                    reason = reason,
                )
            }
            runCatching { sinkToClose?.sendStreamErrorAndClose(sbspErrorCode, reason) }
            runCatching { adapterToStop?.stopSession(sessionId) }
            stateEvent?.let { publishStateChanged(it) }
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

        var replacedSession: ActiveStreamSession? = null
        var replacedSink: StreamFrameSink? = null

        val session: ActiveStreamSession = mutex.withLock {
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
                replacedSession = existing
                replacedSink = existing.activeSink
                existing.activeSink = null
                existing.state = StreamSessionState.STOPPED
                clearPendingToken(existing)
                currentSession = null
            }

            val adapter = backendProvider.selectBackend(request.preferredBackend)
            val sessionId = "str_${UUID.randomUUID().toString().replace("-", "").take(24)}"
            val prepared = adapter.prepareSession(sessionId, request, backendCallbacks)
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

            if (prepared.initialState == StreamSessionState.READY) {
                mintSingleUseToken(created)
            }
            currentSession = created
            created
        }

        // Teardown replaced session outside lock so network/backend I/O never deadlocks mutex.
        replacedSession?.let { old ->
            runCatching {
                replacedSink?.sendStreamErrorAndClose(SbspProtocol.ERR_SESSION_REPLACED, "Session replaced by new stream request")
            }
            runCatching { old.adapter.stopSession(old.sessionId) }
            publishStateChanged(
                StreamStateEvent(
                    sessionId = old.sessionId,
                    state = StreamSessionState.STOPPED,
                    backend = old.adapter.mode,
                    reason = "session_replaced",
                ),
            )
        }

        publishStateChanged(
            StreamStateEvent(
                sessionId = session.sessionId,
                state = session.state,
                backend = session.adapter.mode,
                reason = null,
            ),
        )

        val statusCode = if (session.state == StreamSessionState.AWAITING_DEVICE_CONSENT) {
            HttpStatusCode.Accepted
        } else {
            HttpStatusCode.Created
        }
        return CreateSessionOutcome(
            statusCode = statusCode,
            response = session.toResponse(clock),
        )
    }

    suspend fun getSession(sessionId: String): StreamSessionResponse = mutex.withLock {
        val session = requireActiveSessionLocked(sessionId)
        session.toResponse(clock)
    }

    suspend fun patchSession(
        sessionId: String,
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

        val session = mutex.withLock { requireActiveSessionLocked(sessionId) }
        val updated = session.adapter.reconfigure(sessionId, patch)
        return mutex.withLock {
            val active = requireActiveSessionLocked(sessionId)
            active.width = updated.width
            active.height = updated.height
            active.maxFps = updated.maxFps
            active.bitrateBps = updated.bitrateBps
            active.currentBitrateBps.set(updated.bitrateBps)
            active.turnScreenOff = updated.turnScreenOff
            active.toResponse(clock)
        }
    }

    suspend fun requestKeyframe(sessionId: String) {
        val session = mutex.withLock { requireActiveSessionLocked(sessionId) }
        session.adapter.requestKeyframe(sessionId)
    }

    suspend fun deleteSession(
        sessionId: String,
        sbspErrorCode: Int = SbspProtocol.ERR_OWNER_STOPPED,
        reason: String = "stopped_by_client",
    ) {
        val (session, sink) = mutex.withLock {
            val active = requireActiveSessionLocked(sessionId)
            val s = active.activeSink
            active.activeSink = null
            active.state = StreamSessionState.STOPPED
            clearPendingToken(active)
            currentSession = null
            active to s
        }

        runCatching { sink?.sendStreamErrorAndClose(sbspErrorCode, reason) }
        runCatching { session.adapter.stopSession(session.sessionId) }
        publishStateChanged(
            StreamStateEvent(
                sessionId = session.sessionId,
                state = StreamSessionState.STOPPED,
                backend = session.adapter.mode,
                reason = reason,
            ),
        )
    }

    suspend fun stopAllActiveSessions(
        sbspErrorCode: Int = SbspProtocol.ERR_OWNER_STOPPED,
        reason: String = "owner_kill_switch",
    ) {
        val activeId = mutex.withLock { currentSession?.sessionId } ?: return
        runCatching { deleteSession(activeId, sbspErrorCode, reason) }
    }

    /**
     * Atomically claims a single-use 32-byte `stream_token` during SBSP/1 ClientHello validation.
     */
    suspend fun claimStreamToken(rawTokenBytes: ByteArray): TokenClaimResult {
        var claimedEvent: StreamStateEvent? = null
        val result: TokenClaimResult = mutex.withLock {
            val session = currentSession ?: return@withLock TokenClaimResult.InvalidToken
            val expected = session.pendingTokenBytes ?: return@withLock TokenClaimResult.InvalidToken
            if (!MessageDigest.isEqual(expected, rawTokenBytes)) {
                return@withLock TokenClaimResult.InvalidToken
            }

            val expiresAt = session.pendingTokenExpiresAtMs ?: 0L
            // Consume immediately on match (single-use regardless of expiration outcome).
            clearPendingToken(session)

            if (clock.millis() > expiresAt) {
                return@withLock TokenClaimResult.Expired
            }

            session.state = StreamSessionState.STREAMING
            claimedEvent = StreamStateEvent(
                sessionId = session.sessionId,
                state = StreamSessionState.STREAMING,
                backend = session.adapter.mode,
                reason = null,
            )
            TokenClaimResult.Claimed(session)
        }
        claimedEvent?.let { publishStateChanged(it) }
        return result
    }

    internal suspend fun attachSink(session: ActiveStreamSession, sink: StreamFrameSink) {
        mutex.withLock {
            if (currentSession?.sessionId == session.sessionId) {
                session.activeSink = sink
            }
        }
    }

    internal suspend fun onConnectionClosed(session: ActiveStreamSession) {
        var shouldStopBackend = false
        var stoppedEvent: StreamStateEvent? = null
        mutex.withLock {
            if (currentSession?.sessionId == session.sessionId && session.state == StreamSessionState.STREAMING) {
                session.activeSink = null
                session.state = StreamSessionState.STOPPED
                currentSession = null
                shouldStopBackend = true
                stoppedEvent = StreamStateEvent(
                    sessionId = session.sessionId,
                    state = StreamSessionState.STOPPED,
                    backend = session.adapter.mode,
                    reason = "connection_closed",
                )
            }
        }
        if (shouldStopBackend) {
            runCatching { session.adapter.stopSession(session.sessionId) }
            stoppedEvent?.let { publishStateChanged(it) }
        }
    }

    private fun requireActiveSessionLocked(sessionId: String): ActiveStreamSession {
        val active = currentSession
        if (active == null || active.sessionId != sessionId) {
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
    }

    private fun clearPendingToken(session: ActiveStreamSession) {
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
        const val DEFAULT_STREAM_TOKEN_TTL_MS: Long = 30_000L
    }
}
