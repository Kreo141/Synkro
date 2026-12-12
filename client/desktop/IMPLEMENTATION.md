# Synkro Desktop Client — Implementation Log (`client/desktop/`)

> **Contract Baseline:** `contracts-v1.0.0` (`shared/` — strictly read-only)  
> **Owner Track:** Desktop Client Engineer (`C-*` tasks in `management/TASKS.md`)

---

## 1. Milestone 1 Task Status

| Task | Description | Status | Verification State |
| :--- | :--- | :--- | :--- |
| **C-01** | Scaffold Tauri v2 (Rust + React 19 / TypeScript 5 / Vite 6 / Tailwind CSS) workspace & `contracts-v1.0.0` models | **CI Verified (Green)** | Passed `frontend-check`, `rust-headless-tests`, and `tauri-desktop-check` on both `ubuntu-latest` and `windows-latest`. |
| **C-02** | Rust `rustls` SPKI-pinned HTTP client & OS keychain credential store | **CI Verified (Green)** | Passed `rust-headless-tests` & `tauri-desktop-check` on Linux + Windows. |
| **C-03** | Rust pairing flow, JWT auto-refresh coalescing & Ed25519 challenge fallback | **CI Verified (Green)** | Passed `rust-headless-tests` & `tauri-desktop-check` on Linux + Windows. |
| **C-04** | Rust WSS client with exponential backoff, heartbeat & `resume_from_seq` | **CI Verified (Green)** | Passed `rust-headless-tests` & `tauri-desktop-check` on Linux + Windows. |
| **C-05** | Desktop Pairing Wizard, Device Switcher & Capability Banner UI | **CI Verified (Green)** | Passed `frontend-check`, `rust-headless-tests`, and `tauri-desktop-check` (`1817a08`) on `ubuntu-latest` & `windows-latest`. |
| **C-06** | Spike — Rust `ffmpeg-next` (VA-API / D3D11VA / SW) + `wgpu` NV12 window prototype | **CI Verified (Headless Green; GPU Smoke Harness Ready)** | Passed `rust-headless-tests` (`decoder::` & `viewport::`) and `tauri-desktop-check` (`1817a08`) on Linux & Windows; `native-video` `mirror_spike` ready for manual GPU run. |
| **IG-1 / I-01** | Live Kotlin `:core-server` ↔ Rust Desktop E2E Integration Test Suite | **CI Verified & Real-Device Signed Off (`1b8cd87`)** | Passed automated live Kotlin↔Rust E2E gate (`integration-m1.yml`) and real-device pairing/status/WS verification. |
| **C-07** | Rust `SBSP/1` TLS `:8444` client framer, handshake, `KEEPALIVE_PING`/`PONG` & bounded(2) drop-stale video channel | **Authored (Pending M2 Checkpoint 1 CI Run)** | Static Rust lexer/crate/feature-gate audit + golden binary fixture cross-checks passed locally; full `cargo test --no-default-features` & `cargo check` ready for Linux + Windows CI. |

---

## 2. Implemented Architecture & File Inventory

### 2.1 Frontend Workspace (`client/desktop/`, Tasks C-01 & C-05)
- **Build & Tooling:** `package.json`, `tsconfig.json`, `tsconfig.node.json`, `vite.config.ts`, `vitest.config.ts`, `postcss.config.js`, `tailwind.config.ts`, `index.html`, `src/vite-env.d.ts`, `src/index.css`, `src/main.tsx`.
- **Contract Layer (`src/contracts/`):**
  - `src/contracts/v1.ts`: Strictly typed TypeScript interfaces, `OpenEnum<T>` forward-compatible unions, header/port/WS close-code constants, and zero-dependency runtime guards matching all 11 `shared/schemas/*.schema.json` & `openapi.yaml`.
  - `src/contracts/v1.test.ts`: Vitest unit suite validating all 33 canonical fixtures under `shared/fixtures/json/valid/`, Postel's Law unknown-field tolerance, and negative constraint rejection.
- **Tauri IPC Bridge (`src/lib/tauri.ts`):**
  - Typed wrapper over `@tauri-apps/api/core` (`invoke`) and `@tauri-apps/api/event` (`listen`) behind an injectable `DesktopTransport` interface with safe degradation in plain browser/Node environments.
- **Devices Feature (`src/features/devices/`, Task C-05):**
  - `pairingUri.ts`: Cross-app QR pairing URI parser matching Android Server S-06 exactly:
    `synkro://pair?v=1&host=<tailscale-or-local-host>&port=8443&code=<8-char-code>&spki=<url-encoded-sha256:base64url>&name=<url-encoded-device-name>`
    with strict validation for `spki` (`^sha256:[A-Za-z0-9_-]{43}$`), `port` (`1..65535`), and 8-char `code`.
  - `store.ts`: Zustand store (`createDevicesStore` + `useDevicesStore`) managing paired `DeviceProfile[]`, active selection, live connection state, RTT ms, `DeviceStatus`, `CapabilitiesSnapshot`, pairing workflow states (`idle` / `verifying_health` / `awaiting_approval` / `paired` / `error`), `classifyPairingError` (`PAIRING_REJECTED`, `PAIRING_TIMEOUT`, `PAIRING_LOCKED`, SPKI mismatch), and live `CLIENT_REVOKED` / `SERVER_STOPPED_BY_OWNER` / `SYNC_REQUIRED` alerts.
  - `PairingWizard.tsx`: QR URI paste auto-fill OR manual entry, optional "Verify TLS Pin & Health", explicit 60s waiting-for-approval status, and actionable pairing error banners.
  - `DeviceSwitcher.tsx` & `ConnectionBadge.tsx`: Device selector, Connect/Disconnect WSS, Refresh Snapshot, Self-Revoke, live connection/RTT/Shizuku badges, and Android device hardware/display summary.
  - `CapabilityBanner.tsx`: Renders all 9 features from `CapabilitiesSnapshot` with status pills (`available`, `degraded`, `permission_required`, `privilege_required`, `disabled_by_owner`, `unsupported_on_os`), key `details` (screen backend, SMS read-only caveats, restricted storage paths), and prominent actionable `remediation` text.
  - `devices.test.ts`: Node-environment Vitest suite testing QR URI parsing, Zustand store lifecycle/WS event transitions, and SSR rendering (`react-dom/server`) of `CapabilityBanner` & `PairingWizard` against `shared/fixtures/json/valid/device-capabilities.json` and degraded/permission-missing states.
- **Dashboard Shell (`src/App.tsx`):**
  - Milestone 1 management shell hosting the `DeviceSwitcher`, `ConnectionBadge` header, `PairingWizard`, `CapabilityBanner`, and 8-module navigation rail with live capability status dots.
- **Future Milestone Stubs (`src/features/{screen-controls,notifications,sms,files,location,console,telemetry}/index.ts`).**

### 2.2 Rust Tauri v2 Core (`client/desktop/src-tauri/`, Tasks C-01..C-04 & C-06)
- **Manifest & Tauri v2 Shell:**
  - `Cargo.toml`: Declares all core networking/crypto/Tauri crates; feature-gates `desktop-shell` (`tauri`, enabled by `default`) and `native-video` (`ffmpeg-next`, `wgpu`, `winit`, optional for C-06), plus `[[example]] name = "mirror_spike"` with `required-features = ["native-video"]`.
  - `tauri.conf.json` (with `icons/icon.png` + 4,286-byte Windows `icons/icon.ico`), `capabilities/default.json`, `build.rs`, `src/main.rs`.
  - `src/lib.rs`: `DesktopAppState`, `host_defaults()`, and `#[cfg(feature = "desktop-shell")]` Tauri v2 commands (`get_desktop_runtime_info`, `get_host_defaults`, `list_device_profiles`, `get_device_auth_state`, `fetch_device_health`, `pair_device`, `fetch_device_status`, `fetch_device_capabilities`, `connect_device_events`, `disconnect_device_events`, `revoke_device`) + `setup()` event bridge.
- **Contracts (`src/contracts/mod.rs`):** Canonical `contracts-v1.0.0` `serde` DTOs following Postel's Law + unit tests over all 33 valid JSON fixtures.
- **Networking & Auth (`src/net/{tls,http,ws}.rs`, `src/auth/{keystore,manager}.rs`, `src/sync/mod.rs`):**
  - TLS 1.3-only SPKI pinning (`SpkiPinnedVerifier`), `SynkroHttpClient`, OS Keychain (`keyring` v3) + `Ed25519Identity`, single-flight JWT refresh coalescing, Ed25519 challenge fallback, persistent WSS with heartbeat/RTT/backoff/`resume_from_seq`, and `SyncManager` event caching + Tauri broadcast bridge.
- **Native Video Decode Spike (`src/decoder/`, Task C-06):**
  - `src/decoder/mod.rs` (always compiled & headless CI testable): `DecoderBackend` (`HwVaapi`, `HwD3d11va`, `SwCpu`), `DecoderPreference`, `DecoderConfig`, `DecoderStats`, `DecodedNv12Frame` (+ validation & synthetic BT.709 test pattern), bounded(1) `LatestFrameSlot`, zero-copy `AnnexBNalParser` (3-byte & 4-byte start codes for H.264/H.265), `select_hw_probe_order` + `init_with_fallback`, `VideoDecoder` trait, and `SyntheticNv12Decoder` test double. Unit tests decode golden `shared/fixtures/sbsp/video_config.bin` & `video_frame_idr.bin` payloads and verify HW-to-SW fallback.
  - `src/decoder/ffmpeg_hw.rs` (`#[cfg(feature = "native-video")]`): Production `ffmpeg-next` decoder probing `AV_HWDEVICE_TYPE_VAAPI` (Linux) / `AV_HWDEVICE_TYPE_D3D11VA` (Windows), configuring `AV_CODEC_FLAG_LOW_DELAY`, transferring HW surfaces, and falling back automatically to CPU software decode + `swscale` NV12 conversion.
- **Native GPU Viewport Spike (`src/viewport/` & `examples/mirror_spike.rs`, Task C-06):**
  - `src/viewport/shader.wgsl`: BT.709 limited-range NV12 (`R8Unorm` Y + `Rg8Unorm` UV) → RGB WGSL shader with letterbox scale/offset uniforms.
  - `src/viewport/mod.rs` (always compiled & headless CI testable): `ViewportTransform`, `LetterboxRect` (pure-Rust 16-byte uniform serialization), HiDPI pointer-to-Android coordinate mapping, and embedded `NV12_BT709_WGSL` tests.
  - `src/viewport/renderer.rs` & `src/viewport/window.rs` (`#[cfg(feature = "native-video")]`): `Nv12WgpuRenderer` (`wgpu` 24, `PresentMode::Mailbox` fallback `Fifo`) + `winit 0.30` `ApplicationHandler` mirror window loop.
  - `examples/mirror_spike.rs` (`required-features = ["native-video"]`): Standalone native window smoke harness decoding an Annex-B H.264 file or generating synthetic 1080p60 NV12 frames and logging decode+render latency (<15 ms target) and active `DecoderBackend`.
- **`SBSP/1` Binary Stream Client & REST Stream Session API (`src/stream/` & `src/net/http.rs`, Task C-07 — Milestone 2 Checkpoint 1):**
  - `src/net/http.rs`: Added typed SPKI-pinned REST stream session methods: `create_stream_session` (handling `201 Created` & `202 Accepted`), `get_stream_session`, `patch_stream_session`, `delete_stream_session` (`204`), and `request_stream_keyframe` (`202`), with path-segment validation.
  - `src/net/tls.rs`: Added `build_tls13_pinned_stream_config` (TLS 1.3-only SPKI-pinned `ClientConfig` with empty ALPN for raw `:8444` binary stream).
  - `src/stream/protocol.rs`: Big-endian `SBSP/1` wire codec (48-byte `ClientHello`, 24-byte `ServerHello`, 12-byte `FrameHeader`), pre-allocation payload cap enforcement (`16 MiB` video / `64 KiB` control), strict 43-char unpadded base64url `stream_token` decoder (`[u8; 32]`), all 7 downlink (`0x01`–`0x06`, `0x7F`) + 8 uplink (`0x81`–`0x88`) frame types, and byte-for-byte parity unit tests against all 6 golden fixtures in `shared/fixtures/sbsp/*.bin`.
  - `src/stream/queue.rs`: Bounded(2) drop-stale `VideoPacketQueue` that evicts the oldest stale `VIDEO_FRAME` on backpressure (marking `VIDEO_FLAG_DISCONTINUITY` and counting drops) while **never** dropping `VIDEO_CONFIG`.
  - `src/stream/client.rs`: Full-duplex TLS 1.3 SPKI-pinned `SbspClient` (`tokio-rustls`) enforcing `TCP_NODELAY = true`, `ClientHello`→`ServerHello` status mapping, `KEEPALIVE_PING` (2s default) / `KEEPALIVE_PONG` RTT + bitrate/drop telemetry, 5s stall detector, async `SbspUplinkSender` API ready for C-08/C-09, and 4 live loopback TLS 1.3 mock-server tests (using `rcgen` dev-dependency). 100% headless-CI compatible (zero `native-video`/`tauri` dependencies).

---

## 3. LGPL-2.1 FFmpeg Licensing & Manual C-06 Smoke Check Instructions

- **FFmpeg Licensing Constraint:** Desktop builds linking `native-video` MUST dynamically link **LGPL-2.1 FFmpeg libraries only** (`libavcodec`, `libavutil`, `libswscale` built without `--enable-gpl` / `--enable-nonfree`). Standard H.264/H.265/AV1 decoders in `libavcodec` are LGPL-2.1.
- **Manual Smoke Test on Linux (X11/Wayland) or Windows 10/11 (requires Rust 1.80+ & LGPL FFmpeg dev headers):**
  ```bash
  # 1. Synthetic 1080p60 NV12 GPU shader smoke test (validates wgpu + winit + BT.709 shader):
  cargo run --manifest-path client/desktop/src-tauri/Cargo.toml \
    --no-default-features --features native-video --example mirror_spike

  # 2. Annex-B H.264 hardware/software decode smoke test (logs HW: VA-API / D3D11VA or SW: CPU fallback + ms latency):
  cargo run --manifest-path client/desktop/src-tauri/Cargo.toml \
    --no-default-features --features native-video --example mirror_spike -- path/to/sample_1080p60.h264
  ```

---

## 4. Honest Local Verification & CI History

### Local Checks (Checkpoint 3)
| Check | Command | Exit Code | Outcome |
| :--- | :--- | :---: | :--- |
| **Rust static crate, feature-gate & SBSP fixture audit** | Python Rust-aware lexer audit across all 19 `.rs` files + `Cargo.toml` + `shared/fixtures/sbsp/{video_config,video_frame_idr}.bin` | `0` | **PASS** — 0 issues; `ffmpeg-next`/`wgpu`/`winit` strictly isolated to `native-video` files; golden SBSP Annex-B offsets verified. |
| **Node v26 native TS QR URI tests** | `node --input-type=module` executing `src/features/devices/pairingUri.ts` assertions | `0` | **PASS** — Valid/encoded URIs accepted; invalid scheme/SPKI/code/port rejected. |
| **Local `cargo` / `pnpm` / `npm install`** | Host lacks `cargo`/`rustc`/`pnpm` and sandbox is offline (`ENOTFOUND registry.npmjs.org`) | `127`/`1` | **BLOCKED LOCALLY** — Verified via GitHub Actions `Desktop Client CI` (Linux + Windows). |

### GitHub Actions CI Log
- **Checkpoint 2 Run 1:** Rust core library compiled cleanly on Linux + Windows; fixed `tsconfig.json` `TS6306`/`TS6310`, `net/tls.rs` private `DigitallySignedStruct::new`, and 3 compiler warnings (`ring` deprecation wrapper, unused `heartbeat_ms` initial assignment, top-level Tauri commands).
- **Checkpoint 2 Run 2:** `frontend-check` (Linux + Windows), `rust-headless-tests` (Linux + Windows), and `tauri-desktop-check` (Linux) passed; added 4,286-byte Windows `src-tauri/icons/icon.ico` + `tauri.conf.json` entry.
- **Checkpoint 2 Run 3:** 100% **GREEN** across `ubuntu-latest` and `windows-latest`.
- **Checkpoint 3 (`1817a08`):** 100% **GREEN** across `frontend-check`, `rust-headless-tests`, and `tauri-desktop-check` on `ubuntu-latest` and `windows-latest`.
- **Milestone 1 Integration Gate (`IG-1` / `I-01`):**
  - Added `src-tauri/tests/m1_e2e_integration.rs` (`#[ignore = "Requires live Kotlin Synkro E2E server (SYNKRO_E2E_READY_FILE)"]`) exercising the real production Desktop Rust client (`SynkroHttpClient`, `SpkiPinnedVerifier`, `InMemoryCredentialStore`, `AuthManager`, `WsClient`, `SyncManager`) against the live Kotlin `:core-server` harness across all 6 phases:
    1. Wrong SPKI rejection, pinned TLS 1.3 `/health`, `401 AUTH_REQUIRED`, `426 INVALID_PROTOCOL_VERSION`.
    2. Cross-app `synkro://pair?...` QR URI validation, denied pairing (`403 PAIRING_REJECTED`), approved pairing (`201 Created`) + authenticated `/device/status` & `/capabilities`.
    3. Refresh token rotation, Ed25519 challenge-response (`/auth/challenge` → sign decoded 32-byte nonce → `/auth/verify`), and stale refresh-token reuse detection (`401 REFRESH_TOKEN_REVOKED`) + family revocation.
    4. Full-duplex WSS `/ws/v1/events`: `auth.ok`, live `ping`/`pong` RTT, live `capability.changed` caching, sudden `/control/drop-ws` + 3-event `resume_from_seq` replay in exact monotonic order, and 510-event offline overflow triggering `GapDetected` + `sync.required` (`buffer_overflow`).
    5. Self-revocation (`POST /auth/revoke` → `4003 CLIENT_REVOKED` → `DeviceConnectionState::Revoked`) and Owner Kill Switch (`server.shutting_down` + `4005 SERVER_STOPPED_BY_OWNER` → `DeviceConnectionState::OwnerStopped`).
    6. Pairing brute-force lockout (`429 PAIRING_LOCKED`) run last.
  - Fixed two subtle `WsClient` issues in `src-tauri/src/net/ws.rs` uncovered while wiring live E2E: lowered `MIN_HEARTBEAT_INTERVAL_MS` from `5000` to `250` ms (so server-negotiated `1000ms` heartbeat intervals work without triggering server `4002 HEARTBEAT_TIMEOUT`), and guarded `cmd_rx.recv()` / `shutdown_rx.changed()` in `tokio::select!` so dropped control/shutdown senders never busy-spin.
- **Real-Device `IG-1` Fixes (Standalone Binary & Transport Diagnostics):**
  - `src-tauri/Cargo.toml`: Added `custom-protocol = ["desktop-shell", "tauri?/custom-protocol"]` so `cargo build --release --features custom-protocol` and `pnpm tauri build --no-bundle` embed `../dist` into the standalone executable instead of loading `devUrl` (`http://localhost:1420`), without altering `--no-default-features` or default `desktop-shell` builds.
  - `src-tauri/src/net/http.rs`: Added `pub fn format_error_chain(err: &dyn std::error::Error) -> String` (walking `.source()` with consecutive-duplicate deduplication) and replaced all 13 `SynkroClientError::Transport(e.to_string())` call sites so nested TLS alerts, SPKI mismatch details, and TCP errors surface clearly to the Desktop UI (`PairingWizard` / logs), plus unit test coverage for multi-level error chains.
  - `src/index.css` & `src/features/devices/PairingWizard.tsx`: Added `color-scheme: dark` on `html` in `@layer base` and explicit dark styling (`[color-scheme:dark] bg-slate-900 text-slate-100`, `style={{ colorScheme: "dark" }}`, and `bg-slate-900 text-slate-100` on `<option>` elements) for the **Desktop OS** `<select>` so native dropdown popups render with readable dark contrast on Linux WebKitGTK and Windows WebView2.

---

## 5. Deviations & Contract Change Requests (CCRs)

### Deviations
1. **Pure-Rust Minimal RFC 5280 DER SPKI Extractor (`net/tls.rs`):** Lean ~80-line ASN.1 DER parser avoids heavy X.509 crates.
2. **Feature Gating (`desktop-shell` & `native-video`):** Keeps headless CI (`cargo test --no-default-features`) independent of WebKitGTK and FFmpeg while keeping default builds full Tauri v2 and `mirror_spike` gated on `required-features = ["native-video"]`.
3. **Node-Environment SSR UI Tests (`devices.test.ts`):** Uses `react-dom/server` (`renderToStaticMarkup`) + injectable `DesktopTransport` so all C-05 UI & store tests run cleanly in Vitest's `environment: "node"` without adding `jsdom`.
4. **Zero-Dependency Uniform Serialization (`viewport/mod.rs`):** `LetterboxRect::to_uniform_bytes()` uses pure-Rust `f32::to_ne_bytes()` instead of adding `bytemuck`, and `window.rs` uses `tokio`'s runtime instead of adding `pollster`.

### Contract Change Requests (CCRs)
- **None.** All Milestone 1 tasks (`C-01` through `C-06`) conform strictly to immutable `contracts-v1.0.0`.
