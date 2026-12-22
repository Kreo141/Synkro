# Synkro — Detailed Implementation Task Breakdown

Each task is sized for a single focused agent session (**XS**: 1 file, **S**: 1–2 files, **M**: 3–5 files) with explicit owner track (`SHARED`, `SERVER`, `CLIENT`, `INTEG`), dependencies, acceptance criteria, and verification commands.

> **Legend:** `X-*` = Shared/Contract Validation · `S-*` = Android Server Agent · `C-*` = Desktop Client Agent · `I-*` = Integration & QA Gate

---

## Phase 0 / Milestone 0: Contract Tooling & Freeze

### Task X-01: Set up CI contract linters and schema test fixtures
- **Owner:** Shared / Architect · **Scope:** M (3–5 files) · **Dependencies:** None
- **Description:** Configure automated validation scripts to lint `shared/contracts/openapi.yaml` and validate all `shared/schemas/*.schema.json` against canonical positive and negative JSON test fixtures.
- **Acceptance Criteria:**
  - [x] OpenAPI 3.1 document parses with zero errors or unresolved `$ref` pointers.
  - [x] Every schema in `shared/schemas/` has at least one valid and one invalid fixture validated in CI.
  - [x] Golden binary fixtures exist for `SBSP/1` Hello, `VIDEO_CONFIG`, `VIDEO_FRAME`, `INPUT_TOUCH`, and `INPUT_KEY` frames.
- **Verification:**
  - [x] Validation script exits 0 across all schemas and OpenAPI spec (`python3 shared/scripts/validate_contracts.py`).
- **Files Likely Touched:** `shared/scripts/validate_contracts.py`, `shared/scripts/generate_sbsp_fixtures.py`, `shared/scripts/requirements-ci.txt`, `shared/fixtures/json/**`, `shared/fixtures/sbsp/**`, `.github/workflows/contracts.yml`

### Checkpoint M0: Contract Freeze Gate
- [x] All ADRs in `management/DECISIONS.md` reviewed and approved by project owner.
- [x] Contract ambiguities resolved and `X-01` validation suite passes green (`python3 shared/scripts/validate_contracts.py`).
- [x] Commit and tag repository `contracts-v1.0.0` (unlocks Phase 3A Server & Phase 3B Client parallel tracks).

---

## Milestone 1: Foundation, Security, Tailscale Connectivity & Risk Spikes *(COMPLETE — Signed off 2026-12-11)*

### Android Server Track (`server/android/`)

#### Task S-01: Scaffold Gradle multi-module Android project (SDK 29–35)
- **Owner:** Server · **Scope:** M · **Dependencies:** M0
- **Description:** Create independent Kotlin Gradle project under `server/android/` with module skeleton (`app`, `core-server`, `core-events`, `core-privileges`, and feature modules), `minSdk=29`, `targetSdk=35`, Hilt/Koin, and Kotlin serialization.
- **Acceptance Criteria:**
  - [x] `./gradlew assembleDebug testDebugUnitTest` succeeds cleanly with zero warnings treated as errors.
  - [x] Zero build or source references outside `server/android/` (except optional contract fixture test reads).
- **Verification:** `./gradlew testDebugUnitTest assembleDebug`

#### Task S-02: Implement Android Keystore TLS 1.3 cert manager & SPKI fingerprint generator
- **Owner:** Server · **Scope:** S · **Dependencies:** S-01
- **Description:** Generate persistent ECDSA P-256 server keypair and self-signed X.509 cert in Android Keystore on first run, computing canonical `sha256:<base64url>` SPKI fingerprint.
- **Acceptance Criteria:**
  - [x] TLS server enforces TLS 1.3 only (rejects TLS 1.2 and below). *(Verified in CI and live on Android 16 / Conscrypt)*
  - [x] SPKI fingerprint remains stable across app restarts and device reboots.
- **Verification:** `./gradlew :core-server:testDebugUnitTest` (includes TLS 1.2 rejection test)

#### Task S-03: Implement embedded Ktor CIO server, error middleware & `/health`
- **Owner:** Server · **Scope:** M · **Dependencies:** S-02
- **Description:** Boot Ktor 3.x CIO TLS server on `:8443` with `X-Request-Id`, `X-Synkro-Contract-Version`, canonical `ErrorEnvelope` exception mapping, version header enforcement (`426` on major mismatch), and `GET /api/v1/health`.
- **Acceptance Criteria:**
  - [x] `/api/v1/health` validates strictly against `common.schema.json#/$defs/HealthResponse`.
  - [x] Unhandled exceptions return canonical `ErrorEnvelope` without leaking stack traces.
- **Verification:** `./gradlew :core-server:testDebugUnitTest`

#### Task S-04: Implement Pairing, Ed25519 challenge-response, rotating refresh tokens & Room audit store
- **Owner:** Server · **Scope:** M · **Dependencies:** S-03
- **Description:** Implement `/auth/pair` (opt-in 5m window, 5-attempt lockout, on-device approval), `/auth/token` (rotating refresh token with reuse family revocation), `/auth/challenge`, `/auth/verify`, `/auth/revoke`, and Room persistence for paired clients and audit logs.
- **Acceptance Criteria:**
  - [x] Unauthenticated calls to protected routes return `401 AUTH_REQUIRED`.
  - [x] Reusing a rotated refresh token revokes the client's token family immediately.
  - [x] Revoking a client invalidates tokens and closes active connections.
- **Verification:** `./gradlew :core-server:testDebugUnitTest`

#### Task S-05: Implement WebSocket `/ws/v1/events` bus, 500-event ring buffer & `SynkroCoreService` (`specialUse`)
- **Owner:** Server · **Scope:** M · **Dependencies:** S-04
- **Description:** Build full-duplex WSS handler supporting `auth`, `ping`/`pong`, `subscribe`, monotonic `seq` replay from 500-event ring buffer (`sync.required` on gap), and `SynkroCoreService` (`foregroundServiceType="specialUse"`) with persistent notification + one-tap Kill Switch + `BOOT_COMPLETED` receiver + `WorkManager` watchdog.
- **Acceptance Criteria:**
  - [x] Unauthenticated WS sockets close with code `4001` within 5s.
  - [x] Reconnecting with `resume_from_seq` replays missed events in exact order.
  - [x] Tapping Stop on persistent notification closes all sockets and sends `server.shutting_down`.
- **Verification:** `./gradlew :core-events:testDebugUnitTest :app:testDebugUnitTest`

#### Task S-06: Implement `CapabilityRegistry`, Shizuku binder manager & Android companion setup UI
- **Owner:** Server · **Scope:** M · **Dependencies:** S-05
- **Description:** Implement `GET /api/v1/device/status` and `GET /api/v1/capabilities`, live Shizuku permission/binder listener, and Jetpack Compose UI for QR pairing, paired client revocation, kill switch, and Android 13+ Restricted Settings guide.
- **Acceptance Criteria:**
  - [x] `capability.changed` WS event fires whenever Shizuku starts/stops or a permission changes.
  - [x] Companion UI displays QR code, 8-char pairing code, and SPKI fingerprint clearly.
- **Verification:** `./gradlew :core-privileges:testDebugUnitTest :app:testDebugUnitTest` + live Android 16 verification

### Desktop Client Track (`client/desktop/`)

#### Task C-01: Scaffold Tauri v2 (Rust + React/TypeScript/Tailwind) project
- **Owner:** Client · **Scope:** M · **Dependencies:** M0
- **Description:** Initialize standalone Tauri v2 workspace under `client/desktop/` with Rust backend crates (`tokio`, `reqwest`, `rustls`, `tokio-tungstenite`, `ed25519-dalek`, `keyring`) and React 19 + Vite + Tailwind + generated TypeScript types from `shared/contracts/openapi.yaml`.
- **Acceptance Criteria:**
  - [x] `cargo test` and `pnpm build` succeed on both Linux and Windows CI runners.
  - [x] TypeScript contract models compile cleanly against OpenAPI 3.1 schema.
- **Verification:** `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml && pnpm --dir client/desktop build`

#### Task C-02: Implement Rust `rustls` SPKI-pinned HTTP client & OS keychain credential store
- **Owner:** Client · **Scope:** M · **Dependencies:** C-01
- **Description:** Build custom `rustls::client::danger::ServerCertVerifier` verifying TLS 1.3 and exact SHA-256 SPKI pin, paired with Ed25519 key generation and `keyring` secret storage.
- **Acceptance Criteria:**
  - [x] Connection succeeds when server SPKI matches pin; hard-fails on mismatched cert or TLS 1.2 server.
  - [x] Private keys and refresh tokens never touch plaintext disk files.
- **Verification:** `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml net::tls`

#### Task C-03: Implement Rust pairing flow, JWT auto-refresh & Ed25519 challenge fallback
- **Owner:** Client · **Scope:** M · **Dependencies:** C-02
- **Description:** Implement pairing commands, automatic `401 TOKEN_EXPIRED` refresh-and-retry interceptor, and Ed25519 challenge-response recovery when refresh tokens expire.
- **Acceptance Criteria:**
  - [x] Concurrent requests during token expiry coalesce into a single `/auth/token` call.
  - [x] `403 CLIENT_REVOKED` halts retries and surfaces re-pair prompt.
- **Verification:** `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml auth::`

#### Task C-04: Implement Rust WSS client with exponential backoff, heartbeat & `resume_from_seq`
- **Owner:** Client · **Scope:** M · **Dependencies:** C-03
- **Description:** Build persistent WebSocket manager sending `auth`, `ping` every 15s, in-place JWT refresh, exponential backoff (`1s..30s` + jitter), and Tauri event bridge to React frontend.
- **Acceptance Criteria:**
  - [x] Automatically reconnects after simulated server drop and resumes from last seen `seq`.
  - [x] Triggers full REST snapshot reload on `sync.required`.
- **Verification:** `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml net::ws`

#### Task C-05: Build Desktop Pairing Wizard, Device Switcher & Capability Banner UI
- **Owner:** Client · **Scope:** M · **Dependencies:** C-04
- **Description:** Build React UI for adding/pairing devices (Tailscale host/IP + pairing code + SPKI verification), switching devices, viewing live connection/RTT badge, and rendering feature availability from `GET /api/v1/capabilities`.
- **Acceptance Criteria:**
  - [x] Disabled or permission-missing features show actionable remediation text from server capabilities.
- **Verification:** `pnpm --dir client/desktop test`

#### Task C-06: Spike — Rust `ffmpeg-next` (VA-API / D3D11VA / SW) + `wgpu` NV12 window prototype
- **Owner:** Client · **Scope:** M · **Dependencies:** C-01
- **Description:** Build standalone Rust viewport module decoding a golden Annex-B H.264 test stream via hardware decoder (with automatic CPU fallback) and rendering NV12 planes through a WGSL BT.709 shader in a `winit` window on Linux (X11/Wayland) and Windows.
- **Acceptance Criteria:**
  - [x] Headless decoder/shader/Annex-B pipeline verified in CI on Linux & Windows; native FFmpeg + `wgpu` window prototype (`--features native-video`) ready for Milestone 2 live `SBSP/1` stream wiring (`C-07`/`C-08`).
  - [x] Gracefully falls back to software decode when hardware device init fails.
- **Verification:** `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml decoder::`

### Checkpoint IG-1: Milestone 1 Integration Gate
- [x] **Task I-01:** End-to-end pairing, SPKI pinning, WSS reconnect/replay, Tailscale recovery, Kill Switch (`4005`), and Revocation (`4003`) verified in automated CI (`integration-m1.yml`) and live between `INFINIX Infinix X6853` (Android 16 / API 36) and Linux Desktop standalone binary. See `management/IG1_VERIFICATION_RUNBOOK.md`.

---

## Milestone 2: Remote Screen Streaming & Control (Primary MVP)

**Owner approved proceeding to Milestone 3** after confirming primary Shizuku streaming at `bc4ab29` and MediaProjection consent + live video at `6edc360` on Infinix X6853 (Android 16) with Linux. S-07–S-11 and C-07–C-10 are implemented; remaining full-matrix `IG-2` hardware checks (multi-OEM Pixel/Samsung/Xiaomi matrix, 60-minute soak, and 240 FPS glass-to-glass camera timing) remain tracked in [IG2_VERIFICATION_RUNBOOK.md](IG2_VERIFICATION_RUNBOOK.md) for M6 (`I-07`/`I-08`). See [Android](../server/android/IMPLEMENTATION.md) and [desktop](../client/desktop/IMPLEMENTATION.md) for details.

### Android Server Track
- **Task S-07 (M):** Implement `SBSP/1` TLS `:8444` framed server, single-use `stream_token` handshake, congestion frame-dropper, and `/api/v1/stream/sessions` REST lifecycle. *(Deps: S-05, S-06)*
- **Task S-08 (M):** Implement `ShizukuScrcpyAdapter` — extract SHA-256-verified pinned `scrcpy-server` 3.x JAR, launch via Shizuku `UserService`, bridge video + control abstract sockets to `SBSP/1`, handle rotation and dynamic `PATCH` reconfiguration. *(Deps: S-07)*
- **Task S-09 (S):** Implement physical screen-off mirroring (`setDisplayPowerMode`) and clipboard sync in `ShizukuScrcpyAdapter`, guaranteeing display power restoration on crash/disconnect. *(Deps: S-08)*
- **Task S-10 (M):** Implement `MediaProjectionAdapter` fallback — `ConsentActivity` (`202 awaiting_device_consent`), `ScreenCaptureForegroundService` (`mediaProjection`), hardware `MediaCodec` H.264/H.265 zero-B-frame encoder, and `stream.state_changed` WS events. *(Deps: S-07)*
- **Task S-11 (M):** Implement `SynkroAccessibilityService` fallback input (`dispatchGesture`, `performGlobalAction`, best-effort `ACTION_SET_TEXT`) with minimal event mask and clean capability flags (`can_inject_keycodes: false`). *(Deps: S-10)*

### Desktop Client Track
- **Task C-07 (M):** Implement Rust `SBSP/1` TLS `:8444` client framer, handshake, `KEEPALIVE_PING`/`PONG`, and `VIDEO_CONFIG` / `VIDEO_FRAME` demuxing with bounded drop-stale channel (8-frame burst buffer after latency tuning). *(Deps: C-04, C-06)*
- **Task C-08 (M):** Wire `SBSP/1` frames into `ffmpeg-next` + `wgpu` mirror window with live rotation/aspect-ratio resize, `FLAG_DISCONTINUITY` → `REQUEST_KEYFRAME` recovery, and HUD overlay (FPS, RTT, decoder HW/SW badge, backend mode). *(Deps: C-07)*
- **Task C-09 (M):** Implement HiDPI pointer-to-device coordinate transform, mouse/touch drag, wheel `INPUT_SCROLL`, keyboard mapping (`INPUT_KEY` + UTF-8 `INPUT_TEXT`), clipboard sync, and navigation toolbar (`INPUT_GLOBAL_ACTION`). *(Deps: C-08)*
- **Task C-10 (S):** Implement Desktop stream quality settings drawer (resolution/FPS/bitrate `PATCH`, codec via new session, screen-off toggle, automatic stall recovery & Fallback consent waiting UI). *(Deps: C-08, C-05)*

### Checkpoint IG-2: Milestone 2 Integration Gate (pending hardware evidence)
- [x] Add synthetic Kotlin ↔ Rust stream protocol coverage and [physical verification runbook](IG2_VERIFICATION_RUNBOOK.md).
- [ ] **Task I-02:** End-to-end screen streaming & control test suite covering Shizuku mode, Fallback mode, rotation, dynamic quality change, `FLAG_SECURE` app test, Xiaomi/Pixel/Samsung input verification, and 60-minute continuous stream soak test (glass-to-glass ≤ 80 ms on P2P).

---

## Milestone 3: Notifications, Battery Protection & Connectivity Resilience *(Implementation & Automated E2E Complete; physical IG-3 deferred to final pass)*

### Android Server Track
- [x] **Task S-12 (M):** Implement `SynkroNotificationListenerService`, `GET/DELETE /notifications`, icon cache (`/notifications/icons/{pkg}`), `RemoteInput` reply execution, Android 15 sensitive-notification detection, and WS `notification.*` events. *(Deps: S-05, S-06)*
- [x] **Task S-13 (S):** Implement `BatteryReceiver`, `GET /battery`, `GET/PUT /battery/config`, dismissible low-battery/thermal alerts, and Synkro internal power-saver hooks (cap FPS/dimension, pause location). *(Deps: S-05, S-07)*
- [x] **Task S-14 (M):** Implement `ConnectivityMonitor` (`NetworkCallback`, Tailscale TUN/IP detection), `GET /connectivity`, WS `connectivity.changed`, and optional Shizuku-gated `POST /connectivity/radio` with sole-radio safety guard. *(Deps: S-05, S-06)*

### Desktop Client Track
- [x] **Task C-11 (M):** Build Notification Center panel (live feed, cached app icons, dismiss single/all, inline `RemoteInput` reply box, optional native OS toast forwarding). *(Deps: C-05)*
- [x] **Task C-12 (S):** Build Battery & Connectivity telemetry panel (live gauge, temperature, alert threshold config, Synkro power-saver settings, Tailscale/Wi-Fi/Cellular indicator, guarded radio toggle). *(Deps: C-05)*

### Checkpoint IG-3: Milestone 3 Integration Gate
- [ ] **Task I-03 (Physical Hardware):** Verify notification sync/dismiss/reply latency <1s, battery threshold alerts + power-save throttling, and 12-hour Android Doze/idle battery drain test (≤ 1.5%/hr). *(Automated live Kotlin ↔ Rust E2E verified; physical steps in [FINAL_PHYSICAL_TEST_RUNBOOK.md](FINAL_PHYSICAL_TEST_RUNBOOK.md)).*

---

## Milestone 4: SMS Management & Transparent Location Monitoring *(Implementation & Automated E2E Complete; physical IG-4 deferred to final pass)*

### Android Server Track
- [x] **Task S-15 (M):** Implement SMS `ContentResolver` repository (paginated conversations & messages, optional `READ_CONTACTS` lookup) and `GET /sms/*` endpoints. *(Deps: S-05, S-06)*
- [x] **Task S-16 (M):** Implement `SmsManager` sender (`POST /sms/send`) with 24h `client_message_id` idempotency cache, multipart support, dual-SIM subscriptions, `SENT`/`DELIVERED` receivers, and `SMS_RECEIVED` WS events. *(Deps: S-15)*
- [x] **Task S-17 (M):** Implement `LocationEngine` interface (`FrameworkLocationEngine` via `LocationManager` + optional `GmsFusedLocationEngine` build flavor), `SynkroLocationService` (`foregroundServiceType="location"`) with one-tap "Pause Location" notification action, `/location/*` endpoints, and Room v2 location history. *(Deps: S-05, S-06)*

### Desktop Client Track
- [x] **Task C-13 (M):** Build SMS inbox & conversation view with dual-SIM selector, delivery status checkmarks (`queued`/`sending`/`sent`/`delivered`/`failed`), search, and clear read-only indicator for unsupported delete/mark-read actions. *(Deps: C-05)*
- [x] **Task C-14 (M):** Build Location Monitoring view using MapLibre GL JS + OpenStreetMap tiles, geodesic accuracy radius circle, historical breadcrumb trail, on-demand refresh, and periodic interval controls. *(Deps: C-05)*

### Checkpoint IG-4: Milestone 4 Integration Gate
- [ ] **Task I-04 (Physical Hardware):** Verify physical SIM SMS send/receive/delivery-report/idempotency + Android 13–15 Restricted Settings setup flow; verify periodic location tracking, visible Android indicator, and immediate pause from notification shade. *(Automated live Kotlin ↔ Rust E2E verified; physical steps in [FINAL_PHYSICAL_TEST_RUNBOOK.md](FINAL_PHYSICAL_TEST_RUNBOOK.md)).*

---

## Milestone 5: Resumable File Management & Remote Debugging Console *(Implementation & Automated E2E Complete; physical IG-5 deferred to final pass)*

### Android Server Track
- [x] **Task S-18 (M):** Implement `StorageRootManager` (`MANAGE_EXTERNAL_STORAGE` + SAF `DocumentFile` fallback + Android 10 legacy), canonical path traversal & symlink escape guard, `Android/data` restriction flagging, and `/files/roots`, `/files`, `/files/stat`, `/mkdir`, `/move`, `DELETE /files`. *(Deps: S-05, S-06)*
- [x] **Task S-19 (M):** Implement streaming `GET /files/download` (RFC 9110 `Range` / `206 Partial Content` / `ETag`) and chunked resumable upload store (`POST/GET/PATCH/DELETE /files/uploads/*` + atomic commit + SHA-256 verification + MediaStore scan). *(Deps: S-18)*
- [x] **Task S-20 (M):** Implement `CommandPolicyEngine` (readonly / mutating / opt-in arbitrary shell), structured template catalog (`logcat`, `dumpsys`, `pm`, `am`, `settings`, `wm`, `getprop`), Shizuku process runner with timeout & output cap, WS `command.output`/`command.completed` streaming, and audit log integration. *(Deps: S-04, S-06)*

### Desktop Client Track
- [x] **Task C-15 (M):** Implement Rust resumable Transfer Queue manager (chunked uploads with per-chunk SHA-256, `Range` downloads, pause/resume across reconnects, atomic `.part` rename). *(Deps: C-03)*
- [x] **Task C-16 (M):** Build File Explorer UI (storage root switcher, sortable directory table, local upload/download controls, transfer progress drawer, clear badge on OS-restricted `Android/data` folders). *(Deps: C-15, C-05)*
- [x] **Task C-17 (M):** Build Remote Debugging Console (`xterm.js` streaming viewer, structured preset command launcher, cancel button, clear privilege/policy status banners). *(Deps: C-04, C-05)*

### Checkpoint IG-5: Milestone 5 Integration Gate
- [ ] **Task I-05 (Physical Hardware):** Verify 1 GB upload & download interrupted mid-transfer and resumed to 100% SHA-256 match; verify path traversal rejection; verify `logcat` streaming + cancellation + arbitrary shell policy enforcement + on-device audit entries. *(Automated multi-chunk SHA-256 upload, pre-seeded `.part` Range download resume, streaming command cancel, and security policy checks verified live in Kotlin ↔ Rust E2E; physical 1 GB/Shizuku steps in [FINAL_PHYSICAL_TEST_RUNBOOK.md](FINAL_PHYSICAL_TEST_RUNBOOK.md)).*

---

## Milestone 6: Hardening, Compatibility Matrix & v1.0 Release

- [x] **Task I-06 (M):** Automated security verification sweep (TLS 1.2 rejection, wrong SPKI pin rejection, pairing brute-force lockout `429 PAIRING_LOCKED`, token reuse family revocation `401 REFRESH_TOKEN_REVOKED`, path traversal `403 PATH_OUTSIDE_ROOT`, OS-restricted `Android/data` `403 PATH_RESTRICTED_BY_OS`, disabled arbitrary shell/mutating `403 COMMAND_POLICY_DISABLED`, shell metacharacter injection `400 VALIDATION_ERROR`, and `AuditLogRedactor` checks). *(Deps: IG-5)*
- [ ] **Task I-07 (M — Physical Hardware):** Cross-version Android compatibility matrix test (API 29, 31, 33, 34, 35+ across stock/Pixel, Samsung One UI, Xiaomi HyperOS) and Desktop OS test (Ubuntu/Fedora/Arch X11 & Wayland + Windows 10/11). *(Tracked in [FINAL_PHYSICAL_TEST_RUNBOOK.md](FINAL_PHYSICAL_TEST_RUNBOOK.md)).*
- [ ] **Task I-08 (M — Partial):** Release packaging automation complete (Android env-var release signing + ProGuard rules + `.github/workflows/release.yml` with automated LGPL-2.1 FFmpeg compliance audit). Physical 24-hour stability soak test pending owner final pass in [FINAL_PHYSICAL_TEST_RUNBOOK.md](FINAL_PHYSICAL_TEST_RUNBOOK.md).

### Checkpoint M6: Release 1.0 Gate
- [ ] All P0 & P1 physical hardware checks in [FINAL_PHYSICAL_TEST_RUNBOOK.md](FINAL_PHYSICAL_TEST_RUNBOOK.md) verified by owner.
- [x] Zero unresolved automated build, test, or security defects across Android Server, Desktop Client, and live Kotlin ↔ Rust E2E suite.
- [x] User onboarding documentation complete (Tailscale, Shizuku, Android 13–16 Restricted Settings in [FINAL_PHYSICAL_TEST_RUNBOOK.md](FINAL_PHYSICAL_TEST_RUNBOOK.md)).
