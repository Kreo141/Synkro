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
- [ ] Launch **Synkro Server** on the Android device and grant `POST_NOTIFICATIONS` (Android 13+).
- [ ] Tap **Start Server** on the **Dashboard** tab.
- [ ] Confirm the persistent Android notification appears immediately (with active client count and a visible **Stop / Kill Switch** action) and does not crash on Android 14/15 `specialUse` FGS enforcement.
- [ ] Confirm the **Dashboard** shows the device's Tailscale `100.x.y.z` address (or LAN IP) and port `8443`.

### B. Out-of-Band QR Pairing & TLS 1.3 SPKI Pinning
- [ ] On Android, open the **Pairing** tab and tap **Open Pairing Window (5m)**.
- [ ] Confirm the QR code, 8-character pairing code, 5-minute countdown, and `sha256:...` SPKI fingerprint render clearly.
- [ ] On Desktop, open **Add / Pair Device**, paste the `synkro://pair?v=1&...` payload (or enter Tailscale host/IP, port `8443`, pairing code, and SPKI fingerprint manually).
- [ ] **Negative Pin Test:** Alter 1 character of the SPKI fingerprint and click **Verify TLS Pin & Health** → confirm Desktop hard-fails with a clear **SPKI pin mismatch** error.
- [ ] **Positive Health Test:** Restore the exact SPKI fingerprint and click **Verify TLS Pin & Health** → confirm `200 OK` health response (`contract_version: 1.0.0`).
- [ ] Click **Pair Device** → confirm Desktop enters **"Waiting for on-device approval (up to 60s)"** and Android immediately pops the **"Approve Pairing Request"** dialog showing desktop name & OS.
- [ ] Tap **Approve** on Android → confirm Desktop transitions to **Paired & Connected**, fetches `GET /api/v1/device/status` (model, Android release, API level, display metrics) and `GET /api/v1/capabilities` (all 9 feature cards).
- [ ] Confirm the **Capability Banner** on Desktop accurately reflects missing permissions / degraded SMS (`can_delete: false`) / Shizuku status with actionable remediation text.

### C. Live WebSocket Sync, Heartbeat RTT & Capability Events
- [ ] Confirm the Desktop header shows **Connected** with a live RTT badge (e.g., `12 ms`–`80 ms` over Tailscale).
- [ ] On Android **Dashboard**, toggle an **Owner Master Switch** (e.g., disable **Screen Input / View-Only Mode**) → confirm Desktop updates the `screen_input` card to `disabled_by_owner` **within 2 seconds** without manual refresh (`capability.changed` WS event).
- [ ] *(If Shizuku installed)* Start or stop Shizuku (or grant Shizuku permission from the Android Dashboard) → confirm Desktop updates the Shizuku badge and `commands` / `screen_stream` capabilities live.

### D. Tailscale Wi-Fi ↔ Cellular Handoff & `resume_from_seq` Recovery
- [ ] While Desktop is connected over Tailscale (`Connected` + live RTT), turn **Wi-Fi OFF** on the Android phone so Tailscale hands off to **Cellular (4G/5G)** (or toggle Airplane Mode ON for 10 seconds, then OFF).
- [ ] While the phone is transitioning networks, toggle an Owner Master Switch on Android once so an event is buffered in the 500-event ring buffer.
- [ ] Confirm Desktop enters **Reconnecting** (exponential backoff) and automatically returns to **Connected** within **≤ 10 seconds** after Tailscale connectivity stabilizes.
- [ ] Confirm the toggled capability change arrives automatically on Desktop via `resume_from_seq` replay (no manual reconnect or refresh required).

### E. Android 13–15 Restricted Settings Wizard, Revocation & Kill Switch
- [ ] On Android **Setup** tab, confirm the **Android 13–15 Restricted Settings Guide** deep-link buttons open App Info, Notification Access, Accessibility, All Files Access, and Battery Optimization settings without crashing.
- [ ] On Android **Clients** tab, confirm the paired Desktop appears and the **Audit Log** lists the pairing event without leaking access/refresh tokens.
- [ ] Tap the **Kill Switch** (from Dashboard or the persistent notification shade) → confirm Desktop receives `server.shutting_down`, closes with `4005 SERVER_STOPPED_BY_OWNER`, and pauses auto-reconnect with an owner-stopped banner.
- [ ] Restart the Android server, reconnect Desktop, then revoke the Desktop from Android **Clients → Revoke** (or **Self-Revoke** from Desktop) → confirm Desktop receives `4003 CLIENT_REVOKED`, halts retries permanently, and prompts to re-pair.

---

## 3. Sign-Off Record

| Field | Value |
| :--- | :--- |
| **Automated CI Gate (`integration-m1.yml`)** | *(Pending CI run)* |
| **Android Device / OS / API** | *(e.g., Pixel 9 / Android 15 / API 35)* |
| **Desktop OS** | *(e.g., Ubuntu 24.04 / Windows 11)* |
| **Tailscale Topology** | *(Direct P2P / DERP Relay)* |
| **Measured RTT (Wi-Fi / Cellular)** | *(ms / ms)* |
| **Handoff Reconnect Time** | *(seconds)* |
| **Result** | `[ ] PASS` / `[ ] FAIL (link defects)` |
