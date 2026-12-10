# Synkro Android Server (`server/android/`)

> **Status:** Pre-Implementation Planning Stub — **Do not begin coding until Milestone 0 (`management/DECISIONS.md`) is approved by the project owner.**

---

## Agent Onboarding Checklist

Before writing any code in `server/android/`, the Android Server Agent MUST read:
1. [`../../docs/ARCHITECTURE.md`](../../docs/ARCHITECTURE.md) (Section 3: Android Server Architecture)
2. [`../../docs/ANDROID_PRIVILEGES.md`](../../docs/ANDROID_PRIVILEGES.md) (Android 10–15+ privilege & lifecycle rules)
3. [`../../docs/SECURITY.md`](../../docs/SECURITY.md) (TLS 1.3 Keystore cert, SPKI pinning, Ed25519/JWT auth, Command Policy)
4. [`../../shared/contracts/API_SPECIFICATION.md`](../../shared/contracts/API_SPECIFICATION.md) & [`../../shared/contracts/openapi.yaml`](../../shared/contracts/openapi.yaml)
5. [`../../shared/contracts/WEBSOCKET_SPECIFICATION.md`](../../shared/contracts/WEBSOCKET_SPECIFICATION.md)
6. [`../../shared/protocols/STREAM_BINARY_PROTOCOL.md`](../../shared/protocols/STREAM_BINARY_PROTOCOL.md)
7. [`../../shared/contracts/ERROR_HANDLING.md`](../../shared/contracts/ERROR_HANDLING.md) & [`../../shared/contracts/VERSIONING.md`](../../shared/contracts/VERSIONING.md)
8. [`../../management/TASKS.md`](../../management/TASKS.md) (Tasks `S-01` through `S-20`) & [`../../management/AGENT_COORDINATION.md`](../../management/AGENT_COORDINATION.md)

---

## Planned Gradle Module Structure

```text
server/android/
├── build.gradle.kts
├── settings.gradle.kts
├── app/                      # Compose companion UI, DI wiring, Manifest, BootReceiver, SynkroCoreService
├── core-server/              # Ktor 3.x CIO TLS 1.3 server (:8443), Auth/JWT, ErrorEnvelope middleware
├── core-events/              # EventBus, monotonic seq, 500-event ring buffer, Room audit DB
├── core-privileges/          # Shizuku API 13.x lifecycle, CapabilityRegistry, Restricted Settings helper
├── feature-screen/           # ScreenEngine, SBSP/1 TLS server (:8444), ShizukuScrcpyAdapter, MediaProjectionAdapter
├── feature-notifications/    # SynkroNotificationListenerService, RemoteInput, icon cache
├── feature-sms/              # ContentResolver SMS reader, SmsManager sender + idempotency + receivers
├── feature-commands/         # CommandPolicyEngine, Allowlist templates, Shizuku process runner
├── feature-location/         # LocationEngine (Framework + optional GMS flavor), SynkroLocationService
├── feature-files/            # StorageRootManager (AllFiles + SAF + Legacy), Range download, Resumable uploads
├── feature-connectivity/     # NetworkCallback, Tailscale TUN detector, optional Shizuku radio controller
└── feature-battery/          # BatteryReceiver, alert engine, Synkro power-saver hooks
```

---

## Non-Negotiable Implementation Rules
- **Minimum SDK 29 / Target SDK 35** (Kotlin 2.x, Coroutines, Ktor CIO).
- **Never** use `foregroundServiceType="dataSync"` for the persistent daemon (use `specialUse`); start `location` and `mediaProjection` FGS *only* when those features are active.
- **Never** modify files under `shared/` directly; file a Contract Change Request per `management/AGENT_COORDINATION.md`.
- Maintain `server/android/IMPLEMENTATION.md` with task progress, contract test results, and OEM/OS deviations.
