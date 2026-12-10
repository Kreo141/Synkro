# Synkro — Standardized Error Handling Specification

All HTTP REST error responses MUST conform to the canonical `ErrorEnvelope` (`{ "error": ErrorBody }`) defined in [`../schemas/common.schema.json`](../schemas/common.schema.json). WebSocket `error` events place `ErrorBody` directly inside the envelope's `payload` field (avoiding double nesting).

---

## 1. Canonical Error Envelope

```json
{
  "error": {
    "code": "PERMISSION_DENIED",
    "category": "permission",
    "message": "Notification listener access has not been granted on the Android device.",
    "details": {
      "permission": "BIND_NOTIFICATION_LISTENER_SERVICE",
      "restricted_setting_hint": true
    },
    "retryable": false,
    "retry_after_ms": null,
    "remediation": "Open Synkro on Android -> Permissions -> Notification Access. On Android 13-15 sideloaded builds, enable 'Allow restricted settings' in App Info first.",
    "request_id": "req_01J9XYZ89ABC",
    "timestamp": "2026-12-10T10:20:00.000Z"
  }
}
```

### Field Guarantees
- `code`: Stable `UPPER_SNAKE_CASE` machine-readable identifier (clients branch logic **only** on `code`, never on `message`).
- `category`: One of `auth`, `permission`, `privilege`, `validation`, `not_found`, `conflict`, `rate_limit`, `platform_limit`, `network`, `internal`.
- `message`: Concise, human-readable English diagnostic string safe for display (never leaks stack traces, tokens, or raw file system secrets).
- `details`: Structured key-value context object (always an object, `{}` when empty).
- `retryable`: Boolean indicating whether automated client retry is sensible.
- `retry_after_ms`: Optional integer delay before retrying (populated on `429` or `503`).
- `remediation`: Actionable instructions surfaced in the Desktop UI to help the owner fix the issue.
- `request_id`: Matches `X-Request-Id` response header for cross-app log correlation.

---

## 2. Standard Error Code Catalog

### 2.1 Authentication & Pairing (`category: "auth"`)
| Code | HTTP | Retryable | Meaning |
| :--- | :--- | :--- | :--- |
| `AUTH_REQUIRED` | 401 | No | Missing `Authorization` header or WS `auth` frame. |
| `TOKEN_EXPIRED` | 401 | Yes *(after refresh)* | JWT expired; client should call `POST /api/v1/auth/token`. |
| `TOKEN_INVALID` | 401 | No | Malformed or signature-failed JWT. |
| `REFRESH_TOKEN_REVOKED` | 401 | No | Refresh token expired or reused (family revoked); fall back to Ed25519 challenge or re-pair. |
| `CLIENT_REVOKED` | 403 | No | Owner revoked this desktop client on Android; must re-pair. |
| `PAIRING_DISABLED` | 403 | No | Pairing window is not currently open on the Android device. |
| `PAIRING_CODE_INVALID` | 401 | No | Incorrect pairing code. |
| `PAIRING_CODE_EXPIRED` | 410 | No | Pairing window timed out (5m TTL). |
| `PAIRING_REJECTED` | 403 | No | Device owner tapped "Deny" on the pairing approval dialog. |
| `PAIRING_TIMEOUT` | 408 | Yes | Device owner did not respond to the pairing approval dialog within 60 seconds. |
| `PAIRING_LOCKED` | 429 | Yes *(after cooldown)* | Too many failed pairing attempts (5 max). |

### 2.2 Permissions, Privileges & Policy (`category: "permission" | "privilege" | "platform_limit"`)
| Code | HTTP | Retryable | Meaning |
| :--- | :--- | :--- | :--- |
| `PERMISSION_DENIED` | 403 | No | Required Android runtime or special permission not granted by owner. |
| `RESTRICTED_SETTING_LOCKED` | 403 | No | Sideloaded Android 13–15 app requires manual "Allow restricted settings" unlock. |
| `PRIVILEGE_REQUIRED` | 501 | No | Feature requires Shizuku (`uid 2000`), which is currently stopped or unauthorized. |
| `FEATURE_DISABLED_BY_OWNER` | 403 | No | Owner toggled off the module's master switch in Android Synkro settings. |
| `COMMAND_POLICY_DISABLED` | 403 | No | Requested mutating/arbitrary command is blocked by on-device Command Policy. |
| `OS_PLATFORM_RESTRICTION` | 501 | No | Action is fundamentally blocked by Android OS on non-rooted devices (e.g., deleting SMS without Default SMS role, reading `/sdcard/Android/data` on Android 14+). |

### 2.3 Validation, Resource & Conflict Errors (`category: "validation" | "not_found" | "conflict"`)
| Code | HTTP | Retryable | Meaning |
| :--- | :--- | :--- | :--- |
| `VALIDATION_ERROR` | 400 | No | Schema validation failure; `details.fields` lists invalid field paths. |
| `INVALID_PROTOCOL_VERSION` | 426 | No | Client major contract version is incompatible with server. |
| `RESOURCE_NOT_FOUND` | 404 | No | Notification key, thread, command ID, upload ID, or file path does not exist. |
| `PATH_OUTSIDE_ROOT` | 403 | No | Requested file path attempts traversal/symlink escape outside authorized root. |
| `PATH_RESTRICTED_BY_OS` | 403 | No | Path points into OS-sealed `Android/data` or `Android/obb` on Android 14+. |
| `FILE_ALREADY_EXISTS` | 409 | No | Upload/mkdir/move target exists and `overwrite: false`. |
| `UPLOAD_OFFSET_MISMATCH` | 409 | Yes *(re-query offset)* | Chunk `X-Upload-Offset` does not match server's persisted byte offset (`details.expected_offset`). |
| `CHECKSUM_MISMATCH` | 422 | Yes *(re-upload)* | Completed file or chunk SHA-256 does not match declared digest. |
| `INSUFFICIENT_STORAGE` | 507 | No | Android storage lacks free space for requested upload. |
| `NOTIFICATION_NOT_CLEARABLE` | 409 | No | Notification is ongoing/system-protected and cannot be dismissed. |
| `NOTIFICATION_ACTION_UNSUPPORTED` | 422 | No | Notification action does not accept `RemoteInput` text or PendingIntent expired. |
| `STREAM_SESSION_ACTIVE` | 409 | No | Another stream session is already active and `replace_existing: false`. |
| `STREAM_CONSENT_DENIED` | 403 | No | Owner declined the on-device `MediaProjection` consent prompt. |
| `STREAM_CONSENT_TIMEOUT` | 408 | Yes | Owner did not respond to `MediaProjection` prompt within 60 seconds. |
| `RADIO_SAFETY_BLOCKED` | 409 | No | Attempting to disable the sole active network radio without `force: true`. |

### 2.4 Runtime, Execution & Transient Errors (`category: "rate_limit" | "network" | "internal"`)
| Code | HTTP | Retryable | Meaning |
| :--- | :--- | :--- | :--- |
| `RATE_LIMITED` | 429 | Yes | Client exceeded endpoint rate limit; respect `retry_after_ms`. |
| `COMMAND_TIMEOUT` | 504 | Yes | Command exceeded `timeout_ms` and was terminated. |
| `COMMAND_EXECUTION_FAILED` | 500 | No | Process spawn failed (e.g., Shizuku binder died mid-exec). |
| `LOCATION_DISABLED` | 503 | Yes | Android system Location master toggle / GPS is turned off. |
| `LOCATION_UNAVAILABLE` | 503 | Yes | No location fix obtained within `timeout_ms`. |
| `SMS_SEND_FAILED` | 502 | Yes | Carrier/radio rejected SMS (`details.radio_error_code`). |
| `ENCODER_UNAVAILABLE` | 503 | Yes *(try H.264)* | Requested codec (e.g., AV1/H.265) unavailable on device hardware `MediaCodec`. |
| `INTERNAL_ERROR` | 500 | Yes | Unexpected server fault; logged locally under `request_id`. |

---

## 3. Binary Stream Protocol (`SBSP/1`) Error Codes
Error frames on port `:8444` carry a 16-bit error code mapped directly to this catalog (see [`../protocols/STREAM_BINARY_PROTOCOL.md`](../protocols/STREAM_BINARY_PROTOCOL.md)).
