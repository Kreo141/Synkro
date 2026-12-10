# Android Privileges & Platform Capabilities Investigation

This document evaluates every Android system mechanism relevant to Synkro across **Android 10 (API 29) through Android 15+ (API 35+)** on **non-rooted devices**. No theoretical capabilities are presented as guaranteed behavior; every restriction, reboot behavior, and OEM caveat is explicitly documented.

---

## 1. Summary Comparison Matrix

| Technology | Privilege Level | Root Required? | Survives Reboot? | Unattended Remote Use? | Primary Role in Synkro |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Shizuku** | `shell` (UID 2000) via ADB handoff | No (optional) | **No** (non-rooted) | Yes *until reboot* | Primary `scrcpy-server` host, remote shell/debugging, optional radio toggle |
| **ADB (Direct Host)** | `shell` (UID 2000) via USB/Wireless | No | **No** | No (requires host PC/Wi-Fi pair) | One-time developer setup, Shizuku bootstrap, CI/integration testing |
| **scrcpy (`scrcpy-server` 3.x)** | Inherits `shell` (UID 2000) | No | **No** (follows Shizuku/ADB) | Yes *while Shizuku runs* | Primary low-latency H.264/H.265/AV1 display capture + `INJECT_EVENTS` input |
| **MediaProjection** | User-consented screen capture | No | **No** (token destroyed) | **No** (manual tap every session) | Fallback screen capture when Shizuku is unavailable |
| **AccessibilityService** | UI tree read + gesture dispatch | No | **Yes** | Yes (once unlocked & enabled) | Fallback touch/gesture & global action input (limited text/keycodes) |
| **Foreground Services (FGS)** | App UID + OS scheduling priority | No | Via `BOOT_COMPLETED` (`specialUse` only on A15) | Yes (with persistent notification) | Keeps embedded Ktor/SBSP server alive (`specialUse`), active `location`, active `mediaProjection` |
| **NotificationListenerService** | System notification stream + `RemoteInput` | No | **Yes** | Yes (once unlocked & enabled) | Notification sync, dismissal, inline replies |
| **Special App Access & Runtime Perms** | Granular per-feature grants | No | **Yes** (unless unused auto-revoke) | Yes | SMS, Location, `MANAGE_EXTERNAL_STORAGE`, Doze exemption |
| **Device Owner (`dpm`)** | Enterprise MDM (`DevicePolicyManager`) | No (needs factory reset / no accounts) | **Yes** | Partial (still **cannot** silent-capture screen) | **Not Recommended / Not Used** (high provisioning friction, does not solve `MediaProjection`) |

---

## 2. Detailed Technology Analysis (9-Point Assessment)

### 2.1 Shizuku

1. **What it provides:** An on-device Binder proxy and `UserService` daemon that lets authorized Android apps invoke protected system Binder APIs and spawn processes with ADB `shell` identity without staying tethered to a PC.
2. **What privileges it grants:** Linux `uid 2000` (`shell`), including `INJECT_EVENTS`, `READ_LOGS`, `DUMP`, `PACKAGE_USAGE_STATS`, `GRANT_RUNTIME_PERMISSIONS`, `SurfaceControl` display creation (via `app_process`), `pm`, `am`, `cmd`, `svc`, and `settings`.
3. **What it cannot do:** Cannot obtain `uid 0` (root); cannot bypass `FLAG_SECURE`; cannot read other apps' private `/data/data/<pkg>` directories; cannot execute bootloader/recovery/fastboot commands (`adb reboot bootloader`, `adb sideload`); cannot bootstrap itself after reboot without Wireless Debugging or USB ADB; cannot run interactive PTY shells without explicit PTY wrapping.
4. **Required user authorization:**
   - User installs Shizuku app and starts Shizuku server via Wireless Debugging (Android 11+) or USB ADB (Android 10).
   - User explicitly taps "Allow all the time" when Synkro requests Shizuku Binder permission (`Shizuku.requestPermission()`).
5. **Supported Android versions:** Android 10 (USB ADB start) and Android 11–15+ (Wireless Debugging on-device start without PC).
6. **Limitations & known incompatibilities:**
   - Android 12–15 **Phantom Process Killer** can terminate heavy child processes spawned from shell if not structured cleanly as a Shizuku `UserService` or if OEM battery management intervenes.
   - Wireless Debugging turns off automatically on some OEMs when Wi-Fi disconnects or switches networks, which can kill the Shizuku daemon unless Shizuku's watchdog/settings are configured properly (note: disabling Wireless Debugging *after* Shizuku starts kills `adbd` and Shizuku on many Android 11–15 devices).
   - Xiaomi/HyperOS/MIUI blocks `INJECT_EVENTS` unless **"USB debugging (Security Settings)"** is additionally enabled.
7. **Requires root access:** No. (Supports root mode optionally, which *does* survive reboot, though Synkro targets non-rooted devices.)
8. **Survives device reboots:** **No** on non-rooted devices. User must restart Shizuku after every reboot.
9. **Remote operation without physical interaction:** **Yes** while running; **No** after a reboot (re-enabling Shizuku requires on-device interaction or a local trusted Wi-Fi ADB host).

---

### 2.2 Android Debug Bridge (ADB)

1. **What it provides:** Host-to-device debugging protocol (`adbd`) supporting shell execution, port forwarding (`adb forward`/`reverse`), file sync (`pull`/`push`), APK installation, and rebooting into bootloader/recovery.
2. **What privileges it grants:** `shell` (`uid 2000`) plus transport-level capabilities (`adb sideload`, `adb reboot bootloader`, `adb pair`, `adb tcpip`).
3. **What it cannot do:** Same OS-level boundaries as `uid 2000` (no root, no `/data/data` of non-debuggable apps, no `FLAG_SECURE` bypass).
4. **Required user authorization:** Developer Options enabled, USB Debugging or Wireless Debugging enabled, explicit RSA key fingerprint confirmation on-device.
5. **Supported Android versions:** Android 10–15+ (Wireless Debugging pairing introduced in Android 11).
6. **Limitations & known incompatibilities:** Direct remote ADB over Tailscale is fragile because Android 11+ Wireless Debugging assigns randomized ports on every toggle and disables itself on network changes or reboots. Leaving raw `adbd` exposed on a network interface is also a severe security hazard (unauthenticated once key is trusted, no granular command policy).
7. **Requires root access:** No.
8. **Survives device reboots:** **No** (Wireless Debugging and `adb tcpip` reset on reboot; USB debugging survives only as a toggle awaiting host connection).
9. **Remote operation without physical interaction:** **No** for bootstrapping or post-reboot recovery; Synkro uses ADB strictly for initial setup/testing, never as the primary remote runtime protocol.

---

### 2.3 scrcpy (`scrcpy-server` 3.x)

1. **What it provides:** Lightweight Java server JAR executed via `app_process` (`com.genymobile.scrcpy.Server`) that captures display frames via `SurfaceControl` / `DisplayManager`, hardware-encodes video (`MediaCodec`: H.264, H.265, AV1), injects input events (`InputManager.injectInputEvent`), syncs clipboard, and optionally creates virtual displays (`--new-display`) or powers off the physical panel.
2. **What privileges it grants:** None on its own — it relies entirely on being launched with `shell` (`uid 2000`) privileges (via ADB or Shizuku).
3. **What it cannot do:** Cannot bypass `FLAG_SECURE`; cannot run as an ordinary unprivileged app; cannot maintain a stable wire protocol across major scrcpy versions (its socket protocol is explicitly private/internal).
4. **Required user authorization:** Inherits Shizuku authorization (and OEM "USB debugging (Security Settings)" on Xiaomi/HyperOS for input injection).
5. **Supported Android versions:** Android 10–15+ (requires **scrcpy 3.x** to stay compatible with Android 14/15 `SurfaceControl` & `DisplayManager` reflection changes).
6. **Limitations & known incompatibilities:**
   - Android 14 and 15 changed internal `SurfaceControl` and virtual display APIs; older `scrcpy-server` binaries fail with `NoSuchMethodException`. Synkro must pin and test a specific `scrcpy-server` 3.x release and wrap it behind Synkro's own versioned `SBSP/1` contract.
   - OEM ROMs (Samsung One UI, Xiaomi HyperOS, Vivo OriginOS) occasionally exhibit quirks with virtual displays (`--new-display`) or display power-off; primary display mirroring is the safe default.
   - Because `scrcpy-server` binds a local abstract Unix socket (`localabstract:scrcpy`), Synkro's Android server acts as a local socket bridge, framing packets into `SBSP/1` over TLS `:8444`.
7. **Requires root access:** No.
8. **Survives device reboots:** **No** (depends on Shizuku).
9. **Remote operation without physical interaction:** **Yes** while Shizuku is active; requires zero per-session screen consent taps (major advantage over `MediaProjection`).

---

### 2.4 MediaProjection (Fallback Screen Capture)

1. **What it provides:** Official public Android API (`MediaProjectionManager`) to mirror screen content to a `VirtualDisplay` feeding a `MediaCodec` video encoder.
2. **What privileges it grants:** Read-only pixel capture of non-secure windows (entire screen or single app on Android 14+).
3. **What it cannot do:** Cannot inject input; cannot bypass `FLAG_SECURE`; cannot capture silently without user confirmation; **cannot cache or reuse consent tokens on Android 14+**.
4. **Required user authorization:** Interactive system dialog (`createScreenCaptureIntent()`) tapped by the user **every time** a projection session starts. Also requires `FOREGROUND_SERVICE_MEDIA_PROJECTION` on Android 14+.
5. **Supported Android versions:** Android 10–15+ (with significant tightening in Android 14 & 15).
6. **Limitations & known incompatibilities:**
   - **Android 14+ single-use consent:** Calling `getMediaProjection()` more than once on a saved `Intent` throws `SecurityException`. Stopping capture destroys the session permanently until the user physically taps "Start" again.
   - **Android 14+ single-app sharing:** User may accidentally pick a single app instead of "Entire screen", causing blank frames when switching apps.
   - **Android 15 lifecycle termination:** Screen lock or process backgrounding can invalidate active projections.
7. **Requires root access:** No.
8. **Survives device reboots:** **No** (token destroyed; `mediaProjection` FGS is blocked from `BOOT_COMPLETED` on Android 15).
9. **Remote operation without physical interaction:** **No.** Strictly requires someone at the phone to accept the capture prompt for each session.

---

### 2.5 Android Accessibility Services (`AccessibilityService`)

1. **What it provides:** Framework service capable of reading UI view hierarchies (`AccessibilityNodeInfo`), dispatching simulated touch gestures (`dispatchGesture()`), and triggering global actions (`GLOBAL_ACTION_BACK`, `HOME`, `RECENTS`, `LOCK_SCREEN`, `POWER_DIALOG`).
2. **What privileges it grants:** Gesture injection and global system navigation without `shell` or root.
3. **What it cannot do:** Cannot inject raw hardware keycodes; cannot reliably type text into password fields, Flutter/Canvas apps, games, or non-standard WebViews (`ACTION_SET_TEXT` fails or is blocked); cannot capture pixels reliably for high-FPS video (`takeScreenshot` is rate-limited to ~1 fps).
4. **Required user authorization:** User must enable Synkro in `Settings → Accessibility`. On **Android 13–15 for sideloaded APKs**, the toggle is blocked by **Restricted Settings** until the user manually goes to `App Info → ⋮ → Allow restricted settings` (or installs via a session-based installer / grants via ADB).
5. **Supported Android versions:** Android 10–15+.
6. **Limitations & known incompatibilities:**
   - Android 14/15 aggressively cancels in-flight gesture chains on window focus changes and throttles rapid automated gesture streams.
   - Coordinate-based text entry via virtual keyboards breaks across keyboard apps, languages, and rotations.
   - Heavy battery/performance overhead if `flagRetrieveInteractiveWindows` or broad event masks are enabled — Synkro must subscribe to minimal events (`eventTypes=0` when only dispatching gestures).
7. **Requires root access:** No.
8. **Survives device reboots:** **Yes** (once enabled by user).
9. **Remote operation without physical interaction:** **Yes** (for fallback input once enabled), though significantly inferior to Shizuku `INJECT_EVENTS`.

---

### 2.6 Foreground Services (FGS) & Background Execution Restrictions

1. **What it provides:** High-priority background execution context with a mandatory visible status-bar notification so the Android OS avoids aggressively killing the embedded server.
2. **What privileges it grants:** Keeps network sockets, event listeners, and active sessions alive while the app is not in the foreground.
3. **What it cannot do:** Cannot hide its notification; cannot bypass Android 14/15 service-type rules; cannot bypass Doze network restrictions unless the user grants battery optimization exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
4. **Required user authorization:**
   - `POST_NOTIFICATIONS` runtime permission on Android 13+ (so the user sees the service status and controls).
   - Type-specific prerequisites (`ACCESS_FINE_LOCATION` for `location`; active consent Intent for `mediaProjection`).
   - User-approved "Unrestricted" battery usage (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
5. **Supported Android versions:** Android 10–15+ (strict typed FGS enforced on Android 14+; 6-hour `dataSync` cap and `BOOT_COMPLETED` blocks enforced on Android 15+).
6. **Limitations & known incompatibilities:**
   - **Critical Android 15 `dataSync` Trap:** `foregroundServiceType="dataSync"` is capped at **6 hours per 24-hour window** and crashes with `RemoteServiceException` if `stopSelf()` is not called in `onTimeout()`. It is also blocked from `BOOT_COMPLETED`. **Synkro MUST NOT use `dataSync` for its persistent server.**
   - **Synkro Solution:** Use `foregroundServiceType="specialUse"` (with declared `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` describing the user-initiated remote management daemon). `specialUse` has no 6-hour cap and is **permitted** from `BOOT_COMPLETED` on Android 15. Dynamically attach/start separate `location` and `mediaProjection` services *only* while those specific features are actively running.
   - Aggressive OEM task killers (Xiaomi, Huawei, OPPO, Vivo, Samsung "Deep sleeping apps") require explicit user onboarding instructions to disable OEM battery restrictions.
7. **Requires root access:** No.
8. **Survives device reboots:** **Yes** via `RECEIVE_BOOT_COMPLETED` launching the `specialUse` FGS (and `WorkManager` backup watchdog), provided user opted into auto-start.
9. **Remote operation without physical interaction:** **Yes** (core server, notifications, SMS, files, battery, connectivity, and location if background location granted all recover after reboot).

---

### 2.7 NotificationListenerService

1. **What it provides:** Real-time access to all posted and removed system notifications, their metadata, action buttons, and `RemoteInput` direct-reply endpoints.
2. **What privileges it grants:** `BIND_NOTIFICATION_LISTENER_SERVICE` — read active notifications, call `cancelNotification(key)`, invoke `action.actionIntent.send()` with `RemoteInput` bundles.
3. **What it cannot do:** Cannot dismiss certain system-locked ongoing notifications; cannot reply to apps that do not expose `RemoteInput` actions; cannot read notification content if the user configures lock-screen/sensitive-notification redaction (Android 15 sensitive OTP notification redaction protects 2FA notifications from untrusted listeners!).
4. **Required user authorization:** User enables Notification Access in System Settings. On **Android 13–15 sideloaded APKs**, requires unlocking **"Allow restricted settings"** first (or ADB `cmd notification allow_listener`).
5. **Supported Android versions:** Android 10–15+.
6. **Limitations & known incompatibilities:**
   - **Android 15 Sensitive Notification Protection:** Android 15 may redact OTP/2FA notification content for non-trusted or sideloaded listeners unless exempted via ADB/system trust. Synkro must detect redacted notifications gracefully and surface a note rather than failing.
   - OS can occasionally unbind the listener after low-memory kills; call `requestRebind()` on service restart.
7. **Requires root access:** No.
8. **Survives device reboots:** **Yes.**
9. **Remote operation without physical interaction:** **Yes** once granted.

---

### 2.8 Android Runtime Permissions & Special App Access

1. **What it provides:** Granular access to SMS (`READ_SMS`, `SEND_SMS`, `RECEIVE_SMS`), Contacts (`READ_CONTACTS`), Location (`ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`), Storage (`MANAGE_EXTERNAL_STORAGE` / SAF / `MediaStore`), Notifications (`POST_NOTIFICATIONS`), and Power (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
2. **What privileges it grants:** Direct framework access per granted feature module.
3. **What it cannot do:**
   - Cannot delete or mark SMS as read without `RoleManager.ROLE_SMS` (Default SMS App).
   - Cannot access `/sdcard/Android/data` or `/sdcard/Android/obb` on Android 14–15 even with `MANAGE_EXTERNAL_STORAGE`.
   - Cannot toggle Wi-Fi (`WifiManager.setWifiEnabled()` no-op since Android 10) or Mobile Data (`MODIFY_PHONE_STATE` is system-only).
4. **Required user authorization:**
   - Standard runtime dialogs for Location, Contacts, Notifications.
   - Two-step escalation for `ACCESS_BACKGROUND_LOCATION` on Android 11+ (must grant while-in-use first, then open Settings for "Allow all the time").
   - Special App Access settings screens for `MANAGE_EXTERNAL_STORAGE` and Battery Optimization exemption.
   - **Android 13–15 Hard-Restricted Sideload Unlock:** `READ_SMS`, `SEND_SMS`, `RECEIVE_SMS` are greyed out on sideloaded APKs until the user taps `App Info → ⋮ → Allow restricted settings`.
5. **Supported Android versions:** Android 10–15+ (with API-level branching for Storage and Location).
6. **Limitations & known incompatibilities:** Android 11+ auto-hibernates unused apps and revokes runtime permissions after ~90 days of no UI interaction — mitigated by periodic user interaction or battery-exemption status; server must handle `SecurityException` gracefully and report revoked permissions in `GET /api/v1/capabilities`.
7. **Requires root access:** No.
8. **Survives device reboots:** **Yes.**
9. **Remote operation without physical interaction:** **Yes** once granted.

---

### 2.9 Device Owner Privileges (`DevicePolicyManager`)

1. **What it provides:** Enterprise Mobile Device Management (MDM) APIs: silent APK install/uninstall, kiosk lock-task mode, password/encryption enforcement, Wi-Fi config management, auto-granting standard runtime permissions.
2. **What privileges it grants:** Full managed-device policy authority (`dpm set-device-owner`).
3. **What it cannot do:**
   - **Cannot bypass `MediaProjection` consent dialog!** Even as a non-rooted Device Owner, `MediaProjection` still requires a manual on-device tap every session and loses its token on reboot.
   - Cannot bypass `FLAG_SECURE`.
   - Cannot grant `INJECT_EVENTS` (still requires Shizuku/shell).
4. **Required user authorization:** Cannot be enabled on an already-configured personal phone — requires **removing all Google/user accounts or performing a full factory reset** before running `adb shell dpm set-device-owner`.
5. **Supported Android versions:** Android 10–15+.
6. **Limitations & known incompatibilities:** Disrupts normal personal phone features (disables secondary user profiles, shows persistent "Managed by your organization" lock screen notice, breaks certain OEM/banking flows).
7. **Requires root access:** No.
8. **Survives device reboots:** **Yes.**
9. **Remote operation without physical interaction:** Does **not** unlock unattended screen mirroring or shell commands, making its extreme provisioning cost unjustified for Synkro. **Architectural Verdict: Rejected (see ADR-006).**
