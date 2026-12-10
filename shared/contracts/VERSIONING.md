# Synkro — Contract Compatibility & Versioning Strategy

## 1. Versioning Scheme

Synkro versions its **Applications** and its **Shared Contracts** independently using Semantic Versioning (`MAJOR.MINOR.PATCH`):

- **REST & WebSocket Contract Version:** `1.0.0` (URL major prefix: `/api/v1`, `/ws/v1/events`).
- **Binary Stream Protocol Version:** `SBSP/1` (integer major version `1`, minor feature bitmask in handshake).
- **Android Server App Version:** Independent SemVer (e.g., `0.1.0` during MVP, `1.0.0` at GA).
- **Desktop Client App Version:** Independent SemVer (e.g., `0.1.0`, `1.0.0`).

Decoupling app versions from contract versions allows the Android Server and Desktop Client to ship bug fixes, UI improvements, or OS compatibility patches independently without forcing lockstep upgrades.

---

## 2. Compatibility Guarantees

| Change Type | Version Bump | Backward Compatible? | Examples |
| :--- | :--- | :--- | :--- |
| **Additive / Optional** | `MINOR` (`1.0.0 → 1.1.0`) | **Yes** | Adding a new REST endpoint; adding an optional JSON field with default; adding a new WS event `type`; adding a new capability flag; adding a new `SBSP/1` optional capability bit (e.g., audio channel). |
| **Clarification / Bugfix** | `PATCH` (`1.0.0 → 1.0.1`) | **Yes** | Clarifying descriptions, fixing schema regex/examples without tightening valid inputs. |
| **Breaking Change** | `MAJOR` (`1.x → 2.0.0`) | **No** | Removing or renaming an endpoint/field; changing a field type; making an optional field required; removing an enum value; altering `SBSP/1` fixed header layout. |

### Mandatory Client & Server Tolerance Rules (Postel's Law)
1. **Ignore Unknown JSON Fields:** Both server and client JSON deserializers MUST ignore unknown object properties (`ignoreUnknownKeys = true` in Kotlin `kotlinx.serialization`; no `deny_unknown_fields` in Rust `serde` for responses/events).
2. **Ignore Unknown WS Event Types:** Desktop clients MUST log-and-ignore unrecognized WebSocket event `type` strings rather than disconnecting.
3. **Graceful Enum Fallbacks:** Clients MUST handle unknown enum values gracefully (e.g., unknown `codec`, `plug_source`, or `reason` falls back to `"unknown"` display label).
4. **Never Mutate Existing Meanings:** Existing error codes, HTTP status codes, and field semantics MUST NEVER change meaning within the same `MAJOR` version.

---

## 3. Version Negotiation at Runtime

1. **Discovery (`GET /api/v1/health`):** Returns `contract_version` (e.g., `"1.2.0"`) and `supported_major_versions: [1]`.
2. **Headers on Every Request:**
   - Client sends `X-Synkro-Protocol-Version: 1.0.0`.
   - Server responds with `X-Synkro-Contract-Version: 1.2.0`.
   - If the client requests an unsupported `MAJOR` version, server responds `426 Upgrade Required` with `INVALID_PROTOCOL_VERSION` and `details.supported_major_versions`.
3. **Feature / Capability Negotiation:** Clients MUST inspect `GET /api/v1/capabilities` to gate optional `MINOR`-version features (e.g., `audio_forwarding`, `virtual_display`, `radio_toggle`) rather than hardcoding app version checks.
4. **SBSP Binary Handshake:** Client and server exchange `protocol_major` (must match `1`) and `feature_flags` bitmask; the active feature set is the bitwise `AND` of both sides.

---

## 4. Deprecation & Sunset Policy

1. Deprecated endpoints or fields MUST remain functional for at least **2 minor contract releases** (or 6 months post-GA).
2. Deprecated HTTP endpoints return `Deprecation: true` and `Link: <replacement>; rel="successor-version"` headers.
3. All breaking changes require a formal **Architectural Decision Record (ADR)** in `management/DECISIONS.md` and explicit project-owner approval before modifying anything inside `shared/`.

---

## 5. Multi-Agent Contract Governance

- Neither the Android Server agent nor the Desktop Client agent may modify files under `shared/` unilaterally during Phase 3 implementation.
- If an implementation agent discovers a contract defect or missing field, it must halt contract-dependent changes, log a **Contract Change Request (CCR)**, and wait for Architect/Owner approval + coordinated contract version bump before updating both agents' contract tests.
