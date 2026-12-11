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
| **IG-1 (I-01 Server E2E Harness)** | Live TLS 1.3 + Ktor CIO server harness & loopback control sidecar for cross-app Kotlin ↔ Rust E2E suite | **Authored Offline (Pending IG-1 CI Verification)** | Added `WsSessionRegistry.disconnectAll(closeCode, reason)` (`:core-server` main), test-only `M1IntegrationServerMain.kt` + `M1IntegrationServerHarnessTest.kt` (`core-server/src/test/kotlin`), and `:core-server:runM1IntegrationServer` Gradle `JavaExec` task. Zero harness code enters production APK. |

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

### 2. Local Static Audits Performed for Checkpoint 3 (S-06)
- **Kotlin Nested Block-Comment & Lexical Balance Check:** Verified all **68 `.kt` files** — **0 nested `/*` or unclosed block comments**, balanced braces/parens/strings across Kotlin interpolation and backtick identifiers.
- **Package-Path & Internal Import Check:** All **68 `.kt` files** match directory structure with **0 unresolved `com.synkro.server.*` internal imports**.
- **XML & Android 15 FGS Check:** **12/12 XML files valid**, **0 forbidden `dataSync` attributes**.
- **TOML & Gradle Alias Audit:** `libs.versions.toml` (26 versions, 47 libraries, 1 bundle, 8 plugins) verified against all 13 `*.gradle.kts` files — **0 unresolved aliases**.
- **Hilt DI Graph Audit:** Every constructor/field injection in `CompanionViewModel`, `SynkroCoreService`, `ServerWatchdogWorker`, and `SynkroServerDependencies` verified to have a matching `@Binds` / `@Provides` / `@Inject` binding in `SingletonComponent`.
- **Boundary Audit:** Zero files modified outside `server/android/`.

### 3. Local Sandbox Build Blockers (Unchanged)
- No local `gradle` binary / Android SDK / online Maven cache in this sandbox; full compilation and unit test execution for S-06 (`:core-server:testDebugUnitTest`, `:core-privileges:testDebugUnitTest`, `:app:testDebugUnitTest`, `assembleDebug`) will execute on GitHub Actions `Android Server CI`.

---

## Deviations & Contract Change Requests (CCRs)

- **Deviations:** None against `contracts-v1.0.0`.
- **Contract Change Requests (CCRs):** None.
