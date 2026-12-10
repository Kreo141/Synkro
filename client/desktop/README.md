# Synkro Desktop Client (`client/desktop/`)

> **Status:** Pre-Implementation Planning Stub — **Do not begin coding until Milestone 0 (`management/DECISIONS.md`) is approved by the project owner.**

---

## Agent Onboarding Checklist

Before writing any code in `client/desktop/`, the Desktop Client Agent MUST read:
1. [`../../docs/ARCHITECTURE.md`](../../docs/ARCHITECTURE.md) (Section 4: Desktop Client Architecture & Native Video Pipeline)
2. [`../../docs/TECH_STACK.md`](../../docs/TECH_STACK.md) (Tauri v2 + Rust `ffmpeg-next`/`wgpu`/`winit` + LGPL FFmpeg constraint)
3. [`../../docs/SECURITY.md`](../../docs/SECURITY.md) (`rustls` SPKI pinning, `keyring` secret storage, Ed25519 identity)
4. [`../../shared/contracts/API_SPECIFICATION.md`](../../shared/contracts/API_SPECIFICATION.md) & [`../../shared/contracts/openapi.yaml`](../../shared/contracts/openapi.yaml)
5. [`../../shared/contracts/WEBSOCKET_SPECIFICATION.md`](../../shared/contracts/WEBSOCKET_SPECIFICATION.md)
6. [`../../shared/protocols/STREAM_BINARY_PROTOCOL.md`](../../shared/protocols/STREAM_BINARY_PROTOCOL.md)
7. [`../../shared/contracts/ERROR_HANDLING.md`](../../shared/contracts/ERROR_HANDLING.md) & [`../../shared/contracts/VERSIONING.md`](../../shared/contracts/VERSIONING.md)
8. [`../../management/TASKS.md`](../../management/TASKS.md) (Tasks `C-01` through `C-17`) & [`../../management/AGENT_COORDINATION.md`](../../management/AGENT_COORDINATION.md)

---

## Planned Application Structure

```text
client/desktop/
├── package.json              # pnpm + React 19 + TypeScript 5 + Vite + Tailwind + MapLibre GL + xterm.js
├── src/
│   ├── contracts/            # Generated TypeScript types from shared/contracts/openapi.yaml
│   └── features/             # devices, screen-controls, notifications, sms, files, location, console, telemetry
└── src-tauri/
    ├── Cargo.toml            # Tauri v2, tokio, reqwest+rustls, tokio-tungstenite, ed25519-dalek, keyring, ffmpeg-next, wgpu, winit
    └── src/
        ├── net/              # SPKI-pinned TLS 1.3 HTTP + WSS reconnect/replay client
        ├── auth/             # Pairing, OS keychain storage, token refresh coalescing, Ed25519 challenge
        ├── transfer/         # Resumable chunked upload/download queue + SHA-256 verification
        ├── stream/           # SBSP/1 TLS :8444 client framer + congestion/RTT telemetry
        ├── decoder/          # libavcodec (VA-API Linux / D3D11VA Windows / SW fallback)
        └── viewport/         # Native winit + wgpu NV12->RGB mirror window & HiDPI input capture
```

---

## Non-Negotiable Implementation Rules
- **Linux (X11 & Wayland) and Windows 10/11** first-class parity.
- **Never** rely on WebKitGTK WebCodecs for video decoding; keep live video decoding/rendering strictly in the native Rust `ffmpeg-next` + `wgpu` viewport.
- **Link LGPL-2.1 FFmpeg builds only** (no `--enable-gpl` / `--enable-nonfree`).
- **Never** store private keys or refresh tokens in plaintext files (use OS keychain via `keyring`).
- **Never** modify files under `shared/` directly; file a Contract Change Request per `management/AGENT_COORDINATION.md`.
- Maintain `client/desktop/IMPLEMENTATION.md` with task progress, mock contract test results, and platform/GPU findings.
