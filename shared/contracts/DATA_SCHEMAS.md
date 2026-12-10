# Synkro — Shared Data Schemas Reference

All shared JSON structures are canonically defined as **JSON Schema Draft 2020-12** documents in [`../schemas/`](../schemas/) and referenced directly by [`openapi.yaml`](./openapi.yaml). This document summarizes domain schemas, invariants, and cross-application mapping rules.

---

## 1. Schema Registry

| Schema File | Primary Types Defined | Used By |
| :--- | :--- | :--- |
| [`common.schema.json`](../schemas/common.schema.json) | `ErrorEnvelope`, `ErrorBody`, `HealthResponse`, `PairRequest`, `PairResponse`, `TokenRefreshRequest`, `TokenRefreshResponse`, `ChallengeResponse`, `VerifyChallengeRequest` | All REST endpoints, WS `error` (`ErrorBody`) |
| [`device.schema.json`](../schemas/device.schema.json) | `DeviceStatus`, `DisplayMetrics`, `CapabilitiesSnapshot`, `CapabilityEntry`, `FeatureStatus` | `GET /device/status`, `GET /capabilities`, WS `capability.changed` |
| [`stream.schema.json`](../schemas/stream.schema.json) | `CreateStreamSessionRequest`, `PatchStreamSessionRequest`, `StreamSessionResponse`, `StreamStats`, `StreamStateEvent` | `/stream/sessions/*`, WS `stream.state_changed` |
| [`notification.schema.json`](../schemas/notification.schema.json) | `NotificationItem`, `NotificationAction`, `NotificationListResponse`, `NotificationActionRequest`, `NotificationRemovedEvent` | `/notifications/*`, WS `notification.*` |
| [`sms.schema.json`](../schemas/sms.schema.json) | `SmsConversation`, `SmsMessage`, `SendSmsRequest`, `SendSmsResponse`, `SmsSubscription`, `SmsStatusEvent` | `/sms/*`, WS `sms.*` |
| [`command.schema.json`](../schemas/command.schema.json) | `CommandTemplate`, `ExecuteCommandRequest`, `CommandJob`, `CommandOutputEvent`, `CommandCompletedEvent` | `/commands/*`, WS `command.*` |
| [`location.schema.json`](../schemas/location.schema.json) | `LocationFix`, `LocationConfig`, `UpdateLocationConfigRequest`, `LocationHistoryResponse`, `LocationStateEvent` | `/location/*`, WS `location.*` |
| [`file.schema.json`](../schemas/file.schema.json) | `StorageRoot`, `FileEntry`, `FileListResponse`, `MkdirRequest`, `MoveFileRequest`, `InitUploadRequest`, `UploadSession`, `CompleteUploadResponse` | `/files/*` |
| [`battery.schema.json`](../schemas/battery.schema.json) | `BatteryStatus`, `BatteryConfig`, `BatteryAlertEvent` | `/battery/*`, WS `battery.*` |
| [`connectivity.schema.json`](../schemas/connectivity.schema.json) | `ConnectivityStatus`, `WifiInfo`, `CellularInfo`, `TailscaleInfo`, `RadioToggleRequest` | `/connectivity/*`, WS `connectivity.changed` |
| [`websocket-envelope.schema.json`](../schemas/websocket-envelope.schema.json) | `WebSocketEnvelope`, `WsAuthPayload`, `WsAuthOkPayload`, `WsPingPayload`, `WsPongPayload`, `WsSubscribePayload`, `WsAckPayload`, `WsCommandCancelPayload`, `WsSyncRequiredPayload`, `WsServerShuttingDownPayload` | `/ws/v1/events` |

---

## 2. Cross-Platform Type & Serialization Rules

1. **Field Naming:** Strict `snake_case` for all JSON property names across REST and WebSocket payloads.
2. **Integers & Sizes:**
   - File sizes, byte offsets, and `seq` numbers are 64-bit unsigned/non-negative integers (`int64` in Kotlin `Long`, Rust `u64`, TypeScript `number` safe up to $2^{53}-1$ ≈ 9 PB).
   - Timestamps are RFC 3339 UTC strings (`format: "date-time"`) except latency probes (`client_time_ms` / `server_time_ms`) and `SBSP/1` presentation timestamps (`pts_us` in microseconds), which are 64-bit integers.
3. **Null vs. Omitted Fields:**
   - Optional fields may be `null` or omitted; deserializers MUST treat omitted optional fields identically to `null` (or documented default).
   - Required fields MUST always be present and non-null unless explicitly typed `["<type>", "null"]`.
4. **String Normalization & Limits:**
   - File paths use POSIX forward slashes relative to a `root_id` (e.g., `"/Download/report.pdf"`), never raw device mount strings without a `root_id`.
   - Notification keys are opaque Android `StatusBarNotification.key` strings (may contain `|`, `:`, etc. — MUST be percent-encoded when placed in URL path segments).
   - Phone numbers SHOULD follow E.164 (`+15551234567`) when known, while permitting carrier shortcodes (`"54321"`) and alphanumeric sender IDs for received SMS.
   - SHA-256 digests are lowercase 64-character hexadecimal strings (`^[0-9a-f]{64}$`).
5. **Capability Discovery Invariant (`CapabilitiesSnapshot`):**
   Every feature in `GET /api/v1/capabilities` reports:
   - `status`: `"available" | "permission_required" | "privilege_required" | "disabled_by_owner" | "unsupported_on_os"`
   - `degraded`: Boolean (e.g., `true` when screen streaming is in `media_projection` fallback instead of `shizuku_scrcpy`, or file management is in `saf` fallback instead of `all_files`)
   - `details`: Feature-specific capability flags (e.g., `can_inject_keycodes`, `can_delete_sms`, `supported_codecs`, `restricted_paths`)
   - `remediation`: Optional actionable string if `status != "available"`.
6. **Cross-Field Semantic Invariants:**
   - `BatteryConfig`: `critical_threshold_percent` MUST be strictly less than `low_threshold_percent`; violations return `400 VALIDATION_ERROR`.
   - `ExecuteCommandRequest`: `mode: "template"` requires non-empty `template_id`; `mode: "shell"` requires non-empty `command` (enforced in JSON Schema via `allOf`/`if-then`).
   - `StreamSessionResponse.stream_token`: Unpadded RFC 4648 base64url string of length 43 (encoding 32 raw bytes), or `null` while `state == "awaiting_device_consent"` or on subsequent reads after consumption.
