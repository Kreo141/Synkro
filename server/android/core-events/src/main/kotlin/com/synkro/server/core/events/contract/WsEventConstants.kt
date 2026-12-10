package com.synkro.server.core.events.contract

import kotlinx.serialization.json.Json

/**
 * Canonical WebSocket JSON serializer configured per shared/contracts/VERSIONING.md (Postel's Law):
 * - ignoreUnknownKeys = true for forward-compatible minor contract additions
 * - encodeDefaults = true to ensure required schema fields are always emitted
 * - explicitNulls = true to match canonical JSON fixtures and nullable schema fields
 */
object WsJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        isLenient = false
    }
}

/**
 * Canonical WebSocket event and control frame type identifiers from
 * shared/contracts/WEBSOCKET_SPECIFICATION.md (contracts-v1.0.0).
 */
object WsEventTypes {
    // Client -> Server control messages
    const val AUTH: String = "auth"
    const val PING: String = "ping"
    const val SUBSCRIBE: String = "subscribe"
    const val ACK: String = "ack"
    const val COMMAND_CANCEL: String = "command.cancel"

    // Server -> Client system & lifecycle events
    const val AUTH_OK: String = "auth.ok"
    const val PONG: String = "pong"
    const val SYNC_REQUIRED: String = "sync.required"
    const val CAPABILITY_CHANGED: String = "capability.changed"
    const val SERVER_SHUTTING_DOWN: String = "server.shutting_down"
    const val ERROR: String = "error"

    // Server -> Client domain events
    const val NOTIFICATION_POSTED: String = "notification.posted"
    const val NOTIFICATION_UPDATED: String = "notification.updated"
    const val NOTIFICATION_REMOVED: String = "notification.removed"
    const val SMS_RECEIVED: String = "sms.received"
    const val SMS_STATUS_UPDATED: String = "sms.status_updated"
    const val COMMAND_OUTPUT: String = "command.output"
    const val COMMAND_COMPLETED: String = "command.completed"
    const val LOCATION_UPDATED: String = "location.updated"
    const val LOCATION_STATE_CHANGED: String = "location.state_changed"
    const val BATTERY_CHANGED: String = "battery.changed"
    const val BATTERY_ALERT: String = "battery.alert"
    const val CONNECTIVITY_CHANGED: String = "connectivity.changed"
    const val STREAM_STATE_CHANGED: String = "stream.state_changed"
}

/**
 * Custom WebSocket close codes from shared/contracts/WEBSOCKET_SPECIFICATION.md Section 5.
 */
object WsCloseCodes {
    const val AUTH_REQUIRED: Short = 4001
    const val HEARTBEAT_TIMEOUT: Short = 4002
    const val CLIENT_REVOKED: Short = 4003
    const val PROTOCOL_UNSUPPORTED: Short = 4004
    const val SERVER_STOPPED_BY_OWNER: Short = 4005
    const val SLOW_CONSUMER: Short = 4008
}
