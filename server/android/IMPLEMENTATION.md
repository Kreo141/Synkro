# Synkro Android Server — Implementation Log (`server/android/`)

- **Contract Baseline:** `contracts-v1.0.0` (strictly read-only under `shared/`)
- **SDK Targets:** `minSdk = 29` (Android 10), `targetSdk = 35` (Android 15), `compileSdk = 35`, JVM Target 17
- **Toolchain Target:** Gradle `8.11.1`, AGP `8.7.3`, Kotlin `2.0.21`, KSP `2.0.21-1.0.28`, Ktor `3.0.3` (CIO), `kotlinx.serialization` `1.7.3`, BouncyCastle `1.79`, Hilt `2.52`, Room `2.6.1`, WorkManager `2.10.0`, Shizuku API `13.1.5`, ZXing Core `3.5.3`, JUnit 5 (`5.11.3`) + JUnit 4 (`4.13.2`)

---

## Task Progress (Milestone 1)

| Task | Scope | Status | Notes |
| :--- | :--- | :--- | :--- |
| **S-01** | Scaffold Gradle multi-module Android project (SDK 29–35) + canonical `contracts-v1.0.0` DTOs & fixture unit tests | **CI Passed (`c600bb2`)** | 12 Gradle modules, version catalog, manifests, canonical DTOs (`common`, `device`, `websocket-envelope`), JUnit 5 golden fixture tests. |
| **S-02** | Android Keystore TLS 1.3 cert manager & SPKI fingerprint generator | **CI Passed (`c600bb2`)** | `TlsCertificateProvider`, `SpkiFingerprint`, strict TLS 1.3 `Tls13Config` (`:core-server`), `AndroidKeystoreTlsProvider` (`:app`), `Tls13AndSpkiTest` (TLS 1.3 accept / TLS 1.2 reject). |
| **S-03** | Embedded Ktor CIO server, error middleware & `/api/v1/health` | **CI Passed (`c600bb2`)** | `SynkroApiException`, `configureSynkroServer(...)`, standard headers, `426 INVALID_PROTOCOL_VERSION`, `StatusPages` -> `ErrorEnvelope`, `GET /api/v1/health`, `SynkroHttpServer`. |
| **S-04** | Pairing, Ed25519 challenge-response, rotating refresh tokens & Room audit store | **CI Passed (`c600bb2`)** | `PairingService`, `TokenService`, `ChallengeService`, `SynkroBearerAuth`, bodyless self-revoking `POST /api/v1/auth/revoke`, `AuditLogRedactor`, Room DB/DAOs/Repositories, `AndroidKeystoreJwtKeyProvider`, Hilt wiring. |
| **S-05** | WebSocket `/ws/v1/events` bus, 500-event ring buffer & `SynkroCoreService` (`specialUse`) | **CI Passed (`c600bb2`)** | `InMemorySynkroEventBus`, `WsSessionRegistry`, `/ws/v1/events` route (`4001`/`4002`/`4003`/`4004`/`4005`/`4008`), `SynkroCoreService` (`specialUse`), `SynkroBootReceiver`, `ServerWatchdogWorker`. |
| **S-06** | `CapabilityRegistry`, Shizuku binder manager & Android companion setup UI | **CI Passed (`50669f7`)** | `:core-privileges` (`ShizukuStateManager`, `OwnerMasterSwitches`, `PermissionProbe`, `DefaultCapabilityRegistry` + live `capability.changed`, `AndroidDeviceStatusProvider`); `:core-server` Bearer-protected `GET /api/v1/device/status` & `GET /api/v1/capabilities`; `:app` Hilt wiring, `SynkroCoreService` capability observation, canonical cross-app `synkro://pair` QR URI + ZXing bitmap, Compose M3 Companion UI, and unit tests. |
| **IG-1 (I-01 Server E2E Harness)** | Live TLS 1.3 + Ktor CIO server harness & loopback control sidecar for cross-app Kotlin ↔ Rust E2E suite | **Signed Off (`1b8cd87`)** | Added `WsSessionRegistry.disconnectAll(closeCode, reason)` (`:core-server` main), test-only `M1IntegrationServerMain.kt` + `M1IntegrationServerHarnessTest.kt` (`core-server/src/test/kotlin`), `:core-server:runM1IntegrationServer` Gradle `JavaExec` task, and physical-device Conscrypt TLS 1.3 fixes. |

---

## Task Progress (Milestone 2)

| Task | Scope | Status | Notes |
| :--- | :--- | :--- | :--- |
| **S-07** | `SBSP/1` TLS 1.3 framed server (`:8444`), wire codec, single-use `stream_token` handshake, congestion frame-dropper, rotation race guard, `KEEPALIVE_PING`/`PONG`, and `/api/v1/stream/sessions` REST lifecycle + `:app` wiring | **Verified Live on Android 16** | Pure-JVM codec/server/REST in `:core-server` with byte-for-byte parity on all 6 `shared/fixtures/sbsp/*.bin` vectors and 5 stream JSON fixtures; live Infinix X6853 Shizuku (`uid=2000, v13`) + TLS 1.3 verified PASS. |
| **M1 Polish (4 items)** | `POST_NOTIFICATIONS` runtime prompt (API 33+), `"Android 13-15"` -> `"Android 13+"` copy update, OEM Background Freezer Guidance Card, and explicit `Re-Check Permissions` banner feedback | **Verified Live on Android 16** | Updated `MainActivity`, `SynkroCompanionApp`, `CompanionViewModel`, `CapabilityRegistry`, and unit tests. |
| **S-08 + S-09** | `ShizukuScrcpyAdapter` (pinned `scrcpy-server` v3.3.4 SHA-256 verified, SELinux-safe Shizuku `UserService` + nonce-authenticated loopback bridge, video/control translators, H.264/H.265 SPS rotation detection, dynamic `PATCH` reconfigure) + Physical Screen-Off (`SET_DISPLAY_POWER` with guaranteed restore) + Bi-Directional Clipboard Sync + 1-line tab wrap fix | **Primary streaming validated by owner on Infinix X6853 / Android 16 and Linux at `bc4ab29`. Formal IG-2 pending.** | Implemented in `:feature-screen` with AIDL `ISynkroScrcpyUserService`, `SynkroScrcpyUserService`, `ShizukuScrcpyAdapter`, `ShizukuScrcpyStreamBackendProvider`, `OwnerSwitchesSnapshot.clipboardSync`, Hilt wiring in `ServerModule`, and unit tests (`ScrcpyProtocolTest`, `ShizukuScrcpyAdapterTest`). |
| **S-10** | MediaProjection, system consent, hardware H.264/H.265 and rotation | **Implemented** | Hardware and consent checks pending IG-2. |
| **S-11** | Optional Accessibility remote input and capabilities | **Implemented** | Physical gesture, text and accuracy checks pending IG-2. |

---

## Synchronization Checkpoint 3 (Task S-06) — Files Created & Modified

### `:core-server`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/http/DeviceRoutes.kt` (`DeviceStatusProvider`, `CapabilitiesProvider`, Bearer-protected `GET /api/v1/device/status` & `GET /api/v1/capabilities`)
- Updated `core-server/src/main/kotlin/com/synkro/server/core/server/http/SynkroServerModule.kt` (wired `deviceStatusProvider`, `capabilitiesProvider`, and `configureDeviceRoutes`)
- Updated `core-server/src/test/kotlin/com/synkro/server/core/server/TestFakes.kt` (added default device/capabilities test providers)
- Added `core-server/src/test/kotlin/com/synkro/server/core/server/http/DeviceRoutesTest.kt` (JUnit 5 tests for auth enforcement, schema invariants, headers, and revocation)

### `:core-privileges`
- Added `core-privileges/src/main/kotlin/com/synkro/server/core/privileges/ShizukuStateManager.kt` (`ShizukuState`, `ShizukuStateManager`, `AndroidShizukuStateManager` using Shizuku API 13.1.5 sticky/dead/permission listeners)
- Added `core-privileges/src/main/kotlin/com/synkro/server/core/privileges/OwnerMasterSwitches.kt` (`OwnerSwitchesSnapshot` with all 12 switches from `docs/SECURITY.md` §4.1, `SharedPrefsOwnerMasterSwitchesStore`, `InMemoryOwnerMasterSwitchesStore`)
- Added `core-privileges/src/main/kotlin/com/synkro/server/core/privileges/PermissionProbe.kt` (`PermissionSnapshot`, `PermissionProbe`, `AndroidPermissionProbe` covering API 29–35 runtime/special permissions + Restricted Settings hints)
- Updated `core-privileges/src/main/kotlin/com/synkro/server/core/privileges/CapabilityRegistry.kt` (`CapabilityRegistry` + `DefaultCapabilityRegistry` producing all 9 canonical `CapabilitiesSnapshot` entries and semantically deduplicated live `capability.changed` WS events)
- Added `core-privileges/src/main/kotlin/com/synkro/server/core/privileges/AndroidDeviceStatusProvider.kt` (`DisplayRotationMapper`, `AndroidDeviceStatusProvider` producing canonical `DeviceStatus`)
- Added `core-privileges/src/test/kotlin/com/synkro/server/core/privileges/CapabilityRegistryTest.kt` (JUnit 4 unit tests covering Shizuku bind/dead transitions, owner switch toggles, deduplication, Android 13–15 Restricted Settings hints, and rotation degree invariants)

### `:app` & Build Catalog
- Updated `gradle/libs.versions.toml` & `app/build.gradle.kts` (added `zxing-core` 3.5.3, `androidx-lifecycle-runtime-compose`, `androidx-lifecycle-viewmodel-ktx`)
- Added `app/src/main/kotlin/com/synkro/server/ui/pairing/QrPairingUri.kt` (cross-app QR URI builder/parser matching Desktop Client C-05)
- Added `app/src/main/kotlin/com/synkro/server/ui/pairing/QrCodeBitmapGenerator.kt` (ZXing QR bitmap generator)
- Added `app/src/main/kotlin/com/synkro/server/ui/LocalHostAddressProvider.kt` (Tailscale `100.64.0.0/10` -> LAN IPv4 host resolver + `ServerControlActions`)
- Added `app/src/main/kotlin/com/synkro/server/ui/CompanionViewModel.kt` (`@HiltViewModel` managing server controls, Kill Switch, Shizuku, capabilities, owner switches, 5m QR pairing countdown, incoming approval dialog, paired client revocation, and redacted audit logs)
- Added `app/src/main/kotlin/com/synkro/server/ui/SynkroCompanionApp.kt` (Material 3 Compose UI: Dashboard/Kill Switch, Pairing/QR + Approval Dialog, Clients/Audit Log, Android 13–15 Restricted Settings Wizard with system Settings deep-links)
- Updated `app/src/main/kotlin/com/synkro/server/MainActivity.kt` (hosts `SynkroCompanionApp` with `CompanionViewModel`)
- Updated `app/src/main/kotlin/com/synkro/server/di/ServerModule.kt` (Hilt bindings/providers for `:core-privileges`, `DeviceStatusProvider`, `CapabilitiesProvider`, `HostAddressProvider`, `ServerControlActions`)
- Updated `app/src/main/kotlin/com/synkro/server/service/SynkroCoreService.kt` (starts/stops `ShizukuStateManager` and `CapabilityRegistry.startObserving(serviceScope)`)
- Added `app/src/test/kotlin/com/synkro/server/ui/pairing/QrPairingUriTest.kt`
- Added `app/src/test/kotlin/com/synkro/server/ui/CompanionViewModelTest.kt`

---

## Cross-App QR Pairing URI Format (Desktop C-05 Parity)

```text
synkro://pair?v=1&host=<tailscale-or-local-host>&port=8443&code=<8-char-code>&spki=<url-encoded-sha256:base64url>&name=<url-encoded-device-name>
```

---

## Build & Verification Results (Honest Log)

### 1. CI Verification History
- **Checkpoint 2 (`c600bb2`):** GitHub Actions `Android Server CI` passed **100% green** across both `jvm-contract-tests` (`:core-events`, `:core-server`) and `android-build-and-tests` (`:app`, `:core-privileges`, `:feature-*`, `assembleDebug`).
- **Checkpoint 3 (`1817a08` triage & fix):**
  - `jvm-contract-tests` (`:core-events:test` + `:core-server:test`, including `DeviceRoutesTest`) PASSED GREEN, and `:core-privileges` compiled cleanly.
  - Fixed `CapabilityRegistryTest` failure (`CapabilityRegistry.kt`): removed `.drop(1)` from `DefaultCapabilityRegistry.startObserving(scope)` collectors so early `StateFlow` transitions before collector startup are never dropped (unchanged initial replays remain deduplicated by `SemanticState`), and added `testScheduler.runCurrent()` right after `startObserving` in `CapabilityRegistryTest.kt`.
  - Proactive fix in `CompanionViewModelTest.kt`: wrapped test body in `try { ... } finally { viewModel.viewModelScope.cancel(); collectJob.cancel() }` and launched `async(dispatcher)` so coroutine scheduling and cleanup are deterministic before `runTest` completes.
- **Checkpoint 3 (CI Run #5 triage & fix):**
  - `jvm-contract-tests`, `:core-privileges:testDebugUnitTest`, `:app:compileDebugKotlin`, `:app:hiltJavaCompileDebug`, and DEX packaging all PASSED GREEN.
- **Checkpoint 3 (`50669f7`):** GitHub Actions `Android Server CI` passed **100% green** across `jvm-contract-tests` (`:core-events`, `:core-server`) and `android-build-and-tests` (`:core-privileges`, `:app`, `assembleDebug`).
- **Milestone 1 Integration Gate (`IG-1` / Task `I-01` Server E2E Harness):**
  - Added `WsSessionRegistry.disconnectAll(closeCode: Short, reason: String): Int` in `core-server` main for clean bulk disconnect / simulated network drop.
  - Added test-only `core-server/src/test/kotlin/com/synkro/server/core/server/e2e/M1IntegrationServerMain.kt` booting real `SynkroHttpServer` (strict TLS 1.3 + Ktor CIO, `heartbeatIntervalMs = 1000`), writing atomic `SYNKRO_E2E_READY_FILE`, and serving loopback control endpoints (`/control/open-pairing`, `/control/set-approval`, `/control/emit-capability-changed`, `/control/emit-burst`, `/control/drop-ws`, `/control/kill-switch`, `/control/shutdown`).
  - Added `M1IntegrationServerHarnessTest.kt` (live TLS 1.3 `GET /api/v1/health` + atomic ready file + all 7 control endpoints).
  - Registered `:core-server:runM1IntegrationServer` (`JavaExec` using `test` runtimeClasspath, forwarding `SYNKRO_E2E_*` env vars via configuration-cache-safe `providers.environmentVariablesPrefixedBy`).
- **Real-Device `IG-1` TLS 1.3 Fix (`tlsv1 alert internal error` on Android Conscrypt/BoringSSL):**
  - Root cause: Android Conscrypt/BoringSSL signs TLS 1.3 `CertificateVerify` using `NONEwithECDSA` (`KeyProperties.DIGEST_NONE`), which was omitted from the `v1` Keystore `KeyGenParameterSpec`; additionally `KeyManagerFactory.init(androidKeyStore, null)` can mis-select aliases when multiple keys exist in `AndroidKeyStore`.
  - Updated `TlsCertificateProvider` (`core-server`) to expose `keyManagers: Array<KeyManager>`, introduced pure-JVM `SingleAliasX509ExtendedKeyManager` (matching `"EC"`, `"EC_EC"`, `"ECDSA"`), and added a live TLS 1.3 unit test in `Tls13AndSpkiTest.kt`.
  - Updated `AndroidKeystoreTlsProvider` (`app`) to add `KeyProperties.DIGEST_NONE`, bump `KEY_ALIAS` to `synkro_server_tls_p256_v2` (cleaning up legacy `v1`), and wire `SingleAliasX509ExtendedKeyManager` directly.
  - Added explicit failure logging in `SynkroHttpServer.bridgeConnection` (`logger.warn`) and `SynkroCoreService.onStartCommand` (`Log.e`).
- **Real-Device `IG-1` Follow-Up Fix (Conscrypt `"GENERIC"` KeyType + AndroidKeyStore AES-256-GCM Wrapped PKCS12):**
  - Root cause confirmed on physical Android device: Android Conscrypt TLS 1.3 queries `X509ExtendedKeyManager.chooseServerAlias("GENERIC", ...)`, which previously returned `null`.
  - Updated `SingleAliasX509ExtendedKeyManager` (`core-server`) to accept `"GENERIC"` and `"UNKNOWN"` alongside `"EC"` / `"EC_EC"` / `"ECDSA"`.
  - Promoted `bouncycastle-bcpkix` to `implementation` in `:core-server`, added platform-JCA `EcSelfSignedCertGenerator` (`EcTlsIdentity` + PKCS12 export/load without `.setProvider("BC")`), and reused it in `JvmEphemeralTlsProvider`.
  - Hardened `AndroidKeystoreTlsProvider` (`app`) to wrap a standard ECDSA P-256 PKCS12 blob at rest inside `context.noBackupFilesDir` (`synkro_server_tls_p256_v3.p12.enc`) using a hardware-backed `AndroidKeyStore` AES-256-GCM wrapping key (`synkro_server_tls_wrap_aes256_v1`), cleaning up legacy `v1`/`v2` entries and eliminating OEM KeyMint/StrongBox `CryptoUpcalls` failures.
  - Added unit tests in `Tls13AndSpkiTest.kt` for `"GENERIC"` / `"UNKNOWN"` alias selection and `EcSelfSignedCertGenerator` PKCS12 round-trip live TLS 1.3 handshake.
- **Real-Device `IG-1` Root-Cause Fix (Conscrypt `NativeSsl.getCipherKeyTypes()` + Android Logcat Callback):**
  - Root cause traced on physical `Infinix_X6853` (`10.1.1.10:8443`) via Conscrypt `NativeSsl.java`: BoringSSL omits TLS 1.3 cipher suites from `SSL_get_ciphers()`, so restricting `enabledCipherSuites` exclusively to TLS 1.3 names caused `getCipherKeyTypes()` to return empty `[]` and skip loading any server certificate (`internal_error (80)`).
  - Updated `Tls13Config.configureStrictTls13` (`TlsCertificateProvider.kt`) to retain `CONSCRYPT_ECDSA_KEYTYPE_CIPHERS` alongside `ALLOWED_CIPHER_SUITES` while keeping `enabledProtocols = arrayOf("TLSv1.3")` strictly TLS 1.3-only (verified in `Tls13AndSpkiTest.kt`).
  - Added `onTlsHandshakeFailure: (Throwable) -> Unit = {}` callback to `SynkroHttpServer` and wired `android.util.Log.w("SynkroHttpServer", ...)` in `ServerModule.kt` so Android Logcat always surfaces TLS handshake errors despite SLF4J NOP binding.

### 2. Milestone 2 Checkpoint 1 (`S-07` + 4 M1 Android Polish Items) — Files Created & Modified

#### `:core-server` (Task S-07)
- Updated `core-server/build.gradle.kts` (passed `synkro.sbsp.fixtures.dir` system property to JUnit 5 test task)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/contract/StreamContractDtos.kt` (`StreamCodec`, `StreamBackendPreference`, `StreamBackendMode`, `StreamSessionState`, `CreateStreamSessionRequest`, `PatchStreamSessionRequest`, `StreamStats`, `StreamSessionResponse`, `StreamStateEvent` strictly matching `stream.schema.json`)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/stream/SbspCodec.kt` (big-endian `SBSP/1` wire codec: 48B `ClientHello`, 24B `ServerHello`, 12B frame header, hard 16 MiB video / 64 KiB control / 4096B `INPUT_TEXT` / 65,527B clipboard payload caps checked before allocation, all downlink `0x01..0x06, 0x7F` and uplink `0x81..0x88` message types)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/stream/StreamBackend.kt` (`StreamPolicyProvider`, `StreamFrameSink`, `StreamBackendCallbacks`, `StreamBackendAdapter`, `StreamBackendProvider`, and honest `UnimplementedStreamBackendProvider`)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/stream/StreamSessionManager.kt` (single active session enforcement, `403 FEATURE_DISABLED_BY_OWNER`, `400 VALIDATION_ERROR`, `409 STREAM_SESSION_ACTIVE`, `replace_existing` teardown with `0x7F ERR_SESSION_REPLACED`, `201 Created` / `202 awaiting_device_consent` -> `ready` token minting, atomic single-use 32B / 43-char base64url token claim with 30s TTL, and WS `stream.state_changed` publishing on topic `"stream"`)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/stream/SbspStreamServer.kt` (`SbspOutboundSink` with 50ms congestion frame-dropper, `FLAG_DISCONTINUITY` `0x02`, keyframe request, never dropping `VIDEO_CONFIG`; `SbspStreamServer` reusing `Tls13Config.createServerSocket`, `tcpNoDelay = true`, `sendBufferSize = 262_144`, handshake validation `0x00..0x03`, `KEEPALIVE_PING`/`PONG`, rotation race guard on `INPUT_TOUCH`/`INPUT_SCROLL`, `INPUT_ACK` with `INPUT_DISABLED` enforcement, `onTlsHandshakeFailure` Logcat hook)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/http/StreamRoutes.kt` & updated `SynkroServerModule.kt` (wired Bearer-protected `POST/GET/PATCH/DELETE /api/v1/stream/sessions/{sessionId}` and `POST /api/v1/stream/sessions/{sessionId}/keyframe`)
- Added JUnit 5 test suites:
  - `core-server/src/test/kotlin/com/synkro/server/core/server/stream/SbspCodecAndFixturesTest.kt` (byte-for-byte parity on all 6 `shared/fixtures/sbsp/` binary fixtures, all remaining downlink/uplink round-trips, payload cap enforcement, and all 5 stream JSON fixtures)
  - `core-server/src/test/kotlin/com/synkro/server/core/server/stream/SbspStreamServerTest.kt` (live TLS 1.3 `:8444` handshake, TLS 1.2 reject, version mismatch `0x03`, valid token `0x00`, token replay `0x01`, expired token `0x02`, rotation race guard, `KEEPALIVE_PING`/`PONG`, and `SbspOutboundSink` congestion frame-dropper)
  - `core-server/src/test/kotlin/com/synkro/server/core/server/stream/StreamRoutesAndLifecycleTest.kt` (REST lifecycle `201`, `401`, `403`, `400`, `409`, `replace_existing`, `PATCH`, `keyframe`, `DELETE`, `404`, `202 awaiting_device_consent -> ready -> streaming` token visibility, and `stream.state_changed` WS events)

#### `:app` & `:core-privileges` (S-07 Wiring + 4 M1 Polish Items)
- Updated `app/src/main/kotlin/com/synkro/server/di/ServerModule.kt` (provided `StreamPolicyProvider` backed by `OwnerMasterSwitchesStore`, `StreamBackendProvider` -> `UnimplementedStreamBackendProvider`, `StreamSessionManager` wired into `SynkroServerDependencies`, and `SbspStreamServer` on `:8444` with Android Logcat TLS failure logging)
- Updated `app/src/main/kotlin/com/synkro/server/service/SynkroCoreService.kt` (starts/stops `SbspStreamServer` alongside `SynkroHttpServer`; Kill Switch stops active stream sessions with `ERR_OWNER_STOPPED` before shutting down)
- Updated `app/src/main/kotlin/com/synkro/server/MainActivity.kt` (added `ActivityResultContracts.RequestPermission()` launcher prompting `POST_NOTIFICATIONS` on first launch on Android 13+ / API 33+ and wired Setup tab prompt button)
- Updated `app/src/main/kotlin/com/synkro/server/ui/SynkroCompanionApp.kt` (updated `"Android 13-15"` copy to `"Android 13+"`, added API 33+ `"Grant Notification Permission (Android 13+)"` button, added `"OEM Background Freezer Guidance"` card covering Recents lock + Auto-start/Battery paths for Infinix/Transsion, Xiaomi/HyperOS, Samsung One UI, OPPO/Vivo/OnePlus, and wired explicit refresh confirmation)
- Updated `app/src/main/kotlin/com/synkro/server/ui/CompanionViewModel.kt` (added `onNotificationPermissionResult(granted)` and `refreshCapabilities(showConfirmation: Boolean = false)` updating `statusBanner` with UTC timestamp + `X/9 available` summary even on no-op re-checks)
- Updated `core-privileges/src/main/kotlin/com/synkro/server/core/privileges/CapabilityRegistry.kt` (updated `"Android 13-15"` remediation strings to `"Android 13+"` and `"Android 15+"` for OTP note)
- Updated `core-privileges/src/test/kotlin/com/synkro/server/core/privileges/CapabilityRegistryTest.kt` and `app/src/test/kotlin/com/synkro/server/ui/CompanionViewModelTest.kt`

- **Real-Device M2 Checkpoint 1 Shizuku Binder Fix (`INFINIX Infinix X6853`, Android 16 / API 36):**
  - Root cause confirmed via `adb shell dumpsys package com.synkro.server`: `dev.rikka.shizuku:provider:13.1.5` does not auto-merge `rikka.shizuku.ShizukuProvider`, leaving `ShizukuProvider` absent from the merged APK manifest and `<queries>` empty, so `shizuku_server` could not deliver the binder (`Shizuku.pingBinder() == false`).
  - Added `<queries><package android:name="moe.shizuku.privileged.api" /></queries>` and explicit `<provider android:name="rikka.shizuku.ShizukuProvider" android:authorities="${applicationId}.shizuku" android:enabled="true" android:exported="true" android:multiprocess="false" android:permission="android.permission.INTERACT_ACROSS_USERS_FULL" />` to `app/src/main/AndroidManifest.xml`.
  - Exposed `api(libs.shizuku.provider)` in `core-privileges/build.gradle.kts` and updated the comment in `core-privileges/src/main/AndroidManifest.xml`.
  - Added guarded `android.util.Log` diagnostics (`SynkroShizuku` tag, wrapped in `runCatching` for JVM unit-test safety) in `AndroidShizukuStateManager` on binder received/dead, state transitions, permission results, and errors.
  - Aligned `CompanionViewModel.buildRefreshConfirmationBanner` wording with Desktop to distinguish full available, degraded, and action-needed counts (`X/9 available · Y degraded · Z need setup`) and expanded `CompanionViewModelTest`.

### 3. Milestone 2 Checkpoint 2 (`S-08` + `S-09` + Tab Wrap Fix) — Files Created & Modified

#### `:feature-screen`
- Updated `feature-screen/build.gradle.kts` (enabled `buildFeatures { aidl = true; buildConfig = true }`)
- Updated `feature-screen/consumer-rules.pro` (kept `SynkroScrcpyBridgeMain`, `ScrcpyBridgeController`, `SynkroScrcpyUserService`, and `ISynkroScrcpyUserService` for `app_process` & Shizuku reflection)
- Added `feature-screen/src/main/aidl/com/synkro/server/feature/screen/shizuku/ISynkroScrcpyUserService.aidl`
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/scrcpy/ScrcpyAssetVerifier.kt` (pinned `scrcpy-server` v3.3.4 SHA-256 `8588238c9a5a00aa542906b6ec7e6d5541d9ffb9b5d0f6e1bc0e365e2303079e`, Apache-2.0 attribution, `503 ENCODER_UNAVAILABLE` on missing/tampered asset)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/scrcpy/H264SpsParser.kt` (`VideoSpsDimensionParser` extracting H.264/H.265 SPS dimensions on portrait <-> landscape rotation)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/scrcpy/ScrcpyVideoStreamParser.kt` (1B dummy, 64B device name, 12B codec meta, 12B frame headers, 16 MiB cap, `FLAG_CONFIG`/`FLAG_KEY_FRAME`/delta decoding)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/scrcpy/ScrcpyControlEncoder.kt` (big-endian scrcpy 3.3.4 opcodes: `0x00` key 14B, `0x01` text, `0x02` touch 32B, `0x03` scroll 21B i16fp, `0x05`/`0x06`/`0x0B` + key-tap global actions, `0x09` clipboard, `0x0A` display power 2B, `0x11` reset video 1B, v3.3.4 CLI args)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/scrcpy/ScrcpyDeviceMessageParser.kt` (`0x00` clipboard with UTF-8 boundary-safe 65,527B cap, `0x01` ack, `0x02` UHID skip)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/ScrcpyBridgeController.kt` (shared `uid 2000` `shell` bridge engine: extracts/verifies read-only `/data/local/tmp/synkro_scrcpy_server_3.3.4.jar`, launches `app_process`, drains logs to `SynkroScrcpyProc`, connects `localabstract:scrcpy_<scid>` video+control sockets, bridges to nonce-authenticated loopback TCP ports, and guarantees `SET_DISPLAY_POWER(on=true)` + `KEYCODE_WAKEUP` fallback on stop/EOF/crash/destroy)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/ScrcpyBridgeProtocol.kt` (pure-Kotlin binary stdin + `SYNKRO_BRIDGE_V1`-prefixed stdout IPC protocol resilient to ART/native stdout noise)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/SynkroScrcpyBridgeMain.kt` (`@Keep` standalone `app_process` entry point launched via `IShizukuService.newProcess`, bypassing `LoadedApk.makeApplicationInner()` entirely, with non-blocking stdin command loop, async `StartSession` worker, stdin-EOF crash cleanup, and JVM shutdown hook)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/ShizukuRemoteProcessClient.kt` (`ShizukuRemoteProcessConnector` calling `IShizukuService.Stub.asInterface(Shizuku.getBinder()).newProcess(cmd, null, null)` with `/system/bin/sh -c 'CLASSPATH="$1" exec /system/bin/app_process / --nice-name="$2" "$3"'` + `FallbackScrcpyUserServiceConnector` falling back to `Shizuku.bindUserService` if `newProcess` fails while binder is alive)
- Updated `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/SynkroScrcpyUserService.kt` (`@Keep` legacy Shizuku `UserService` fallback delegating to `ScrcpyBridgeController`)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/ShizukuScrcpyUserServiceClient.kt` (`DisplayMetricsProvider`, `DeviceStatusDisplayMetricsProvider`, `ScrcpyUserServiceHandle`, `AndroidShizukuUserServiceConnector`)
- Added `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/ShizukuScrcpyAdapter.kt` (`StreamBackendAdapter` implementation: nonce-authenticated loopback listeners, rotation dimension detection emitting `VIDEO_CONFIG` + `DISPLAY_STATE`, zero-restart `turn_screen_off` toggle via `PATCH`, seamless child restart on `max_dimension`/`max_fps`/`bitrate_bps` `PATCH`, owner-switch-gated bi-directional clipboard sync, `ERR_SHIZUKU_DIED` on binder death, guaranteed display power restore)
- Updated `feature-screen/src/main/kotlin/com/synkro/server/feature/screen/shizuku/ShizukuScrcpyStreamBackendProvider.kt` (wires `FallbackScrcpyUserServiceConnector(primary = ShizukuRemoteProcessConnector.forAndroid(context), fallback = AndroidShizukuUserServiceConnector(context))`)
- Added JUnit 4 unit test suites:
  - `feature-screen/src/test/kotlin/com/synkro/server/feature/screen/scrcpy/ScrcpyProtocolTest.kt`
  - `feature-screen/src/test/kotlin/com/synkro/server/feature/screen/shizuku/ShizukuScrcpyAdapterTest.kt`
  - `feature-screen/src/test/kotlin/com/synkro/server/feature/screen/shizuku/ShizukuRemoteProcessBridgeTest.kt`

- **Real-Device Android 16 / Infinix XOS Shizuku `UserService` Fix (`INFINIX Infinix X6853`, Android 16 / API 36, Shizuku `13.6.0.r1086.2650830c`):**
  - Root cause confirmed empirically on live hardware (`adb logcat`): Shizuku's `moe.shizuku.starter.ServiceStarter` calls `LoadedApk.makeApplication(true, null)` inside a headless `ActivityThread`, which crashes on Android 16 / Infinix XOS with `NullPointerException: Attempt to invoke virtual method 'boolean java.lang.Object.equals(java.lang.Object)' on a null object reference at android.app.LoadedApk.makeApplicationInner(LoadedApk.java:1536)` and exits with status 1, causing `Shizuku.bindUserService()` to hang for its 10s timeout (`EncoderFailed`).
  - Verified on device that `shizuku_server` v13.6.0 implements `IShizukuService.newProcess(cmd, env, dir)` (binding child lifecycle to caller's `IBinder` death) and that `/system/bin/sh -c 'CLASSPATH="$1" exec /system/bin/app_process / --nice-name="$2" "$3"'` loads `com.synkro.server`'s `base.apk` under `u:r:shell:s0` (`Enforcing`) in ~340ms with zero SELinux denials and zero `LoadedApk` initialization.
  - Made `ShizukuRemoteProcessConnector` (`IShizukuService.newProcess` -> `SynkroScrcpyBridgeMain`) the primary Shizuku launcher with automatic `FallbackScrcpyUserServiceConnector` fallback to `AndroidShizukuUserServiceConnector` (`Shizuku.bindUserService`), preserving all Android 10–16 SELinux invariants, SHA-256 JAR verification, nonce-authenticated loopback TCP bridging, multi-generation dynamic `PATCH` reconfigures, and guaranteed physical display power restoration (`[0x0A, 0x01]` + `input keyevent 224` fallback).
  - Fixed Android `libcore` IPv6 `::1` vs IPv4 `127.0.0.1` loopback mismatch via shared `ScrcpyBridgeController.ipv4LoopbackAddress()` (`InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))`) across `ShizukuScrcpyAdapter`, `ScrcpyBridgeController`, and tests.
- **Real-Device Video Quality & Latency Tuning (`INFINIX Infinix X6853`, Android 16 / API 36):**
  - Root cause confirmed via live `adb logcat` + `scrcpy-server.jar` v3.3.4 DEX: `0x11` (`TYPE_RESET_VIDEO`) destroys & recreates `VirtualDisplay` + `MediaCodec` (`SurfaceCapture.requestInvalidate()`), and `SbspOutboundSink` (`DEFAULT_QUEUE_CAPACITY = 2`, duplicate `requestKeyframe()` on both drop and recovery) triggered 18 full VirtualDisplay/MediaCodec teardowns in 32s (often 128–512ms apart) while `scrcpy-server` defaulted to `i-frame-interval = 10`s.
  - Added `video_codec_options=i-frame-interval=2` in `ScrcpyControlEncoder.buildScrcpyServerArgs` (verified against `CodecOption.parseOption` in v3.3.4 DEX) for clean 2s natural IDR recovery without encoder teardown, and enforced a 5s atomic cooldown (`DEFAULT_RESET_VIDEO_COOLDOWN_MS = 5_000L`) in `ShizukuScrcpyAdapter.requestKeyframe`.
  - Removed the duplicate `requestKeyframe()` trigger in `SbspOutboundSink` (`SbspStreamServer.kt`) and raised `DEFAULT_QUEUE_CAPACITY` from `2` to `8` frames while preserving contract §6.2 `50ms` congestion drop timeout and never-drop `VIDEO_CONFIG` semantics.
  - Increased `ScrcpyBridgeController.BRIDGE_BUFFER_BYTES` (`16 KiB` -> `64 KiB`), set `256 KiB` loopback video socket buffers, and wrapped `videoSocket.inputStream` in `BufferedInputStream(..., 64 * 1024)` in `ShizukuScrcpyAdapter`.

#### `:core-privileges` & `:app`
- Updated `core-privileges/src/main/kotlin/com/synkro/server/core/privileges/OwnerMasterSwitches.kt` (added `clipboardSync: Boolean = true`, persisted via `KEY_CLIPBOARD_SYNC`)
- Updated `app/src/main/kotlin/com/synkro/server/di/ServerModule.kt` (bound `ShizukuScrcpyStreamBackendProvider` into `StreamSessionManager`)
- Updated `app/src/main/kotlin/com/synkro/server/ui/SynkroCompanionApp.kt` (1-line tab label fix: `maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis` + `"Clipboard Sync (Screen Stream)"` switch row)

### 4. Local Static Audits Performed for Milestone 2 Checkpoint 2
- **Kotlin Lexical, Nested Block-Comment & Internal Import Check:** Verified all **91 `.kt` files** — **0 nested `/*` or unclosed block comments**, balanced delimiters/strings, **0 unresolved `com.synkro.server.*` internal imports**, **0 forbidden `.setProvider(...)` calls**.
- **AIDL Syntax & Contract Check:** Verified `ISynkroScrcpyUserService.aidl` package, method signatures, and `in` direction tags match `SynkroScrcpyUserService.kt` and `AndroidShizukuUserServiceConnector` 1:1.
- **H.264 SPS Parser Verification:** Verified Annex-B H.264 SPS decoding against `1080x2400`, `2400x1080`, and `720x1600` bitstreams.
- **XML, TOML/Gradle & Hilt DI Check:** All **12/12 XML files** valid (0 `dataSync`, `ShizukuProvider` + `<queries>` intact), all Gradle/TOML aliases valid, Hilt `SingletonComponent` graph complete.
- **Boundary Audit:** Zero files modified outside `server/android/`.

### 5. Local Sandbox Build Blockers (Unchanged)
- No local `gradle` binary / Android SDK / online Maven cache in this sandbox; full compilation, AIDL generation, and unit tests (`:core-events:test`, `:core-server:test`, `:core-privileges:testDebugUnitTest`, `:feature-screen:testDebugUnitTest`, `:app:testDebugUnitTest`, `assembleDebug`) will execute on GitHub Actions `Android Server CI`.

---

## Deviations & Contract Change Requests (CCRs)

- **Deviations:** None against `contracts-v1.0.0`.
- **Contract Change Requests (CCRs):** None.

## Milestone 2 Checkpoint 3 — S-11 fallback input

- Android binds **Synkro Remote Input** only after the owner enables it in Accessibility settings. The service requires the platform binding permission and subscribes to zero event types. It requests gesture dispatch and active-window access for explicit text insertion. No event contents are recorded.
- The capability probe observes actual service connection and disconnection. A projection session without the same live binding remains view-only. Start a new session after enabling the service. Fallback advertises touch, scroll and best-effort UTF-8 text, with `can_inject_keycodes: false`. The screen capability probe also checks hardware surface encoders and consent notification availability.
- Fallback collects one bounded pointer path and dispatches it on release. It supports taps, long presses, swipes, wheel gestures, Back, Home, Recents, notifications, Quick Settings and system volume. Android can cancel gestures under rapid input or focus changes. Raw keys, simultaneous pointers, clipboard, power and forced rotation remain unavailable. Text insertion preserves the focused selection when possible and rejects password or sensitive fields.
- `AccessibilityInputTest` covers coordinate scaling, gesture bounds, cancellation, rotation, malformed input, absent service and UTF-8 editing. `CapabilityRegistryTest` covers fallback permission changes, owner override, notification delivery and hardware availability. Physical dispatch, OEM behavior and input accuracy remain open under IG-2.

## Milestone 2 Checkpoint 3 — S-10 MediaProjection

- The existing stream backend provider selects authorized Shizuku first in auto mode. It selects MediaProjection when Shizuku is unavailable or the desktop explicitly requests it. Explicit Shizuku requests still require authorization. The scrcpy bridge, encoder flags and reset cooldown are unchanged.
- The phone owner taps a **Screen sharing requests** notification and approves Android's [MediaProjection dialog](https://developer.android.com/media/grow/media-projection). Notifications must be allowed. A private activity and non-sticky, typed foreground service consume one result for the waiting session. Decline, timeout, replacement and stale approvals cannot start a subsequent stream. Tapping the ongoing sharing notification stops the session.
- On SBSP token redemption a single non-secure virtual display feeds a hardware AVC or HEVC surface encoder. [MediaFormat](https://developer.android.com/reference/android/media/MediaFormat) settings request zero B-frames, zero latency, an FPS cap and periodic IDRs. Rotation and quality changes swap encoder surfaces and resize the existing display. Unsupported combinations return `503 ENCODER_UNAVAILABLE` before reconfiguration. Fallback screen-off requests return `501 PRIVILEGE_REQUIRED`.
- Android handles protected content. The public API does not reliably identify a secure window, so the adapter makes no claim based on black pixels. Android 14+ requests the full default display for input mapping. Input is suppressed when a captured region's reported size differs from that display, or the display is off. Clipboard and physical screen-off remain Shizuku-only.
- All four `ProjectionTest` tests passed in the Android SDK 35 Gradle suite. They exercise aligned portrait/landscape scaling, input geometry and power guards, unsupported settings, and Annex-B/SBSP framing. Hardware encoding, consent, revocation, rotation, protected content and performance still require IG-2 device evidence.


### Shared session lifecycle

- Authenticated session reads, PATCH, keyframe and DELETE require the initiating client ID. The server enforces the 60-second approval deadline and 30-second token deadline, releases abandoned sessions and ignores stale callbacks. Revocation, owner switch-off and lost SBSP clients trigger cleanup. A ten-second read timeout covers silent peers that never close TCP. Clipboard capability bits follow the owner switch at handshake.
- The pure JVM event and server suites passed locally (58 tests), including cross-client isolation, timeout, denial, late callback, failed replacement, revocation, and token claim coverage. All 30 feature-screen, five core-privileges and seven app debug tests passed (100 total including core). The debug APK assembled, its signature verified and its embedded scrcpy SHA-256 matched the pin. Debug lint passed for app, feature-screen and core-privileges with warnings after making SDK guards explicit in PermissionProbe. Both synthetic backends passed the live Kotlin ↔ Rust loopback suite over pinned TLS. The [IG-2 runbook](../../management/IG2_VERIFICATION_RUNBOOK.md) tracks physical evidence.

---

## Milestone 3 — Notifications, Battery & Connectivity (`S-12`, `S-13`, `S-14`)

Implemented strictly against the immutable `contracts-v1.0.0` baseline (`shared/contracts/openapi.yaml`, `shared/schemas/{notification,battery,connectivity}.schema.json`, `shared/contracts/WEBSOCKET_SPECIFICATION.md`, `shared/contracts/ERROR_HANDLING.md`).

### 1. Contract DTOs, Routes & Stream Power-Saver Hook (`:core-server`)
- **Contract DTOs:** Added `NotificationContractDtos.kt`, `BatteryContractDtos.kt`, and `ConnectivityContractDtos.kt` matching `shared/schemas/` with schema validation (`NotificationActionRequest.validate()`, `BatteryStatus.validate()`, `BatteryConfig.validate()` enforcing `critical_threshold_percent < low_threshold_percent`).
- **REST Routes:** Added Bearer-protected `NotificationRoutes.kt` (`GET /api/v1/notifications?include_ongoing=true`, `DELETE /api/v1/notifications?confirm=true`, `GET /api/v1/notifications/icons/{packageName}` with `ETag`, `Cache-Control: max-age=86400`, `If-None-Match` -> `304`, `DELETE /api/v1/notifications/{notificationKey}`, `POST /api/v1/notifications/{notificationKey}/actions/{actionId}`), `BatteryRoutes.kt` (`GET /api/v1/battery`, `GET/PUT /api/v1/battery/config`), and `ConnectivityRoutes.kt` (`GET /api/v1/connectivity`, `POST /api/v1/connectivity/radio`), wired into `SynkroServerModule.kt`.
- **Power-Saver Hook:** Added `StreamSessionManager.applyPowerSaveCap(maxFps, maxDimension)` and `clearPowerSaveCap()` to clamp new and active stream sessions when `:feature-battery` activates Synkro power-saver mode.

### 2. Task S-12 — Notification Mirroring (`:feature-notifications` + `:core-privileges` + `:app`)
- Added `NotificationListenerBinding` in `:core-privileges`, observed live by `DefaultCapabilityRegistry` and `AndroidPermissionProbe` so `capability.changed` fires immediately on Notification Access bind/unbind.
- Implemented `SynkroNotificationListenerService` (declared in `app/src/main/AndroidManifest.xml` with `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE`), `NotificationMapper` (Android 15 / API 35+ sensitive/OTP redaction detection, deterministic action IDs, removal reason mapping), `AppIconCache` + `AndroidAppIconLoader` (bounded LRU PNG cache with SHA-256 ETag), and pure-JVM `NotificationMirrorEngine` enforcing `OwnerMasterSwitches.notifications` (`403 FEATURE_DISABLED_BY_OWNER`), `PERMISSION_DENIED`, `409 NOTIFICATION_NOT_CLEARABLE`, `422 NOTIFICATION_ACTION_UNSUPPORTED`, `RemoteInput` inline reply execution, and WS `notification.posted` / `notification.updated` / `notification.removed` (`remote_dismissed` tagging).

### 3. Task S-13 — Battery Monitoring & Protection (`:feature-battery` + `:app`)
- Implemented `BatteryReceiver` (`ACTION_BATTERY_CHANGED`, `ACTION_POWER_CONNECTED`/`DISCONNECTED`, `ACTION_POWER_SAVE_MODE_CHANGED`, API 29+ `PowerManager.currentThermalStatus`), `SharedPrefsBatteryConfigStore`, `AndroidBatteryLocalNotifier` (strictly dismissible `setOngoing(false)` warning notification on `synkro_battery_alerts_channel`; never locks phone or blocks emergency calls), and pure-JVM `BatteryMonitorEngine`.
- Emits deduplicated `battery.changed` and hysteresis/cooldown-guarded `battery.alert` (`low`, `critical`, `high_temperature`, `recovered`) WS events, applies/clears `StreamSessionManager` caps via `BatteryPowerSaveHooks`, and exposes `periodicLocationPausedByBatterySaver: StateFlow<Boolean>` for M4 location integration.

### 4. Task S-14 — Connectivity Monitoring & Guarded Radio Control (`:feature-connectivity` + `:app`)
- Implemented `ConnectivityMonitor` (`ConnectivityManager.NetworkCallback` with 300ms debounce, `NetworkCapabilities`, Wi-Fi/Cellular/VPN probes), `TailscaleDetector` (`100.64.0.0/10` CGNAT IPv4 + `tailscale0`/`tun*` interface detection), `ShizukuRadioCommandExecutor` (`IShizukuService.newProcess` executing `/system/bin/svc wifi|data enable|disable`), and pure-JVM `ConnectivityEngine`.
- Emits deduplicated `connectivity.changed` WS events and enforces all three radio-toggle guards: owner switch (`403 FEATURE_DISABLED_BY_OWNER`, default OFF), active authorized Shizuku (`501 PRIVILEGE_REQUIRED`), and sole-radio safety guard (`409 RADIO_SAFETY_BLOCKED` unless `force: true`).

### 5. App Wiring & Verification
- Wired all M3 controllers, monitors, and hooks into `ServerModule.kt` and `SynkroCoreService.kt` (start/stop lifecycle + kill-switch cleanup).
- Added unit tests in `core-server` (`M3ContractFixturesAndRoutesTest`), `feature-notifications` (`NotificationMirrorEngineTest`), `feature-battery` (`BatteryMonitorEngineTest`), and `feature-connectivity` (`ConnectivityEngineTest`).
- Fixed M3 unit tests (`BatteryMonitorEngineTest`, `ConnectivityEngineTest`, `NotificationMirrorEngineTest`) to collect live `eventBus.events` and pass named `AppIconCache(loader = { null })`; full Gradle build + tests verified green.

---

## Milestone 4 — SMS Management & Transparent Location Monitoring (`S-15`, `S-16`, `S-17`)

- **`:core-server`:** Added `SmsContractDtos.kt`, `LocationContractDtos.kt`, `CursorCodec.kt`, `SmsRoutes.kt` (`/api/v1/sms/conversations`, `/api/v1/sms/conversations/{threadId}/messages`, `/api/v1/sms/send`, `/api/v1/sms/subscriptions`), `LocationRoutes.kt` (`/api/v1/location/current`, `/api/v1/location/config`, `/api/v1/location/history`), wired into `SynkroServerModule.kt`, plus `M4ContractFixturesAndRoutesTest.kt`.
- **Task S-15 & S-16 (`:feature-sms`):** Implemented `SmsManagerEngine` (owner switch guards, permission + Android 13+ Restricted Settings hints, cursor pagination, 24h `client_message_id` idempotency cache, 20 SMS/min rate limit, WS `sms.received` / `sms.status_updated`, redacted audit log — never logging plaintext SMS bodies), `AndroidSmsRepository` (`Telephony.Sms`, optional `READ_CONTACTS`, `SubscriptionManager`), `AndroidSmsDispatchAdapter` + `SmsEventReceiver`, and `SmsManagerEngineTest`.
- **Task S-17 (`:feature-location` + `:app`):** Implemented pure-FOSS `FrameworkLocationEngine` (`LocationManager` without proprietary Play Services), `LocationMonitoringEngine` (on-demand fixes, periodic tracking, `pauseByOwnerNotification()`, and M3 `BatteryMonitorEngine.periodicLocationPausedByBatterySaver` integration), `SynkroLocationService` (`foregroundServiceType="location"` with persistent notification + one-tap **Pause Location** action), Room v2 schema upgrade (`LocationHistoryRoom.kt` + `SynkroDatabase` `MIGRATION_1_2`), Hilt DI wiring in `ServerModule.kt`, and `LocationMonitoringEngineTest`.

---

## Milestone 5 — Resumable File Management & Remote Debugging Console (`S-18`, `S-19`, `S-20`)

- **`:core-server`:** Added `FileContractDtos.kt`, `CommandContractDtos.kt`, `FileRoutes.kt` (RFC 9110 `parseHttpByteRange` + streaming `206 Partial Content` + chunked upload routes `/api/v1/files/uploads/*`), `CommandRoutes.kt` (`200` sync vs `202` streaming + `/cancel`), wired into `SynkroServerModule.kt` (with default `commandCancelHandler` delegating to `commandsController.cancelCommandJob`), plus `M5ContractFixturesAndRoutesTest.kt`.
- **Task S-18 & S-19 (`:feature-files`):** Implemented `StorageRootManager` (`AndroidStorageRootProvider` + `AndroidMediaStoreScanner`), `FileManagerEngine` (canonical path-traversal & symlink-escape guard returning `403 PATH_OUTSIDE_ROOT`, `Android/data` & `Android/obb` flagged `os_restricted: true` and rejected with `403 PATH_RESTRICTED_BY_OS`, streaming `FileDownloadHandle`, disk-backed chunked upload staging with `X-Upload-Offset`, `X-Chunk-Sha256`, full SHA-256 verification, atomic commit), and `FileManagerEngineTest`.
- **Task S-20 (`:feature-commands` + `:app`):** Implemented `CommandProcessRunner` (standard `ProcessBuilder` + Shizuku `IShizukuService.newProcess`), `RemoteCommandEngine` (3-tier policy `readonly`/`mutating`/`arbitrary`, 8 safe argv templates with strict regex arg validation, max 4 concurrent jobs, timeout + `max_output_bytes` truncation, live WS `command.output` / `command.completed`, REST & WS cancellation, redacted audit logging), Hilt DI + `SynkroCoreService` shutdown cancellation, and `RemoteCommandEngineTest`.

---

## Milestone 6 — Live E2E, Security Verification & Release Packaging (`I-06`, `I-08`)

- **Live Kotlin ↔ Rust E2E Harness:** Added `core-server/src/test/kotlin/com/synkro/server/core/server/e2e/M3ToM5E2eControllers.kt` wired into `M1IntegrationServerMain.kt` so `:core-server:runM1IntegrationServer` tests M1–M5 end-to-end plus `I-06` security checks over live pinned TLS 1.3.
- **Release Packaging:** Added optional environment-variable release signing (`SYNKRO_RELEASE_*`) to `app/build.gradle.kts`, expanded `app/proguard-rules.pro` for kotlinx.serialization, Shizuku, Ktor, Room, and Hilt, and verified `:app:assembleRelease` + `lintVitalRelease` pass 100% cleanly across all 12 Gradle modules.

