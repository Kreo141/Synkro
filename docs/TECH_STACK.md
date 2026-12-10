# Synkro — Recommended Technology Stack & Justification

All recommended technologies are **free, open-source**, actively maintained, and require **zero paid infrastructure or commercial licenses**.

---

## 1. Android Server Stack (`server/android/`)

| Layer | Recommended Choice | License | Justification | Evaluated Alternatives & Why Rejected |
| :--- | :--- | :--- | :--- | :--- |
| **Language** | **Kotlin 2.x** + Coroutines / Flow | Apache-2.0 | First-class Android SDK support, structured concurrency ideal for managing network sockets, stream loops, and background services safely. | Java (verbose, poor async ergonomics); Rust/JNI core (excessive JNI boilerplate for Android Binder/ContentResolver/Shizuku APIs). |
| **Android SDK Targets** | `minSdk = 29` (Android 10), `targetSdk = 35` (Android 15) | Apache-2.0 | Covers Android 10–15+ as required while adopting modern Android 14/15 FGS, scoped storage, and security APIs explicitly. | Targeting <34 hides Android 14/15 FGS/MediaProjection restrictions and causes unexpected breakage on modern devices. |
| **Embedded HTTP / WS Server** | **Ktor 3.x (`CIO` Engine)** | Apache-2.0 | Pure Kotlin coroutine I/O, low idle memory (~10–25 MB), first-class TLS 1.3 + WebSockets + streaming bodies + `kotlinx.serialization`, tiny DEX footprint. | **Netty:** Heavy memory/DEX footprint (~30–60 MB idle), overkill for single-owner device. **NanoHTTPD:** Obsolete thread-per-connection model, no native TLS/WebSockets. |
| **Serialization** | **kotlinx.serialization (JSON)** | Apache-2.0 | Compile-time codegen (no reflection overhead or ProGuard pitfalls), fast, zero extra runtime bloat. | Gson (reflection-based, null-safety hazards); Moshi (extra codegen config with no advantage over kotlinx.serialization in Ktor). |
| **Privileged Screen Engine** | **Shizuku API 13.x** + pinned **`scrcpy-server` 3.x** | Apache-2.0 | Industry-proven `SurfaceControl`/`MediaCodec`/`INJECT_EVENTS` implementation updated for Android 14/15 without reinventing private reflection shims. | Writing custom AOSP `SurfaceControl` reflection from scratch (high maintenance burden across every Android quarterly release). |
| **Fallback Screen Engine** | Android `MediaProjection` + `MediaCodec` + `AccessibilityService` | Apache-2.0 | Standard OS APIs enabling basic streaming/touch when Shizuku is inactive. | None available on non-rooted Android. |
| **Local Persistence** | **Room (SQLite)** + **Android Keystore / Tink** | Apache-2.0 | Stores paired client public keys, refresh token hashes, audit logs, alert configs, and resumable upload metadata safely with hardware-backed key encryption. | Plain SharedPreferences (unencrypted, not queryable for audit logs). |
| **Location Provider** | **Android `LocationManager`** (core) + optional **GMS `FusedLocationProviderClient`** flavor | Apache-2.0 | Keeps base build 100% FOSS and compatible with de-Googled/AOSP/GrapheneOS devices while allowing GMS fusion where available. | Hard GMS-only dependency (breaks AOSP/Huawei/GrapheneOS devices). |
| **Companion UI** | **Jetpack Compose (Material 3)** | Apache-2.0 | Minimal, clean on-device UI for QR pairing, permission wizard (including Android 13–15 Restricted Settings guide), capability dashboard, kill switch, and audit log viewer. | XML Views (legacy boilerplate). |
| **DI & Background Watchdog** | **Hilt** (or Koin) + **WorkManager** | Apache-2.0 | Clean module boundaries + OS-compliant periodic health checks after boot/process death. | Manual service locators (harder to mock in unit tests). |

---

## 2. Desktop Client Stack (`client/desktop/`)

| Layer | Recommended Choice | License | Justification | Evaluated Alternatives & Why Rejected |
| :--- | :--- | :--- | :--- | :--- |
| **Application Shell & Core** | **Tauri v2 (Rust 1.80+ backend + React 19 / TypeScript 5 / Vite / Tailwind CSS)** | MIT / Apache-2.0 | Low idle memory (~50–90 MB), small native installers for Linux & Windows, memory-safe Rust networking/crypto/file I/O, and rapid development of rich dashboard UIs (SMS, Files, Maps, Notifications). | **Electron:** 300–600 MB RAM overhead + inconsistent Linux VA-API flags. **Qt 6 (C++):** Memory-safety burden + complex C++ Windows/Linux packaging. **Pure Rust (`egui`/`Iced`):** Slower to build complex rich UIs (vector maps, accessible tables, terminal, rich SMS chat). *(Tracked as ADR-002 for owner approval.)* |
| **Native Screen Mirror & Video Decode** | **Rust `ffmpeg-next` (`libavcodec`) + `wgpu` + `winit`** | MIT / Apache-2.0 / LGPL-2.1 (FFmpeg dynamic/LGPL build) | Bypasses Linux WebKitGTK's missing/broken WebCodecs & Wayland DMABUF crashes completely! Supports VA-API (Linux), D3D11VA (Windows), and automatic CPU fallback, with GPU NV12→RGB WGSL shader rendering for sub-frame latency. | **WebCodecs inside Tauri WebView:** Broken/missing on many Linux WebKitGTK distros. **GStreamer:** Heavy dynamic plugin tree packaging pain on Windows. **Bundled `scrcpy` CLI subprocess:** Couples desktop directly to scrcpy's private wire protocol and prevents unified TLS/auth over `:8444`. |
| **Async Networking & TLS** | **`tokio` + `reqwest` + `rustls` + `tokio-tungstenite`** | MIT / Apache-2.0 | Pure-Rust TLS 1.3 (`rustls`) with custom `ServerCertVerifier` for exact SPKI certificate pinning, zero OpenSSL distro version mismatches across Linux/Windows. | OpenSSL bindings (cross-compilation and Linux distro ABI headaches). |
| **Cryptography & Key Storage** | **`ed25519-dalek` + `sha2` + `keyring`** | MIT / Apache-2.0 | Hardware/OS secret store integration (Linux Secret Service / KWallet, Windows Credential Manager) for private keys and refresh tokens. | Storing tokens in plaintext JSON config files (insecure). |
| **Location Map UI** | **MapLibre GL JS** + OpenStreetMap / OpenFreeMap tiles | BSD-3-Clause / ODbL | 100% free, open-source vector/raster map rendering with zero paid API keys. | Google Maps / Mapbox SDK (require API keys, billing accounts, or proprietary licenses). |
| **Remote Console UI** | **`xterm.js`** | MIT | Clean ANSI-capable streaming output viewer for `logcat` and diagnostic command results. | Plain `<pre>` text area (freezes DOM on large `logcat` output). |
| **Frontend State & Validation** | **Zustand** + **TanStack Query** + **Zod / OpenAPI TypeScript codegen** | MIT | Strict contract typing generated directly from `shared/contracts/openapi.yaml` and `shared/schemas/*.schema.json`. | Hand-written untyped `fetch` models (causes contract drift). |

> **FFmpeg Licensing Note:** To keep Synkro permissively licensed without GPL contagion, desktop builds must link **LGPL-2.1 FFmpeg builds** (dynamically linked `libavcodec`/`libavutil` built without `--enable-gpl` / `--enable-nonfree` — standard H.264/H.265/AV1 decoders in `libavcodec` are LGPL-2.1!).

---

## 3. Networking & Infrastructure Stack

| Component | Recommended Choice | Cost | Justification |
| :--- | :--- | :--- | :--- |
| **Remote Overlay Network** | **Tailscale** (Personal Free Tier) | \$0 / month | WireGuard P2P mesh, automatic NAT traversal, global DERP TCP/443 fallback, MagicDNS, supports up to 6 users and unlimited personal devices. |
| **Self-Hosted Control Plane Alternative (Optional)** | **Headscale** | \$0 (self-hosted) | Drop-in open-source Tailscale coordination server for users who later want 100% self-hosted coordination; requires zero changes in Synkro since Synkro treats Tailscale as a standard IPv4/IPv6 network interface. |
| **Transport Security** | **Application TLS 1.3 + SPKI Pinning** | \$0 | Eliminates blind trust in the Tailscale coordination plane or LAN neighbors; no external CA or public domain required. |

---

## 4. Shared Contract & Verification Tooling

| Purpose | Tool | Usage |
| :--- | :--- | :--- |
| **REST Contract Spec** | OpenAPI 3.1 (`shared/contracts/openapi.yaml`) | Lint with Spectral / Redocly; generate Rust/TS/Kotlin test validators. |
| **Schema Validation** | JSON Schema Draft 2020-12 (`shared/schemas/*.schema.json`) | Shared fixtures validated in both Android (JVM) and Desktop (Rust + TS) CI suites. |
| **Android Testing** | JUnit 5, MockK, Ktor `testApplication`, Espresso/Robolectric | Unit, HTTP/WS contract tests, and permission-matrix tests. |
| **Desktop Testing** | `cargo test`, `wiremock`/`tokio` mock server, Vitest, Playwright | Rust protocol/decoder unit tests + UI integration tests against mock Synkro server. |
| **Cross-App Integration** | Docker/Linux headless runner + physical Android test harness (`pytest` or Rust harness) | End-to-end API, WS, SBSP/1 stream, file transfer resume, and chaos disconnect tests. |
