# Synkro — Architectural Decision Records (ADRs)

> **Status Key:** `Proposed (Pending Owner Approval)` · `Accepted` · `Superseded`  
> **Gate Rule:** All `Proposed` ADRs below MUST be reviewed and marked `Accepted` (or revised) by the project owner before Phase 3 implementation begins.

---

## ADR-001: Dual-Mode Screen Streaming Engine (Shizuku + `scrcpy-server` 3.x Primary; `MediaProjection` + `AccessibilityService` Fallback)
- **Status:** `Accepted`
- **Context:** Remote screen streaming & control is Synkro's primary feature. On Android 10–15+, `MediaProjection` requires a manual physical tap per session (single-use token on Android 14+, destroyed on reboot) and `AccessibilityService` cannot inject raw keycodes or type reliably into secure/custom views. Meanwhile, `scrcpy-server` 3.x running via Shizuku (`uid 2000`) provides low-latency `SurfaceControl` + `MediaCodec` video and full `INJECT_EVENTS` input without per-session consent dialogs while active, though it does not survive device reboot on non-rooted phones.
- **Decision:** Implement a clean `ScreenEngine` abstraction on Android supporting **Shizuku + bundled pinned `scrcpy-server` 3.x** as the primary engine and **`MediaProjection` + `AccessibilityService`** as the standard fallback, bridging both into Synkro's own versioned **`SBSP/1`** wire protocol (`:8444`).
- **Consequences:**
  - *Pros:* Best-in-class latency and full keyboard/mouse control when Shizuku is active; graceful fallback when Shizuku is stopped; desktop client never breaks when scrcpy changes its internal private protocol.
  - *Cons:* Must maintain two Android capture/input adapters and verify `scrcpy-server` 3.x updates for future Android 16+ releases. Unattended post-reboot screen mirroring remains impossible on non-rooted Android.

---

## ADR-002: Desktop Client Stack — Tauri v2 (Rust + React/TS) + Native Rust FFmpeg/wgpu Mirror Window
- **Status:** `Accepted`
- **Context:** The Desktop Client must run natively on Linux (X11/Wayland) and Windows 10/11 with low memory usage, rich administrative UIs (SMS, Files, Map, Notifications, Console), AND sub-80 ms hardware-accelerated H.264/H.265 video decoding. Research confirmed that Linux **WebKitGTK** (used by Tauri WebViews on Linux) has fragmented/missing WebCodecs support and Wayland DMABUF bugs, whereas Electron consumes 300–600 MB RAM.
- **Decision:** Use **Tauri v2** (Rust core + React/TypeScript/Tailwind UI) for the management dashboard, paired with a **dedicated native Rust mirror window (`ffmpeg-next` LGPL `libavcodec` + `wgpu` NV12 WGSL shader + `winit`)** for live video decoding and input capture.
- **Alternatives Considered:**
  1. *Pure Rust (`egui` / `Iced` + `wgpu`):* Single-window native binary and lowest RAM, but slower to build rich dashboard widgets (vector maps, terminal, accessible tables).
  2. *Electron + Chromium WebCodecs:* Uniform webview video decoding, but heavy 300–600 MB RAM footprint and fragile Linux VA-API flags.
  3. *Qt 6 (C++/QML + FFmpeg):* Low RAM and mature multimedia, but C++ memory-safety burden and heavier cross-platform build setup.
- **Consequences:**
  - *Pros:* Zero WebKitGTK video bugs on Linux; VA-API (Linux), D3D11VA (Windows), and CPU fallback all handled uniformly in Rust; low idle RAM (~50–90 MB); crisp HiDPI input mapping; fast React dashboard iteration.
  - *Cons:* Screen mirror opens as a dedicated native window alongside the management dashboard (like scrcpy) rather than inside a DOM `<div>`; requires packaging LGPL-2.1 FFmpeg dynamic libraries.

---

## ADR-003: Dedicated TLS 1.3 Binary TCP Protocol (`SBSP/1`) Over Tailscale Instead of WebRTC
- **Status:** `Accepted`
- **Context:** Streaming video over the internet typically invokes WebRTC for NAT traversal, DTLS/SRTP, and UDP media. However, Synkro runs over **Tailscale**, which already handles WireGuard encryption, NAT traversal (Magicsock UDP hole punching), and DERP TCP/443 fallback.
- **Decision:** Use **three purpose-built protocols** over Tailscale (all TLS 1.3 SPKI-pinned):
  1. **HTTPS REST (`:8443/api/v1`)** for CRUD, auth, capabilities, and resumable file transfers (`Range` + chunked `PATCH`).
  2. **WSS WebSocket (`:8443/ws/v1/events`)** for real-time telemetry, notifications, SMS, command streaming, and `seq` replay.
  3. **Dedicated Binary TLS/TCP (`:8444`, `SBSP/1`)** with `TCP_NODELAY`, zero B-frames, bounded queues, and smart server-side P-frame dropping for live screen video + input.
- **Consequences:**
  - *Pros:* Eliminates ~30–40 MB `libwebrtc` NDK build complexity; avoids redundant NAT traversal/encryption; TCP inside Tailscale P2P runs over WireGuard UDP (no TCP-over-TCP on P2P) and works seamlessly over DERP fallback; future `transport: "quic"` option remains open in `POST /stream/sessions`.
  - *Cons:* Over congested DERP fallback relays (TCP-over-TCP), latency can spike higher than unreliable UDP; mitigated by server-side congestion frame dropping and dynamic bitrate reduction.

---

## ADR-004: Direct FOSS / Sideloaded Android Distribution (Non-Play-Store Target)
- **Status:** `Accepted`
- **Context:** Several core requirements — `READ_SMS`/`SEND_SMS` without being the Default SMS App, `MANAGE_EXTERNAL_STORAGE` for full shared-storage file browsing, and `foregroundServiceType="specialUse"` — face strict Google Play Store rejection policies.
- **Decision:** Target **direct owner distribution** (signed open-source APK via GitHub Releases / F-Droid-compatible build) rather than Google Play Store. Include an in-app **Android 13–15 Restricted Settings Setup Wizard** guiding the user through `App Info → ⋮ → Allow restricted settings`.
- **Consequences:**
  - *Pros:* Full SMS companion functionality (without forcing Synkro as the user's primary SMS app), full shared-storage file browsing, and zero Play Store policy churn.
  - *Cons:* Users must manually unlock Android 13–15 Restricted Settings once during setup (or install via session-based installer / ADB). SMS delete and mark-as-read remain unavailable by Android OS design (requires `RoleManager.ROLE_SMS`).

---

## ADR-005: Android 15 Persistence Strategy — `specialUse` FGS + Dynamic Feature FGS (Never `dataSync`)
- **Status:** `Accepted`
- **Context:** Android 15 enforces a strict **6-hour per 24-hour cap** on `foregroundServiceType="dataSync"` and blocks launching `dataSync`, `location`, `connectedDevice`, and `mediaProjection` from `BOOT_COMPLETED`.
- **Decision:** Run `SynkroCoreService` with `android:foregroundServiceType="specialUse"` (declaring `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`), paired with `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `ConnectivityManager.NetworkCallback`, `BOOT_COMPLETED` (user opt-in), and `WorkManager` health watchdog. Launch separate `location` and `mediaProjection` foreground services **only** while those features are actively running.
- **Consequences:**
  - *Pros:* Survives 24h+ idle operation and optional reboot recovery cleanly on Android 10–15+ without crashing on Android 15's 6-hour `dataSync` timeout.
  - *Cons:* Visible persistent notification is mandatory (aligned with Synkro's transparency principle); Shizuku still requires manual restart after reboot.

---

## ADR-006: Reject Android Device Owner (`dpm set-device-owner`) Provisioning
- **Status:** `Accepted`
- **Context:** Device Owner grants enterprise MDM APIs and survives reboots, raising the question of whether it solves unattended remote control.
- **Decision:** **Do NOT use Device Owner.** Investigation confirmed Device Owner **cannot** bypass `MediaProjection` consent dialogs or `FLAG_SECURE`, does not grant `INJECT_EVENTS`, and requires removing all accounts or factory-resetting a personal phone.
- **Consequences:** Much lower onboarding friction and zero disruption to personal device usage, with no loss of achievable screen-control capabilities.

---

## ADR-007: Defense-in-Depth Security — Mandatory Application TLS 1.3 + SPKI Pinning + Ed25519 Pairing
- **Status:** `Accepted`
- **Context:** Tailscale already encrypts peer-to-peer traffic via WireGuard, creating a temptation to run plaintext HTTP over Tailscale IPs.
- **Decision:** Mandate **application-layer TLS 1.3** with server-generated Keystore ECDSA P-256 cert + out-of-band **SPKI fingerprint pinning** during QR/code pairing, plus Ed25519 client identity, rotating refresh tokens, and per-feature master switches + audit log on Android.
- **Consequences:** Protects against compromised sibling machines on the tailnet, LAN MITM when using direct local Wi-Fi, and rogue processes; enables instant single-client revocation from the phone.

---

## ADR-008: Embedded Android Server Engine — Ktor 3.x (`CIO`)
- **Status:** `Accepted`
- **Context:** Android server requires low idle RAM, TLS 1.3, WebSockets, streaming file I/O, and Kotlin Coroutines integration.
- **Decision:** Use **Ktor 3.x with the `CIO` engine** (`~10–25 MB` idle footprint, coroutine-native, zero Netty bloat, native TLS + WebSockets).

---

## ADR-009: Location Engine — Framework `LocationManager` Core + Optional GMS Fused Flavor
- **Status:** `Accepted`
- **Context:** `FusedLocationProviderClient` offers superior battery efficiency on standard Google-certified phones, but requires proprietary Google Play Services (absent on GrapheneOS, LineageOS without GApps, Huawei, and pure AOSP).
- **Decision:** Abstract behind `LocationEngine` interface: ship pure-FOSS `FrameworkLocationEngine` (`LocationManager`) as the default baseline, plus an optional `gms` Gradle flavor adding `GmsFusedLocationEngine` when Google Play Services is available on the device.

---

## ADR-010: Programmatic Wi-Fi / Mobile Data Toggling Policy
- **Status:** `Accepted`
- **Context:** Standard Android 10–15+ APIs block programmatic Wi-Fi (`WifiManager.setWifiEnabled()` no-op) and Mobile Data (`MODIFY_PHONE_STATE` system-only) toggling. Shizuku (`svc wifi/data`) works while Shizuku is alive, but cannot receive remote commands if all radios are already off.
- **Decision:** Rely on Android native Wi-Fi ↔ Cellular failover + Tailscale roaming for connectivity recovery. Offer `POST /api/v1/connectivity/radio` strictly as an **optional P2 Shizuku-only feature**, disabled by default in on-device settings, with a built-in safety lock blocking disabling the sole active radio unless `force: true` is passed.
