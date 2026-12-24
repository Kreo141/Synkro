# Synkro — Final Physical Hardware Test & Onboarding Runbook

All software implementation milestones (**M0–M5** + **M6 automated security sweep, live Kotlin ↔ Rust pinned TLS 1.3 E2E suite, and release packaging CI**) are complete and verified in automated tests.

This runbook consolidates **every physical-device and real-hardware test** to run during your final verification pass before tagging `v1.0.0`, along with the end-user onboarding steps for **Tailscale**, **Shizuku**, and **Android 13–16 Restricted Settings**.

---

## 1. User Onboarding & Device Preparation

### 1.1 Tailscale Private Mesh Network
1. Install **Tailscale** on both your Android phone and Linux/Windows desktop and sign into the same private tailnet.
2. Confirm both devices show `Connected` and have `100.64.0.0/10` Tailscale IPs.
3. Ensure Tailscale ACLs allow TCP `:8443` (HTTPS/WSS control plane) and TCP `:8444` (SBSP/1 binary video/input plane) between your desktop and phone. Never expose `:8443` or `:8444` to the public internet.

### 1.2 Shizuku Setup (Recommended Full-Privilege Mode)
1. Install **Shizuku** on Android.
2. Enable **Developer Options → Wireless Debugging** on Android.
3. Inside Shizuku, tap **Pairing** and complete Wireless Debugging pairing, then tap **Start**.
4. Open **Synkro** on Android and grant Shizuku authorization when prompted.
5. Verify the Synkro Dashboard shows **Shizuku Active** (`uid=2000`).

### 1.3 Android 13–16 Restricted Settings (Required for Sideloaded APK)
When installing the Synkro APK outside the Play Store, Android 13+ locks Notification Listener, Accessibility Service, and SMS runtime permissions behind Restricted Settings:
1. Open **Settings → Apps → See all apps → Synkro**.
2. Tap the **⋮ (three-dot menu)** in the top-right corner → **Allow restricted settings** (confirm with biometric/PIN).
3. Return to Synkro's **Setup** tab and grant:
   - **Notifications** (`POST_NOTIFICATIONS`) + **Notification Access** (`SynkroNotificationListenerService`)
   - **SMS** (`READ_SMS`, `SEND_SMS`, `RECEIVE_SMS`, `READ_PHONE_STATE`) & optional **Contacts** (`READ_CONTACTS`)
   - **Location** (`ACCESS_FINE_LOCATION` + `ACCESS_BACKGROUND_LOCATION` if using periodic tracking)
   - **All Files Access** (`MANAGE_EXTERNAL_STORAGE`) for full shared-storage browsing
   - **Battery Optimization Exemption** (`Ignore battery optimizations`) + OEM background-freezer whitelist (Samsung Sleeping Apps, Xiaomi Autostart/No Restrictions, Infinix/Transsion Background Freeze)
   - *(Optional, MediaProjection fallback only)* **Accessibility → Synkro Remote Input**

---

## 2. Final Physical Verification Checklist

Run the checks below in order on your physical Android phone(s) and Desktop (Linux and/or Windows).

### Gate IG-2 — Screen Streaming & Input Control (`I-02`)
*(Detailed timing procedure in [IG2_VERIFICATION_RUNBOOK.md](IG2_VERIFICATION_RUNBOOK.md))*
- [ ] **Shizuku + scrcpy mode:** Launch Native Mirror (H.264 & H.265), verify smooth rendering, crisp colors, touch/drag accuracy (±2 px), scroll wheel, full keyboard + UTF-8 text, `Alt+*` navigation shortcuts, and bi-directional clipboard sync.
- [ ] **Live Quality `PATCH` & Rotation:** Change resolution/FPS/bitrate live without restarting; rotate device portrait ↔ landscape and verify automatic window resize and accurate touch coordinates.
- [ ] **Physical Screen-Off (`S-09`):** Toggle **Turn Phone Screen Off** while mirroring; verify phone display turns off and **reliably turns back on** when stopping mirror or force-killing the desktop window.
- [ ] **MediaProjection Fallback (`S-10` / `S-11`):** Switch mode to `MediaProjection`, verify desktop waits in `awaiting_device_consent`, approve on-device prompt within 60s, verify live video + Accessibility gestures/navigation/best-effort text.
- [ ] **`FLAG_SECURE` Boundary:** Open a banking app or incognito tab and verify protected content renders black (Synkro never bypasses Android security boundaries).
- [ ] **Latency & 60-Minute Soak:** Measure P2P glass-to-glass latency (target ≤ 80 ms on LAN/Tailscale P2P) and run a 60-minute continuous stream checking for stable RAM/FPS and zero memory leaks.

### Gate IG-3 — Notifications, Battery Protection & Connectivity (`I-03`)
- [ ] **Live Notification Sync:** Trigger a chat/test notification on Android; verify it appears in Desktop **Notifications** within 1 second with the app icon.
- [ ] **Inline `RemoteInput` Reply & Dismiss:** Send an inline reply from Desktop and confirm it delivers on Android; dismiss a single notification and verify it clears on Android; test **Dismiss All** and confirm ongoing/pinned notifications remain intact.
- [ ] **Android 15+ Sensitive Notification Handling:** Verify OTP/2FA notifications show the redacted/sensitive indicator cleanly if Android restricts sensitive content.
- [ ] **Battery Telemetry & Power-Saver Hooks:** Confirm live battery %, charging state, temperature, and voltage match the phone. Lower thresholds temporarily in Desktop **Battery & Connectivity** (`PUT /battery/config`) to trigger a dismissible low-battery/thermal alert and confirm it does **not** lock or block device operation.
- [ ] **Connectivity & Sole-Radio Safety Guard:** Verify Tailscale IP, Wi-Fi SSID/RSSI, and Cellular status update live on Wi-Fi ↔ 5G switch. Confirm toggling off the **only** active radio fails safely with `409 RADIO_SAFETY_BLOCKED` unless explicitly forced.
- [ ] **12-Hour Idle / Doze Drain Test:** Leave Synkro server running idle with Tailscale connected for 12 hours; verify battery drain ≤ 1.5%/hr and instant WSS reconnection afterward.

### Gate IG-4 — SMS Management & Transparent Location Monitoring (`I-04`)
- [ ] **Physical SIM SMS Inbox & Dual-SIM:** Open Desktop **SMS Inbox**, verify conversations and messages load with pagination and SIM selector shows active carrier subscription(s).
- [ ] **Idempotent SMS Send & Delivery Status:** Send an SMS to another phone; verify status transitions (`queued` → `sending` → `sent` → `delivered`) and confirm an inbound reply pushes live over WSS (`sms.received`).
- [ ] **Read-Only OS Boundary:** Confirm Desktop UI clearly notes that delete/mark-read are unsupported without Default SMS role and never offers broken delete buttons.
- [ ] **On-Demand & Periodic Location (`S-17` / `C-14`):** Open Desktop **Location Map**, verify OpenStreetMap tiles load in MapLibre GL, tap **Get Current Location** and confirm pin + geodesic accuracy circle match reality.
- [ ] **Transparent Notification & One-Tap Pause:** Enable periodic tracking (`60s` or `300s`), confirm Android displays the persistent **`SynkroLocationService`** notification, verify breadcrumb trail populates in history, then tap **Pause Location** directly from the Android notification shade and verify Desktop immediately shows the owner-paused state banner.

### Gate IG-5 — Resumable File Management & Remote Debugging Console (`I-05`)
- [ ] **Storage Roots & OS-Restricted Folders:** Open Desktop **File Explorer**, verify Internal Storage root capacity bar and `all_files` (or `saf`) badge, navigate to `/Android`, and verify `data` / `obb` show the **OS Restricted** badge and cannot be opened or modified.
- [ ] **1 GB Interrupted Upload & Resume:** Upload a ~1 GB test file; mid-transfer toggle Wi-Fi off/on (or click **Pause** then **Resume**); confirm the transfer resumes from the server offset and completes with **100% SHA-256 match** (verify via the **SHA-256** button on the uploaded file).
- [ ] **1 GB Interrupted Download & Resume:** Download a ~1 GB file from Android; pause/drop network mid-transfer and resume; confirm `.part` resumes via RFC 9110 `206 Partial Content`, atomically renames on completion, and matches `sha256sum` 100%.
- [ ] **Remote Debugging Console (`S-20` / `C-17`):** Open Desktop **Remote Console**, verify 3-tier policy badges (`Read-Only: ON`, `Mutating: OFF`, `Arbitrary Shell: OFF`).
- [ ] **Live Shizuku `logcat` Streaming & Cancellation:** Run `logcat_tail` with **Stream over WSS** enabled; verify live lines stream into `xterm.js`; click **Cancel Job** and verify termination (`canceled`) + on-device Audit Log entry in the Android app.
- [ ] **Arbitrary Shell Policy Gate:** Verify Raw Shell input is blocked by default (`403 COMMAND_POLICY_DISABLED`), then toggle **Arbitrary Shell** ON in the Android app's Owner Switches, run a benign command (e.g., `uname -a`), and toggle it back OFF.

### Gate M6 — Compatibility Matrix & 24-Hour Soak (`I-07`, `I-08`)
- [ ] **Multi-Device / OS Matrix:** Test across available Android versions (API 29–36; AOSP/Pixel, Samsung One UI, Xiaomi HyperOS, Infinix/Transsion) and Desktop platforms (Linux X11/Wayland with VA-API/SW decode, Windows 10/11 with D3D11VA/SW decode).
- [ ] **24-Hour Stability Soak & Reboot Recovery:** Run Synkro over 24 hours across network switches, screen mirror bursts, idle Doze, and an Android reboot (verifying `SynkroBootReceiver` + `ServerWatchdogWorker` recovery and persistent SPKI fingerprint stability).
- [ ] **Release Signing & Packaging Verification:** Run `.github/workflows/release.yml` (or tag `v1.0.0`), verify Android APK installs cleanly, Windows archive runs with bundled LGPL-2.1 FFmpeg DLLs + `FFMPEG_LGPL_LICENSE.txt`, and Linux archive launches cleanly with bundled LGPL FFmpeg `.so` libraries + `FFMPEG_LGPL_LICENSE.txt`.

---

## 3. Sign-Off Record

| Gate | Device(s) Tested | Desktop OS | Result | Date / Notes |
| :--- | :--- | :--- | :--- | :--- |
| IG-1 (Auth, TLS, WSS) | Infinix X6853 (Android 16) | Linux | **PASS** | Signed off `1b8cd87` |
| IG-2 (Screen Mirror) | | | Pending | Primary streaming validated at `bc4ab29` |
| IG-3 (Notif, Battery, Conn) | | | Pending | |
| IG-4 (SMS & Location) | | | Pending | |
| IG-5 (Files & Console) | | | Pending | |
| M6 (Matrix & 24h Soak) | | | Pending | |
