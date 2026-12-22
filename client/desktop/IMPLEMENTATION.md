# Synkro Desktop Client — Implementation Log (`client/desktop/`)

> **Contract Baseline:** `contracts-v1.0.0` (`shared/` — strictly read-only)  
> **Owner Track:** Desktop Client Engineer (`C-*` tasks in `management/TASKS.md`)

---

## 1. Milestones 1 and 2 Task Status

| Task | Description | Status | Verification State |
| :--- | :--- | :--- | :--- |
| **C-01** | Scaffold Tauri v2 (Rust + React 19 / TypeScript 5 / Vite 6 / Tailwind CSS) workspace & `contracts-v1.0.0` models | **CI Verified (Green)** | Passed `frontend-check`, `rust-headless-tests`, and `tauri-desktop-check` on both `ubuntu-latest` and `windows-latest`. |
| **C-02** | Rust `rustls` SPKI-pinned HTTP client & OS keychain credential store | **CI Verified (Green)** | Passed `rust-headless-tests` & `tauri-desktop-check` on Linux + Windows. |
| **C-03** | Rust pairing flow, JWT auto-refresh coalescing & Ed25519 challenge fallback | **CI Verified (Green)** | Passed `rust-headless-tests` & `tauri-desktop-check` on Linux + Windows. |
| **C-04** | Rust WSS client with exponential backoff, heartbeat & `resume_from_seq` | **CI Verified (Green)** | Passed `rust-headless-tests` & `tauri-desktop-check` on Linux + Windows. |
| **C-05** | Desktop Pairing Wizard, Device Switcher & Capability Banner UI | **CI Verified (Green)** | Passed `frontend-check`, `rust-headless-tests`, and `tauri-desktop-check` (`1817a08`) on `ubuntu-latest` & `windows-latest`. |
| **C-06** | Spike — Rust `ffmpeg-next` (VA-API / D3D11VA / SW) + `wgpu` NV12 window prototype | **CI Verified (Headless Green; GPU Smoke Harness Ready)** | Passed `rust-headless-tests` (`decoder::` & `viewport::`) and `tauri-desktop-check` (`1817a08`) on Linux & Windows; `native-video` `mirror_spike` ready for manual GPU run. |
| **IG-1 / I-01** | Live Kotlin `:core-server` ↔ Rust Desktop E2E Integration Test Suite | **CI Verified & Real-Device Signed Off (`1b8cd87`)** | Passed automated live Kotlin↔Rust E2E gate (`integration-m1.yml`) and real-device pairing/status/WS verification. |
| **C-07** | Rust `SBSP/1` TLS `:8444` client framer, handshake, `KEEPALIVE_PING`/`PONG` & bounded(2) drop-stale video channel | **CI Verified (Green)** | Passed `rust-headless-tests` & live Android 16 Shizuku hardware checkpoint verification. |
| **C-08** | Wire `SBSP/1` frames into `ffmpeg-next` + `wgpu` isolated `--mirror-session` window with rotation resize, `FLAG_DISCONTINUITY`→`REQUEST_KEYFRAME`, and HUD overlay | **Implemented** | Owner validated primary streaming on Infinix X6853 (Android 16) and Linux at baseline `bc4ab29`. Formal latency and IG-2 remain open. |
| **C-09** | HiDPI pointer/drag/scroll, keyboard (`INPUT_KEY` + UTF-8 `INPUT_TEXT` + `Alt+*` shortcuts), clipboard sync, navigation toolbar, screen-off toggle & `"Remove Local Profile"` | **Implemented** | Automated coverage for keyboard, geometry, clipboard controls and screen power. Physical accuracy and restoration still need IG-2 evidence. |
| **C-10** | Quality drawer, consent, capability-aware controls and stream recovery | **Implemented, IG-2 pending** | Local Linux checks below. Physical-device acceptance remains open. |
| **C-11** | Notification Center UI, cached app icons, inline `RemoteInput` reply, single/all dismiss & live WSS sync | **Implemented** | Passed 59 Rust headless tests (including pinned TLS 1.3 M3 loopback), 29 Vitest tests, strict `tsc --noEmit`, and `vite build`. |
| **C-12** | Battery & Connectivity telemetry panel, dismissible alerts, protection config form & guarded radio toggle | **Implemented** | Passed 59 Rust headless tests, 29 Vitest tests, strict `tsc --noEmit`, and `vite build`. |

---

## Milestone 3 — Notifications, Battery & Connectivity (`C-11`, `C-12`)

- **Rust Backend (`src-tauri/src/net/http.rs`, `src-tauri/src/lib.rs`):**
  - Added RFC 3986 path-segment percent-encoding (`percent_encode_path_segment`) so Android notification keys containing `|` or punctuation are safely encoded on `DELETE /api/v1/notifications/{notificationKey}` and `POST /api/v1/notifications/{notificationKey}/actions/{actionId}`.
  - Added SPKI-pinned HTTP methods: `list_notifications`, `dismiss_notification`, `dismiss_all_notifications` (`?confirm=true`), `invoke_notification_action`, `reply_notification`, `fetch_notification_icon` (raw PNG bytes), `get_battery`, `get_battery_config`, `update_battery_config`, `get_connectivity`, and `toggle_radio`.
  - Added authenticated `DesktopAppState` wrappers (`execute_with_auth`), an in-memory per-device package icon cache (`data:image/png;base64,...`, bounded to 256 entries and cleared on revoke/local profile removal), and 10 Tauri v2 commands registered in `tauri::generate_handler!`.
  - Verified `SyncManager` and `WsClient` subscribe to `notifications`, `battery`, and `connectivity` by default and forward `notification.*`, `battery.*`, `connectivity.changed`, and `sync.required` events over `synkro://device-event`.
- **Task C-11 — Notification Center (`src/features/notifications/`):**
  - `store.ts`: Zustand store (`createNotificationsStore`, `useNotificationsStore`) syncing initial `GET /api/v1/notifications`, caching `/api/v1/notifications/icons/{pkg}` data URLs (with `null` negative caching for monogram fallback), handling live `notification.posted` / `notification.updated` / `notification.removed` / `sync.required` / reconnect events, single & clearable-only Dismiss All, inline `RemoteInput` reply & action buttons, search/app/ongoing filters, and opt-in Web Notification toast forwarding (degrading gracefully when unavailable).
  - `NotificationCenterPanel.tsx`: Dark-themed Notification Center wired into `App.tsx` with capability/remediation banners (`permission_required`, `disabled_by_owner`), Android 15+ sensitive/redacted & ongoing/pinned badges, cached icons + monogram fallback, inline reply forms, and action feedback.
  - `notifications.test.ts`: Vitest suite covering golden fixture loading, icon cache + 404 fallback, live WSS mutations & `sync.required` resync, inline reply/dismiss flows, filtering, and SSR panel rendering.
- **Task C-12 — Battery & Connectivity Telemetry (`src/features/telemetry/`):**
  - `store.ts`: Zustand store (`createTelemetryStore`, `useTelemetryStore`) loading `GET /api/v1/battery`, `GET /api/v1/battery/config`, and `GET /api/v1/connectivity`, handling live `battery.changed`, `battery.alert` (dismissible list), `connectivity.changed`, and `sync.required` events, validating `BatteryConfig` invariants (`critical_threshold_percent < low_threshold_percent` + schema bounds), and classifying `RADIO_SAFETY_BLOCKED` / `FEATURE_DISABLED_BY_OWNER` / `PRIVILEGE_REQUIRED` errors.
  - `TelemetryPanel.tsx`: Dark-themed Battery & Connectivity panel wired into `App.tsx` with live battery percentage gauge, charging/plug/temperature/voltage/thermal/power-save indicators, dismissible alerts, editable Protection & Power-Saver Config form (`PUT /api/v1/battery/config`), Tailscale/Wi-Fi/Cellular cards, and two-step guarded Wi-Fi / Mobile Data toggles with explicit sole-radio safety error handling.
  - `telemetry.test.ts`: Vitest suite covering golden fixtures, live WSS events, alert dismissal, config invariant validation & save, radio error classification, and SSR panel rendering.
- **Local Verification:**
  - `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features`: **59 passed, 0 failed** (including `percent_encodes_notification_keys_and_rejects_empty_segments` and `m3_endpoints_roundtrip_over_pinned_tls13_loopback`).
  - `npm --prefix client/desktop test`: **5 test files, 29 tests passed**.
  - `npm --prefix client/desktop run build` (`tsc --noEmit && tsc -p tsconfig.node.json --noEmit && vite build`): **PASS** (0 errors).

---

## Milestone 2, Checkpoint 3 (C-10)

- **Quality and power.** The Screen Mirror panel exposes Auto, Shizuku and MediaProjection capture modes. Long-edge limits are 854, 1280, 1920 and 4096 px (native within the v1 ceiling). Select 15, 30 or 60 FPS and 0.5–16 Mbps. Live quality changes and Shizuku display power use authenticated PATCH. The frozen v1 schema permits codec selection only at creation, so H.264 ↔ H.265 explicitly restarts the session and requires fresh consent on MediaProjection.
- **Consent.** Rust subscribes before POST. For HTTP 202 the UI displays instructions and a cancel button. Rust waits up to 60 seconds for matching `stream.state_changed`, using GET to retrieve the single-use token and reconcile missed events every three seconds. The child receives the token over stdin. Stop, timeout and launch failure trigger best-effort DELETE.
- **Recovery.** The existing SBSP watchdog requires five seconds without video or pong. A stalled or disconnected Shizuku stream gets at most four automatic reconnect attempts with exponential delays, retaining quality and power settings and declining to replace a different active session. A fallback disconnect prompts a manual restart. Neither a static picture with live pongs nor explicit user stop triggers automatic resets.
- **Input.** Session state and SBSP capability bits gate controls. Fallback sends printable native keystrokes as UTF-8 and provides a Send text field. Negative input acknowledgements surface in the panel. Secure or custom fields may reject input. Screen-off, clipboard sync, raw keys, power and rotation actions require Shizuku.
- **Local automated checks.** Linux passed 57 Rust headless tests including loopback TLS, consent filtering, cancellation and fallback key mapping. The separate live Kotlin ↔ Rust integration suite passed both synthetic backend paths, token retrieval, input acknowledgement, PATCH with rotated video configuration and keyframe delivery. TypeScript, 21 Vitest tests and Vite production build passed with pnpm and the existing dependencies. `cargo check --features native-video` and `cargo check --features custom-protocol,native-video` passed using temporary Ubuntu FFmpeg 6.1 development headers and Clang 19 libraries. This checks compilation only. Physical capture, GPU display, timings and stability await IG-2.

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
- **Screen Mirror Controls Feature (`src/features/screen-controls/`, Tasks C-08 & C-09):**
  - `store.ts`: Zustand store (`createScreenMirrorStore` + `useScreenMirrorStore`) managing mirror launch/stop, live `MirrorTelemetry` HUD state, screen-off toggle (`PATCH /stream/sessions/{sessionId}`), SBSP/1 `INPUT_GLOBAL_ACTION` constants (`0x01`–`0x09`), desktop-to-Android clipboard push/paste, and received Android clipboard previews.
  - `ScreenMirrorPanel.tsx`: Responsive dark control deck with Launch/Stop Native Mirror button (disabled when disconnected), Live HUD Telemetry Strip (FPS, RTT, HW/SW Decoder badge, Resolution & Rotation, Bitrate, Dropped frames, `FLAG_SECURE`, Screen-Off), 9-button Android Navigation Toolbar + Force Keyframe + live Screen Off toggle, and Bi-Directional Clipboard Sync bar.
  - `screen-controls.test.ts`: Node-environment Vitest tests verifying store lifecycle, telemetry/clipboard/close event handling, and `ScreenMirrorPanel` SSR output (`renderToStaticMarkup`).
- **Stale Local Profile Cleanup (`DeviceSwitcher.tsx`, `devices/store.ts`, `devices.test.ts`):**
  - Added `"Remove Local Profile"` button + `removeLocalProfile` store action backed by `remove_local_device_profile` Tauri command so stale pre-reinstall duplicate profiles can be deleted locally without contacting an unreachable server.
- **Dashboard Shell (`src/App.tsx`):**
  - Subscribes to `listenMirrorEvents`, routes `Native Screen Mirror` sidebar item to `<ScreenMirrorPanel />`, and passes `onRemoveLocalProfile` to `<DeviceSwitcher />`.
- **Future Milestone Stubs (`src/features/{sms,files,location,console}/index.ts`).**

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
  - `src/net/http.rs`: Added typed SPKI-pinned REST stream session methods: `create_stream_session` (`201`/`202`), `get_stream_session`, `patch_stream_session`, `delete_stream_session` (`204`), and `request_stream_keyframe` (`202`).
  - `src/net/tls.rs`: Added `build_tls13_pinned_stream_config` (TLS 1.3-only SPKI-pinned `ClientConfig` with empty ALPN for `:8444`).
  - `src/stream/{protocol,queue,client}.rs`: Big-endian `SBSP/1` codec with 6 golden fixture parity tests, bounded(2) drop-stale `VideoPacketQueue` (never dropping `VIDEO_CONFIG`), and full-duplex TLS 1.3 `SbspClient` with `TCP_NODELAY`, keepalive RTT/stall detection, and 4 loopback TLS tests.
- **Subprocess Native Mirror Pipeline & Interactive Viewport (`src/mirror/`, `src/viewport/{keymap,renderer,window}.rs`, `src/decoder/ffmpeg_hw.rs`, `src/main.rs`, `src/lib.rs`, Tasks C-08 & C-09):**
  - `Cargo.toml`: Updated `ffmpeg-next = { version = "8.0", optional = true }` (with default features enabled, supporting FFmpeg 6.1 on `ubuntu-24.04` through BtbN LGPL-2.1 FFmpeg 8.0 `win64-lgpl-shared` on `windows-latest`).
  - `src/decoder/ffmpeg_hw.rs`: Updated to `ffmpeg_next::util::format::Pixel`, `ffmpeg::util::error::EAGAIN`, raw `AVPixelFormat` HW surface checks (`AV_PIX_FMT_VAAPI`/`AV_PIX_FMT_D3D11`), borrowed `match &self.config.codec`, and bounds-checked NV12 plane slicing using `DecoderError::DecodeFailed`.
  - `src/viewport/renderer.rs`: Verified `wgpu 24.0.5` `RenderPassColorAttachment` fields (`view`, `resolve_target`, `ops` — no `depth_slice`).
  - `src/viewport/keymap.rs` (always compiled & headless-tested): Translates keys + modifiers into Android `KeyEvent.KEYCODE_*` + `META_*` (`INPUT_KEY`), routes shifted symbols/non-ASCII UTF-8 via `INPUT_TEXT` (<= 4096B), maps `Escape`→`BACK` and `Alt+Left/H/S/N/Q/P/R/Up/Down/O` mirror shortcuts, plus `#[cfg(feature = "native-video")] map_winit_key_event`.
  - `src/viewport/window.rs`: Added `run_interactive_mirror_window` (`InteractiveMirrorApp`) with live rotation/aspect-ratio resize, ~2 Hz HUD title + telemetry emission, HiDPI left-click press/drag/release/focus-cancel `INPUT_TOUCH`, right-click `BACK`, middle-click `HOME`, wheel `INPUT_SCROLL`, and keyboard/shortcut forwarding.
  - `src/mirror/ipc.rs`: Subprocess JSON-lines IPC structs (`MirrorLaunchConfig` with redacted `Debug`, `MirrorTelemetry`, `MirrorChildEvent`, `MirrorParentCommand`) + round-trip unit tests.
  - `src/mirror/pipeline.rs` (always compiled & headless-tested): `StreamDecodeController<D: VideoDecoder>` handling `VIDEO_CONFIG` reconfigure and `VIDEO_FLAG_DISCONTINUITY` → rate-limited (500 ms cooldown) `REQUEST_KEYFRAME` + delta skip until next IDR, plus `compute_target_window_logical_size` and `format_mirror_window_title` + unit tests.
  - `src/mirror/child.rs` (`#[cfg(feature = "native-video")]`): Isolated `--mirror-session` child process (`main.rs` intercepts `--mirror-session` before Tauri/GTK init), routing `tracing` strictly to `stderr`, reading `MirrorLaunchConfig` from `stdin` (zero CLI token leakage), wiring `SbspClient` + `FfmpegVideoDecoder` + `StreamDecodeController` → `LatestFrameSlot`, and running `run_interactive_mirror_window` on the child main thread.
  - `src/mirror/mod.rs` & `src/lib.rs`: Parent `MirrorSessionManager` (`start_mirror_session`, `stop_mirror_session`, `send_global_action`, `send_clipboard`, `send_text`, `request_keyframe`, `set_screen_off`, guaranteed `DELETE /api/v1/stream/sessions/{sessionId}` cleanup on close/exit, Tauri event bridge emitting `synkro://mirror-telemetry`, `synkro://mirror-state`, `synkro://mirror-clipboard`), plus `remove_local_device_profile` Tauri command & unit test.

- **Native Video Quality & Low-Latency Pipeline Fixes (M2 Live-Mirror Tuning):**
  - `src/viewport/renderer.rs`, `src/viewport/shader.wgsl`, `src/viewport/mod.rs`:
    - Fixed washed-out sRGB double-gamma bug by preferring non-sRGB `Unorm` swapchain formats (`find(|f| !f.is_srgb())`, e.g. `Bgra8Unorm`/`Rgba8Unorm`) and adding an IEC 61966-2-1 sRGB→linear EOTF fallback gated by `surface_is_srgb` in the 48-byte `ViewportRenderUniforms` buffer.
    - Added dynamic YCbCr color matrix (`BT.709` / `BT.601`) and quantization range (`Limited` 16–235 / `Full` 0–255) uniforms driven by decoded `AVFrame` metadata.
    - Added a uniform-branch 4-tap supersampled box downscale filter in `shader.wgsl` when scaling below `0.75×` (eliminating `<0.5×` single-tap bilinear text aliasing at `860px` logical height).
    - Added automatic `SurfaceError::Outdated | Lost` surface reconfiguration and `render_last_frame()` so static screens stay rendered immediately on window resize/expose.
  - `src/decoder/mod.rs` & `src/decoder/ffmpeg_hw.rs`:
    - Added `VideoColorSpace` / `VideoColorRange` on `DecodedNv12Frame` (read from `AVFrame` *before* `av_hwframe_transfer_data`).
    - Enforced `thread_count = 1` for HW decoders (`VA-API` / `D3D11VA`) and `thread_type = FF_THREAD_SLICE` for SW CPU fallback (eliminating multi-frame `FF_THREAD_FRAME` decode latency).
    - Drained all queued decoded frames in a `while` loop on `receive_frame()` (transferring only the newest `AVFrame`), handled `send_packet` `EAGAIN` by draining instead of failing into `REQUEST_KEYFRAME`, included transfer time in `decode_time_us`, avoided unnecessary codec context teardown when `VIDEO_CONFIG` dimensions/extradata are unchanged, and prepended cached SPS/PPS atomically onto the first access unit.
  - `src/stream/queue.rs`, `src/stream/client.rs`, `src/stream/protocol.rs`, `src/mirror/pipeline.rs`, `src/mirror/child.rs`, `src/viewport/window.rs`:
    - Moved synchronous FFmpeg decoding off `tokio::spawn` onto a real dedicated OS thread (`synkro-video-decode`) using `VideoPacketReceiver::recv_blocking()` and non-blocking `try_request_keyframe()`.
    - Raised `VIDEO_QUEUE_CAPACITY` from `2` → `8`, fixed eviction to preserve IDR keyframes over delta frames and tag the exact post-gap delta frame with `VIDEO_FLAG_DISCONTINUITY`, and bumped `DEFAULT_KEYFRAME_COOLDOWN` from `500ms` → `3000ms`.
    - Replaced 4ms `winit` polling with cross-thread `EventLoopProxy<MirrorUserEvent>` (`FrameReady`, `StateUpdated`, `Shutdown`) immediate wakeup + `render_last_frame()` on resize/expose.
    - Buffered TLS reads with `BufReader::with_capacity(64 KiB)`, eliminated extra `VideoFrame` payload clone via `drain(..8)`, and preferred non-zero `ServerHello` initial dimensions.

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

### Local Checks (Milestone 2 — Checkpoint 2: C-08 & C-09)
| Check | Command | Exit Code | Outcome |
| :--- | :--- | :---: | :--- |
| **Rust static lexer, delimiter, crate & feature-gate audit** | Python Rust-aware lexer audit across all 29 `.rs` files + `Cargo.toml` (`ffmpeg-next = "6.1"`, `default-features = false`, `["codec", "software-scaling"]`) | `0` | **PASS** — 0 syntax/delimiter/import/Postel issues; `ffmpeg_next`/`wgpu`/`winit` strictly isolated to `native-video`-gated files/functions. |
| **Node v26 native TS & relative import audit** | `node` loading `src/contracts/v1.ts` & `src/features/devices/pairingUri.ts` + Python import/unused-import audit across all 24 `.ts`/`.tsx` files | `0` | **PASS** — All relative imports resolved; 0 unused imports across all edited/new TS/TSX files. |
| **Local `cargo` / `pnpm` / `npm install`** | Host lacks `cargo`/`rustc`/`pnpm` and sandbox is offline (`ENOTFOUND registry.npmjs.org`) | `127`/`1` | **BLOCKED LOCALLY** — Ready for GitHub Actions `Desktop Client CI` (`frontend-check`, `rust-headless-tests`, and `tauri-desktop-check` with `--features custom-protocol,native-video` on `ubuntu-24.04` & `windows-latest`). |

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
- **None.** All Milestones 1–6 tasks (`C-01` through `C-17` and `I-06`/`I-08` automation) conform strictly to immutable `contracts-v1.0.0`.

---

## 6. Milestone 4 — SMS Management & Transparent Location Monitoring (`C-13`, `C-14`)

- **Rust Backend (`src-tauri/src/net/http.rs`, `src-tauri/src/lib.rs`):** Added 8 M4 SPKI-pinned HTTP methods (`list_sms_conversations`, `list_sms_messages`, `send_sms`, `list_sms_subscriptions`, `get_current_location` with dynamic `timeout_ms + 5s` HTTP timeout, `get_location_config`, `update_location_config`, `get_location_history`), query percent-encoding, `DesktopAppState` wrappers, and 8 Tauri commands.
- **Task C-13 — SMS Inbox (`src/features/sms/`):** Zustand store (`store.ts`), `SmsPanel.tsx` (dual-SIM selector, delivery checkmarks `queued`/`sending`/`sent`/`delivered`/`failed`, search, pagination, UUIDv4 idempotent sends, live WSS sync, and explicit non-default-SMS Read-Only OS Boundary notice), and `sms.test.ts`.
- **Task C-14 — Location Map (`src/features/location/`):** Zustand store (`store.ts`), `LocationMapCanvas.tsx` (MapLibre GL JS + OpenStreetMap raster tiles, geodesic accuracy circle GeoJSON polygon, historical breadcrumb polyline), `LocationPanel.tsx` (on-demand refresh, periodic interval/accuracy controls, owner-pause & battery-saver WSS state banners), and `location.test.ts`.

---

## 7. Milestone 5 — Resumable File Management & Remote Debugging Console (`C-15`, `C-16`, `C-17`)

- **Task C-15 — Rust Resumable Transfer Queue (`src-tauri/src/transfer/mod.rs`, `src-tauri/src/net/http.rs`, `src-tauri/src/lib.rs`):**
  - Added 16 M5 HTTP methods & Tauri commands for storage roots, directory CRUD, streaming `Range` downloads (`DownloadedRange`), chunked uploads, transfer queue control, and remote command catalog/execution/cancellation.
  - Implemented `TransferQueueManager` supporting multi-chunk SHA-256 uploads (`PATCH /api/v1/files/uploads/{uploadId}` with automatic `409 UPLOAD_OFFSET_MISMATCH` server offset resync), RFC 9110 `Range` `.part` downloads with atomic rename, Pause / Resume / Cancel controls, and live `synkro://transfer-updated` Tauri events.
  - Fixed Rust `ExecuteCommandRequest` serialization (`skip_serializing_if = "Option::is_none"`) discovered during live Kotlin ↔ Rust E2E testing.
- **Task C-16 — File Explorer UI (`src/features/files/`):** Storage root switcher with access mode (`all_files`/`saf`/`legacy`) and capacity bars, breadcrumb navigation, sorting, create/move/delete/SHA-256 actions, explicit **OS Restricted** badges on `Android/data` & `Android/obb`, upload/download controls, live Transfer Queue Drawer with Pause/Resume/Cancel, and `files.test.ts`.
- **Task C-17 — Remote Debugging Console (`src/features/console/`):** Lazy-loaded `@xterm/xterm` + `@xterm/addon-fit` viewer (`XtermViewer.tsx`), 3-tier policy & Shizuku status badges, structured preset template launcher with typed argument fields, gated opt-in Raw Shell execution, live WSS `command.output`/`command.completed` streaming, active job cancellation, job history, and `console.test.ts`.

---

## 8. Milestone 6 — Live E2E, Security Verification & Release Packaging (`I-06`, `I-08`)

- **Live Kotlin ↔ Rust M1–M6 E2E & `I-06` Security Suite (`src-tauri/tests/m3_m6_e2e.rs`):** Verified end-to-end over live pinned TLS 1.3 across Notifications, Battery, Connectivity, idempotent SMS, Location, 220 KiB multi-chunk SHA-256 upload, pre-seeded `.part` `206 Partial Content` Range download resume, streaming command + cancellation, and all `I-06` negative security assertions (`403 PATH_OUTSIDE_ROOT`, `403 PATH_RESTRICTED_BY_OS`, `403 COMMAND_POLICY_DISABLED`, `400 VALIDATION_ERROR`, `429 PAIRING_LOCKED`, `401 REFRESH_TOKEN_REVOKED`).
- **Release Packaging CI (`.github/workflows/release.yml`):** Automated Android Release APK + Linux/Windows Tauri v2 binaries with automated LGPL-2.1 FFmpeg dynamic linkage & license compliance verification and SHA-256 checksums.
- **Verification Results:**
  - `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features`: **60 passed, 0 failed**.
  - `pnpm run typecheck && pnpm test && pnpm run build`: **9 test files, 39 tests passed**, 0 TypeScript errors, production Vite bundle clean.
  - Live Kotlin ↔ Rust E2E (`m1_e2e_integration` incl. `ig2` + `m3_m6_e2e`): **1 passed, 0 failed (100% green)**.

