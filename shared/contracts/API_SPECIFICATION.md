# Synkro — HTTP REST API Specification (`v1`)

> **Machine-Readable Contract:** [`openapi.yaml`](./openapi.yaml)  
> **Data Models:** [`DATA_SCHEMAS.md`](./DATA_SCHEMAS.md) & [`../schemas/`](../schemas/)  
> **Error Format:** [`ERROR_HANDLING.md`](./ERROR_HANDLING.md)  
> **Versioning Policy:** [`VERSIONING.md`](./VERSIONING.md)

---

## 1. Base Connection & Conventions

- **Transport:** HTTPS over TLS 1.3 only (`SPKI` certificate pinning required).
- **Default Port:** `8443` (configurable on Android server).
- **Base URL:** `https://<device-tailscale-host-or-ip>:8443/api/v1`
- **Content-Type:** `application/json; charset=utf-8` (except binary file download/upload chunk bodies using `application/octet-stream`).
- **Timestamps:** RFC 3339 UTC strings (`2026-12-10T10:15:30.123Z`).
- **Authentication:** `Authorization: Bearer <access_token>` required on **all endpoints** except:
  - `GET /api/v1/health` (returns minimal unauthenticated liveness + contract version)
  - `POST /api/v1/auth/pair`
  - `POST /api/v1/auth/token` (refresh token body)
  - `POST /api/v1/auth/challenge` & `POST /api/v1/auth/verify` (Ed25519 challenge-response)
- **Standard Request Headers:**
  - `X-Synkro-Client-Version`: SemVer string (e.g., `1.0.0`)
  - `X-Synkro-Protocol-Version`: Contract version (e.g., `1.0.0`)
  - `X-Request-Id`: Optional client UUID echoed in responses and error envelopes
- **Standard Response Headers:**
  - `X-Request-Id`: Server correlation ID
  - `X-Synkro-Server-Version`: Android server SemVer
  - `X-Synkro-Contract-Version`: Supported contract SemVer (`1.0.0`)

---

## 2. Endpoint Summary

### 2.1 Health, Identity & Authentication

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/health` | Public | Minimal server liveness (`status`, `contract_version`, `server_version`, `device_id`). No PII or device details. |
| `POST` | `/auth/pair` | Pairing Code | Complete out-of-band pairing using active `pairing_code` + client Ed25519 public key. Blocks (long-poll up to 60s) awaiting on-device owner approval; returns `201 Created` (`client_id`, `access_token`, `refresh_token`), `403 PAIRING_REJECTED` on deny, or `408 PAIRING_TIMEOUT` if unanswered. |
| `POST` | `/auth/token` | Refresh Token | Rotate `refresh_token` and issue a fresh `access_token` (1h TTL). |
| `POST` | `/auth/challenge` | Client ID | Request 32-byte random challenge nonce (60s TTL) for offline Ed25519 re-authentication. |
| `POST` | `/auth/verify` | Ed25519 Sig | Verify signed challenge nonce; returns fresh `access_token` + `refresh_token`. |
| `POST` | `/auth/revoke` | Bearer | Self-revoke the currently authenticated client session (no request body) and close its active sockets. Revoking *other* paired clients is an on-device-only owner action. |

### 2.2 Device Status & Capabilities

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/device/status` | Bearer | Device model, Android version/API level, display metrics, uptime, server status, active sessions summary. |
| `GET` | `/capabilities` | Bearer | **Authoritative runtime capability map:** reports per-feature status (`available`, `permission_required`, `privilege_required`, `disabled_by_owner`, `unsupported_on_os`), active screen backend (`shizuku_scrcpy` vs `media_projection`), Shizuku state, and exact OS limitations (e.g., `sms.can_delete: false`, `files.restricted_paths: ["/sdcard/Android/data", "/sdcard/Android/obb"]`). |

### 2.3 Screen Streaming Sessions (Control Plane for `SBSP/1`)

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `POST` | `/stream/sessions` | Bearer | Negotiate a screen stream session (`preferred_backend`, `codec`, `max_dimension`, `max_fps`, `bitrate_bps`, `turn_screen_off`, `input_enabled`). Returns `201 Created` (Shizuku ready immediately) with a single-use unpadded base64url `stream_token` (43 chars → 32 bytes, 30s TTL), OR `202 Accepted` (`state: "awaiting_device_consent"`, `stream_token: null`) for MediaProjection fallback; once WS `stream.state_changed` reports `"ready"`, the client calls `GET /stream/sessions/{sessionId}` to retrieve the freshly minted 30s `stream_token`. |
| `GET` | `/stream/sessions/{sessionId}` | Bearer | Inspect active stream session state, negotiated codec/resolution, and live server-side frame stats. When called immediately after an `awaiting_device_consent` session transitions to `"ready"`, returns the newly minted single-use `stream_token` once (30s TTL from approval). |
| `PATCH` | `/stream/sessions/{sessionId}` | Bearer | Dynamically adjust `max_dimension`, `max_fps`, `bitrate_bps`, or `turn_screen_off` without tearing down the session. |
| `POST` | `/stream/sessions/{sessionId}/keyframe` | Bearer | Request an immediate IDR video keyframe. |
| `DELETE` | `/stream/sessions/{sessionId}` | Bearer | Terminate stream session, release encoder/display resources, restore physical screen power if turned off. |

### 2.4 Notifications

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/notifications` | Bearer | List currently active notifications (`?include_ongoing=true`). App icons are fetched separately via `GET /notifications/icons/{packageName}`. |
| `GET` | `/notifications/icons/{packageName}` | Bearer | Fetch cached PNG app icon (`image/png`, `Cache-Control: max-age=86400`, `ETag`). |
| `DELETE` | `/notifications/{notificationKey}` | Bearer | Dismiss a single clearable notification (`notificationKey` URL-encoded). Returns `409 NOTIFICATION_NOT_CLEARABLE` if ongoing/locked. |
| `DELETE` | `/notifications` | Bearer | Dismiss all clearable notifications (`?confirm=true`). |
| `POST` | `/notifications/{notificationKey}/actions/{actionId}` | Bearer | Invoke a notification action button or `RemoteInput` direct reply (`{ "reply_text": "..." }`). Returns `204 No Content` on success. |

### 2.5 SMS Management

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/sms/conversations` | Bearer | Paginated SMS thread list (`?limit=50&cursor=...`), including resolved contact name, snippet, unread count, latest timestamp. |
| `GET` | `/sms/conversations/{threadId}/messages` | Bearer | Paginated messages in a thread (`?limit=50&cursor=...`, reverse-chronological). |
| `POST` | `/sms/send` | Bearer | Send SMS (`{ "client_message_id": "<uuid>", "recipient": "+1...", "body": "...", "subscription_id": null }`). Idempotent on `client_message_id`. Returns `202 Accepted` with `message_id` and `status: "queued"`; subsequent transitions arrive via `sms.status_updated` WS event. |
| `GET` | `/sms/subscriptions` | Bearer | List available SIM slots / `subscription_id` values for dual-SIM selection. |

### 2.6 Remote Debugging & Command Execution

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/commands/catalog` | Bearer | List available structured command templates, required privilege tier (`standard` / `shizuku`), risk tier (`readonly` / `mutating` / `arbitrary`), and current on-device policy status. |
| `POST` | `/commands/execute` | Bearer | Execute a command (`mode: "template"` or `"shell"`, `template_id`/`args` or `command`, `timeout_ms` max 300000, `max_output_bytes` max 4194304, `stream_output: true/false`). Returns `200 OK` (completed sync) or `202 Accepted` (`command_id` for WS `command.output` streaming). |
| `GET` | `/commands/{commandId}` | Bearer | Retrieve command job status, exit code, duration, and buffered output summary. |
| `POST` | `/commands/{commandId}/cancel` | Bearer | Cancel a running command (`SIGTERM` → `SIGKILL` after 2s). |

### 2.7 Location Monitoring

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/location/current` | Bearer | Request an on-demand location fix (`?accuracy=balanced|high_accuracy&timeout_ms=15000&max_age_ms=60000`). Returns `LocationFix` or `503 LOCATION_DISABLED`. |
| `GET` | `/location/config` | Bearer | Read current periodic location monitoring state and active provider (`framework_location_manager` or `gms_fused`). |
| `PUT` | `/location/config` | Bearer | Update periodic tracking (`UpdateLocationConfigRequest`: `{ "enabled": true, "interval_seconds": 300, "accuracy": "balanced" }`). Enabling activates the visible Android `location` foreground service; disabling stops it immediately. Returns full `LocationConfig`. |
| `GET` | `/location/history` | Bearer | Retrieve paginated recent locally stored fixes (`?since=<rfc3339>&limit=50&cursor=...`). |

### 2.8 Remote File Management (Resumable Transfers)

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/files/roots` | Bearer | List authorized storage roots (e.g., `primary_shared` `/storage/emulated/0`, or SAF-granted document trees) with free/total bytes and storage access mode (`all_files`, `saf`, `legacy`). |
| `GET` | `/files` | Bearer | List directory entries (`?root_id=primary_shared&path=/Download&limit=200&cursor=...&sort=name|modified|size`). Clearly flags OS-restricted paths. |
| `GET` | `/files/stat` | Bearer | Get single file/directory metadata + optional SHA-256 (`?root_id=...&path=...&compute_sha256=false`). |
| `POST` | `/files/mkdir` | Bearer | Create directory (`{ "root_id": "...", "path": "/Download/Backups" }`). |
| `PATCH` | `/files/move` | Bearer | Rename or move file/directory within authorized root (`{ "root_id": "...", "source_path": "...", "destination_path": "..." }`). |
| `DELETE` | `/files` | Bearer | Delete file or directory (`?root_id=...&path=...&recursive=false`). |
| `GET` | `/files/download` | Bearer | Stream file bytes (`?root_id=...&path=...`). Supports RFC 9110 `Range: bytes=<start>-<end>` (`206 Partial Content`), `Accept-Ranges: bytes`, `ETag`, and `X-Synkro-File-Size`. |
| `POST` | `/files/uploads` | Bearer | Initiate resumable upload session (`{ "root_id": "...", "path": "/Download/video.mp4", "total_size": 1073741824, "sha256": "...", "overwrite": false }`). Returns `upload_id`, `chunk_size_bytes` (default 1 MiB), `offset: 0`, `expires_at`. |
| `GET` | `/files/uploads/{uploadId}` | Bearer | Query current acknowledged `offset` to resume an interrupted upload. |
| `PATCH` | `/files/uploads/{uploadId}` | Bearer | Upload raw binary chunk (`Content-Type: application/octet-stream`, headers `X-Upload-Offset: <bytes>` and optional `X-Chunk-Sha256: <hex>`). Returns updated `UploadSession` (`upload_id`, `offset`, `remaining_bytes`, etc.). Returns `409 UPLOAD_OFFSET_MISMATCH` if out of sync. |
| `POST` | `/files/uploads/{uploadId}/complete` | Bearer | Finalize upload, verify full-file SHA-256 against declared digest, atomically move staging file to target path, and trigger MediaStore scan. |
| `DELETE` | `/files/uploads/{uploadId}` | Bearer | Abort upload and delete temporary staging file. |

### 2.9 Connectivity & Battery Management

| Method | Path | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/connectivity` | Bearer | Current Wi-Fi, Cellular, VPN/Tailscale interface info, and active transport details. |
| `POST` | `/connectivity/radio` | Bearer | Optional privileged radio toggle (`{ "radio": "wifi"|"mobile_data", "enabled": true|false, "force": false }`). Requires Shizuku + explicit on-device opt-in; rejects disabling the sole active radio unless `force: true`. |
| `GET` | `/battery` | Bearer | Current battery telemetry (level, charging, plug source, temperature °C, voltage mV, health, power save mode). |
| `GET` | `/battery/config` | Bearer | Get battery alert thresholds and Synkro power-saving automation policy. |
| `PUT` | `/battery/config` | Bearer | Configure `low_threshold_percent`, `critical_threshold_percent` (must satisfy `critical_threshold_percent < low_threshold_percent`, else `400 VALIDATION_ERROR`), `high_temp_celsius`, `local_notification_enabled`, and `synkro_power_save` rules. |

---

## 3. Pagination & Rate Limiting Rules

- **Cursor Pagination:** All list endpoints (`sms/conversations`, `sms/.../messages`, `files`, `location/history`) return `{ "items": [...], "next_cursor": "<opaque-string|null>", "has_more": true|false }`. Cursors are opaque base64url strings; clients must never parse them.
- **Rate Limits:**
  - `POST /auth/pair`: Max 5 failed attempts per 15 minutes → `429 PAIRING_LOCKED` + temporary pairing lock.
  - `POST /sms/send`: Default safety cap of 20 SMS/minute (configurable on-device) to prevent runaway client loops.
  - `POST /commands/execute`: Max 4 concurrent commands.
  - `POST /stream/sessions`: Max 1 active screen stream session at a time (new session either returns `409 STREAM_SESSION_ACTIVE` or replaces existing if `replace_existing: true`).
