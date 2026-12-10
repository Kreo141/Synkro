package com.synkro.server.core.server.ws

import com.synkro.server.core.events.ReplayResult
import com.synkro.server.core.events.SynkroEventBus
import com.synkro.server.core.events.contract.WsAckPayload
import com.synkro.server.core.events.contract.WsAuthOkPayload
import com.synkro.server.core.events.contract.WsAuthPayload
import com.synkro.server.core.events.contract.WsCloseCodes
import com.synkro.server.core.events.contract.WsCommandCancelPayload
import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsJson
import com.synkro.server.core.events.contract.WsPingPayload
import com.synkro.server.core.events.contract.WsPongPayload
import com.synkro.server.core.events.contract.WsReplayStatus
import com.synkro.server.core.events.contract.WsSubscribePayload
import com.synkro.server.core.events.contract.WsSyncRequiredPayload
import com.synkro.server.core.events.contract.WsSyncRequiredReason
import com.synkro.server.core.events.contract.WsTopic
import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.contract.ErrorBody
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.http.SynkroApiException
import com.synkro.server.core.server.http.SynkroServerConfig
import com.synkro.server.core.server.http.resolveRequestId
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

fun interface CommandCancelHandler {
    suspend fun onCancelCommand(clientId: String, commandId: String)
}

data class WsEndpointConfig(
    val authTimeoutMs: Long = DEFAULT_AUTH_TIMEOUT_MS,
    val heartbeatIntervalMs: Int = DEFAULT_HEARTBEAT_INTERVAL_MS,
    val maxOutboundBufferBytes: Long = DEFAULT_MAX_OUTBOUND_BUFFER_BYTES,
) {
    companion object {
        const val DEFAULT_AUTH_TIMEOUT_MS: Long = 5_000L
        const val DEFAULT_HEARTBEAT_INTERVAL_MS: Int = 15_000
        const val DEFAULT_MAX_OUTBOUND_BUFFER_BYTES: Long = 2L * 1024L * 1024L
    }
}

/**
 * Full-duplex WebSocket event endpoint `/ws/v1/events` strictly conforming to
 * shared/contracts/WEBSOCKET_SPECIFICATION.md (Task S-05).
 */
fun Route.configureWebSocketEvents(
    serverConfig: SynkroServerConfig,
    tokenService: TokenService,
    eventBus: SynkroEventBus,
    sessionRegistry: WsSessionRegistry,
    wsConfig: WsEndpointConfig = WsEndpointConfig(),
    commandCancelHandler: CommandCancelHandler = CommandCancelHandler { _, _ -> },
) {
    val json = WsJson.instance
    val clock = serverConfig.clock

    webSocket(ContractConstants.WS_V1_EVENTS_PATH) {
        val requestId = call.resolveRequestId()

        // Security rule (T6): reject query-string tokens immediately without logging values.
        val queryNames = call.request.queryParameters.names()
        if (queryNames.any { it.equals("token", ignoreCase = true) || it.equals("access_token", ignoreCase = true) }) {
            sendErrorFrame(
                clock = clock,
                errorBody = ErrorBody(
                    code = ErrorCodes.AUTH_REQUIRED,
                    category = ErrorCategory.AUTH,
                    message = "Authentication tokens must not be passed in WebSocket URL query parameters.",
                    retryable = false,
                    remediation = "Send an initial WebSocket 'auth' JSON frame within 5 seconds of connecting.",
                    requestId = requestId,
                    timestamp = nowIso(clock),
                ),
            )
            close(CloseReason(WsCloseCodes.AUTH_REQUIRED, "AUTH_REQUIRED"))
            return@webSocket
        }

        // Step 1: Await initial `auth` frame within 5 seconds.
        val initialText = withTimeoutOrNull(wsConfig.authTimeoutMs) {
            awaitNextTextFrame()
        }
        if (initialText == null) {
            sendErrorFrame(
                clock = clock,
                errorBody = ErrorBody(
                    code = ErrorCodes.AUTH_REQUIRED,
                    category = ErrorCategory.AUTH,
                    message = "WebSocket authentication timed out waiting for initial 'auth' frame.",
                    retryable = true,
                    requestId = requestId,
                    timestamp = nowIso(clock),
                ),
            )
            close(CloseReason(WsCloseCodes.AUTH_REQUIRED, "AUTH_TIMEOUT"))
            return@webSocket
        }

        val initialEnvelope = runCatching { json.decodeFromString<WsEnvelope>(initialText) }.getOrNull()
        if (initialEnvelope == null || initialEnvelope.type != WsEventTypes.AUTH) {
            sendErrorFrame(
                clock = clock,
                errorBody = ErrorBody(
                    code = ErrorCodes.AUTH_REQUIRED,
                    category = ErrorCategory.AUTH,
                    message = "First WebSocket frame must be a valid 'auth' envelope.",
                    retryable = false,
                    requestId = requestId,
                    timestamp = nowIso(clock),
                ),
            )
            close(CloseReason(WsCloseCodes.AUTH_REQUIRED, "AUTH_REQUIRED"))
            return@webSocket
        }

        val authPayload = runCatching {
            json.decodeFromJsonElement<WsAuthPayload>(initialEnvelope.payload)
        }.getOrNull()
        if (authPayload == null || authPayload.validate().isNotEmpty()) {
            sendErrorFrame(
                clock = clock,
                errorBody = ErrorBody(
                    code = ErrorCodes.VALIDATION_ERROR,
                    category = ErrorCategory.VALIDATION,
                    message = "Invalid WebSocket 'auth' payload.",
                    retryable = false,
                    requestId = requestId,
                    timestamp = nowIso(clock),
                ),
                correlationId = initialEnvelope.correlationId,
            )
            close(CloseReason(WsCloseCodes.AUTH_REQUIRED, "AUTH_REQUIRED"))
            return@webSocket
        }

        if (!isSupportedMajorVersion(authPayload.protocolVersion)) {
            sendErrorFrame(
                clock = clock,
                errorBody = ErrorBody(
                    code = ErrorCodes.INVALID_PROTOCOL_VERSION,
                    category = ErrorCategory.VALIDATION,
                    message = "Unsupported WebSocket protocol major version '${authPayload.protocolVersion}'.",
                    details = buildJsonObject {
                        put(
                            "supported_major_versions",
                            buildJsonArray {
                                ContractConstants.SUPPORTED_MAJOR_VERSIONS.forEach {
                                    add(kotlinx.serialization.json.JsonPrimitive(it))
                                }
                            },
                        )
                    },
                    retryable = false,
                    requestId = requestId,
                    timestamp = nowIso(clock),
                ),
                correlationId = initialEnvelope.correlationId,
            )
            close(CloseReason(WsCloseCodes.PROTOCOL_UNSUPPORTED, "PROTOCOL_UNSUPPORTED"))
            return@webSocket
        }

        val authenticated = try {
            tokenService.verifyAccessToken(authPayload.accessToken)
        } catch (ex: SynkroApiException) {
            sendErrorFrame(
                clock = clock,
                errorBody = ex.toErrorBody(requestId = requestId, timestamp = nowIso(clock)),
                correlationId = initialEnvelope.correlationId,
            )
            val closeCode = if (ex.code == ErrorCodes.CLIENT_REVOKED) {
                WsCloseCodes.CLIENT_REVOKED
            } else {
                WsCloseCodes.AUTH_REQUIRED
            }
            close(CloseReason(closeCode, ex.code))
            return@webSocket
        }

        val sessionId = "ws_${UUID.randomUUID().toString().replace("-", "")}"
        val activeTopics = AtomicReference<Set<WsTopic>>(
            authPayload.subscriptions?.toSet() ?: WsTopic.entries.toSet(),
        )
        val lastSentSeq = AtomicLong(0L)
        val lastAckedSeq = AtomicLong(0L)
        val queuedBytes = AtomicLong(0L)
        val outboundChannel = Channel<String>(capacity = Channel.UNLIMITED)

        fun tryEnqueue(text: String): Boolean {
            val sizeBytes = text.toByteArray(Charsets.UTF_8).size.toLong()
            val projected = queuedBytes.addAndGet(sizeBytes)
            if (projected > wsConfig.maxOutboundBufferBytes) {
                queuedBytes.addAndGet(-sizeBytes)
                return false
            }
            val result = outboundChannel.trySend(text)
            if (!result.isSuccess) {
                queuedBytes.addAndGet(-sizeBytes)
                return false
            }
            return true
        }

        sessionRegistry.register(
            WsSessionRegistry.ManagedSession(
                sessionId = sessionId,
                clientId = authenticated.clientId,
                webSocketSession = this,
                enqueueOutbound = ::tryEnqueue,
            ),
        )

        // Start outbound writer coroutine with slow-consumer byte tracking.
        val writerJob = launch {
            for (text in outboundChannel) {
                val sizeBytes = text.toByteArray(Charsets.UTF_8).size.toLong()
                queuedBytes.addAndGet(-sizeBytes)
                send(Frame.Text(text))
            }
        }

        // Compute replay BEFORE starting live fan-out and dedupe via lastSentSeq.
        val requestedResumeSeq = authPayload.resumeFromSeq ?: 0L
        val replayResult = eventBus.replayFrom(
            resumeFromSeq = requestedResumeSeq,
            topics = activeTopics.get(),
        )
        val currentSeq = eventBus.currentSeq()

        val (replayStatus, replayedEvents, gapInfo) = when (replayResult) {
            ReplayResult.None -> Triple(WsReplayStatus.NONE, emptyList(), null)
            is ReplayResult.Replayed -> Triple(WsReplayStatus.REPLAYED, replayResult.events, null)
            is ReplayResult.GapDetected -> Triple(WsReplayStatus.GAP_DETECTED, emptyList(), replayResult)
        }

        // Send auth.ok
        val authOkEnvelope = WsEnvelope(
            id = newEventId(),
            type = WsEventTypes.AUTH_OK,
            seq = currentSeq,
            timestamp = nowIso(clock),
            correlationId = initialEnvelope.correlationId,
            payload = json.encodeToJsonElement(
                WsAuthOkPayload(
                    deviceId = serverConfig.deviceId,
                    clientId = authenticated.clientId,
                    serverVersion = serverConfig.serverVersion,
                    contractVersion = ContractConstants.CONTRACT_VERSION,
                    heartbeatIntervalMs = wsConfig.heartbeatIntervalMs,
                    replayStatus = replayStatus,
                    replayedCount = replayedEvents.size,
                ),
            ).jsonObject,
        )
        tryEnqueue(json.encodeToString(authOkEnvelope))

        // Replay missed events in exact order, or emit sync.required on gap.
        if (replayedEvents.isNotEmpty()) {
            for (event in replayedEvents) {
                val seq = event.envelope.seq ?: 0L
                if (!tryEnqueue(json.encodeToString(event.envelope))) {
                    close(CloseReason(WsCloseCodes.SLOW_CONSUMER, "SLOW_CONSUMER"))
                    break
                }
                if (seq > lastSentSeq.get()) {
                    lastSentSeq.set(seq)
                }
            }
        } else if (gapInfo != null) {
            val gapReason = if (gapInfo.oldestAvailableSeq == null || requestedResumeSeq > gapInfo.currentSeq) {
                WsSyncRequiredReason.SERVER_RESTARTED
            } else {
                WsSyncRequiredReason.BUFFER_OVERFLOW
            }
            val syncEnvelope = WsEnvelope(
                id = newEventId(),
                type = WsEventTypes.SYNC_REQUIRED,
                seq = null,
                timestamp = nowIso(clock),
                correlationId = null,
                payload = json.encodeToJsonElement(
                    WsSyncRequiredPayload(
                        reason = gapReason,
                        domains = activeTopics.get().toList(),
                    ),
                ).jsonObject,
            )
            tryEnqueue(json.encodeToString(syncEnvelope))
            lastSentSeq.set(currentSeq)
        } else {
            lastSentSeq.set(currentSeq)
        }

        // Start live event fan-out collector.
        val liveEventsJob = launch {
            eventBus.events.collect { published ->
                val seq = published.envelope.seq
                if (seq != null && seq <= lastSentSeq.get()) {
                    return@collect
                }
                val subscribed = activeTopics.get()
                if (published.topic != null && published.topic !in subscribed) {
                    return@collect
                }
                val encoded = json.encodeToString(published.envelope)
                if (!tryEnqueue(encoded)) {
                    close(CloseReason(WsCloseCodes.SLOW_CONSUMER, "SLOW_CONSUMER"))
                    return@collect
                }
                if (seq != null && seq > lastSentSeq.get()) {
                    lastSentSeq.set(seq)
                }
            }
        }

        // Main client -> server control message loop with 3x heartbeat watchdog.
        val heartbeatTimeoutMs = wsConfig.heartbeatIntervalMs.toLong() * 3L
        try {
            while (true) {
                val frameResult = withTimeoutOrNull(heartbeatTimeoutMs) {
                    incoming.receiveCatching()
                }
                if (frameResult == null) {
                    close(CloseReason(WsCloseCodes.HEARTBEAT_TIMEOUT, "HEARTBEAT_TIMEOUT"))
                    break
                }
                if (frameResult.isClosed) {
                    break
                }
                val frame = frameResult.getOrNull() ?: break
                if (frame !is Frame.Text) {
                    continue
                }

                val text = frame.readText()
                val envelope = runCatching { json.decodeFromString<WsEnvelope>(text) }.getOrNull()
                if (envelope == null) {
                    tryEnqueue(
                        encodeErrorEnvelope(
                            clock = clock,
                            errorBody = ErrorBody(
                                code = ErrorCodes.VALIDATION_ERROR,
                                category = ErrorCategory.VALIDATION,
                                message = "Malformed WebSocket JSON envelope.",
                                retryable = false,
                                requestId = requestId,
                                timestamp = nowIso(clock),
                            ),
                        ),
                    )
                    continue
                }

                when (envelope.type) {
                    WsEventTypes.PING -> {
                        val ping = runCatching {
                            json.decodeFromJsonElement<WsPingPayload>(envelope.payload)
                        }.getOrNull()
                        if (ping == null || ping.validate().isNotEmpty()) {
                            tryEnqueue(
                                encodeErrorEnvelope(
                                    clock = clock,
                                    errorBody = ErrorBody(
                                        code = ErrorCodes.VALIDATION_ERROR,
                                        category = ErrorCategory.VALIDATION,
                                        message = "Invalid 'ping' payload.",
                                        retryable = false,
                                        requestId = requestId,
                                        timestamp = nowIso(clock),
                                    ),
                                    correlationId = envelope.correlationId,
                                ),
                            )
                        } else {
                            val pong = WsEnvelope(
                                id = newEventId(),
                                type = WsEventTypes.PONG,
                                seq = null,
                                timestamp = nowIso(clock),
                                correlationId = envelope.correlationId,
                                payload = json.encodeToJsonElement(
                                    WsPongPayload(
                                        clientTimeMs = ping.clientTimeMs,
                                        serverTimeMs = clock.millis(),
                                    ),
                                ).jsonObject,
                            )
                            tryEnqueue(json.encodeToString(pong))
                        }
                    }

                    WsEventTypes.AUTH -> {
                        // In-place JWT refresh without dropping the WebSocket connection.
                        val refreshAuth = runCatching {
                            json.decodeFromJsonElement<WsAuthPayload>(envelope.payload)
                        }.getOrNull()
                        if (refreshAuth == null) {
                            tryEnqueue(
                                encodeErrorEnvelope(
                                    clock = clock,
                                    errorBody = ErrorBody(
                                        code = ErrorCodes.VALIDATION_ERROR,
                                        category = ErrorCategory.VALIDATION,
                                        message = "Invalid in-place 'auth' refresh payload.",
                                        retryable = false,
                                        requestId = requestId,
                                        timestamp = nowIso(clock),
                                    ),
                                    correlationId = envelope.correlationId,
                                ),
                            )
                            continue
                        }
                        try {
                            val refreshedClient = tokenService.verifyAccessToken(refreshAuth.accessToken)
                            if (refreshedClient.clientId != authenticated.clientId) {
                                close(CloseReason(WsCloseCodes.AUTH_REQUIRED, "CLIENT_MISMATCH"))
                                break
                            }
                            refreshAuth.subscriptions?.let { activeTopics.set(it.toSet()) }
                            val refreshedOk = WsEnvelope(
                                id = newEventId(),
                                type = WsEventTypes.AUTH_OK,
                                seq = eventBus.currentSeq(),
                                timestamp = nowIso(clock),
                                correlationId = envelope.correlationId,
                                payload = json.encodeToJsonElement(
                                    WsAuthOkPayload(
                                        deviceId = serverConfig.deviceId,
                                        clientId = authenticated.clientId,
                                        serverVersion = serverConfig.serverVersion,
                                        contractVersion = ContractConstants.CONTRACT_VERSION,
                                        heartbeatIntervalMs = wsConfig.heartbeatIntervalMs,
                                        replayStatus = WsReplayStatus.NONE,
                                        replayedCount = 0,
                                    ),
                                ).jsonObject,
                            )
                            tryEnqueue(json.encodeToString(refreshedOk))
                        } catch (ex: SynkroApiException) {
                            tryEnqueue(
                                encodeErrorEnvelope(
                                    clock = clock,
                                    errorBody = ex.toErrorBody(requestId = requestId, timestamp = nowIso(clock)),
                                    correlationId = envelope.correlationId,
                                ),
                            )
                            val closeCode = if (ex.code == ErrorCodes.CLIENT_REVOKED) {
                                WsCloseCodes.CLIENT_REVOKED
                            } else {
                                WsCloseCodes.AUTH_REQUIRED
                            }
                            close(CloseReason(closeCode, ex.code))
                            break
                        }
                    }

                    WsEventTypes.SUBSCRIBE -> {
                        val sub = runCatching {
                            json.decodeFromJsonElement<WsSubscribePayload>(envelope.payload)
                        }.getOrNull()
                        if (sub == null) {
                            tryEnqueue(
                                encodeErrorEnvelope(
                                    clock = clock,
                                    errorBody = ErrorBody(
                                        code = ErrorCodes.VALIDATION_ERROR,
                                        category = ErrorCategory.VALIDATION,
                                        message = "Invalid 'subscribe' payload.",
                                        retryable = false,
                                        requestId = requestId,
                                        timestamp = nowIso(clock),
                                    ),
                                    correlationId = envelope.correlationId,
                                ),
                            )
                        } else {
                            activeTopics.set(sub.topics.toSet())
                        }
                    }

                    WsEventTypes.ACK -> {
                        val ack = runCatching {
                            json.decodeFromJsonElement<WsAckPayload>(envelope.payload)
                        }.getOrNull()
                        if (ack != null && ack.validate().isEmpty()) {
                            lastAckedSeq.set(ack.seq)
                        }
                    }

                    WsEventTypes.COMMAND_CANCEL -> {
                        val cancel = runCatching {
                            json.decodeFromJsonElement<WsCommandCancelPayload>(envelope.payload)
                        }.getOrNull()
                        if (cancel == null || cancel.validate().isNotEmpty()) {
                            tryEnqueue(
                                encodeErrorEnvelope(
                                    clock = clock,
                                    errorBody = ErrorBody(
                                        code = ErrorCodes.VALIDATION_ERROR,
                                        category = ErrorCategory.VALIDATION,
                                        message = "Invalid 'command.cancel' payload.",
                                        retryable = false,
                                        requestId = requestId,
                                        timestamp = nowIso(clock),
                                    ),
                                    correlationId = envelope.correlationId,
                                ),
                            )
                        } else {
                            commandCancelHandler.onCancelCommand(authenticated.clientId, cancel.commandId)
                        }
                    }

                    else -> {
                        tryEnqueue(
                            encodeErrorEnvelope(
                                clock = clock,
                                errorBody = ErrorBody(
                                    code = ErrorCodes.VALIDATION_ERROR,
                                    category = ErrorCategory.VALIDATION,
                                    message = "Unsupported client WebSocket message type '${envelope.type}'.",
                                    retryable = false,
                                    requestId = requestId,
                                    timestamp = nowIso(clock),
                                ),
                                correlationId = envelope.correlationId,
                            ),
                        )
                    }
                }
            }
        } catch (ex: CancellationException) {
            throw ex
        } finally {
            liveEventsJob.cancel()
            outboundChannel.close()
            writerJob.cancel()
            sessionRegistry.unregister(sessionId)
        }
    }
}

private suspend fun DefaultWebSocketServerSession.awaitNextTextFrame(): String? {
    for (frame in incoming) {
        if (frame is Frame.Text) {
            return frame.readText()
        }
    }
    return null
}

private suspend fun DefaultWebSocketServerSession.sendErrorFrame(
    clock: Clock,
    errorBody: ErrorBody,
    correlationId: String? = null,
) {
    runCatching {
        send(Frame.Text(encodeErrorEnvelope(clock, errorBody, correlationId)))
    }
}

/**
 * Places ErrorBody directly inside WsEnvelope.payload (NO outer "error" wrapper)
 * per shared/contracts/ERROR_HANDLING.md and WEBSOCKET_SPECIFICATION.md Section 4.1.
 */
private fun encodeErrorEnvelope(
    clock: Clock,
    errorBody: ErrorBody,
    correlationId: String? = null,
): String {
    val envelope = WsEnvelope(
        id = newEventId(),
        type = WsEventTypes.ERROR,
        seq = null,
        timestamp = nowIso(clock),
        correlationId = correlationId,
        payload = WsJson.instance.encodeToJsonElement(errorBody).jsonObject,
    )
    return WsJson.instance.encodeToString(envelope)
}

private fun isSupportedMajorVersion(version: String): Boolean {
    val major = version.trim().substringBefore('.').toIntOrNull() ?: return false
    return major in ContractConstants.SUPPORTED_MAJOR_VERSIONS
}

private fun newEventId(): String = "evt_${UUID.randomUUID().toString().replace("-", "")}"

private fun nowIso(clock: Clock): String = DateTimeFormatter.ISO_INSTANT.format(clock.instant())
