# Synkro — Security Model, Threat Model & Privacy Architecture

## 1. Security Philosophy

Synkro grants high-impact access to a personal smartphone (screen view/control, notifications, SMS, files, location, shell diagnostics). Therefore, security is **defense-in-depth**, **transparent to the device owner**, and **strictly compliant with Android's security boundaries**:

1. **Zero Stealth:** The Android app always displays an ongoing persistent notification while the server is running, displays an additional unmistakable indicator when location tracking or screen capture is active, and provides a one-tap **Kill Switch** to terminate all remote access immediately.
2. **Never Trust the Network Layer Alone:** Even though Tailscale encrypts traffic with WireGuard, Synkro enforces **mandatory application-layer TLS 1.3 with SPKI certificate pinning** and **cryptographic per-client authentication** on every endpoint and socket.
3. **Explicit Owner Consent & Least Privilege:** Features are opt-in and permission-isolated. High-risk capabilities (arbitrary shell execution, radio toggling) are **disabled by default** and require explicit toggles on the physical phone.
4. **No Security Bypasses:** Synkro never circumvents `FLAG_SECURE`, never auto-clicks system dialogs, and never conceals permissions.

---

## 2. Threat Model (STRIDE Analysis)

### Assets Protected
- Screen pixels & input injection channel (can unlock/interact with arbitrary non-secure apps).
- SMS messages & ability to send paid/OTP SMS.
- Notifications (including 2FA codes where not redacted by Android 15).
- Device files (`/storage/emulated/0`).
- Device GPS location history.
- Shizuku `shell` (`uid 2000`) execution surface.
- Paired client credentials & server private keys.

### Threat Actors & Mitigations

| Threat | Attack Vector | Mitigation in Synkro |
| :--- | :--- | :--- |
| **T1: Unauthorized Tailnet / LAN Peer** | Another machine on the same Wi-Fi LAN or a compromised secondary device on the user's tailnet attempts to connect to `:8443` or `:8444`. | Mandatory per-client Ed25519 pairing + Bearer JWT auth; unpaired peers get `401 AUTH_REQUIRED`. Optional setting to bind strictly to Tailscale interface (`100.64.0.0/10`) and reject LAN. Rate limiting + lockout on pairing endpoint. |
| **T2: Man-in-the-Middle (MITM) / Rogue Server** | Attacker on local Wi-Fi or rogue DNS impersonates the Android server IP to steal credentials or inject fake notifications. | Server generates an ECDSA P-256 TLS certificate in Android Keystore on first launch. Pairing exchanges the **SHA-256 SPKI fingerprint** out-of-band (QR code or visual 6-digit SAS code). Desktop `rustls` pins this exact SPKI fingerprint and hard-fails on any mismatch. |
| **T3: Stolen Desktop Device / Compromised Client** | User's laptop is lost or compromised while still paired with the phone. | Client private key and refresh tokens stored in OS Keychain (`keyring`). Device owner can **revoke** the lost desktop from the Android app in one tap, immediately closing active WS/SBSP sockets and invalidating its `client_id` and tokens. |
| **T4: Remote Shell / Command Abuse** | Compromised desktop attempts destructive `pm uninstall`, `settings put`, or exfiltration via Shizuku shell. | Tiered Command Policy on Android: Tier 1 (Read-Only diagnostics) vs Tier 2 (Mutating allowlist) vs Tier 3 (Arbitrary shell — **OFF by default**, must be toggled physically on the phone). Every command execution is recorded in an immutable on-device audit log and optionally prompts on-device notification. |
| **T5: Path Traversal / Arbitrary File Read** | Crafted file path (`../../data/system/...` or symlink) attempts to escape authorized storage roots. | Server canonicalizes all paths (`File.canonicalPath`), enforces strict prefix containment within authorized storage roots, blocks symlink traversal outside roots, and rejects with `403 PATH_OUTSIDE_ROOT`. |
| **T6: Token Leakage in Logs / URLs** | Access tokens passed as WebSocket query parameters (`?token=...`) leak into crash dumps or proxies. | Tokens are **never** placed in URL query strings. REST uses `Authorization: Bearer` header; WebSocket authenticates via the first encrypted JSON `auth` frame (or HTTP upgrade header); SBSP/1 uses a single-use 32-byte `stream_token` inside the encrypted TLS handshake header with a 30-second TTL. |
| **T7: Brute-Force Pairing Attack** | Attacker on LAN/Tailnet tries guessing the pairing code. | Pairing window is **opt-in** (disabled until owner taps "Pair New Device" on phone), expires in **5 minutes**, uses high-entropy 8-character Base32 code (40 bits) or 256-bit QR secret, and locks out after **5 failed attempts** with immediate alert on phone. |
| **T8: Replay / Double-Send SMS** | Network retry causes duplicate SMS billing or actions. | `POST /api/v1/sms/send` requires client-generated `client_message_id` (UUIDv4) with a 24-hour idempotency cache on Android. |

---

## 3. Cryptographic Design & Pairing Protocol

### 3.1 Server Identity & TLS 1.3
- On first startup, Android generates a **P-256 ECDSA keypair** and long-lived self-signed X.509 certificate stored inside **Android Keystore** (hardware-backed TEE/StrongBox where available).
- TLS configuration on both `:8443` (Ktor) and `:8444` (SBSP/1):
  - **Minimum & Only Version:** TLS 1.3 (`TLS_AES_256_GCM_SHA384`, `TLS_CHACHA20_POLY1305_SHA256`, `TLS_AES_128_GCM_SHA256`).
  - **SPKI Fingerprint:** `sha256:<base64url(SHA256(SubjectPublicKeyInfo))>`.

### 3.2 Out-of-Band Pairing Flow

```mermaid
sequenceDiagram
    participant Owner as Device Owner
    participant Phone as Android Server
    participant PC as Desktop Client

    Owner->>Phone: Tap "Pair New Device"
    Phone->>Phone: Generate ephemeral pairing_code (8 chars, 5m TTL)\nDisplay QR + Code + SPKI Fingerprint
    Owner->>PC: Scan QR or enter Host + Pairing Code + Fingerprint
    PC->>PC: Generate Ed25519 client keypair (stored in OS Keychain)
    PC->>Phone: TLS 1.3 Connect (verify exact SPKI Fingerprint!)
    PC->>Phone: POST /api/v1/auth/pair { pairing_code, client_name, client_os, client_public_key }
    Phone->>Phone: Validate code (constant-time, max 5 tries)\nPrompt Owner "Approve pairing with <client_name>?"
    Owner->>Phone: Tap "Approve"
    Phone->>Phone: Persist { client_id, client_public_key, scopes }\nMint access_token (JWT, 1h) + refresh_token (30d)
    Phone-->>PC: 201 Created { device_id, client_id, access_token, refresh_token, expires_in }
    PC->>PC: Pin SPKI fingerprint + store tokens in OS Keychain
```

### 3.3 Token Lifecycle & Re-Authentication
- **`access_token`:** Signed JWT (`EdDSA` or `ES256` using server signing key in Keystore), **1-hour TTL**, claims: `sub` (`client_id`), `iss` (`device_id`), `iat`, `exp`, `jti`, `scopes`.
- **`refresh_token`:** 256-bit cryptographically random opaque token; server stores only its `SHA-256` hash. **Rotates on every refresh** (`POST /api/v1/auth/token`); reuse of a rotated-out refresh token triggers automatic family revocation (compromise detection).
- **Challenge-Response Fallback:** If a refresh token expires after 30 days offline, a still-paired client can re-authenticate without re-pairing by signing a server-issued nonce (`POST /api/v1/auth/challenge` → `POST /api/v1/auth/verify`) using its paired **Ed25519 private key**, unless the owner revoked that `client_id`.
- **Stream Session Token (`stream_token`):** Single-use 32-byte random token returned by `POST /api/v1/stream/sessions`, bound to `{ session_id, client_id }`, valid for **30 seconds**, consumed immediately upon TLS `:8444` handshake.

---

## 4. Authorization, Scopes & Audit Logging

### 4.1 Feature Capability Switches (On-Device Master Controls)
Even for an authenticated paired client, the device owner controls per-module master switches directly in the Android app:
- `screen_stream`: Enabled by default (after permission grant).
- `screen_input`: Independently toggleable ("View-Only Mode" option!).
- `notifications`: Opt-in per permission.
- `sms_read` / `sms_send`: Independently toggleable (`sms_send` can be disabled while keeping `sms_read` enabled).
- `files_read` / `files_write`: Independently toggleable.
- `location`: Opt-in with one-tap notification pause.
- `commands_readonly`: Enabled when Shizuku granted.
- `commands_mutating`: **Disabled by default** (explicit owner opt-in).
- `commands_arbitrary_shell`: **Disabled by default** (explicit owner opt-in with warning banner).
- `connectivity_radio_toggle`: **Disabled by default** (explicit owner opt-in, Shizuku only).

### 4.2 Immutable On-Device Audit Log
Stored in Room SQLite (retained 30 days, viewable in Android UI, exportable locally):
- Timestamp (UTC), `client_id`, `client_name`, source IP, action category, sanitized target/parameters (SMS bodies & passwords redacted!), outcome (`allowed`, `denied`, `failed`).
- Logged events: pairings, revocations, failed auth attempts, screen sessions started/stopped, SMS sent, files written/deleted, location queries, every remote command executed, radio toggle attempts.

---

## 5. Android Permission & Platform Compliance Model

### 5.1 Complete Permission Manifest Matrix

| Permission / Access | Android API | Required For | Sideload Restricted Setting (A13–15)? | Optional? |
| :--- | :--- | :--- | :--- | :--- |
| `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | 29+ | Core server & connectivity telemetry | No | Core |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | 29+ / 34+ | Persistent core daemon (`specialUse`) | No | Core |
| `RECEIVE_BOOT_COMPLETED` | 29+ | Optional auto-start server after reboot | No | Optional |
| `POST_NOTIFICATIONS` | 33+ | Persistent status, location, battery alerts | No | Core (A13+) |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 29+ | Prevent Doze from killing server sockets | No (Special Settings) | Recommended |
| `Shizuku` (`moe.shizuku.manager.permission.API_V23`) | 29+ | Primary scrcpy streaming, input, remote shell | No (Shizuku app prompt) | Optional (High-value) |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | 34+ | Fallback screen capture | No | Optional |
| `BIND_ACCESSIBILITY_SERVICE` | 29+ | Fallback touch/gesture input | **Yes** (A13–15 unlock) | Optional |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | 29+ | Notification sync, dismiss, reply | **Yes** (A13–15 unlock) | Optional |
| `READ_SMS`, `SEND_SMS`, `RECEIVE_SMS` | 29+ | SMS conversations, sending, live sync | **Yes** (A13–15 hard-restricted) | Optional |
| `READ_CONTACTS` | 29+ | Resolving contact names in SMS/notifications | No | Optional |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | 29+ | On-demand location fix | No | Optional |
| `ACCESS_BACKGROUND_LOCATION` | 29+ (two-step 30+) | Periodic background location monitoring | No (Settings escalation) | Optional |
| `FOREGROUND_SERVICE_LOCATION` | 34+ | Active location tracking FGS | No | Optional |
| `MANAGE_EXTERNAL_STORAGE` | 30+ | Full shared storage file management | No (Special Settings) | Optional (SAF fallback) |
| `READ_EXTERNAL_STORAGE` / `WRITE_EXTERNAL_STORAGE` | 29 only (`maxSdkVersion=29`) | Legacy Android 10 file management | No | Optional (A10) |

### 5.2 Android 13–15 Sideload Onboarding UX
Because Synkro is distributed directly (FOSS APK / GitHub Releases) rather than via Google Play, Android 13–15 applies **Restricted Settings** to Notification Access, Accessibility, and SMS permissions. The Android companion app includes a built-in **Guided Setup Wizard** that:
1. Detects when a restricted permission is blocked.
2. Explains clearly *why* Android restricts sideloaded APKs and provides a deep-link button directly to `App Info` (`ACTION_APPLICATION_DETAILS_SETTINGS`) with 3 visual steps (`⋮ → Allow restricted settings → Return & Enable`).
3. Also documents the optional session-based installer / ADB grant commands for advanced users.
