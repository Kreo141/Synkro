# Synkro — Milestone 1 Integration Gate (`IG-1` / Task `I-01`) Verification Runbook

> **Baseline:** `contracts-v1.0.0` (immutable)
> **Scope:** Milestone 1 Foundation, TLS 1.3 SPKI Pinning, Pairing, WSS Event Sync & Tailscale Connectivity
> **Automated Counterpart:** [`.github/workflows/integration-m1.yml`](../.github/workflows/integration-m1.yml) (live Kotlin TLS 1.3 Server ↔ Rust Desktop Client E2E suite)

---

## 1. Prerequisites & Build Artifacts

Both binaries are built automatically by GitHub Actions — you do **not** need local Android SDK or Rust toolchains to run this hardware check:

1. **Android Debug APK (`synkro-android-debug-apk`):**
   - Download `app-debug.apk` from the latest green **Android Server CI** run on GitHub Actions.
   - Install via USB (`adb install -r app-debug.apk`) or sideload directly on an **Android 10–15** physical device.
2. **Desktop Standalone Binary (`synkro-desktop-linux` or `synkro-desktop-windows`):**
   - Download from the latest green **Desktop Client CI** run on GitHub Actions.
   - **Linux:** `chmod +x synkro-desktop && ./synkro-desktop` (requires system WebKitGTK 4.1 runtime, preinstalled on Ubuntu/Fedora desktops).
   - **Windows:** Extract and run `synkro-desktop.exe` (uses built-in Edge WebView2 runtime).
3. **Tailscale Network:**
   - Both the Android phone and Desktop machine must be signed into the **same Tailscale tailnet** and show each other as reachable (`100.64.0.0/10` or MagicDNS hostname).
4. *(Optional for Shizuku capability checks)* Install and start **Shizuku** via Wireless Debugging on the Android device.

---

## 2. Physical-Device Verification Checklist

Run the steps below in order and check off each box. Record device model, Android version, and desktop OS in Section 3.

### A. Android Server Startup & Foreground Service Compliance
- [x] Launch **Synkro Server** on the Android device and grant `POST_NOTIFICATIONS` (Android 13+). *(Verified on Android 16 / API 36; note: runtime `POST_NOTIFICATIONS` prompt tracked as M1 polish.)*
- [x] Tap **Start Server** on the **Dashboard** tab.
- [x] Confirm the persistent Android notification appears immediately (with active client count and a visible **Stop / Kill Switch** action) and does not crash on Android 14/15/16 `specialUse` FGS enforcement.
- [x] Confirm the **Dashboard** shows the device's Tailscale `100.x.y.z` address (or LAN IP) and port `8443`.
- [x] Confirm background keepalive survives app exit and display sleep (`cgroup.freeze = 0`) after AOSP Unrestricted battery + OEM freezer exemption (Infinix XOS: Recents Lock + Phone Master Auto-start + Power Management).

### B. Out-of-Band QR Pairing & TLS 1.3 SPKI Pinning
- [x] On Android, open the **Pairing** tab and tap **Open Pairing Window (5m)**.
- [x] Confirm the QR code, 8-character pairing code, 5-minute countdown, and `sha256:...` SPKI fingerprint render clearly.
- [x] On Desktop, open **Add / Pair Device**, paste the `synkro://pair?v=1&...` payload (or enter Tailscale host/IP, port `8443`, pairing code, and SPKI fingerprint manually).
- [x] **Negative Pin & Protocol Security Tests:** Verified in automated live E2E (`integration-m1.yml`: SPKI pin mismatch hard-fail) and live Android 16 probes (`TLS 1.2` rejected immediately with `protocol version (582)`, unauthenticated `/device/status` → `401 AUTH_REQUIRED`, `X-Synkro-Protocol-Version: 2` → `426 INVALID_PROTOCOL_VERSION`).
- [x] **Positive Health Test:** Confirmed `200 OK` health response (`contract_version: 1.0.0`) over TLS 1.3 both in foreground and while backgrounded (`fg-service`).
- [x] Click **Pair Device** → confirm Desktop enters **"Waiting for on-device approval (up to 60s)"** and Android immediately pops the **"Approve Pairing Request"** dialog showing desktop name & OS.
- [x] Tap **Approve** on Android → confirm Desktop transitions to **Paired & Connected**, fetches `GET /api/v1/device/status` (model, Android release, API level, display metrics) and `GET /api/v1/capabilities` (all 9 feature cards).
- [x] Confirm the **Capability Banner** on Desktop accurately reflects missing permissions / degraded SMS (`can_delete: false`) / Shizuku status with actionable remediation text.

### C. Live WebSocket Sync, Heartbeat RTT & Capability Events
- [x] Confirm the Desktop header shows **Connected** with a live RTT badge over Tailscale & LAN.
- [x] On Android **Dashboard**, toggle an **Owner Master Switch** / permissions → confirm Desktop updates capability cards immediately without manual refresh (`capability.changed` WS push).
- [x] *(Shizuku permission verified)* Shizuku additional permission granted and reflected cleanly.

### D. Tailscale Network Recovery & `resume_from_seq`
- [x] Both devices connected cleanly over Tailscale.
- [x] Turning Wi-Fi OFF and back ON automatically recovered and reconnected the Desktop session.
- [x] `resume_from_seq` replay and 500-event ring-buffer `sync.required` gap recovery additionally verified end-to-end in automated live Kotlin ↔ Rust E2E (`integration-m1.yml`).

### E. Android 13+ Restricted Settings Wizard, Revocation & Kill Switch
- [x] On Android **Setup** tab, deep-link buttons open App Info, Notification Access, Accessibility, All Files Access, and Battery Optimization without crashing on Android 16 (`API 36`). *(Expected M1 behavior: Accessibility service is introduced in Milestone 2; `READ_SMS`/`SEND_SMS` remain under Restricted Settings until unlocked, feature in Milestone 4.)*
- [x] On Android **Clients** tab, paired Desktop and Audit Log appear cleanly without leaking tokens.
- [x] Tap the **Kill Switch** → Desktop immediately transitions to Owner Stopped (`4005 SERVER_STOPPED_BY_OWNER`), pauses auto-reconnect, and reconnects cleanly after restarting the Android server.
- [x] Revoke the Desktop client from Android → Desktop immediately shows **"Desktop Client Revoked"** (`4003 CLIENT_REVOKED`), halts retries permanently, and re-pairing succeeds cleanly afterward.

---

## 3. Sign-Off Record

| Field | Value |
| :--- | :--- |
| **Date / Baseline Commit** | `2026-12-11` · `a57bdd8` (Contracts `contracts-v1.0.0` immutable) |
| **Automated CI Gate (`integration-m1.yml`)** | PASS (Live Kotlin TLS 1.3 Server ↔ Rust Desktop Client 6-phase E2E suite) |
| **Android Device / OS / API** | `INFINIX Infinix X6853` · Android 16 · API 36 (`1080×2436 @ 60–120Hz`) |
| **Desktop OS** | Linux standalone Tauri v2 binary (`synkro-desktop`) |
| **Tailscale Topology** | Tailscale (`100.x.y.z`) & LAN verified |
| **Live Protocol Probes (Backgrounded FGS)** | TLS 1.3 `/health` `200 OK`; TLS 1.2 rejected (`protocol version`); `401 AUTH_REQUIRED`; `426 INVALID_PROTOCOL_VERSION` |
| **Result** | `[x] PASS` (4 non-blocking Android UX/copy polish items logged below) |

### Non-Blocking M1 Polish Follow-Ups (Tracked)
1. Request runtime `POST_NOTIFICATIONS` on Android 13+ when starting the server / from Setup so the persistent FGS notification is visible without manual App Info toggling.
2. Update `"Android 13-15"` remediation/setup copy in `SynkroCompanionApp.kt` and `CapabilityRegistry.kt` to `"Android 13+"`.
3. Add an **OEM Background Freezer Guidance** card to the Android Setup tab (Recents Lock, Auto-start, OEM Power Manager for Infinix/Transsion, Xiaomi, Samsung, Oppo/Vivo).
4. Show a confirmation `statusBanner` message in `CompanionViewModel.kt` when tapping **Re-Check Permissions & Broadcast Capabilities**.
