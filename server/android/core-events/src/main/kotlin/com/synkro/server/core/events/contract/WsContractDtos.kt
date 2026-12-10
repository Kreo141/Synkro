package com.synkro.server.core.events.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

private val WS_EVENT_TYPE_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$")

/**
 * Canonical WebSocket envelope matching shared/schemas/websocket-envelope.schema.json.
 */
@Serializable
data class WsEnvelope(
    val id: String,
    val type: String,
    val seq: Long? = null,
    val timestamp: String,
    @SerialName("correlation_id")
    val correlationId: String? = null,
    val payload: JsonObject,
) {
    fun validate(): List<String> = buildList {
        if (id.isEmpty()) add("id must have minLength 1")
        if (!WS_EVENT_TYPE_REGEX.matches(type)) {
            add("type '$type' violates pattern ${WS_EVENT_TYPE_REGEX.pattern}")
        }
        if (seq != null && seq < 0L) add("seq must be >= 0")
        if (timestamp.isBlank()) add("timestamp must not be blank")
    }
}

@Serializable
enum class WsTopic {
    @SerialName("notifications")
    NOTIFICATIONS,

    @SerialName("sms")
    SMS,

    @SerialName("battery")
    BATTERY,

    @SerialName("location")
    LOCATION,

    @SerialName("connectivity")
    CONNECTIVITY,

    @SerialName("commands")
    COMMANDS,

    @SerialName("stream")
    STREAM,

    @SerialName("capabilities")
    CAPABILITIES,
}

@Serializable
data class WsAuthPayload(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("client_version")
    val clientVersion: String,
    @SerialName("protocol_version")
    val protocolVersion: String,
    @SerialName("resume_from_seq")
    val resumeFromSeq: Long? = null,
    val subscriptions: List<WsTopic>? = null,
) {
    fun validate(): List<String> = buildList {
        if (resumeFromSeq != null && resumeFromSeq < 0L) {
            add("resume_from_seq must be >= 0")
        }
    }
}

@Serializable
enum class WsReplayStatus {
    @SerialName("none")
    NONE,

    @SerialName("replayed")
    REPLAYED,

    @SerialName("gap_detected")
    GAP_DETECTED,
}

@Serializable
data class WsAuthOkPayload(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("client_id")
    val clientId: String,
    @SerialName("server_version")
    val serverVersion: String,
    @SerialName("contract_version")
    val contractVersion: String,
    @SerialName("heartbeat_interval_ms")
    val heartbeatIntervalMs: Int,
    @SerialName("replay_status")
    val replayStatus: WsReplayStatus,
    @SerialName("replayed_count")
    val replayedCount: Int,
) {
    fun validate(): List<String> = buildList {
        if (heartbeatIntervalMs < 5000) add("heartbeat_interval_ms must be >= 5000")
        if (replayedCount < 0) add("replayed_count must be >= 0")
    }
}

@Serializable
data class WsPingPayload(
    @SerialName("client_time_ms")
    val clientTimeMs: Long,
) {
    fun validate(): List<String> = buildList {
        if (clientTimeMs < 0L) add("client_time_ms must be >= 0")
    }
}

@Serializable
data class WsPongPayload(
    @SerialName("client_time_ms")
    val clientTimeMs: Long,
    @SerialName("server_time_ms")
    val serverTimeMs: Long,
) {
    fun validate(): List<String> = buildList {
        if (clientTimeMs < 0L) add("client_time_ms must be >= 0")
        if (serverTimeMs < 0L) add("server_time_ms must be >= 0")
    }
}

@Serializable
data class WsSubscribePayload(
    val topics: List<WsTopic>,
)

@Serializable
data class WsAckPayload(
    val seq: Long,
) {
    fun validate(): List<String> = buildList {
        if (seq < 0L) add("seq must be >= 0")
    }
}

@Serializable
data class WsCommandCancelPayload(
    @SerialName("command_id")
    val commandId: String,
) {
    fun validate(): List<String> = buildList {
        if (commandId.isEmpty()) add("command_id must have minLength 1")
    }
}

@Serializable
enum class WsSyncRequiredReason {
    @SerialName("buffer_overflow")
    BUFFER_OVERFLOW,

    @SerialName("server_restarted")
    SERVER_RESTARTED,
}

@Serializable
data class WsSyncRequiredPayload(
    val reason: WsSyncRequiredReason,
    val domains: List<WsTopic>,
)

@Serializable
enum class WsShutdownReason {
    @SerialName("owner_kill_switch")
    OWNER_KILL_SWITCH,

    @SerialName("os_shutdown")
    OS_SHUTDOWN,

    @SerialName("update")
    UPDATE,
}

@Serializable
data class WsServerShuttingDownPayload(
    val reason: WsShutdownReason,
    @SerialName("reconnect_after_ms")
    val reconnectAfterMs: Long? = null,
) {
    fun validate(): List<String> = buildList {
        if (reconnectAfterMs != null && reconnectAfterMs < 0L) {
            add("reconnect_after_ms must be >= 0")
        }
    }
}
