# Synkro Binary Stream Protocol Specification (`SBSP/1`)

`SBSP/1` is the dedicated, low-latency, full-duplex binary wire protocol used on **TCP port `8444` over TLS 1.3 (SPKI-pinned)** for live Android screen video streaming and remote input injection.

By defining `SBSP/1` as a clean shared contract, the Desktop Client is **completely decoupled** from whether the Android Server captures/injects via `scrcpy-server` 3.x (Shizuku) or `MediaProjection` + `AccessibilityService` (Fallback).

---

## 1. Transport & Socket Settings

- **Protocol:** Raw binary framing over **TLS 1.3** (`TCP :8444`, default).
- **Socket Options (Mandatory on Both Ends):**
  - `TCP_NODELAY = true` (disables Nagle's algorithm so 20-byte touch packets transmit immediately).
  - Server outbound send buffer sized conservatively (`256 KiB`–`512 KiB`) to prevent kernel bufferbloat and detect congestion early.
- **Byte Order:** **Big-Endian (Network Byte Order)** for all multi-byte integers (`u16`, `u32`, `u64`, `i32`, `f32`).

---

## 2. Session Handshake (Before Streaming Starts)

1. Client first negotiates a session via `POST /api/v1/stream/sessions` on `:8443` and receives `{ session_id, stream_port, stream_token }` (single-use 32-byte token encoded as unpadded RFC 4648 base64url — 43 characters — with a 30s TTL). In `MediaProjection` fallback (`202 Accepted`, `state: "awaiting_device_consent"`), `stream_token` is `null` until the owner approves the on-device dialog; once WS `stream.state_changed` reports `"ready"`, the client retrieves the freshly minted 30s `stream_token` via `GET /api/v1/stream/sessions/{sessionId}`.
2. Client opens TLS 1.3 connection to `<device>:8444` verifying the pinned server SPKI fingerprint.
3. **Client Hello (48 bytes fixed):**
   | Offset | Size | Type | Value / Description |
   | :--- | :--- | :--- | :--- |
   | `0` | 4 | ASCII | Magic bytes `"SBSP"` (`0x53 0x42 0x53 0x50`) |
   | `4` | 1 | `u8` | `protocol_major = 1` |
   | `5` | 1 | `u8` | `protocol_minor = 0` |
   | `6` | 2 | `u16` | `client_flags` bitmask (`0x0001` = supports H.265, `0x0002` = supports AV1, `0x0004` = supports clipboard sync) |
   | `8` | 32 | `[u8; 32]` | Raw binary `stream_token` (base64url-decoded from the 43-char unpadded token issued by REST) |
   | `40` | 8 | `u64` | `reserved = 0` |

4. **Server Hello (24 bytes fixed):**
   | Offset | Size | Type | Value / Description |
   | :--- | :--- | :--- | :--- |
   | `0` | 4 | ASCII | Magic bytes `"SBSP"` |
   | `4` | 1 | `u8` | `protocol_major = 1` |
   | `5` | 1 | `u8` | `status`: `0x00 = OK`, `0x01 = INVALID_TOKEN`, `0x02 = SESSION_EXPIRED`, `0x03 = VERSION_UNSUPPORTED`, `0x04 = ENGINE_ERROR` |
   | `6` | 2 | `u16` | `negotiated_flags` bitmask (`client_flags & server_flags`) |
   | `8` | 1 | `u8` | `codec_id`: `0x01 = H.264 (AVC)`, `0x02 = H.265 (HEVC)`, `0x03 = AV1` |
   | `9` | 1 | `u8` | `backend_mode`: `0x01 = SHIZUKU_SCRCPY`, `0x02 = MEDIA_PROJECTION_FALLBACK` |
   | `10` | 2 | `u16` | `initial_width` (encoded video width in px) |
   | `12` | 2 | `u16` | `initial_height` (encoded video height in px) |
   | `14` | 1 | `u8` | `initial_rotation`: `0 = 0°`, `1 = 90°`, `2 = 180°`, `3 = 270°` |
   | `15` | 1 | `u8` | `input_capabilities` bitmask (`0x01 = touch`, `0x02 = keycodes`, `0x04 = text_utf8`, `0x08 = scroll`, `0x10 = clipboard`, `0x20 = display_power`) |
   | `16` | 8 | `u64` | `server_time_us` (monotonic microsecond clock reference) |

If `status != 0x00`, server closes the TLS socket immediately after flushing Server Hello.

---

## 3. Common Frame Header (12 Bytes)

After a successful handshake, **every message in both directions** uses a 12-byte header followed by `payload_len` bytes:

| Offset | Size | Type | Description |
| :--- | :--- | :--- | :--- |
| `0` | 1 | `u8` | `msg_type` (see Sections 4 & 5) |
| `1` | 1 | `u8` | `flags` (message-specific bitmask) |
| `2` | 2 | `u16` | `reserved` (`0x0000`) |
| `4` | 4 | `u32` | `payload_len` (bytes; hard cap: **16 MiB** for video frames, **64 KiB** for control/clipboard frames) |
| `8` | 4 | `u32` | `seq` (per-direction monotonic frame counter) |

---

## 4. Server → Client Frames (Downlink)

### `0x01` — `VIDEO_CONFIG`
Sent at stream start and immediately before any resolution/rotation/codec reconfiguration.
- Payload:
  - `width: u16` (post-rotation encoded video width in px — matches `INPUT_TOUCH` / `INPUT_SCROLL` coordinate space)
  - `height: u16` (post-rotation encoded video height in px — matches `INPUT_TOUCH` / `INPUT_SCROLL` coordinate space)
  - `rotation: u8` (`0..3`: `0=0°`, `1=90°`, `2=180°`, `3=270°` informational device rotation)
  - `codec_id: u8` (`1=H.264`, `2=H.265`, `3=AV1`)
  - `reserved: u16`
  - `extradata: [u8]` (Annex-B SPS/PPS for H.264, VPS/SPS/PPS for H.265, or sequence header OBU for AV1).

### `0x02` — `VIDEO_FRAME`
Single encoded access unit (elementary Annex-B NAL units, zero B-frames).
- Header `flags`:
  - `0x01` (`FLAG_KEYFRAME`): Frame is an IDR keyframe (safe decoder recovery point).
  - `0x02` (`FLAG_DISCONTINUITY`): Preceding delta frame(s) were intentionally dropped due to congestion; decoder should wait for `FLAG_KEYFRAME` if needed.
- Payload:
  - `pts_us: u64` (encoder presentation timestamp in microseconds)
  - `encoded_bytes: [u8]` (remaining `payload_len - 8` bytes).

### `0x03` — `DISPLAY_STATE`
Sent when orientation changes, physical display power changes, or a `FLAG_SECURE` black-frame condition is detected (when observable).
- Payload (8 bytes): `width: u16`, `height: u16`, `rotation: u8`, `screen_on: u8` (`0|1`), `flags: u16` (`0x0001 = FLAG_SECURE_ACTIVE`; remaining bits reserved `0`).

### `0x04` — `CLIPBOARD_EVENT` (Server → Client)
Pushed when Android clipboard changes (Shizuku mode only, if clipboard sync enabled).
- Payload: `sequence: u64`, `utf8_text: [u8]` (max **65,527 bytes** so total frame `payload_len` never exceeds 64 KiB / 65,536 bytes).

### `0x05` — `KEEPALIVE_PONG`
Response to Client `KEEPALIVE_PING`.
- Payload: `client_ts_us: u64`, `server_ts_us: u64`, `dropped_frames_total: u32`, `current_bitrate_bps: u32`.

### `0x06` — `INPUT_ACK` (Optional / Diagnostics)
Acknowledges critical input events or reports unsupported input rejection.
- Payload: `input_seq: u32`, `status: u8` (`0=OK`, `1=UNSUPPORTED_IN_FALLBACK`, `2=INPUT_DISABLED`, `3=INJECT_FAILED`).

### `0x7F` — `STREAM_ERROR`
Sent before graceful teardown on fatal capture error.
- Payload: `error_code: u16`, `utf8_reason: [u8]`.
  - `0x0001`: `SHIZUKU_DIED`
  - `0x0002`: `MEDIA_PROJECTION_STOPPED`
  - `0x0003`: `ENCODER_FAILED`
  - `0x0004`: `SESSION_REPLACED`
  - `0x0005`: `OWNER_STOPPED`

---

## 5. Client → Server Frames (Uplink)

### `0x81` — `INPUT_TOUCH` (24 bytes payload)
| Field | Type | Description |
| :--- | :--- | :--- |
| `action` | `u8` | `0=DOWN`, `1=UP`, `2=MOVE`, `3=CANCEL` |
| `pointer_id` | `u64` | Unique touch/mouse pointer identifier (supports multi-touch) |
| `x` | `u32` | Pixel X in current `VIDEO_CONFIG` coordinate space (`0..width-1`) |
| `y` | `u32` | Pixel Y in current `VIDEO_CONFIG` coordinate space (`0..height-1`) |
| `width` | `u16` | Video width that `x` was computed against (guards race during rotation!) |
| `height` | `u16` | Video height that `y` was computed against |
| `pressure` | `u16` | Normalized fixed-point `0..65535` (`65535 = 1.0`) |
| `buttons` | `u8` | Mouse button bitmask (`1=primary`, `2=secondary`, `4=middle`) |

*Rotation Race Guard:* If `(width, height)` in `INPUT_TOUCH` does not match the server's latest display dimensions (e.g., mid-rotation), the server discards the stale coordinate safely rather than tapping the wrong button.

### `0x82` — `INPUT_KEY` (13 bytes payload)
| Field | Type | Description |
| :--- | :--- | :--- |
| `action` | `u8` | `0=DOWN`, `1=UP` |
| `android_keycode` | `u32` | Standard `android.view.KeyEvent.KEYCODE_*` constant |
| `repeat` | `u32` | Repeat count (`0` for initial press) |
| `meta_state` | `u32` | Standard `KeyEvent.META_*` modifier bitmask (Shift, Ctrl, Alt, Meta) |

### `0x83` — `INPUT_TEXT`
Injects UTF-8 text string directly (Shizuku mode: scrcpy text injection / clipboard-paste fallback for non-ASCII; Fallback mode: `ACTION_SET_TEXT` on focused editable node if accessible).
- Payload: `utf8_bytes: [u8]` (max 4096 bytes).

### `0x84` — `INPUT_SCROLL` (20 bytes payload)
- Payload: `x: u32`, `y: u32`, `width: u16`, `height: u16`, `hscroll: f32` (`-1.0..1.0` normalized steps), `vscroll: f32` (`-1.0..1.0` normalized steps).

### `0x85` — `INPUT_GLOBAL_ACTION` (1 byte payload)
Works in **both** Shizuku and Accessibility Fallback modes!
- `action_id: u8`:
  - `0x01`: `BACK`
  - `0x02`: `HOME`
  - `0x03`: `RECENTS`
  - `0x04`: `NOTIFICATIONS_SHADE`
  - `0x05`: `QUICK_SETTINGS`
  - `0x06`: `POWER_WAKE_OR_LOCK`
  - `0x07`: `VOLUME_UP`
  - `0x08`: `VOLUME_DOWN`
  - `0x09`: `ROTATE_DEVICE`

### `0x86` — `SET_CLIPBOARD`
- Payload: `paste_immediately: u8` (`0|1`), `sequence: u64`, `utf8_text: [u8]` (max **65,527 bytes** so total frame `payload_len` never exceeds 64 KiB / 65,536 bytes).

### `0x87` — `REQUEST_KEYFRAME` (0 bytes payload)
Instructs the Android encoder to emit an immediate IDR keyframe (sent after decoder reset or packet discontinuity).

### `0x88` — `KEEPALIVE_PING` (8 bytes payload)
Sent every **2 seconds** during active streaming. If no `KEEPALIVE_PONG` or `VIDEO_FRAME` arrives within **5 seconds**, the client considers the stream stalled and initiates recovery.
- Payload: `client_ts_us: u64`.

---

## 6. Congestion Control & Latency Policy

1. **Zero B-Frames:** Android encoder MUST disable B-frames (`bf=0`, baseline/main/high low-latency profile) so frames decode in arrival order without reordering delay.
2. **Server-Side Smart Dropping:** When the outbound TLS socket cannot accept a non-keyframe `VIDEO_FRAME` within `50 ms`, the server drops the frame, sets `FLAG_DISCONTINUITY` on the next transmitted frame, and requests an IDR keyframe as soon as backpressure clears. It NEVER drops `VIDEO_CONFIG` frames.
3. **Client-Side Bounded Queues:** Desktop client uses a bounded compressed queue (`cap=2`) and a latest-frame decoded swap slot (`cap=1`), dropping stale frames on decode backpressure rather than allowing latency to grow unbounded.
