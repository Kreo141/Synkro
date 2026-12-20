# Synkro — Implementation Roadmap

Development follows the four-phase contract-first workflow (Define Features → Define Contracts → Independent Server & Client Implementation → Integration Verification). Milestones are sliced vertically so the highest-risk technical assumptions (Shizuku + `scrcpy-server` 3.x + `SBSP/1` + native Rust FFmpeg/wgpu decoding) are proven **first** (fail-fast).

---

## Milestone Overview

```mermaid
flowchart LR
    M0["M0: Approval &\nContract Freeze"] --> M1["M1: Foundation,\nTLS Auth & Spikes"]
    M1 --> M2["M2: Screen Streaming\n& Remote Control (MVP)"]
    M2 --> M3["M3: Notifications,\nBattery & Connectivity"]
    M3 --> M4["M4: SMS &\nLocation Monitoring"]
    M4 --> M5["M5: Resumable Files &\nRemote Debugging"]
    M5 --> M6["M6: Hardening, Soak,\nMatrix & Release 1.0"]
```

---

## Milestone Breakdown & Exit Gates

### Milestone 0 — Architecture Approval & Contract Freeze *(Complete)*
- **Goal:** Owner reviews and approves ADRs (`DECISIONS.md`), tech stack, and `shared/` contracts (`v1.0.0`).
- **Deliverables:** Approved `docs/*`, `shared/*`, `management/*`; Git tag `contracts-v1.0.0`.
- **Exit Gate:** All pending ADRs marked `Accepted`; zero unresolved schema lint warnings; Server and Client agents unlocked for Phase 3.

### Milestone 1 — Foundation, Security, Tailscale Connectivity & Risk Spikes *(Complete)*
- **Goal:** Establish independent Android & Desktop project scaffolds, TLS 1.3 SPKI certificate pinning, out-of-band pairing, JWT/Ed25519 auth, WebSocket reconnect/replay bus, AND complete the fail-fast technical spikes (Shizuku + `scrcpy-server` 3.x bridge on Android 14/15; Rust `ffmpeg-next` + `wgpu` VA-API/D3D11VA decode on Linux/Windows).
- **Parallelism:** Server tasks `S-01..S-06` and Client tasks `C-01..C-06` run completely in parallel against mock contracts, converging at **Integration Gate IG-1**.
- **Exit Gate (IG-1):** Desktop pairs with Android over Tailscale via QR/code, pins SPKI fingerprint, maintains WSS heartbeat across Wi-Fi ↔ 5G switch, and passes automated Auth + Health + Capabilities contract tests.

### Milestone 2 — Remote Screen Streaming & Input Control (Primary MVP) *(Checkpoint 3, IG-2 open)*
- **Progress:** S-07–S-11 and C-07–C-10 implemented. The owner validated primary streaming on Infinix X6853 / Android 16 and Linux at `bc4ab29`. Complete the [IG-2 runbook](IG2_VERIFICATION_RUNBOOK.md) and obtain owner confirmation before starting Milestone 3.
- **Goal:** Deliver real-time mirroring over `SBSP/1` (`:8444`). Shizuku and scrcpy provide full input and clipboard sync. MediaProjection requires local approval and supports optional Accessibility gestures, navigation and best-effort text.
- **Parallelism:** Server `S-07..S-11` and Client `C-07..C-10` run in parallel using synthetic H.264 test vectors and `SBSP/1` protocol simulators, converging at **Integration Gate IG-2**.
- **Exit Gate (IG-2):** Glass-to-glass latency ≤ 80 ms on LAN/P2P, rotation & dynamic quality `PATCH` work cleanly, input coordinates accurate within ±2 px, `FLAG_SECURE` & Fallback consent UX verified, 60-minute continuous stream shows zero memory leak.

### Milestone 3 — Notifications, Battery Protection & Connectivity Resilience
- **Goal:** Implement live notification sync/dismiss/`RemoteInput` replies, battery telemetry/alerts/Synkro power-saving throttling, connectivity telemetry, and Android 15 `specialUse` FGS + `WorkManager` persistence.
- **Exit Gate (IG-3):** Notifications post/dismiss/reply within 1s; battery alerts trigger dismissible notifications without blocking device; Android server survives 12h Doze/idle soak test at ≤ 1.5%/hr drain.

### Milestone 4 — SMS Management & Transparent Location Monitoring
- **Goal:** Implement read/send/delivery-status SMS management (without Default SMS role) with Android 13–15 Restricted Settings onboarding, plus on-demand and periodic location tracking (`LocationManager` core + optional GMS fused flavor) with MapLibre GL desktop map and one-tap on-device pause.
- **Exit Gate (IG-4):** Idempotent SMS send + delivery status verified on physical SIM; SMS read-only/no-delete boundaries reflected cleanly in UI; periodic location displays persistent Android indicator and pauses immediately from notification shade.

### Milestone 5 — Resumable File Management & Remote Debugging Console
- **Goal:** Implement shared-storage file browsing (`MANAGE_EXTERNAL_STORAGE` + SAF fallback), RFC 9110 Range downloads, chunked resumable uploads with SHA-256 verification, and Shizuku tiered remote command execution with live `xterm.js` streaming and on-device audit log.
- **Exit Gate (IG-5):** 1 GB upload and download survive mid-transfer Tailscale/Wi-Fi drop and resume with 100% SHA-256 match; path traversal & `Android/data` restrictions verified; arbitrary shell blocked until explicitly toggled on-device.

### Milestone 6 — Compatibility Matrix, Security Audit, Soak Testing & v1.0 Release
- **Goal:** Full Android 10–15 compatibility sweep (AOSP/Pixel, Samsung One UI, Xiaomi HyperOS), Linux (X11/Wayland, Intel/AMD/NVIDIA) + Windows 10/11 desktop verification, TLS negative security tests, 24h stability soak, signed release packaging (APK + AppImage/`.deb` + Windows `.msi`).
- **Exit Gate (Release 1.0):** All P0 and P1 requirements in `docs/REQUIREMENTS.md` verified, zero critical/high defects, complete user setup guide (Tailscale + Shizuku + Restricted Settings).

---

## Post-1.0 Backlog (P2 / Future)
- Audio forwarding over `SBSP/1` (Android 11+ via `scrcpy-server` Opus/AAC stream; additive minor bump `SBSP/1.1`).
- Virtual display desktop mode (`scrcpy --new-display`) on supported Android 14/15 devices.
- Optional QUIC datagram transport (`transport: "quic"`) for extreme packet-loss cellular environments.
- Optional Headscale quick-setup documentation.
- Multi-device tiled monitoring view in Desktop Client.
