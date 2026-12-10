# Synkro Desktop Client — Implementation Log (`client/desktop/`)

> **Contract Baseline:** `contracts-v1.0.0` (`shared/` — strictly read-only)  
> **Owner Track:** Desktop Client Engineer (`C-*` tasks in `management/TASKS.md`)

---

## 1. Milestone & Task Status

| Task | Description | Status | Verification State |
| :--- | :--- | :--- | :--- |
| **C-01** | Scaffold Tauri v2 (Rust + React 19 / TypeScript 5 / Vite 6 / Tailwind CSS) workspace & `contracts-v1.0.0` models | **Authored Offline (Pending Toolchain/CI Verification)** | JSON/TOML validation & Node v26 native TS contract assertions passed; `cargo test` & `pnpm`/`npm` build blocked locally (see Section 4). |
| **C-02** | Rust `rustls` SPKI-pinned HTTP client & OS keychain credential store | **Authored Offline (Pending Rust Toolchain & Online Registry Verification)** | Static Rust crate/lexer/feature-gate audit passed (0 issues); `cargo test --no-default-features` blocked locally by missing `cargo`/`rustc` and offline crates.io. |
| **C-03** | Rust pairing flow, JWT auto-refresh coalescing & Ed25519 challenge fallback | **Authored Offline (Pending Rust Toolchain & Online Registry Verification)** | Static Rust audit passed (0 issues); unit tests authored for single-flight coalescing, challenge fallback, terminal `CLIENT_REVOKED`, pairing error codes, and `revoke_self`. |
| **C-04** | Rust WSS client with exponential backoff, heartbeat & `resume_from_seq` | **Authored Offline (Pending Rust Toolchain & Online Registry Verification)** | Static Rust audit passed (0 issues); unit tests authored for backoff jitter bounds, close codes `4001`–`4008`, `SequenceTracker`, direct `ErrorBody` WS parsing, and Postel's Law unknown event tolerance. |
| **C-05** | Desktop Pairing Wizard, Device Switcher & Capability Banner UI | Pending | — |
| **C-06** | Spike — Rust `ffmpeg-next` (VA-API / D3D11VA / SW) + `wgpu` NV12 window prototype | Pending | — |

---

## 2. Implemented Architecture & File Inventory

### 2.1 Frontend Workspace (`client/desktop/`, Task C-01)
- **Build & Tooling:** `package.json`, `tsconfig.json`, `tsconfig.node.json`, `vite.config.ts`, `vitest.config.ts`, `postcss.config.js`, `tailwind.config.ts`, `index.html`, `src/vite-env.d.ts`, `src/index.css`, `src/main.tsx`, `src/App.tsx`.
- **Contract Layer (`src/contracts/`):**
  - `src/contracts/v1.ts`: Strictly typed TypeScript interfaces, `OpenEnum<T>` forward-compatible unions, header/port/WS close-code constants, and zero-dependency runtime guards matching all 11 schemas in `shared/schemas/*.schema.json` and `shared/contracts/openapi.yaml`.
  - `src/contracts/v1.test.ts`: Vitest unit suite validating all 33 canonical fixtures under `shared/fixtures/json/valid/`, Postel's Law unknown-field tolerance, and negative constraint rejection on `shared/fixtures/json/invalid/`.
- **Feature Module Stubs (`src/features/`):**
  - `devices/index.ts`, `screen-controls/index.ts`, `notifications/index.ts`, `sms/index.ts`, `files/index.ts`, `location/index.ts`, `console/index.ts`, `telemetry/index.ts`.

### 2.2 Rust Tauri v2 Core (`client/desktop/src-tauri/`, Tasks C-01..C-04)
- **Manifest & Tauri v2 Shell:**
  - `Cargo.toml`: Declares all required crates (`tokio`, `reqwest` with `rustls-tls`, `rustls` 0.23 with `ring`, `tokio-tungstenite`, `futures-util`, `ed25519-dalek`, `sha2`, `base64`, `subtle`, `rand` 0.8, `uuid`, `chrono`, `async-trait`, `keyring` 3, `serde`, `serde_json`, `thiserror`, `tracing`, `tracing-subscriber`), feature-gating `desktop-shell` (`tauri`, enabled by default) and `native-video` (`ffmpeg-next`, `wgpu`, `winit`, optional for C-06).
  - `tauri.conf.json`, `capabilities/default.json` (least-privilege `core:default`), `build.rs`, `icons/icon.png`, `src/main.rs`.
  - `src/lib.rs`: `DesktopAppState` managing paired device runtimes (`SynkroHttpClient`, `AuthManager`, `WsClient` lifecycle, `SyncManager`) and `#[cfg(feature = "desktop-shell")]` Tauri v2 IPC commands (`get_desktop_runtime_info`, `list_device_profiles`, `get_device_auth_state`, `fetch_device_health`, `pair_device`, `fetch_device_status`, `fetch_device_capabilities`, `connect_device_events`, `disconnect_device_events`, `revoke_device`) + `setup()` event bridge ready for C-05 UI.
- **Contracts (`src/contracts/mod.rs`, Task C-01):**
  - Canonical `serde` structs and enums covering all 11 `contracts-v1.0.0` schemas + header constants (`X-Synkro-Client-Version`, `X-Synkro-Protocol-Version`, `X-Synkro-Contract-Version`, `X-Request-Id`). Strictly enforces `VERSIONING.md` Postel's Law (no `deny_unknown_fields` on responses/events; `#[serde(other)] Unknown` on response/event enums). Includes unit tests for all 33 canonical fixtures.
- **TLS 1.3 SPKI Pinning & HTTP Client (`src/net/`, Task C-02):**
  - `src/net/tls.rs`: Custom `rustls::client::danger::ServerCertVerifier` (`SpkiPinnedVerifier`) enforcing **TLS 1.3 only** (`rustls::version::TLS13`), pure-Rust RFC 5280 ASN.1 DER `SubjectPublicKeyInfo` extractor, canonical `"sha256:" + base64url_nopad(SHA256(spki_der))` pin formatter/parser, constant-time digest verification (`subtle::ConstantTimeEq`), and unit tests verifying SPKI extraction (X.509 v3 & v1), pin match/mismatch, and TLS 1.2 signature rejection.
  - `src/net/http.rs`: `SynkroHttpClient` (`reqwest` + pinned `rustls::ClientConfig`) attaching `X-Synkro-Client-Version`, `X-Synkro-Protocol-Version: 1.0.0`, and UUIDv4 `X-Request-Id` on every request; 70s timeout for blocking `POST /api/v1/auth/pair`; canonical `ErrorEnvelope` parser (`SynkroClientError::Api`); typed helpers for `health()`, `pair()`, `refresh_token()`, `auth_challenge()`, `auth_verify()`, `revoke_self()` (no body), `device_status()`, `capabilities()`, and generic `authenticated_json` / `authenticated_no_content`.
- **Keychain Store & Auth Manager (`src/auth/`, Tasks C-02 & C-03):**
  - `src/auth/keystore.rs`: `CredentialStore` trait, `KeyringCredentialStore` (`keyring` v3 OS keychain storage — zero plaintext secret files on disk), `InMemoryCredentialStore` (headless test double), redacted `Debug` for `StoredCredentials`, and `Ed25519Identity` key generation + unpadded base64url challenge signing/verification helpers (`ed25519-dalek`).
  - `src/auth/manager.rs`: `AuthManager<C, S>` implementing `pair_device` (validating SPKI pin & handling `401/403/408/410/429`), single-flight JWT refresh coalescing (`tokio::sync::Mutex<()>` ensuring concurrent `401 TOKEN_EXPIRED` callers execute exactly one `/auth/token` rotation), automatic Ed25519 challenge-response fallback (`/auth/challenge` -> sign decoded nonce -> `/auth/verify`) on `401 REFRESH_TOKEN_REVOKED`, terminal halt + credential wipe on `403 CLIENT_REVOKED`, `execute_with_auth` interceptor, and `revoke_self()`.
- **Persistent WebSocket & Sync Engine (`src/net/ws.rs` & `src/sync/mod.rs`, Task C-04):**
  - `src/net/ws.rs`: `WsClient` over `tokio-tungstenite` with identical `SpkiPinnedVerifier` TLS 1.3 connector (`wss://<host>:8443/ws/v1/events`, zero query-string tokens), initial `auth` frame + `auth.ok` negotiation, `ping`/`pong` RTT heartbeat + 5s pong watchdog timeout, proactive in-place JWT refresh (<5m remaining) without dropping socket, monotonic `SequenceTracker` (`resume_from_seq`), `sync.required` forwarding, direct `ErrorBody` parsing on WS `error` frames (no outer `"error"` wrapper), Postel's Law log-and-ignore on unknown WS event types, exponential backoff (`1s -> 2s -> 4s -> 8s -> 16s -> 30s` with `±20%` jitter), and close-code policy (`4001` refresh+reconnect, `4002`/`4008` reconnect, `4003`/`4004` terminal stop, `4005` owner-stopped pause).
  - `src/sync/mod.rs`: `SyncManager` maintaining per-device `DeviceProfile` caches (`connection_state`, `last_rtt_ms`, `last_seen_seq`, `last_status`, `last_capabilities`), updating cached `CapabilitiesSnapshot` on `capability.changed`, broadcasting `DeviceEventEnvelope`, and bridging events to Tauri v2 WebView via `tauri::async_runtime::spawn` + `app_handle.emit("synkro://device-event", ...)` under `#[cfg(feature = "desktop-shell")]`.
- **Future Milestone Stubs (`src/{transfer,stream,decoder,viewport}/mod.rs`):** Ready for Tasks C-06..C-15.

---

## 3. Honest Build & Verification Results

All commands below were executed locally against the workspace without mocking or fabricating results:

| Check | Exact Command | Exit Code | Actual Result / Output Summary |
| :--- | :--- | :---: | :--- |
| **Static Rust crate, syntax & policy audit** | Python Rust-aware lexer audit across all 15 `src-tauri/src/**/*.rs` files + `tomllib` parse of `Cargo.toml` | `0` | **PASS** — All 15 Rust files have balanced delimiters, every `use <crate>::` is declared in `Cargo.toml`, zero `deny_unknown_fields` attributes in code, zero query-string tokens, and `tauri` is cleanly gated under `#[cfg(feature = "desktop-shell")]`. |
| **Config JSON & TOML validation** | Python `json.load` on all 5 JSON configs + `tomllib.load` on `src-tauri/Cargo.toml` | `0` | **PASS** — All 5 JSON configs and `Cargo.toml` parse cleanly. |
| **Node v26 native TS contract & stub verification** | `node --input-type=module -e ...` importing `src/contracts/v1.ts`, all 8 `src/features/*/index.ts`, and `postcss.config.js` against `shared/fixtures/json/{valid,invalid}` | `0` | **PASS** — `ALL 18 NODE NATIVE TS CONTRACT & FEATURE STUB ASSERTIONS PASSED`. |
| **Rust headless unit test suite** | `cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features` | `127` | **BLOCKED** — `bash: cargo: command not found` (`rustc`/`cargo` not installed). |
| **Frontend pnpm build** | `pnpm --dir client/desktop build` | `127` | **BLOCKED** — `bash: pnpm: command not found`. |
| **Frontend npm build / registry check** | `npm --prefix client/desktop install --dry-run --fetch-retries=0 --fetch-timeout=5000` | `1` | **BLOCKED** — `ENOTFOUND registry.npmjs.org` (offline sandbox). |

---

## 4. Environment Blockers

1. **Missing Rust Toolchain:** Neither `rustc` nor `cargo` is installed on the current host, preventing local execution of `cargo check` and `cargo test --no-default-features` for Tasks C-01..C-04.
2. **Missing `pnpm`:** Node `v26.13.1` and `npm 11.20.0` are installed, but `pnpm` is not installed.
3. **Offline Sandbox:** Outbound DNS/network access to `registry.npmjs.org` and `crates.io` is unavailable (`ENOTFOUND`), preventing dependency installation locally.
4. **Missing Linux Native Dev Libraries:** `pkg-config` reports missing `webkit2gtk-4.1`, `gtk+-3.0`, `glib-2.0` (needed for default `desktop-shell` builds on Linux) and missing `libavcodec`, `libavutil` (needed for optional `native-video` / Task C-06).

### Recommended CI / Developer Runner Commands (Once Environment Is Provisioned)
```bash
# Headless Rust unit tests (Tasks C-01..C-04: contracts, TLS/SPKI, keystore, auth coalescing, WS):
cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features

# Targeted task verification commands from management/TASKS.md:
cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features net::tls
cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features auth::
cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features net::ws

# Full Tauri v2 Rust tests (requires webkit2gtk-4.1 on Linux or WebView2 on Windows):
cargo test --manifest-path client/desktop/src-tauri/Cargo.toml

# Frontend install, typecheck, contract tests, and production bundle:
pnpm --dir client/desktop install
pnpm --dir client/desktop test
pnpm --dir client/desktop build
```

---

## 5. Deviations & Contract Change Requests (CCRs)

### Deviations
1. **Pure-Rust Minimal RFC 5280 DER SPKI Extractor (`net/tls.rs`):**
   - Implemented an auditable ~80-line RFC 5280 ASN.1 DER TLV parser directly in `net/tls.rs` to extract exact `SubjectPublicKeyInfo` bytes instead of adding heavy X.509 parser crates (`x509-parser`/`der`). Keeps the dependency tree lean and zero-panic.
2. **Cargo Feature Gating (`desktop-shell` & `native-video`):**
   - `desktop-shell` (`tauri`) is enabled by `default`; `native-video` (`ffmpeg-next`, `wgpu`, `winit`) is optional for C-06. Headless CI can run `cargo test --no-default-features` on all C-01..C-04 modules without WebKitGTK or FFmpeg.
3. **`AuthApiClient` Trait Abstraction (`auth/manager.rs`):**
   - Added `#[async_trait] pub trait AuthApiClient` implemented directly by `SynkroHttpClient` so `AuthManager` unit tests can deterministically verify 8-way concurrent single-flight refresh coalescing, Ed25519 challenge fallback, and terminal `CLIENT_REVOKED` behavior without needing live sockets.
4. **Placeholder App Icon (`src-tauri/icons/icon.png`):**
   - Valid 32x32 RGBA PNG placeholder so `tauri::generate_context!()` compiles cleanly.

### Contract Change Requests (CCRs)
- **None.** All C-02, C-03, and C-04 requirements aligned cleanly with the immutable `contracts-v1.0.0` baseline (including blocking `/auth/pair`, body-less `/auth/revoke`, direct `ErrorBody` in WS `error` payload, TLS 1.3 + SPKI pinning, and Postel's Law).

---

## 6. CI Verification & Fix Log

### Run 1 Fixes (`Desktop Client CI` on `ubuntu-latest` & `windows-latest`)
- **Result observed on Run 1:** `synkro-desktop` Rust library compiled cleanly with zero errors on both Linux and Windows; 2 compile/typecheck failures and 3 warnings were identified and fixed:
  1. **Frontend TypeScript (`TS6306` / `TS6310`):**
     - Removed `"references": [{ "path": "./tsconfig.node.json" }]` from `tsconfig.json`, added `"types": ["node"]` to `tsconfig.node.json`, updated `package.json` `"typecheck"` and `"build"` scripts to check both `tsconfig.json` and `tsconfig.node.json` (`tsc --noEmit && tsc -p tsconfig.node.json --noEmit`), and switched `vite.config.ts` / `vitest.config.ts` path aliases to ESM-native `fileURLToPath(new URL("./src", import.meta.url))`.
  2. **Rust Unit Test Compile Error (`E0624` in `src-tauri/src/net/tls.rs`):**
     - Replaced the private `DigitallySignedStruct::new(...)` call (`rustls 0.23.48`) in unit tests with direct validation of pin parsing/rejection, malformed DER rejection, SPKI match/mismatch verification, `supported_verify_schemes()`, and TLS 1.3-only `ClientConfig` construction.
  3. **Compiler Warnings & `desktop-shell` Audit:**
     - Centralized `#[allow(deprecated)] fn default_crypto_provider()` in `src-tauri/src/net/tls.rs` wrapping `rustls::crypto::ring::default_provider()` (keeping `ring` so Windows runners do not require `cmake`/`nasm` for `aws-lc-rs`).
     - Removed redundant initial assignment to `heartbeat_ms` in `src-tauri/src/net/ws.rs` by binding `initial_heartbeat_ms` directly from the `auth_wait` match expression and using `updated_heartbeat_ms` on in-place re-auth.
     - Promoted `#[cfg(feature = "desktop-shell")] #[tauri::command]` handlers to top-level in `src-tauri/src/lib.rs` (eliminating any submodule macro visibility risk with `tauri::generate_handler!`) and passed `envelope` by value in `SyncManager::spawn_tauri_event_bridge` (`src-tauri/src/sync/mod.rs`).
     - Note on `tauri-build` in `[build-dependencies]`: Cargo does not allow `optional = true` on `[build-dependencies]`, so `tauri-build` remains declared unconditionally in `Cargo.toml` while `build.rs` gates `tauri_build::build()` under `#[cfg(feature = "desktop-shell")]`.

### Run 2 Fix (`tauri-desktop-check` on `windows-latest`)
- **Result observed on Run 2:** `frontend-check` (Linux + Windows), `rust-headless-tests` (Linux + Windows), and `tauri-desktop-check` (Linux) all **PASSED**. `tauri-desktop-check (windows-latest)` failed only due to missing `client/desktop/src-tauri/icons/icon.ico` required by `tauri-build` / `tauri-winres`.
- **Fix Applied:**
  1. Generated a valid 4,286-byte Windows ICO at `client/desktop/src-tauri/icons/icon.ico` (`ICONDIR` + `ICONDIRENTRY` + 40-byte `BITMAPINFOHEADER` with `biHeight = 64` + 4,096-byte 32x32 32-bit BGRA XOR bitmap + 128-byte AND mask) and verified binary offsets/headers via Python.
  2. Added `"icons/icon.ico"` to `bundle.icon` in `client/desktop/src-tauri/tauri.conf.json` and validated JSON.


