# Synkro — System Architecture

## 1. High-Level System Architecture

Synkro follows a **Contract-First, Two-Application Client-Server Architecture** over a zero-trust peer-to-peer overlay network (Tailscale) with direct local-LAN support. Neither application imports source code or build artifacts from the other; all integration occurs strictly through versioned specifications in `shared/`.

```mermaid
flowchart LR
    subgraph Desktop["Desktop Client (Linux / Windows)"]
        UI["React / TypeScript UI\n(Dashboard, SMS, Files,\nNotifications, Map, Shell)"]
        RustCore["Tauri v2 Rust Core\n(HTTPS, WSS, TLS Pinning,\nTransfer Manager, Auth)"]
        VideoWin["Native Rust Mirror Window\n(FFmpeg HW Decode +\nwgpu NV12 Shader + winit)"]
        UI <--> RustCore
        RustCore <--> VideoWin
    end

    subgraph Network["Tailscale Overlay (WireGuard P2P / DERP) or Direct LAN"]
        P8443["TCP :8443 — TLS 1.3\nHTTPS REST (/api/v1)\nWSS Events (/ws/v1/events)"]
        P8444["TCP :8444 — TLS 1.3\nSBSP/1 Binary Stream\n(H.264/H.265 + Input)"]
    end

    subgraph Android["Android Server (Android 10–15+)"]
        Ktor["Embedded Ktor CIO Server\n(Auth, Routing, Rate Limit)"]
        StreamBridge["SBSP/1 Stream Bridge\n(Session & Congestion Ctrl)"]
        Modules["Feature Modules\n(Notif, SMS, Files, Loc,\nBattery, Net, Command)"]
        ScreenAdapter["ScreenEngine Interface"]
        ShizukuAdapter["ShizukuScrcpyAdapter\n(scrcpy-server 3.x / uid 2000)"]
        FallbackAdapter["MediaProjectionAdapter\n(MediaProjection + Accessibility)"]
        CompanionUI["Jetpack Compose UI\n(Pairing, Permissions,\nKill Switch, Audit Log)"]

        Ktor <--> Modules
        Ktor --> StreamBridge
        StreamBridge <--> ScreenAdapter
        ScreenAdapter --> ShizukuAdapter
        ScreenAdapter --> FallbackAdapter
        CompanionUI <--> Modules
    end

    RustCore <--> P8443 <--> Ktor
    VideoWin <--> P8444 <--> StreamBridge
```

---

## 2. Networking Architecture (Tailscale & Protocol Selection)

### 2.1 Why Tailscale?
Tailscale provides a zero-configuration, free-tier-compatible WireGuard mesh network (personal tier: up to 6 users, unlimited personal devices) with:
- **End-to-End WireGuard Encryption:** ChaCha20-Poly1305 directly between desktop and Android device; Tailscale coordination servers only broker public keys and endpoints, never decrypting data.
- **Automatic NAT Traversal (Magicsock):** STUN-like UDP hole punching traverses residential routers and most CGNAT cellular networks directly peer-to-peer with minimal latency.
- **Seamless DERP Fallback:** When symmetric NATs or strict corporate firewalls block direct UDP, Tailscale automatically relays encrypted WireGuard packets over HTTPS/443 DERP servers and continuously probes to upgrade back to direct P2P.
- **Local vs. Remote Optimization:** When desktop and phone share the same LAN, Tailscale discovers local RFC 1918 / link-local endpoints and routes packets directly over Wi-Fi without leaving the local router. Synkro also supports optional direct LAN IP/mDNS endpoints if the user temporarily disables Tailscale.
- **Android `VpnService` Considerations:**
  - Android permits only **one** active `VpnService` at a time. Users running another VPN simultaneously cannot use the Tailscale Android app concurrently; this constraint is documented clearly.
  - Enable **Always-On VPN** for Tailscale (without "Block connections without VPN" unless desired) and exempt both **Tailscale** and **Synkro** from Android battery optimization (Doze) to prevent stale UDP NAT mappings.

### 2.2 Multi-Protocol Communication Selection Matrix

No single protocol is optimal for every workload. Synkro separates traffic into three purpose-built channels, all protected by **application-layer TLS 1.3 with SPKI certificate pinning** (defense-in-depth on top of WireGuard):

| Traffic Class | Selected Protocol | Port | Why This Protocol? | Rejected Alternatives & Why |
| :--- | :--- | :--- | :--- | :--- |
| **Control Plane, CRUD, Auth, Capabilities, File Transfers** | **HTTPS/1.1+2 REST** (`/api/v1/*`) | `8443/tcp` | Stateless, cacheable, standard HTTP `Range` (206) for resumable downloads, chunked `PATCH` for resumable uploads, native OpenAPI 3.1 contract validation. | gRPC (heavier Android binary size, awkward resumable binary file streaming); raw TCP (reinvents framing/status codes). |
| **Real-Time Events, Telemetry & Command Streaming** | **WSS WebSocket** (`/ws/v1/events`) | `8443/tcp` | Full-duplex, low overhead, shares `:8443` TLS listener, supports structured JSON event envelopes with monotonic `seq` numbers for reconnect replay and bidirectional `command.cancel` / heartbeat. | HTTP polling (wastes battery/bandwidth); SSE (unidirectional, cannot carry client acks/subscriptions/cancel frames). |
| **Live Screen Video & Remote Input** | **Dedicated TLS 1.3 Binary TCP (`SBSP/1`)** | `8444/tcp` | On Tailscale P2P, TCP runs over WireGuard UDP (avoiding TCP-over-TCP); works seamlessly over DERP fallback; zero heavy `libwebrtc` native dependency (~30 MB+); exact NAL-unit framing + tiny 16–32 byte input packets with `TCP_NODELAY` and server-side congestion frame dropping. | **WebRTC:** Duplicates NAT traversal/encryption already done by Tailscale, massive Android NDK/JNI build burden, brittle ICE transitions across Tailscale TUN. **JSON WebSocket:** Base64/JSON serialization overhead and head-of-line interference with control events. **Raw UDP:** Fails silently on some networks without building custom FEC/congestion control (future optional `quic` transport reserved in contract). |

### 2.3 Connection Lifecycle & Recovery

1. **Discovery & Target Resolution:** Desktop stores a per-device profile containing `{ device_id, tailscale_dns_name, last_tailscale_ip, optional_lan_ip, spki_sha256_pin, client_id }`. On connect, it prefers LAN (if reachable and enabled) → Tailscale MagicDNS/IPv4 (`100.x.y.z`).
2. **Android Server Binding:** Ktor binds `0.0.0.0:8443` (or optionally restricts to the Tailscale `tun0` + `wlan0` interfaces via user setting "Bind Tailscale/LAN only — disallow cellular public bind").
3. **WebSocket Reconnect & Replay:**
   - Heartbeat: Client sends `ping` every 15s (configurable to 30s on cellular); server responds with `pong` within 5s.
   - Disconnect detection triggers exponential backoff: `1s → 2s → 4s → 8s → 16s → 30s` (±20% random jitter).
   - On reconnect, client sends `resume_from_seq` in the initial `auth` frame. Server replays missed events from a 500-event in-memory ring buffer; if `resume_from_seq` is older than buffer head, server emits `sync.required` instructing client to re-fetch snapshots via REST.
4. **Stream Recovery:**
   - Dedicated `SBSP/1` stream tracks frame timestamps and keepalives (5s timeout).
   - On stall or congestion (`sendBuffer` backlog > threshold), server drops non-keyframe P-frames cleanly and triggers an immediate encoder IDR sync frame (`PARAMETER_KEY_REQUEST_SYNC_FRAME`) once the socket drains.
   - If the stream socket drops, client calls `POST /api/v1/stream/sessions` to renegotiate seamlessly (instant in Shizuku mode; displays consent prompt status in `MediaProjection` fallback mode).

---

## 3. Android Server Architecture (`server/android/`)

### 3.1 Layered Modular Architecture

```text
server/android/
├── app/                      # Android entry point, Application, Compose UI, DI wiring
├── core-server/              # Ktor CIO embedded HTTPS/WSS server, TLS keystore, Auth/JWT middleware
├── core-events/              # EventBus, monotonic seq generator, 500-event ring buffer, audit logger
├── core-privileges/          # Shizuku Binder lifecycle manager, CapabilityRegistry, PermissionMonitor
├── feature-screen/           # ScreenEngine interface, SBSP/1 TCP/TLS server, ShizukuScrcpyAdapter, MediaProjectionAdapter
├── feature-notifications/    # SynkroNotificationListenerService, RemoteInput executor, icon cache
├── feature-sms/              # SMS ContentResolver repository, SmsManager sender, BroadcastReceivers
├── feature-commands/         # CommandPolicyEngine, Allowlist registry, Shizuku process runner, timeout watchdog
├── feature-location/         # LocationEngine interface, FrameworkLocationEngine, optional GmsLocationEngine, LocationFgs
├── feature-files/            # StorageRootManager (AllFiles + SAF), ResumableUploadStore, Range download streamer
├── feature-connectivity/     # NetworkCallback monitor, Tailscale TUN detector, optional Shizuku radio controller
└── feature-battery/          # BatteryReceiver, ThresholdAlertEngine, SynkroPowerSaverController
```

### 3.2 Dual-Mode Screen Streaming Engine (`feature-screen`)

Both capture backends implement one strict Kotlin interface:

```text
interface ScreenEngine {
    val mode: StreamBackendMode // SHIZUKU_SCRCPY | MEDIA_PROJECTION_ACCESSIBILITY
    fun capabilities(): ScreenCapabilities
    suspend fun startSession(config: StreamConfig, frameSink: SbspFrameSink): ScreenSessionHandle
    suspend fun reconfigure(sessionId: String, patch: StreamConfigPatch)
    suspend fun injectInput(packet: SbspInputPacket): InputResult
    suspend fun requestKeyframe()
    suspend fun stopSession(sessionId: String)
}
```

#### Primary Mode: `ShizukuScrcpyAdapter`
1. Verifies Shizuku binder is alive and authorized (`Shizuku.checkSelfPermission() == GRANTED`).
2. Extracts bundled, SHA-256-verified `scrcpy-server` 3.x JAR to app cache (`/data/local/tmp` or app-readable path accessible by `shell` `uid 2000` via Shizuku `UserService`).
3. Spawns `app_process` running `com.genymobile.scrcpy.Server` via a Shizuku `UserService` bound process with configured `max_size`, `video_bit_rate`, `max_fps`, `video_codec`, `stay_awake`, `power_off_on_close=false`, `tunnel_forward=true`.
4. Connects locally to `localabstract:scrcpy_<scid>` (video socket + control socket).
5. **Bridge Translation:**
   - Demuxes scrcpy raw codec metadata + framed NAL units → wraps into versioned `SBSP/1` `VIDEO_CONFIG` and `VIDEO_FRAME` packets → writes to TLS `:8444`.
   - Reads `SBSP/1` input packets (`TOUCH`, `KEY`, `SCROLL`, `TEXT`, `CLIPBOARD`, `DISPLAY_POWER`) → translates into scrcpy 3.x binary control messages → writes to scrcpy control socket.
   - **Critical Benefit:** When scrcpy updates its internal private protocol in future Android 16/17 releases, **only `ShizukuScrcpyAdapter` changes**; the Desktop Client and `SBSP/1` contract remain 100% untouched!

#### Fallback Mode: `MediaProjectionAdapter`
1. Triggered only when Shizuku is unavailable and the user chooses fallback mode.
2. Emits a high-priority local notification / launches `ConsentActivity` on-device to invoke `MediaProjectionManager.createScreenCaptureIntent()`. Returns `202 Accepted` (`state: "awaiting_device_consent"`) on session creation and notifies desktop via `stream.state_changed` once approved or denied.
3. Starts `ScreenCaptureForegroundService` (`foregroundServiceType="mediaProjection"`), obtains `MediaProjection`, creates `VirtualDisplay`, pipes surface to hardware `MediaCodec` (`KEY_LATENCY=0`, zero B-frames, low-latency H.264), and frames output NAL units directly into `SBSP/1`.
4. Routes `TOUCH` and `GLOBAL_ACTION` input packets to `SynkroAccessibilityService` (`dispatchGesture()` / `performGlobalAction()`). Rejects unsupported raw keycode packets cleanly with capability flags so desktop UI adapts automatically.

### 3.3 Android Service & Lifecycle Management
- **`SynkroCoreService` (`foregroundServiceType="specialUse"`):** Owns Ktor server (`:8443`), EventBus, CapabilityRegistry, Battery/Connectivity monitors, and `WorkManager` heartbeat registration. Displays persistent notification showing server status, connected desktop count, active features, and a direct **"Stop Server"** kill-switch action.
- **`SynkroLocationService` (`foregroundServiceType="location"`):** Started *only* while periodic location tracking is active; immediately stopped when tracking is disabled, displaying an independent "Pause Location" action.
- **`SynkroCaptureService` (`foregroundServiceType="mediaProjection"`):** Started *only* during active Fallback `MediaProjection` sessions; immediately stopped when the stream ends.
- **`SynkroBootReceiver` (`BOOT_COMPLETED`):** If owner enabled "Auto-start server on boot", launches `SynkroCoreService` (`specialUse` — permitted on Android 15) and enqueues `WorkManager` health watchdog. Never attempts to start `location` or `mediaProjection` FGS on boot.

---

## 4. Desktop Client Architecture (`client/desktop/`)

### 4.1 Hybrid Tauri v2 + Native Video Viewport Architecture

To deliver a rich cross-platform dashboard **without** suffering Linux WebKitGTK's broken/missing WebCodecs and Wayland DMABUF bugs, the desktop client splits responsibilities cleanly between the Tauri WebView and a native Rust video/input engine:

```text
client/desktop/
├── src-tauri/                     # Rust backend & native subsystems
│   ├── src/
│   │   ├── main.rs / lib.rs       # Tauri v2 command registry & app lifecycle
│   │   ├── net/                   # reqwest + rustls (SPKI pin), tokio-tungstenite WSS, reconnect loop
│   │   ├── auth/                  # Ed25519 keypair, OS keychain (keyring crate), pairing, token refresh
│   │   ├── sync/                  # Device profiles, event dispatcher, state cache
│   │   ├── transfer/              # Resumable chunked file upload/download queue + SHA-256 verification
│   │   ├── stream/                # SBSP/1 TLS client, packet framer, congestion/RTT stats
│   │   ├── decoder/               # ffmpeg-next (libavcodec: VA-API Linux / D3D11VA Win / sw fallback)
│   │   └── viewport/              # Native winit + wgpu mirror window (NV12->RGB WGSL shader, HiDPI input)
│   └── Cargo.toml
└── src/                           # React 19 + TypeScript + Tailwind UI (Management Dashboard)
    ├── features/
    │   ├── devices/               # Device switcher, QR/code pairing wizard, transport health badge
    │   ├── screen-controls/       # Launch/configure mirror window, codec/FPS/bitrate/rotation presets
    │   ├── notifications/         # Live notification center, dismiss, inline reply composer
    │   ├── sms/                   # Virtualized conversation list, chat thread, dual-SIM send + status
    │   ├── files/                 # Dual-pane / tree file explorer, drag-drop upload, resumable transfer drawer
    │   ├── location/              # MapLibre GL + OpenStreetMap viewer, breadcrumb trail, interval controls
    │   ├── console/               # xterm.js streaming command runner + safe preset diagnostics
    │   └── telemetry/             # Battery gauge, thermal/low-battery alert rules, connectivity panel
    └── contracts/                 # Generated TypeScript types strictly from shared/schemas & openapi.yaml
```

### 4.2 Low-Latency Native Video Pipeline (Rust `stream` → `decoder` → `viewport`)

```mermaid
flowchart LR
    Net["Tokio TLS Socket :8444\n(SBSP/1 Reader Task)"] -->|"bounded(2) channel\n(drop stale P-frames)"| Dec["Decoder Thread\n(libavcodec: VA-API /\nD3D11VA / Software)"]
    Dec -->|"bounded(1) latest-frame\nNV12 buffer (<1ms DMA)"| GPU["wgpu Render Thread\n(R8Unorm Y + RG8Unorm UV\nWGSL BT.709 Shader)"]
    GPU --> Win["Native winit Window\n(X11 / Wayland / Win32)"]
    Win -->|"Mouse / Wheel / Key /\nTouch events"| Inp["SBSP/1 Input Writer\n(TCP_NODELAY)"]
    Inp --> Net
```

- **Zero WebView Involvement in Video Hot Path:** Decoded video frames never cross Tauri's IPC/JSON bridge and never depend on WebKitGTK/GStreamer or WebView2 codecs.
- **Deterministic Latency Bounds:** Bounded channels (`capacity=2` compressed, `capacity=1` decoded latest-frame overwrite) guarantee the renderer always presents the freshest frame instead of accumulating buffer lag.
- **Hardware Decode with Graceful Fallback:** Probes `AV_HWDEVICE_TYPE_D3D11VA` (Windows) or `AV_HWDEVICE_TYPE_VAAPI` (Linux), automatically falling back to multi-slice software `h264`/`hevc` decoding if GPU drivers are misconfigured — displaying decoder mode (`HW: VA-API`, `HW: D3D11VA`, or `SW: CPU`) in the mirror HUD.
- **Input Coordinate Transform:** Viewport maintains aspect-ratio letterboxing geometry and rotation metadata (`0°/90°/180°/270°`), mapping physical cursor coordinates cleanly to normalized Android display coordinates (`0..video_width`, `0..video_height`).

---

## 5. Monorepo Independence & Boundary Rules

| Boundary | Rule |
| :--- | :--- |
| **Build Systems** | `server/android/` uses Gradle (Kotlin DSL); `client/desktop/` uses Cargo + pnpm/Vite. Neither invokes the other's build tool. |
| **Dependencies** | Zero shared runtime libraries. Only contract specs (`shared/contracts/openapi.yaml`, `shared/schemas/*.schema.json`, `shared/protocols/STREAM_BINARY_PROTOCOL.md`) are shared. |
| **Code Generation** | Each app optionally generates its own DTOs/validators from `shared/schemas/` and `openapi.yaml` during its own build, verifying parity via contract tests. |
| **Deployability** | Android server ships as a signed `.apk`; Desktop client ships as Linux AppImage/`.deb`/`.rpm` and Windows `.msi`/`.exe`. Minor contract versions remain backward-compatible so server and client can upgrade independently. |
