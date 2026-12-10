# Synkro — Functional & Non-Functional Requirements

## 1. Conventions

Requirement priorities follow MoSCoW:
- **P0 (Must-Have / MVP):** Required for initial functional release.
- **P1 (Should-Have / Core):** Essential for full feature parity across all 8 domains.
- **P2 (Nice-to-Have / Post-MVP):** Planned enhancements once core stability is verified.

Each requirement specifies testable acceptance criteria and applicable privilege tier (`Standard`, `Authorized`, `Shizuku`, or `Dual-Mode`).

---

## 2. Functional Requirements

### 2.1 Remote Screen Streaming & Control (FR-SCR)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-SCR-01** | P0 | Dual-Mode | Stream Android display in real time over `SBSP/1` using hardware-accelerated H.264 (mandatory) and H.265/AV1 (optional when supported by both endpoints). | Stream starts within 2s of request on LAN/Tailscale P2P; decodes continuously at configured FPS without memory growth over 60 minutes. |
| **FR-SCR-02** | P0 | Dual-Mode | Support remote touch interaction (tap, long-press, drag/swipe, multi-touch pinch where supported) mapped accurately across display resolutions and aspect ratios. | Pointer coordinates map within ±2 logical pixels in both portrait and landscape orientations across HiDPI and standard monitors. |
| **FR-SCR-03** | P0 | Dual-Mode | Support mouse scrolling and standard navigation actions (Back, Home, Recents, Power/Wake, Volume Up/Down). | Mouse wheel translates to vertical/horizontal scroll; navigation toolbar/shortcuts execute reliably in both Shizuku and Accessibility modes. |
| **FR-SCR-04** | P0 | Shizuku (full) / Fallback (limited) | Support desktop keyboard input (ASCII/UTF-8 text injection, control keys: Enter, Backspace, Tab, Escape, Arrows, Copy/Paste clipboard sync). | In Shizuku mode, typing and key combos work across all apps; in Fallback mode, limitations on secure/custom views are explicitly surfaced in UI. |
| **FR-SCR-05** | P0 | Dual-Mode | Provide dynamic stream quality controls: max resolution (`480p`, `720p`, `1080p`, `native`), target FPS (`15`, `30`, `60`), target bitrate (`500 kbps`–`16 Mbps`), and codec selection. | Changing quality parameters via `PATCH /api/v1/stream/sessions/{id}` reconfigures the encoder cleanly within 1.5s without requiring full app reconnect. |
| **FR-SCR-06** | P0 | Dual-Mode | Automatically detect and adapt to device screen rotation (0°, 90°, 180°, 270°). | Rotating the phone updates video frame dimensions and input coordinate transform automatically within 500ms. |
| **FR-SCR-07** | P0 | Dual-Mode | Handle temporary network interruptions by detecting stream stall (heartbeat timeout), closing stale sockets, requesting fresh IDR keyframes, or cleanly re-establishing the session. | Dropping network for 5s and restoring it recovers video within 5s (Shizuku mode) or prompts clear status (Fallback mode if token expired). |
| **FR-SCR-08** | P1 | Shizuku | Support optional "Keep physical screen off while mirroring" (`stay-awake` / `setDisplayPowerMode(OFF)`) to conserve device battery and OLED burn-in. | Toggling screen-off dims/turns off the physical display while mirroring continues; disconnecting restores display power cleanly. |
| **FR-SCR-09** | P0 | Dual-Mode | Surface clear UI feedback when a `FLAG_SECURE` window renders black or when Fallback mode requires on-device `MediaProjection` consent. | Client displays a non-intrusive status banner explaining `MediaProjection` pending consent or `Shizuku unavailable`. |

### 2.2 Notification Management (FR-NTF)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-NTF-01** | P0 | Authorized | Retrieve all active notifications on connect (`GET /api/v1/notifications`), including package name, app label, title, body, timestamp, group key, clearable flag, and available actions. | Active notifications match Android's shade within 1s of connection; app icons are cached and served efficiently. |
| **FR-NTF-02** | P0 | Authorized | Push real-time `notification.posted`, `notification.updated`, and `notification.removed` events over WebSocket. | New or dismissed notifications on the phone reflect on desktop within 1s over Tailscale P2P. |
| **FR-NTF-03** | P0 | Authorized | Dismiss individual clearable notifications (`DELETE /api/v1/notifications/{key}`) and optionally dismiss all clearable notifications. | Dismissing on desktop removes the notification from Android's shade and broadcasts `notification.removed`. Non-clearable items return `409 NOTIFICATION_NOT_CLEARABLE`. |
| **FR-NTF-04** | P1 | Authorized | Support direct inline replies (`RemoteInput`) and non-activity notification action buttons (`POST /api/v1/notifications/{key}/actions/{actionId}`). | Replying to an SMS/WhatsApp/Signal notification with `RemoteInput` delivers the reply successfully and confirms via HTTP 204. |

### 2.3 SMS Management (FR-SMS)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-SMS-01** | P1 | Authorized | List SMS conversations (`GET /api/v1/sms/conversations`) with pagination, contact name resolution (if `READ_CONTACTS` granted), snippet, unread count, and latest timestamp. | Loads 100+ threads in <500ms using paginated queries (`limit`/`cursor`). |
| **FR-SMS-02** | P1 | Authorized | Retrieve chronological messages for a thread (`GET /api/v1/sms/conversations/{threadId}/messages`) with pagination. | Returns sent and received messages with status (`received`, `sending`, `sent`, `delivered`, `failed`) and SIM subscription ID. |
| **FR-SMS-03** | P1 | Authorized | Send SMS (single or multipart >160 chars) remotely (`POST /api/v1/sms/send`) with idempotency key and SIM slot selection on dual-SIM devices. | Message transmits via `SmsManager`; duplicate retry with same `client_message_id` does not double-send. |
| **FR-SMS-04** | P1 | Authorized | Synchronize real-time incoming SMS (`sms.received`) and outgoing delivery status transitions (`sms.status_updated`: `queued` → `sent` → `delivered`/`failed`) over WebSocket. | Incoming SMS appears on desktop within 2s; carrier `SENT` and `DELIVERED` broadcasts update message state accurately. |
| **FR-SMS-05** | P1 | Authorized | Explicitly indicate in API capabilities and UI that deleting/marking-as-read SMS is unsupported because Synkro is not the Default SMS App. | No silent write failures; UI disables delete/mark-read controls with explanatory tooltip. |

### 2.4 Remote Debugging & Command Execution (FR-CMD)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-CMD-01** | P1 | Standard / Shizuku | Expose device capability tiers (`standard`, `shizuku`) and list supported structured diagnostic commands (`logcat`, `dumpsys`, `pm`, `am`, `settings`, `wm`, `getprop`, `svc`). | `GET /api/v1/capabilities` accurately reflects whether Shizuku is bound and authorized. |
| **FR-CMD-02** | P1 | Shizuku | Execute remote commands with configurable timeout (default 30s, max 300s), output size cap (default 4 MiB), and cancellation support. | Timed-out commands terminate child processes cleanly (`SIGTERM` → `SIGKILL`) and return `COMMAND_TIMEOUT`. |
| **FR-CMD-03** | P1 | Shizuku | Stream stdout/stderr chunks in real time over WebSocket (`command.output`) and emit final exit code (`command.completed`) for long-running commands like `logcat`. | Streaming `logcat` renders live in desktop console and terminates cleanly when client sends `command.cancel` or disconnects. |
| **FR-CMD-04** | P1 | Shizuku | Enforce explicit on-device security policy: read-only diagnostics enabled when Shizuku is granted; mutating/arbitrary shell execution requires explicit opt-in toggle in Android app settings and records an audit entry. | Arbitrary shell requests return `403 COMMAND_POLICY_DISABLED` unless explicitly enabled by device owner on-device. |

### 2.5 Location Monitoring (FR-LOC)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-LOC-01** | P1 | Authorized | Retrieve current device location on demand (`GET /api/v1/location/current`) returning latitude, longitude, accuracy (m), altitude, speed, bearing, provider, and timestamp. | Returns fresh fix within configured timeout (default 15s) or explicit `LOCATION_DISABLED` / `LOCATION_UNAVAILABLE` error. |
| **FR-LOC-02** | P1 | Authorized | Support configurable periodic location monitoring (`PUT /api/v1/location/config`) with intervals (`off`, `60s`, `300s`, `900s`, `3600s`) and accuracy mode (`balanced`, `high_accuracy`). | Updates push via `location.updated` WS events; disabling stops location listener and removes the `location` FGS type immediately. |
| **FR-LOC-03** | P1 | Authorized | Display location and historical breadcrumb trail on an open-source map (MapLibre GL + OpenStreetMap tiles) on desktop. | Map renders current pin, accuracy radius circle, last-updated timestamp, and battery-aware refresh controls without paid map keys. |
| **FR-LOC-04** | P0 | Authorized | Display a persistent, unmistakable on-device notification whenever periodic location monitoring is active, with a one-tap "Pause Location" action on the phone. | Owner can halt remote location tracking directly from the Android notification shade at any time. |

### 2.6 Remote File Management (FR-FIL)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-FIL-01** | P1 | Authorized | Browse accessible storage roots and directories (`GET /api/v1/files?path=...`), returning name, path, type, size, modified timestamp, MIME type, and read/write permissions. | Lists 1,000-file directory in <300ms; clearly marks OS-restricted directories (`Android/data`, `Android/obb`) as inaccessible. |
| **FR-FIL-02** | P1 | Authorized | Download files with HTTP `Range` support (`GET /api/v1/files/download`) for resumable large transfers and SHA-256 verification. | Downloading a 1 GB file streams in constant memory (<16 MB server heap) and resumes cleanly after a mid-transfer disconnect. |
| **FR-FIL-03** | P1 | Authorized | Upload files using chunked resumable upload sessions (`POST /api/v1/files/uploads`, `PATCH .../uploads/{id}`, `POST .../complete`) with offset verification and SHA-256 integrity check. | Uploading a 1 GB file survives a 10s network drop and resumes from the last acknowledged byte offset without restarting from byte 0. |
| **FR-FIL-04** | P1 | Authorized | Support basic filesystem mutations: create directory, rename/move, and delete (with confirmation) within authorized storage roots. | Path traversal attempts (`../`, symlink escapes outside authorized root) are strictly rejected with `403 PATH_OUTSIDE_ROOT`. |
| **FR-FIL-05** | P1 | Authorized | Support both `MANAGE_EXTERNAL_STORAGE` (primary for sideloaded installs) and SAF (`ACTION_OPEN_DOCUMENT_TREE`) fallback when full storage access is not granted. | App remains functional for user-selected directories even if All Files Access is declined. |

### 2.7 Device Connectivity Management (FR-NET)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-NET-01** | P0 | Authorized | Maintain persistent Android server daemon using `specialUse` Foreground Service + `NetworkCallback` + `WorkManager` health watchdog, with user-approved battery optimization exemption. | Daemon survives 24h idle/Doze test on Android 10–15+ without being terminated or hitting Android 15's 6-hour `dataSync` limit. |
| **FR-NET-02** | P0 | Standard | Monitor network transitions (Wi-Fi ↔ Cellular, Tailscale TUN up/down, IP changes) and emit `connectivity.changed` events; desktop client automatically reconnects with exponential backoff + jitter. | Switching from Wi-Fi to 5G re-establishes WebSocket connectivity automatically within 10s after Tailscale converges. |
| **FR-NET-03** | P1 | Standard | Report detailed connectivity status (`GET /api/v1/connectivity`): Wi-Fi SSID (if location granted)/RSSI, cellular type, Tailscale interface IP/status, active endpoint mode (`lan` vs `tailscale_p2p` vs `tailscale_derp`). | Desktop UI shows live transport badge and RTT latency. |
| **FR-NET-04** | P2 | Shizuku | Optional privileged Wi-Fi / Mobile Data toggle (`POST /api/v1/connectivity/radio`) strictly gated behind Shizuku + explicit user setting, with UI warning about self-disconnection risk. | Prevents disabling the *only* active transport without an explicit `force: true` flag and safety warning; degrades gracefully to `501 PRIVILEGE_REQUIRED` without Shizuku. |

### 2.8 Battery Monitoring & Protection (FR-BAT)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-BAT-01** | P0 | Standard | Monitor and report battery percentage, charging state, plug source (AC/USB/Wireless), temperature (°C), voltage (mV), health, and Android Power Saver mode. | Telemetry updates within 2s of state change or 1% level drop via `battery.changed` WS event. |
| **FR-BAT-02** | P1 | Standard | Support user-configurable low-battery thresholds (e.g., warning at 20%, critical at 10%) and thermal warning threshold (e.g., 42°C) triggering desktop and dismissible on-device alerts. | Reaching threshold emits `battery.alert` event and shows dismissible desktop + Android notifications without blocking device usage. |
| **FR-BAT-03** | P1 | Standard | Provide optional Synkro internal power-saving policies when battery drops below threshold: cap stream FPS to 15 / resolution to 720p, pause periodic location updates, or stop idle streams. | Enabling power-saving mode automatically throttles Synkro's own resource consumption while preserving connectivity. |

### 2.9 Pairing, Security & On-Device Transparency (FR-SEC)

| ID | Priority | Privilege | Requirement | Acceptance Criteria |
| :--- | :--- | :--- | :--- | :--- |
| **FR-SEC-01** | P0 | Standard | Pair desktop clients via on-device QR code or 8-character single-use pairing code (5-minute TTL) with TLS certificate fingerprint verification. | Unpaired clients receive `401 AUTH_REQUIRED` on all endpoints except `GET /api/v1/health` (minimal) and `POST /api/v1/auth/pair`. |
| **FR-SEC-02** | P0 | Standard | Allow device owner to view all paired desktop clients, active sessions, recent sensitive actions (remote commands, screen sessions, SMS sent, file writes), and instantly revoke any client from the Android UI. | Revoking a client immediately terminates its WebSocket and Stream sockets and invalidates its tokens. |
| **FR-SEC-03** | P0 | Standard | Provide a one-tap "Emergency Kill Switch / Stop Server" button in the Android app and persistent notification. | Pressing Stop immediately closes all network sockets, stops screen capture, and halts all remote access. |

---

## 3. Non-Functional Requirements

| ID | Category | Target / Metric | Verification Method |
| :--- | :--- | :--- | :--- |
| **NFR-PERF-01** | Stream Latency | Glass-to-glass screen streaming latency **≤ 80 ms** on local LAN / Tailscale direct P2P (<15 ms RTT) and **≤ 200 ms** over Tailscale DERP / cellular. | Timestamp overlay stopwatch test & frame pipeline telemetry logs. |
| **NFR-PERF-02** | Input Latency | Remote touch/key injection round-trip **≤ 40 ms** on LAN / Tailscale P2P. | Instrumented input-to-ACK and frame-response timing. |
| **NFR-PERF-03** | API Responsiveness | Control-plane REST API p95 latency **≤ 150 ms** on LAN / P2P (excluding file transfers and slow shell commands). | Automated integration latency benchmark suite. |
| **NFR-RES-01** | Android Idle Battery | Background idle battery drain **≤ 1.5% per hour** (screen off, no active video stream, no continuous GPS). | 12-hour `dumpsys batterystats` measurement on physical device. |
| **NFR-RES-02** | Android Idle RAM | Embedded server idle RSS memory **≤ 60 MB**; active 1080p stream **≤ 140 MB**. | Android Studio Profiler / `dumpsys meminfo`. |
| **NFR-RES-03** | Desktop RAM | Desktop client idle RAM **≤ 120 MB**; active 1080p60 hardware-decoded stream **≤ 250 MB**. | OS task manager / `ps_mem` profiling on Linux & Windows. |
| **NFR-REL-01** | Connection Recovery | Automatic WebSocket reconnection with exponential backoff (1s → 2s → 4s → max 30s + jitter) and zero event loss within 500-event server replay window. | Network chaos / link drop tests. |
| **NFR-REL-02** | Transfer Integrity | 100% SHA-256 checksum match on resumed file uploads and downloads up to 4+ GB. | Automated interrupted multi-hundred-MB transfer tests. |
| **NFR-SEC-01** | Encryption | Mandatory TLS 1.3 (cipher suites restricted to AEAD: AES-256-GCM / ChaCha20-Poly1305) with SPKI certificate pinning on all ports (`:8443`, `:8444`), even over Tailscale. | `testssl` / TLS handshake negative tests (rejects TLS 1.2, rejects wrong cert). |
| **NFR-SEC-02** | Least Privilege | Permissions are requested incrementally per feature module; denying SMS or Location must never break Screen Streaming, Files, or Notifications. | Permission-matrix automated UI/API tests. |
| **NFR-COMP-01** | Android Compatibility | Supports Android 10 (API 29) through Android 15 (API 35) without crashes across AOSP/Pixel, Samsung One UI, and Xiaomi HyperOS. | Matrix testing on API 29, 31, 33, 34, 35 emulators + physical devices. |
| **NFR-COMP-02** | Desktop Compatibility | Native binaries/packages for Linux (AppImage / `.deb` / `.rpm` on X11 & Wayland) and Windows 10/11 (`.msi` / `.exe`). | CI cross-platform build and smoke tests. |
| **NFR-MNT-01** | Contract Independence | Android server and Desktop client build, test, and deploy independently using only `shared/` contracts; zero cross-app source imports. | Independent CI pipelines + OpenAPI/JSON Schema contract test suites. |
| **NFR-COST-01** | Operating Cost | \$0/month mandatory operating cost; zero required paid cloud servers, API keys, or commercial licenses. | Dependency license & infrastructure audit (MIT/Apache-2.0/BSD/LGPL compatible). |
