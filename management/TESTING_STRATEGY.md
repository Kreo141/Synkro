# Synkro — Testing, Contract Verification & Integration Strategy

## 1. Testing Pyramid & Ownership

Because the Android Server and Desktop Client are developed by independent agents, **Contract Tests** are the primary safeguard against integration drift before Phase 4.

| Test Layer | Owner | Runs In CI? | Purpose |
| :--- | :--- | :--- | :--- |
| **1. Schema & Spec Lint** | Shared | Every PR | Validate `openapi.yaml` (OpenAPI 3.1), all `shared/schemas/*.schema.json`, and golden `SBSP/1` binary fixtures. |
| **2. Unit Tests** | Server / Client independently | Every PR | Pure logic: crypto/SPKI pinning, JWT rotation, path canonicalization, command policy engine, coordinate mapping, `SBSP/1` binary serializer/deserializer, retry/backoff state machines. |
| **3. Contract Tests (Isolated)** | Server / Client independently | Every PR | **Server:** Ktor `testApplication` verifies every route's response JSON against `shared/schemas/*.schema.json` and `openapi.yaml`. **Client:** Rust `wiremock` + mock WS + mock `SBSP/1` server replays golden fixtures to verify deserialization, error handling, and stream decoding. |
| **4. Live Integration Tests (Phase 4)** | QA / Integration Harness | Per Milestone Gate (IG-1..IG-5) | Real Desktop Client core communicating with real Android Server over Tailscale/LAN across all 9 integration dimensions. |
| **5. Compatibility, Security & Soak** | QA / Release | Pre-Release (M6) | Android 10–15 + OEM matrix, Linux/Windows GPU matrix, TLS/auth negative security tests, 12h/24h battery & memory soak tests. |

---

## 2. Mandatory Integration Test Matrix (Phase 4)

No feature may be declared complete until its corresponding Phase 4 integration test passes against a physical Android device over Tailscale:

| Area | Test Scenarios | Pass Criteria |
| :--- | :--- | :--- |
| **API Compatibility** | Validate every REST endpoint response, pagination cursor, status code, `X-Request-Id`, and `ErrorEnvelope` against `openapi.yaml`. | 100% schema conformance; unknown extra fields ignored gracefully. |
| **WebSocket Compatibility** | Auth handshake, `4001` unauth timeout, `ping`/`pong` RTT, topic filtering, in-place JWT refresh, `resume_from_seq` replay after drop, `sync.required` on >500-event gap. | Zero missed events within 500-event window; clean snapshot recovery beyond window. |
| **Authentication & Security** | Pairing happy path, wrong code lockout (5 tries → `429`), expired code (`410`), TLS 1.2 rejection, wrong SPKI pin rejection, rotated refresh token reuse → family revoke, live client revocation kills open WS + SBSP sockets. | 100% security assertions pass; zero token leaks in logcat/client logs. |
| **Screen Streaming** | Shizuku `scrcpy-server` 3.x start/stop/reconfigure (`480p`/`720p`/`1080p`, 15/30/60 FPS, H.264/H.265), portrait↔landscape rotation, screen-off toggle, `FLAG_SECURE` app display, Fallback `MediaProjection` consent accept/deny/timeout. | Glass-to-glass ≤ 80 ms on LAN/P2P; zero crashes on rotation or `FLAG_SECURE`; screen power always restored on stop. |
| **Remote Input** | Tap, long-press, swipe/scroll, multi-touch, UTF-8 text, modifier keys (Ctrl+C/V), navigation global actions in Shizuku mode; gesture + global actions + graceful keycode-unsupported feedback in Fallback mode. | Coordinate accuracy ≤ ±2 px on 100% & 150%/200% HiDPI monitors; rotation race frames safely discarded. |
| **File Transfers** | Directory browse, mkdir, move, delete, `Android/data` restricted flag, path traversal (`../` & symlink) rejection, 1 GB download with mid-transfer network drop (`Range` resume), 1 GB upload with mid-transfer drop (`PATCH` offset resume + `409` offset mismatch recovery). | 100% SHA-256 match post-resume; server heap stays <32 MB during 1 GB streaming. |
| **Notifications, SMS, Location, Commands, Battery** | Live notification post/dismiss/`RemoteInput` reply; dual-SIM SMS send + idempotency duplicate check + `SENT`/`DELIVERED` transitions; location fix + periodic notification pause; `logcat` streaming + cancel + arbitrary shell disabled by default; low-battery threshold alert + Synkro FPS cap. | All functional acceptance criteria in `docs/REQUIREMENTS.md` pass cleanly. |
| **Connection Recovery (Chaos)** | Toggle phone Wi-Fi off (handoff to 5G Tailscale), enable Airplane Mode for 15s then disable, force Tailscale DERP fallback (block UDP), reboot phone and verify `specialUse` FGS recovery (and clear `shizuku_active: false` reporting). | Auto-reconnect succeeds within 10s of network restoration; clear UI status after reboot. |
| **Version Compatibility** | Client `1.0.0` against Server `1.1.0` (extra optional fields + new WS event type); Client `2.0.0` against Server `1.0.0` (`426 INVALID_PROTOCOL_VERSION`). | Forward-compatible minor versions succeed without error; major mismatch rejected cleanly. |

---

## 3. Target Device & OS Verification Matrix (M6)

### Android Matrix
| Tier | Target | Focus |
| :--- | :--- | :--- |
| **API 29 (Android 10)** | Emulator + Physical (if available) | Legacy storage, USB-started Shizuku, `WifiManager` deprecation behavior |
| **API 31–32 (Android 12/12L)** | Emulator / Physical | `MANAGE_EXTERNAL_STORAGE`, Wireless Debugging Shizuku, two-step background location |
| **API 33 (Android 13)** | Emulator / Physical | `POST_NOTIFICATIONS`, sideload Restricted Settings introduction |
| **API 34 (Android 14)** | Physical (Pixel / AOSP) | Typed FGS (`specialUse`, `location`, `mediaProjection`), single-use `MediaProjection` consent, `Android/data` seal |
| **API 35 (Android 15)** | Physical (Pixel + Samsung One UI + Xiaomi HyperOS) | `specialUse` on `BOOT_COMPLETED`, avoiding `dataSync` 6h cap, Xiaomi `INJECT_EVENTS` Security Setting, sensitive OTP notification redaction |

### Desktop Matrix
- **Linux:** Ubuntu 24.04 (Wayland & X11), Fedora/Arch — Intel VA-API, AMD VA-API, NVIDIA (plus forced software fallback mode).
- **Windows:** Windows 10 22H2 & Windows 11 24H2 — D3D11VA hardware decode (Intel/AMD/NVIDIA) + software fallback + HiDPI scaling (100%, 150%, 200%).

---

## 4. Soak & Resource Benchmarks
- **12-Hour Idle Battery Soak (Android):** Server running over Tailscale with screen off, no stream, no periodic GPS → assert drain ≤ 1.5%/hr via `adb shell dumpsys batterystats`.
- **60-Minute Continuous Stream Soak (Both Ends):** 1080p30 H.264 stream over Tailscale → assert flat RSS memory curve (no leak), Android idle/active RSS ≤ 140 MB, Desktop RSS ≤ 250 MB, zero dropped audio/control channels.
- **24-Hour Stability Soak:** Periodic Wi-Fi/5G toggles, hourly file transfers, continuous notifications → assert zero ANRs, zero unhandled exceptions, and valid `specialUse` FGS continuity.
