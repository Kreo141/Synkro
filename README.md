# Synkro

Synkro lets you mirror and control your Android phone from a Linux or Windows desktop over Tailscale. The Android app hosts the server. The desktop uses a native FFmpeg and wgpu mirror window alongside a Tauri control panel.

**Development status** — All software implementation milestones (**M0–M5** plus **M6** automated security verification, live Kotlin ↔ Rust pinned TLS 1.3 E2E suite, and release packaging CI) are complete and verified in automated tests. All physical-device hardware checks (`IG-2` through `M6` soak/matrix) are consolidated in [FINAL_PHYSICAL_TEST_RUNBOOK.md](management/FINAL_PHYSICAL_TEST_RUNBOOK.md) for final owner sign-off prior to `v1.0.0`.

## Implemented Features (`contracts-v1.0.0`)

- **Security & Connectivity (M1):** TLS 1.3-only SPKI certificate pinning, QR/code out-of-band pairing with on-device approval, Ed25519 challenge-response, rotating refresh tokens with reuse family revocation, OS keychain storage, full-duplex WSS with 500-event replay buffer, Kill Switch (`4005`), and redacted audit log.
- **Native Screen Mirroring & Input (M2):** `SBSP/1` (`:8444`) hardware-decoded FFmpeg (LGPL-2.1 dynamic) + `wgpu` NV12 viewport with Shizuku + `scrcpy-server` v3.3.4 (touch, keyboard, clipboard, screen-off) and MediaProjection + optional Accessibility fallback.
- **Notifications, Battery & Connectivity (M3):** Live Notification Center with cached icons, dismiss, and inline `RemoteInput` replies; battery telemetry/thermal alerts and Synkro power-saving hooks; Tailscale/Wi-Fi/Cellular monitoring with sole-radio safety guard.
- **SMS Management & Transparent Location (M4):** Paginated SMS inbox with dual-SIM selector, 24h `client_message_id` idempotent sends, live delivery status, and explicit non-default-SMS read-only boundaries; pure-FOSS `LocationManager` on-demand + periodic tracking with MapLibre GL + OpenStreetMap desktop map and one-tap Android notification-shade Pause.
- **Resumable File Manager & Remote Debugging Console (M5):** Shared-storage browsing (`MANAGE_EXTERNAL_STORAGE` + SAF fallback) with path-traversal/symlink/`Android/data` guards, resumable chunked uploads (`PATCH` + per-chunk & full SHA-256), RFC 9110 `Range` `.part` downloads, and 3-tier remote command engine (`readonly` / `mutating` / opt-in `arbitrary`) with Shizuku live `xterm.js` streaming and cancellation.
- **Hardening & Release Packaging (M6):** Live Kotlin ↔ Rust pinned TLS 1.3 E2E + `I-06` security sweep (`integration-m1.yml`), environment-variable Android release signing, and LGPL-2.1 FFmpeg-audited release workflow (`release.yml`).

## Choose a streaming mode

| Mode | How it starts | Input and limitations |
| --- | --- | --- |
| Shizuku + scrcpy 3.3.4 | Start Shizuku and authorize Synkro on the phone. Auto prefers this path. | Touch, keyboard, navigation, clipboard and optional physical screen-off. Device policies can limit controls. |
| MediaProjection | Tap the Synkro notification and approve Android's screen sharing dialog each session. | View-only by default without Accessibility. Optional gestures, navigation and best-effort text with **Synkro Remote Input** enabled. No raw keys, clipboard sync or screen-off. |

## Try it

1. Download a matching Android + desktop pair from the [GitHub Releases](https://github.com/Kreo141/Synkro/releases) page (always pick both files from the same release):
   - **Android preview:** `synkro-android-debug.apk` — install this APK for testing (`synkro-android-app-release-unsigned.apk` must be signed before Android can install it).
   - **Linux x86_64 (Debian 13, Ubuntu 24.04+, Linux Mint 22.x):** `synkro-desktop-linux-x86_64.tar.gz` — extract, keep `lib/` beside the binary, and run `./synkro-desktop-linux-x86_64/synkro-desktop` (LGPL FFmpeg shared libraries are bundled; only standard WebKitGTK 4.1 / GTK 3 system runtimes are required).
   - **Windows x86_64:** `synkro-desktop-windows-x86_64.zip` — extract and keep the LGPL-2.1 FFmpeg DLLs beside the executable.
   - *(Optional)* Verify downloads against `SHA256SUMS.txt` from the same release, or use matching commit artifacts from [Android Server CI](https://github.com/Kreo141/Synkro/actions/workflows/android-server.yml) and [Desktop Client CI](https://github.com/Kreo141/Synkro/actions/workflows/desktop-client.yml) for untagged builds.
2. Put both devices on your private tailnet. Allow TCP 8443 for HTTPS/WSS and 8444 for the SBSP/1 stream between them. Keep both ports off the public internet.
3. Install the APK, follow the onboarding steps (Tailscale, Shizuku, Android 13–16 Restricted Settings) in [FINAL_PHYSICAL_TEST_RUNBOOK.md](management/FINAL_PHYSICAL_TEST_RUNBOOK.md), tap **Start Server**, and pair from the Desktop Pairing Wizard.
4. Connect WSS to access Screen Mirroring, Notifications, SMS Inbox, File Explorer, Location Map, Remote Console, and Battery & Connectivity telemetry.

Protected surfaces can appear black. Synkro leaves Android's secure content protection in place. Only enable Accessibility if you want fallback remote input. See [Android's MediaProjection lifecycle](https://developer.android.com/media/grow/media-projection) and [Synkro security](docs/SECURITY.md).

## Develop and verify

Use JDK 21, Gradle 8.11.1, Android SDK 35, Rust stable, Node 22 and pnpm. The [Android workflow](.github/workflows/android-server.yml) downloads the pinned scrcpy asset and verifies its SHA-256 before assembly. The [desktop workflow](.github/workflows/desktop-client.yml) lists the native dependencies and platform-specific build steps.

```sh
# From the repository root, with the verified scrcpy asset in place
(cd server/android && gradle :core-events:test :core-server:test testDebugUnitTest assembleDebug)
(cd client/desktop && pnpm install --no-frozen-lockfile && pnpm run typecheck && pnpm test && pnpm run build)
cargo test --manifest-path client/desktop/src-tauri/Cargo.toml --no-default-features
cargo build --manifest-path client/desktop/src-tauri/Cargo.toml --release --features custom-protocol,native-video
python3 shared/scripts/validate_contracts.py --strict-external
python3 shared/scripts/generate_sbsp_fixtures.py --verify
```

Install [the pinned contract validators](shared/scripts/requirements-ci.txt) into a Python virtual environment for strict validation. The [integration workflow](.github/workflows/integration-m1.yml) runs the full live Kotlin ↔ Rust loopback E2E and `I-06` security suite across M1–M5. Physical hardware verification steps are consolidated in [FINAL_PHYSICAL_TEST_RUNBOOK.md](management/FINAL_PHYSICAL_TEST_RUNBOOK.md).

- [Android implementation](server/android/IMPLEMENTATION.md) · [Desktop implementation](client/desktop/IMPLEMENTATION.md)
- [Architecture](docs/ARCHITECTURE.md) · [Android privileges](docs/ANDROID_PRIVILEGES.md) · [Decisions](management/DECISIONS.md)
- [REST](shared/contracts/API_SPECIFICATION.md) · [Events](shared/contracts/WEBSOCKET_SPECIFICATION.md) · [SBSP/1](shared/protocols/STREAM_BINARY_PROTOCOL.md) · [Versioning](shared/contracts/VERSIONING.md)
- [Roadmap](management/ROADMAP.md) · [Tasks](management/TASKS.md) · [Test strategy](management/TESTING_STRATEGY.md) · [Final Physical Test Runbook](management/FINAL_PHYSICAL_TEST_RUNBOOK.md)
