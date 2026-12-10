# Synkro Android Server — Implementation Log (`server/android/`)

- **Contract Baseline:** `contracts-v1.0.0` (strictly read-only under `shared/`)
- **SDK Targets:** `minSdk = 29` (Android 10), `targetSdk = 35` (Android 15), `compileSdk = 35`, JVM Target 17
- **Toolchain Target:** Gradle `8.11.1`, AGP `8.7.3`, Kotlin `2.0.21`, KSP `2.0.21-1.0.28`, Ktor `3.0.3` (CIO), `kotlinx.serialization` `1.7.3`, BouncyCastle `1.79` (`bcprov-jdk18on`, test `bcpkix-jdk18on`), Hilt `2.52`, Room `2.6.1`, WorkManager `2.10.0`, Shizuku API `13.1.5`, JUnit 5 (`5.11.3`) + JUnit 4 (`4.13.2`)

---

## Task Progress

| Task | Scope | Status | Notes |
| :--- | :--- | :--- | :--- |
| **S-01** | Scaffold Gradle multi-module Android project (SDK 29–35) + canonical `contracts-v1.0.0` DTOs & fixture unit tests | **Authored Offline (Pending Online Gradle/SDK Build Verification)** | 12 Gradle modules, version catalog, manifests, canonical DTOs (`common`, `device`, `websocket-envelope`), and JUnit 5 golden fixture tests. |
| **S-02** | Android Keystore TLS 1.3 cert manager & SPKI fingerprint generator | **Authored Offline (Pending Online Gradle/SDK Build Verification)** | `TlsCertificateProvider`, `SpkiFingerprint`, strict TLS 1.3 `Tls13Config` (`:core-server`), `AndroidKeystoreTlsProvider` (`:app`), `JvmEphemeralTlsProvider` + `Tls13AndSpkiTest` (TLS 1.3 accept / TLS 1.2 rejection). |
| **S-03** | Embedded Ktor CIO server, error middleware & `/api/v1/health` | **Authored Offline (Pending Online Gradle/SDK Build Verification)** | `SynkroApiException`, `configureSynkroServer(...)` with `X-Request-Id` / `X-Synkro-Server-Version` / `X-Synkro-Contract-Version`, `426 INVALID_PROTOCOL_VERSION`, `StatusPages` -> `ErrorEnvelope` (no stack traces), `GET /api/v1/health`, `SynkroHttpServer` (TLS 1.3 listener fronting loopback Ktor CIO), and `SynkroHealthAndMiddlewareTest`. |
| **S-04** | Pairing, Ed25519 challenge-response, rotating refresh tokens & Room audit store | **Authored Offline (Pending Online Gradle/SDK Build Verification)** | Pure-JVM `PairingService`, `TokenService` (ES256 JWT + SHA-256 refresh rotation + reuse family revocation), `ChallengeService` (32-byte nonce + BouncyCastle Ed25519 verify), `SynkroBearerAuth`, self-revoking `POST /api/v1/auth/revoke` (no body -> `204`), `AuditLogRedactor`, Room DB/DAOs/Repositories (`SynkroDatabase`) + `AndroidKeystoreJwtKeyProvider` + Hilt `ServerModule` in `:app`, and `AuthRoutesAndServicesTest`. |
| **S-05** | WebSocket `/ws/v1/events` bus, 500-event ring buffer & `SynkroCoreService` (`specialUse`) | **Authored Offline (Pending Online Gradle/SDK Build Verification)** | `InMemorySynkroEventBus` (monotonic `seq`, 500-event ring buffer, topic-filtered `replayFrom`) + `InMemorySynkroEventBusTest` in `:core-events`; `WsSessionRegistry`, `/ws/v1/events` route (no query tokens, 5s auth timeout `4001`, `auth.ok` + replay / `sync.required`, in-place JWT refresh, `ping`/`pong`, `subscribe`, `ack`, `command.cancel`, `4002` heartbeat watchdog, `4008` slow-consumer guard, `4003` live revocation, `ErrorBody` directly in `payload`, `server.shutting_down` + `4005`) + `WsEventsRouteTest` in `:core-server`; full `SynkroCoreService` (`specialUse`), `SynkroBootReceiver` (opt-in), `ServerWatchdogWorker` (15m watchdog + 30d audit prune), and `AppWiringUnitTest` in `:app`. |
| **S-06** | `CapabilityRegistry`, Shizuku binder manager & Android companion setup UI | Not Started | Next checkpoint |

---

## Files Added / Updated in Synchronization Checkpoint 2 (S-02..S-05)

### `:core-events`
- Updated `core-events/src/main/kotlin/com/synkro/server/core/events/EventBus.kt` (`replayFrom` with topic filtering)
- Added `core-events/src/main/kotlin/com/synkro/server/core/events/InMemorySynkroEventBus.kt`
- Added `core-events/src/test/kotlin/com/synkro/server/core/events/InMemorySynkroEventBusTest.kt`

### `:core-server`
- Updated `gradle/libs.versions.toml` & `core-server/build.gradle.kts` (added `bouncycastle-bcprov`, test `bouncycastle-bcpkix`, test `ktor-client-websockets`)
- Updated `core-server/src/main/kotlin/com/synkro/server/core/server/contract/ContractConstants.kt` (`HEADER_SERVER_VERSION`, `HEADER_CLIENT_VERSION`)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/tls/TlsCertificateProvider.kt` (`TlsCertificateProvider`, `SpkiFingerprint`, `Tls13Config`)
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/http/SynkroApiException.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/http/AuthRoutes.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/http/SynkroServerModule.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/http/SynkroHttpServer.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/auth/AuthModelsAndRepositories.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/auth/AuthCrypto.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/auth/TokenService.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/auth/PairingService.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/auth/ChallengeService.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/auth/BearerAuth.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/ws/WsSessionRegistry.kt`
- Added `core-server/src/main/kotlin/com/synkro/server/core/server/ws/WsEventsRoute.kt`
- Added test suites:
  - `core-server/src/test/kotlin/com/synkro/server/core/server/TestFakes.kt`
  - `core-server/src/test/kotlin/com/synkro/server/core/server/tls/JvmEphemeralTlsProvider.kt`
  - `core-server/src/test/kotlin/com/synkro/server/core/server/tls/Tls13AndSpkiTest.kt`
  - `core-server/src/test/kotlin/com/synkro/server/core/server/http/SynkroHealthAndMiddlewareTest.kt`
  - `core-server/src/test/kotlin/com/synkro/server/core/server/auth/AuthRoutesAndServicesTest.kt`
  - `core-server/src/test/kotlin/com/synkro/server/core/server/ws/WsEventsRouteTest.kt`

### `:app`
- Updated `app/build.gradle.kts` (added `META-INF/versions/9/OSGI-INF/MANIFEST.MF` packaging exclude for BouncyCastle)
- Added `app/src/main/kotlin/com/synkro/server/tls/AndroidKeystoreTlsProvider.kt`
- Added `app/src/main/kotlin/com/synkro/server/tls/AndroidKeystoreJwtKeyProvider.kt`
- Added `app/src/main/kotlin/com/synkro/server/data/db/SynkroEntities.kt`
- Added `app/src/main/kotlin/com/synkro/server/data/db/SynkroDaos.kt`
- Added `app/src/main/kotlin/com/synkro/server/data/db/SynkroDatabase.kt`
- Added `app/src/main/kotlin/com/synkro/server/data/db/RoomAuthRepositories.kt`
- Added `app/src/main/kotlin/com/synkro/server/data/prefs/SynkroPreferences.kt` (`SynkroPreferences`, `PairingApprovalCoordinator`)
- Added `app/src/main/kotlin/com/synkro/server/di/ServerModule.kt` (`ServerBindingsModule`, `ServerProvidesModule`)
- Added `app/src/main/kotlin/com/synkro/server/worker/ServerWatchdogWorker.kt`
- Updated `app/src/main/kotlin/com/synkro/server/service/SynkroCoreService.kt` (full `specialUse` FGS + live client count + Kill Switch)
- Updated `app/src/main/kotlin/com/synkro/server/receiver/SynkroBootReceiver.kt` (opt-in boot start + WorkManager enqueue)
- Added `app/src/test/kotlin/com/synkro/server/AppWiringUnitTest.kt`

---

## Build & Verification Results (Honest Log)

### 1. Static Verification Executed Successfully in This Environment
- **Kotlin Nested Block-Comment Scan:** Scanned all 54 `.kt` files with a strict lexical block-comment state machine — **0 nested `/*` or unclosed block comments**.
- **XML & Android 15 FGS Attribute Check:** Parsed all 12 Android XML files via `xml.etree.ElementTree` — **12/12 valid, 0 forbidden `dataSync` attributes**.
- **TOML Version Catalog & Gradle Alias Audit:** Parsed `gradle/libs.versions.toml` (25 versions, 44 libraries, 1 bundle, 8 plugins) and verified every `libs.*` alias across all 13 `*.gradle.kts` files — **0 unresolved aliases**.
- **Kotlin Syntax, Package-Path & Internal Import Audit:** Audited all **54 Kotlin source & test files** across `server/android/` — **all package declarations match file paths, all braces/parentheses balanced, 0 unresolved `com.synkro.server.*` internal imports, and all external import namespaces correspond to declared Gradle dependencies**.
- **Directory Boundary Audit:** Confirmed via `git diff --name-only` that this agent modified only files inside `server/android/`.

### 2. GitHub Actions CI Fix Log (`Android Server CI`)
- **2026-12-10 (`:core-server:compileKotlin` fix & proactive audit):**
  - `:core-events` compiled cleanly on CI; `:core-server` failed due to Kotlin's nested block-comment rule (`/*` inside KDoc `/api/v1/auth/*`).
  - Fixed `AuthRoutes.kt:21` and `SynkroServerModule.kt:132` KDoc comments (`/api/v1/auth/...`).
  - Proactive audit also caught and fixed:
    - `BearerAuth.kt`: added missing `import io.ktor.server.application.install` (verified `override suspend fun evaluate` matches Ktor 3.0+ `KTOR-7084`).
    - `WsEventsRoute.kt`: sent in-place auth refresh error frame directly via `sendErrorFrame(...)` before `close(...)` so the frame flushes ahead of `Frame.Close`.
    - `WsEventsRouteTest.kt`: launched `wsSessionRegistry.shutdownAll(...)` concurrently while receiving `server.shutting_down` and awaiting `closeReason`.
    - `Tls13AndSpkiTest.kt`: widened TLS 1.2 handshake rejection assertion to `IOException` (covering `SSLHandshakeException`, `SSLException`, and `EOFException` across OpenJDK 17/21 builds).

### 3. Gradle Compilation / Runtime Test Blockers (Local Sandbox Only)
1. **No `gradle` CLI or `gradle-wrapper.jar` in sandbox** (`gradle: command not found`, `./gradlew: No such file or directory`). Bootstrap on a Gradle-equipped host with:
   ```bash
   cd server/android && gradle wrapper --gradle-version 8.11.1
   ```
2. **No Android SDK installed (`ANDROID_HOME` / `ANDROID_SDK_ROOT` unset)** — required for `:app` compilation (`compileSdk = 35`).
3. **Offline sandbox** prevents resolving Google Maven and Maven Central artifacts (`Ktor 3.0.3`, `BouncyCastle 1.79`, `Hilt 2.52`, `Room 2.6.1`, `JUnit 5`).
4. Once on a networked CI/dev host, execute:
   ```bash
   cd server/android
   ./gradlew :core-events:testDebugUnitTest :core-server:testDebugUnitTest :app:testDebugUnitTest assembleDebug
   ```

---

## Architectural Notes, Deviations & Contract Change Requests (CCRs)

- **Ktor CIO + Strict TLS 1.3 (`SynkroHttpServer`):** Ktor 3.0.x's lightweight `CIO` engine does not support JSSE `sslConnector` directly. `SynkroHttpServer` fronts loopback-bound Ktor CIO (`127.0.0.1:<ephemeral>`) with a strict JSSE/Conscrypt TLS 1.3-only `SSLServerSocket` (`Tls13Config.createServerSocket`) on `bindHost:8443`. This preserves Ktor CIO's minimal Android DEX/RAM footprint, works directly with non-exportable Android Keystore hardware private keys via `KeyManagerFactory`, and enforces TLS 1.3-only handshakes identically on JVM and Android API 29–35.
- **Ed25519 Verification on Android API 29–32:** Uses BouncyCastle (`org.bouncycastle:bcprov-jdk18on:1.79`) `Ed25519Signer` so signature verification works uniformly on Android 10–12 (where platform Conscrypt lacks JCA `Ed25519`) as well as Android 13–15 and JVM 17+. `Ed25519Verifier` accepts both canonical 32-byte raw base64url keys and 44-byte X.509 SPKI DER keys.
- **Deviations:** None against `contracts-v1.0.0`.
- **Contract Change Requests (CCRs):** None.
