package com.synkro.server.core.server.ws

import com.synkro.server.core.events.contract.WsCloseCodes
import com.synkro.server.core.events.contract.WsEnvelope
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.events.contract.WsJson
import com.synkro.server.core.events.contract.WsServerShuttingDownPayload
import com.synkro.server.core.events.contract.WsShutdownReason
import com.synkro.server.core.server.auth.SessionRevocationListener
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks live authenticated WebSocket sessions for:
 * - Active desktop client count displayed in SynkroCoreService notification
 * - Immediate socket termination on client revocation (4003 CLIENT_REVOKED)
 * - Graceful server.shutting_down broadcast & close (4005) on Kill Switch
 */
class WsSessionRegistry(
    private val clock: Clock = Clock.systemUTC(),
) : SessionRevocationListener {
    data class ManagedSession(
        val sessionId: String,
        val clientId: String,
        val webSocketSession: WebSocketSession,
        val enqueueOutbound: (String) -> Boolean,
    )

    private val sessions = ConcurrentHashMap<String, ManagedSession>()
    private val _activeSessionCount = MutableStateFlow(0)
    val activeSessionCount: StateFlow<Int> = _activeSessionCount.asStateFlow()

    fun register(session: ManagedSession) {
        sessions[session.sessionId] = session
        _activeSessionCount.value = sessions.size
    }

    fun unregister(sessionId: String) {
        if (sessions.remove(sessionId) != null) {
            _activeSessionCount.value = sessions.size
        }
    }

    fun activeSessionsForClient(clientId: String): List<ManagedSession> =
        sessions.values.filter { it.clientId == clientId }

    override suspend fun onClientRevoked(clientId: String) {
        disconnectClient(
            clientId = clientId,
            closeCode = WsCloseCodes.CLIENT_REVOKED,
            reason = "CLIENT_REVOKED",
        )
    }

    suspend fun disconnectClient(
        clientId: String,
        closeCode: Short = WsCloseCodes.CLIENT_REVOKED,
        reason: String = "CLIENT_REVOKED",
    ) {
        val targets = activeSessionsForClient(clientId)
        for (managed in targets) {
            runCatching {
                managed.webSocketSession.close(CloseReason(closeCode, reason))
            }
            unregister(managed.sessionId)
        }
    }

    suspend fun disconnectAll(
        closeCode: Short,
        reason: String,
    ): Int {
        val snapshot = sessions.values.toList()
        for (managed in snapshot) {
            runCatching {
                managed.webSocketSession.close(CloseReason(closeCode, reason))
            }
            unregister(managed.sessionId)
        }
        return snapshot.size
    }

    suspend fun shutdownAll(
        reason: WsShutdownReason = WsShutdownReason.OWNER_KILL_SWITCH,
        reconnectAfterMs: Long? = null,
    ) {
        val payload = WsJson.instance.encodeToJsonElement(
            WsServerShuttingDownPayload(
                reason = reason,
                reconnectAfterMs = reconnectAfterMs,
            ),
        ).jsonObject

        val envelope = WsEnvelope(
            id = "evt_${UUID.randomUUID().toString().replace("-", "")}",
            type = WsEventTypes.SERVER_SHUTTING_DOWN,
            seq = null,
            timestamp = DateTimeFormatter.ISO_INSTANT.format(clock.instant()),
            correlationId = null,
            payload = payload,
        )
        val encoded = WsJson.instance.encodeToString(envelope)

        val snapshot = sessions.values.toList()
        for (managed in snapshot) {
            runCatching {
                managed.webSocketSession.send(Frame.Text(encoded))
            }
            runCatching {
                managed.webSocketSession.close(
                    CloseReason(WsCloseCodes.SERVER_STOPPED_BY_OWNER, "SERVER_STOPPED_BY_OWNER"),
                )
            }
            unregister(managed.sessionId)
        }
    }
}
