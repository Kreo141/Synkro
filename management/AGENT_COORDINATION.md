# Synkro — Multi-Agent Development Coordination Protocol

This document defines the binding operational rules enabling separate **Android Server** and **Desktop Client** AI agents to work in parallel without integration drift.

---

## 1. Roles & Ownership Boundaries

| Agent / Role | Owned Paths (Read/Write) | Read-Only Paths | Prohibited Actions |
| :--- | :--- | :--- | :--- |
| **Architect / Coordinator** | `docs/`, `shared/`, `management/`, `README.md` | Entire repo | Implementing feature code before contract approval |
| **Android Server Agent** | `server/android/` | `docs/`, `shared/`, `management/` | Editing `shared/` or `client/desktop/` directly |
| **Desktop Client Agent** | `client/desktop/` | `docs/`, `shared/`, `management/` | Editing `shared/` or `server/android/` directly |
| **QA / Integration Agent** | `tests/integration/` *(Phase 4)*, test reports | Entire repo | Modifying production code directly without filing findings |

---

## 2. Four-Phase Development Workflow

1. **Phase 1 — Define Features *(Complete)*:** Functional/non-functional requirements, Android platform feasibility, and acceptance criteria documented in `docs/`.
2. **Phase 2 — Define Contracts *(Complete, Pending Approval)*:** REST (`openapi.yaml`), WebSocket (`WEBSOCKET_SPECIFICATION.md`), Binary Stream (`STREAM_BINARY_PROTOCOL.md`), Schemas (`shared/schemas/*.schema.json`), Errors, and Versioning frozen at `v1.0.0`.
3. **Phase 3A (Server) & Phase 3B (Client) — Parallel Independent Implementation:**
   - Begins **only after** `Checkpoint M0` is approved by the project owner.
   - Each agent follows `management/TASKS.md` sequentially along its track, running its own unit + isolated contract tests after every task.
   - Each agent maintains its own `IMPLEMENTATION.md` inside its app folder (`server/android/IMPLEMENTATION.md`, `client/desktop/IMPLEMENTATION.md`) recording module status, test results, and any known deviations.
4. **Phase 4 — Integration Verification (Milestone Gates IG-1 through IG-5):**
   - Both apps are tested together against a real Android device over Tailscale following `management/TESTING_STRATEGY.md`.
   - No milestone feature is marked complete until its Integration Gate passes green.

---

## 3. Contract Change Request (CCR) Governance

- **Strict Immutability:** Neither Server nor Client agent may unilaterally alter any endpoint path, JSON field name/type, error code, WebSocket event, or `SBSP/1` byte layout in `shared/`.
- **Filing a CCR:** If an agent discovers a contract gap or Android/Desktop platform blocker during Phase 3:
  1. Document the issue in its `IMPLEMENTATION.md` under `## Contract Change Requests` with: exact contract file, proposed diff, backward-compatibility impact (`PATCH`/`MINOR`/`MAJOR`), and rationale.
  2. Notify the Coordinator / Project Owner.
  3. Wait for Architect review, ADR update (if breaking), `shared/` contract version bump, and fixture regeneration.
  4. Both Server and Client agents update their contract test suites against the new version before resuming integration.

---

## 4. Deviation Tracking Rule

If an OS quirk (e.g., OEM-specific `SurfaceControl` or Linux driver quirk) forces a temporary behavioral variance that does not alter wire schemas, the agent MUST:
1. Document the deviation explicitly in `server/android/IMPLEMENTATION.md` or `client/desktop/IMPLEMENTATION.md` (affected OS/OEM, exact symptom, fallback behavior, tracking issue).
2. Surface the limitation truthfully via `GET /api/v1/capabilities` or `ErrorEnvelope.remediation` rather than hiding it silently.
