# Synkro — Project Overview & Feasibility Assessment

## 1. Executive Summary

**Synkro** is a self-hosted, open-source remote Android management system enabling a device owner to view, control, monitor, and manage an Android smartphone (Android 10–15+) from a Linux or Windows desktop computer across local or remote networks.

The system consists of two completely independent applications within a single monorepo:
1. **Synkro Android Server (`server/android/`)**: Runs directly on the Android device as an explicit, user-authorized foreground service. It exposes an encrypted REST API, WebSocket event bus, and binary low-latency media/input stream over Tailscale (or LAN).
2. **Synkro Desktop Client (`client/desktop/`)**: Runs on Linux and Windows desktops, presenting a unified control panel (notifications, SMS, file explorer, location map, remote shell, battery/connectivity telemetry) alongside a hardware-accelerated native screen mirror and input controller.

Synkro is designed for **personal, transparent, owner-authorized administration** without paid cloud infrastructure, subscriptions, or Google Play Store distribution dependencies (distributed directly as signed open-source APK/desktop releases).

---

## 2. Project Objectives

1. **Low-Latency Remote Screen Control (Primary Objective):** Deliver smooth, responsive real-time screen mirroring and touch/mouse/keyboard control across both local Wi-Fi and remote cellular/WAN links via Tailscale.
2. **Unified Device Administration:** Centralize notifications (read/dismiss/reply), SMS conversations (read/send/status), file browsing and resumable large transfers, location monitoring, remote shell/debugging commands, and battery/connectivity telemetry.
3. **Zero Recurring Infrastructure Cost:** Rely exclusively on free and open-source software and Tailscale's free personal tier (WireGuard P2P + DERP fallback).
4. **Strict Security & Platform Honesty:** Enforce defense-in-depth (TLS 1.3 certificate pinning + cryptographic device pairing on top of WireGuard), adhere strictly to Android's security model, and never bypass OS consent dialogs or `FLAG_SECURE`.
5. **Independent Multi-Agent Development:** Specify unambiguous, machine-readable contracts so separate Android Server and Desktop Client agents can build and verify in parallel without coupling.

---

## 3. Scope & Non-Goals

### In Scope
- Android 10 (API 29) through Android 15+ (API 35+) on non-rooted devices (with enhanced privileged mode via Shizuku).
- Linux (X11 and Wayland) and Windows 10/11 desktop clients.
- Direct distribution (GitHub Releases / sideloaded APK / F-Droid-compatible FOSS build).
- Single-device and multi-device client management (desktop client can pair with multiple personal Android phones).
- Peer-to-peer remote access over Tailscale (and direct LAN fallback when on the same subnet).

### Explicitly Out of Scope (Non-Goals)
- **Stealth / Hidden Operation:** No hiding app icons, no suppressing foreground service notifications, no covert surveillance.
- **Root-Only Hacks or Security Bypasses:** No bypassing `FLAG_SECURE` (banking/DRM apps), no bypassing `MediaProjection` consent dialogs via Accessibility auto-clicking, no exploiting OS vulnerabilities.
- **Google Play Store Compliance Compromises:** Features like `READ_SMS`/`SEND_SMS` without being the Default SMS App, `MANAGE_EXTERNAL_STORAGE`, and `specialUse` FGS face Play Store rejections; Synkro targets direct owner sideloading/FOSS distribution rather than stripping core functionality for Play Store review.
- **Unattended Post-Reboot Remote Control on Non-Rooted Devices:** Non-rooted Android does not allow Shizuku (`uid 2000`) or `MediaProjection` consent tokens to survive a device reboot. Synkro will NOT promise unattended post-reboot screen mirroring.
- **Full MDM / Enterprise Fleet Management:** No Device Owner provisioning requirement (which demands factory reset).
- **Audio Streaming in MVP:** Focus MVP on video + input + core management; audio forwarding (Android 11+ via `scrcpy-server` / `AudioPlaybackCapture`) is planned as a post-MVP enhancement.

---

## 4. Feature Feasibility Matrix

Every feature is classified strictly using the five feasibility tiers:
- **Fully Supported**: Standard Android APIs work reliably across Android 10–15+ without special privileges.
- **Supported with User Authorization**: Standard Android APIs work once the owner grants runtime or special app permissions (including Android 13–15 "Allow restricted settings" for sideloaded APKs).
- **Partially Supported**: Core capabilities work, but Android OS restrictions limit specific sub-operations.
- **Requires Special Privileges**: Requires Shizuku (`shell` UID 2000) or equivalent elevated privilege; degrades or becomes unavailable when Shizuku is stopped (e.g., after reboot).
- **Not Realistically Achievable (Non-Rooted)**: Blocked by Android's security architecture on ordinary non-rooted devices.

| Feature | Sub-Capability | Feasibility Classification | Affected Android Versions | Notes & Recommended Implementation |
| :--- | :--- | :--- | :--- | :--- |
| **1. Screen Streaming & Control** | High-perf mirroring + full touch/mouse/keyboard without per-session consent (while active) | **Requires Special Privileges** | Android 10–15+ | **Primary Mode:** Shizuku `UserService` running bundled `scrcpy-server` 3.x (`MediaCodec` H.264/H.265 + `INJECT_EVENTS`). Lost on reboot until Shizuku restarts via Wireless Debugging (11+) or USB ADB (10). |
| | Standard mirroring + gesture/global-action control (no Shizuku) | **Partially Supported** | Android 10–15+ | **Fallback Mode:** `MediaProjection` (requires manual tap every session; Android 14+ single-use token, cannot cache) + `AccessibilityService` (`dispatchGesture`, no raw keycodes, fragile text input). |
| | Capture `FLAG_SECURE` apps (banking, DRM) | **Not Realistically Achievable (Non-Rooted)** | Android 10–15+ | OS renders secure surfaces black for both `SurfaceControl` (shell) and `MediaProjection`. Accepted platform boundary. |
| | Unattended post-reboot screen mirroring | **Not Realistically Achievable (Non-Rooted)** | Android 10–15+ | Shizuku dies on reboot; `MediaProjection` tokens are destroyed on reboot and cannot launch from `BOOT_COMPLETED`. |
| **2. Notification Management** | Read, live-sync, dismiss, inline reply (`RemoteInput`) | **Supported with User Authorization** | Android 10–15+ | `NotificationListenerService`. Survives reboot once granted. Sideloaded APKs on Android 13–15 require unlocking "Allow restricted settings" in App Info. |
| **3. SMS Management** | Read conversations, live incoming SMS, send SMS + Sent/Delivered status (without Default SMS role) | **Supported with User Authorization** | Android 10–15+ | `ContentResolver` (`content://sms`), `SMS_RECEIVED`, `SmsManager`. Sideloaded APKs on Android 13–15 require "Allow restricted settings". Non-Play-Store only. |
| | Delete SMS, edit SMS, mark incoming SMS as read in system DB | **Not Realistically Achievable (Non-Rooted)** *(without Default SMS role)* | Android 10–15+ | Restricted exclusively to the Default SMS App (`RoleManager.ROLE_SMS`) since Android 4.4. Synkro remains a companion app and does not claim Default SMS role. |
| **4. Remote Debugging & Commands** | `logcat`, `dumpsys`, `pm`, `am`, `settings`, `cmd`, `svc`, `wm` | **Requires Special Privileges** | Android 10–15+ | Executed via Shizuku (`uid 2000`) with tiered allowlist, timeout, and output caps. |
| | Basic read-only device info / own logs | **Fully Supported** | Android 10–15+ | Standard Android APIs (`Build`, `ActivityManager`, own app logs). |
| | `adb reboot bootloader/recovery`, `fastboot`, `adb sideload`, `adb pair` | **Not Realistically Achievable (Non-Rooted)** | Android 10–15+ | Require external host USB/ADB transport or pre-OS recovery environment; impossible via Shizuku. |
| | Root shell (`uid 0`), reading other apps' `/data/data` | **Not Realistically Achievable (Non-Rooted)** | Android 10–15+ | Explicitly out of scope. |
| **5. Location Monitoring** | On-demand & periodic GPS/network location with visible notification | **Supported with User Authorization** | Android 10–15+ | `LocationManager` baseline (FOSS) + optional GMS `FusedLocationProviderClient`. Requires `ACCESS_FINE_LOCATION`, optional `ACCESS_BACKGROUND_LOCATION` (two-step on 11+), and `FOREGROUND_SERVICE_LOCATION` (14+). |
| **6. Remote File Management** | Browse, download, upload, resume, mkdir, delete in shared storage (`/sdcard/*`) | **Supported with User Authorization** | Android 10–15+ | `MANAGE_EXTERNAL_STORAGE` (Android 11+) / legacy storage (Android 10), with SAF (`ACTION_OPEN_DOCUMENT_TREE`) fallback if declined. Chunked resumable HTTP transfers. |
| | Access other apps' `/sdcard/Android/data` and `/sdcard/Android/obb` | **Not Realistically Achievable (Non-Rooted)** | Android 14–15+ | Sealed off by Android 14/15 even for `MANAGE_EXTERNAL_STORAGE` and SAF. Exposed transparently as restricted directories. |
| **7. Connectivity Management** | Persistent daemon, network-change detection, auto-reconnect over Wi-Fi/Cellular/Tailscale | **Supported with User Authorization** | Android 10–15+ | `specialUse` Foreground Service (avoids Android 15 `dataSync` 6-hour cap & `BOOT_COMPLETED` block), Doze exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), `NetworkCallback`, `WorkManager` watchdog. |
| | Programmatically toggle Wi-Fi / Mobile Data via standard app APIs | **Not Realistically Achievable (Non-Rooted)** | Android 10–15+ | `WifiManager.setWifiEnabled()` is a no-op on API 29+; `TelephonyManager.setDataEnabled()` requires `MODIFY_PHONE_STATE` (system-only). |
| | Programmatically toggle Wi-Fi / Mobile Data via Shizuku (`svc wifi/data`) | **Requires Special Privileges** *(with reachability caveat)* | Android 10–15+ | Works while Shizuku is alive, **but cannot receive remote commands if all network interfaces are already offline**; useful only for optional local on-device watchdog rules or toggling secondary interfaces. |
| **8. Battery Monitoring & Protection** | Battery telemetry, configurable low-battery/thermal alerts, Synkro power-saving throttling | **Fully Supported** | Android 10–15+ | `ACTION_BATTERY_CHANGED` + `BatteryManager`. Alerts are always dismissible and never restrict emergency calling or phone usability. |

---

## 5. Key Assumptions Requiring Verification During Prototyping (Phase 3 / M1)

To ensure no unverified technical assumptions are treated as guaranteed facts, the following items are scheduled as **early fail-fast validation spikes** in Milestone 1:
1. **OEM Input Injection Parity:** Validate `scrcpy-server` 3.x input injection (`INJECT_EVENTS`) on target physical devices (specifically Xiaomi HyperOS/MIUI "USB debugging (Security Settings)", Samsung One UI, and stock Pixel Android 15).
2. **Shizuku + `scrcpy-server` Socket Bridge Stability:** Confirm that spawning `scrcpy-server` inside a Shizuku `UserService` and bridging its local abstract socket (`localabstract:scrcpy`) to Ktor/TLS socket `:8444` does not trigger Android 14/15 Phantom Process Killer during 4-hour soak tests.
3. **Android 15 `specialUse` FGS Survival:** Verify `specialUse` FGS launch from `BOOT_COMPLETED` and long-running (>24h) survival with `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` on Android 15 physical hardware.
4. **Tailscale Roaming Latency:** Measure connection recovery latency during Wi-Fi ↔ 5G handoffs on Android with Tailscale Always-On VPN enabled.
5. **Linux Wayland/X11 `wgpu` + VA-API Decoding:** Verify `ffmpeg-next` VA-API hardware decode + `wgpu` NV12 shader rendering across Intel, AMD, and NVIDIA Linux drivers as well as Windows D3D11VA, including automatic software decode fallback.
