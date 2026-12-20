# Synkro

Synkro lets you mirror and control your Android phone from a Linux or Windows desktop over Tailscale. The Android app hosts the server. The desktop uses a native FFmpeg and wgpu mirror window alongside a Tauri control panel.

**Development status** — Milestones 0 and 1 are complete. Milestone 2, Checkpoint 3 is implemented and awaiting [physical IG-2 verification](management/IG2_VERIFICATION_RUNBOOK.md) and owner sign-off. The owner validated primary streaming on an Infinix X6853 running Android 16 with Linux at `bc4ab29`. Formal latency, endurance and fallback results are still pending. Later roadmap features remain planned.

## Choose a streaming mode

| Mode | How it starts | Input and limitations |
| --- | --- | --- |
| Shizuku + scrcpy 3.3.4 | Start Shizuku and authorize Synkro on the phone. Auto prefers this path. | Touch, keyboard, navigation, clipboard and optional physical screen-off. Device policies can limit controls. |
| MediaProjection | Tap the Synkro notification and approve Android's screen sharing dialog each session. | View-only by default without Accessibility. Optional gestures, navigation and best-effort text with **Synkro Remote Input** enabled. No raw keys, clipboard sync or screen-off. |

## Try it

1. Download `synkro-android-debug-apk` from [Android Server CI](https://github.com/Kreo141/Synkro/actions/workflows/android-server.yml) and `synkro-desktop-linux` or `synkro-desktop-windows` from [Desktop Client CI](https://github.com/Kreo141/Synkro/actions/workflows/desktop-client.yml) for the same commit. These are development builds. Keep the Windows DLLs beside the executable. On Linux, run `chmod +x synkro-desktop && ./synkro-desktop` with the matching FFmpeg and WebKitGTK runtimes.
2. Put both devices on your private tailnet. Allow TCP 8443 for HTTPS/WSS and 8444 for the SBSP/1 stream between them. Keep both ports off the public internet.
3. Install the APK, allow Synkro notifications and tap **Start Server**. On **Pairing**, open a pairing window. Enter the phone's Tailscale address, port, code and fingerprint on the desktop. Compare the fingerprint on the phone and approve the pairing there. See the [pairing guide](management/IG1_VERIFICATION_RUNBOOK.md).
4. Connect WSS and open **Native Screen Mirror → Stream settings**. Choose a mode, resolution, frame rate, bitrate and codec. Start with H.264 and **Launch Native Mirror**. For fallback, approve on the phone within 60 seconds.
5. Use **Apply settings** for live quality changes. The frozen v1 API negotiates the codec at session creation, so **Restart with new codec** starts another session and requires new fallback consent. Stop from the desktop or the phone.

Protected surfaces can appear black. Synkro leaves Android's secure content protection in place. Only enable Accessibility if you want fallback remote input. It allows gestures and access to the focused editable field. See [Android's MediaProjection lifecycle](https://developer.android.com/media/grow/media-projection) and [Synkro security](docs/SECURITY.md).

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

Install [the pinned contract validators](shared/scripts/requirements-ci.txt) into a Python virtual environment for strict validation. The [integration workflow](.github/workflows/integration-m1.yml) runs the live Kotlin ↔ Rust loopback suite with simulated screen backends. Hardware results belong in the [IG-2 runbook](management/IG2_VERIFICATION_RUNBOOK.md).

- [Android implementation](server/android/IMPLEMENTATION.md) · [Desktop implementation](client/desktop/IMPLEMENTATION.md)
- [Architecture](docs/ARCHITECTURE.md) · [Android privileges](docs/ANDROID_PRIVILEGES.md) · [Decisions](management/DECISIONS.md)
- [REST](shared/contracts/API_SPECIFICATION.md) · [Events](shared/contracts/WEBSOCKET_SPECIFICATION.md) · [SBSP/1](shared/protocols/STREAM_BINARY_PROTOCOL.md) · [Versioning](shared/contracts/VERSIONING.md)
- [Roadmap](management/ROADMAP.md) · [Tasks](management/TASKS.md) · [Test strategy](management/TESTING_STRATEGY.md)
