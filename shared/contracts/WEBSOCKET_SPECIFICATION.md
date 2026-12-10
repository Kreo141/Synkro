# Synkro — WebSocket Real-Time Event Specification (`v1`)

> **Envelope Schema:** [`../schemas/websocket-envelope.schema.json`](../schemas/websocket-envelope.schema.json)  
> **Error Format:** [`ERROR_HANDLING.md`](./ERROR_HANDLING.md)

---

## 1. Connection & Handshake

- **Endpoint:** `wss://<device-tailscale-host-or-ip>:8443/ws/v1/events`
- **Transport:** TLS 1.3 with identical SPKI certificate pinning as HTTPS REST.
- **Authentication (Zero Query-String Secrets):**
  - Client MUST NOT put tokens in the URL query string.
  - Client MAY supply `Authorization: Bearer <access_token>` in the HTTP Upgrade headers **AND MUST** send an initial `auth` JSON frame within **5 seconds** of socket open (supporting browser/WebView or Rust clients cleanly).
  - Server closes unauthenticated sockets after 5 seconds with WebSocket close code `4001` (`AUTH_TIMEOUT`).

### Initial Authentication & Replay Handshake

**Client → Server (`auth`):**
```json
{
  "id": "msg_01J9...",
  "type": "auth",
  "timestamp": "2026-12-10T10:15:30.000Z",
  "payload": {
    "access_token": "<jwt>",
    "client_version": "1.0.0",
    "protocol_version": "1.0.0",
    "resume_from_seq": 1042,
    "subscriptions": [
      "notifications",
      "sms",
      "battery",
      "location",
      "connectivity",
      "commands",
      "stream",
      "capabilities"
    ]
  }
}
```

**Server → Client (`auth.ok`):**
```json
{
  "id": "evt_01J9...",
  "type": "auth.ok",
  "seq": 1045,
  "timestamp": "2026-12-10T10:15:30.045Z",
  "payload": {
    "device_id": "dev_9f8a...",
    "client_id": "cli_3c12...",
    "server_version": "1.0.0",
    "contract_version": "1.0.0",
    "heartbeat_interval_ms": 15000,
    "replay_status": "replayed",
    "replayed_count": 3
  }
}
```

- `replay_status` values:
  - `"none"`: Fresh session (`resume_from_seq` was `null` or `0`).
  - `"replayed"`: Server immediately streams missed events `(resume_from_seq + 1) .. current_seq` in order.
  - `"gap_detected"`: Requested `resume_from_seq` fell outside the server's 500-event ring buffer (or server restarted). Server emits `sync.required` so client re-fetches full REST snapshots.

---

## 2. Standard Envelope Format

Every WebSocket text frame is a UTF-8 JSON object matching `websocket-envelope.schema.json`:

```json
{
  "id": "evt_01J9XYZ...",
  "type": "<namespace>.<event_name>",
  "seq": 1046,
  "timestamp": "2026-12-10T10:15:32.100Z",
  "correlation_id": "cmd_01J9...",
  "payload": {}
}
```

| Field | Direction | Required | Description |
| :--- | :--- | :--- | :--- |
| `id` | Both | Yes | Unique frame ID (UUIDv7 / ULID). |
| `type` | Both | Yes | Dot-delimited event or control message type. |
| `seq` | Server → Client | On domain events | Monotonically increasing 64-bit integer per server boot epoch (omitted on `pong` / `error`). |
| `timestamp` | Both | Yes | RFC 3339 UTC timestamp. |
| `correlation_id` | Both | Optional | Ties streaming frames (`command.output`, `error`) to an originating request/command ID. |
| `payload` | Both | Yes | Structured JSON object defined by the event type's schema. |

---

## 3. Client → Server Control Messages

| `type` | Payload Fields | Behavior |
| :--- | :--- | :--- |
| `auth` | `access_token`, `client_version`, `protocol_version`, `resume_from_seq?`, `subscriptions?` | Must be first message after connect; can also be sent later to refresh an expiring JWT without dropping the socket! |
| `ping` | `{ "client_time_ms": 1765361730000 }` | Application-level heartbeat; server replies immediately with `pong` containing `client_time_ms` and `server_time_ms` for RTT estimation. |
| `subscribe` | `{ "topics": ["notifications", "battery", ...] }` | Dynamically replaces active topic filter on this connection. |
| `ack` | `{ "seq": 1046 }` | Optional client checkpoint informing server of highest processed sequence number. |
| `command.cancel` | `{ "command_id": "cmd_..." }` | Cancels an in-flight streaming command immediately. |

---

## 4. Server → Client Event Catalog

### 4.1 System & Lifecycle Events
| `type` | Topic | Payload Summary |
| :--- | :--- | :--- |
| `auth.ok` | *(always)* | Session metadata, negotiated heartbeat interval, replay status. |
| `pong` | *(always)* | `{ "client_time_ms", "server_time_ms" }`. |
| `sync.required` | *(always)* | `{ "reason": "buffer_overflow" \| "server_restarted", "domains": ["notifications", "sms", "battery", "connectivity", "capabilities"] }`. |
| `capability.changed` | `capabilities` | Full `CapabilitiesSnapshot` when Shizuku binds/dies, a permission is granted/revoked, or owner toggles a master switch. |
| `server.shutting_down` | *(always)* | `{ "reason": "owner_kill_switch" \| "os_shutdown" \| "update", "reconnect_after_ms": null \| 5000 }`. |
| `error` | *(always)* | Standard `ErrorBody` object directly (no outer `"error"` wrapper; see `common.schema.json#/$defs/ErrorBody`). |

### 4.2 Domain Events
| `type` | Topic | Payload Schema Reference | Trigger |
| :--- | :--- | :--- | :--- |
| `notification.posted` | `notifications` | `NotificationItem` | New notification posted on Android. |
| `notification.updated` | `notifications` | `NotificationItem` | Existing notification updated in place (same `key`). |
| `notification.removed` | `notifications` | `{ "key": "...", "reason": "user_dismissed" \| "remote_dismissed" \| "app_canceled" \| "timeout" \| "other" }` | Notification dismissed or cleared. |
| `sms.received` | `sms` | `SmsMessage` | New incoming SMS intercepted via `SMS_RECEIVED` / `ContentObserver`. |
| `sms.status_updated` | `sms` | `{ "message_id", "client_message_id", "status": "queued"\|"sent"\|"delivered"\|"failed", "error_code": null \| "..." }` | Carrier `SENT` or `DELIVERED` broadcast received. |
| `command.output` | `commands` | `{ "command_id", "stream": "stdout"\|"stderr", "chunk": "<utf8>", "offset_bytes": 1024, "truncated": false }` | Real-time output chunk from running command (`logcat`, etc.). |
| `command.completed` | `commands` | `{ "command_id", "exit_code": 0, "status": "completed"\|"timed_out"\|"canceled"\|"failed", "duration_ms": 412, "truncated": false }` | Command execution finished. |
| `location.updated` | `location` | `LocationFix` | Periodic or on-demand location fix acquired. |
| `location.state_changed` | `location` | `{ "enabled": false, "reason": "updated_by_client" \| "paused_by_owner_notification" \| "gps_disabled" \| "permission_revoked" \| "battery_saver_paused" }` | Tracking state changed on-device. |
| `battery.changed` | `battery` | `BatteryStatus` | Battery percentage (≥1% delta), charging state, plug source, or power-save mode changed. |
| `battery.alert` | `battery` | `{ "alert_type": "low"\|"critical"\|"high_temperature"\|"recovered", "level_percent": 10, "temperature_c": 34.2, "power_save_applied": true, "triggered_at": "..." }` | Configured threshold crossed or recovered. |
| `connectivity.changed` | `connectivity` | `ConnectivityStatus` | Network switched (Wi-Fi/Cellular), Tailscale TUN state or IP changed. |
| `stream.state_changed` | `stream` | `{ "session_id", "state": "awaiting_device_consent"\|"ready"\|"streaming"\|"stopped"\|"failed", "reason": null \| "...", "backend": "shizuku_scrcpy"\|"media_projection" }` | Stream lifecycle transition (critical for `MediaProjection` consent notification!). |

---

## 5. Heartbeat, Token Refresh & Close Codes

- **Heartbeat Watchdog:**
  - Client sends `ping` every `heartbeat_interval_ms` (default 15s on Wi-Fi/LAN, 30s if server signals battery-saver mode).
  - If client receives no `pong` within 5s, it treats the link as dead, closes the socket, and starts exponential backoff (`1s → 2s → 4s → 8s → 16s → 30s` + ±20% jitter).
  - If server receives no client frame for `3 × heartbeat_interval_ms`, it closes the socket (`4002 HEARTBEAT_TIMEOUT`) to reclaim resources.
- **In-Place Token Refresh:** When the 1-hour JWT has <5 minutes remaining, the desktop refreshes via `POST /api/v1/auth/token` and sends a new `auth` frame over the open WebSocket so no event continuity is lost.
- **Custom WebSocket Close Codes:**
  - `4001`: `AUTH_REQUIRED` / `AUTH_TIMEOUT` / `TOKEN_INVALID` (client must refresh token before reconnecting)
  - `4002`: `HEARTBEAT_TIMEOUT` (safe to reconnect immediately)
  - `4003`: `CLIENT_REVOKED` (terminal — do NOT auto-reconnect; prompt user to re-pair)
  - `4004`: `PROTOCOL_UNSUPPORTED` (terminal — version mismatch)
  - `4005`: `SERVER_STOPPED_BY_OWNER` (owner tapped Kill Switch; pause auto-reconnect or use slow manual retry)
  - `4008`: `SLOW_CONSUMER` (client failed to drain outbound queue > 2 MB; reconnect and full-sync)
