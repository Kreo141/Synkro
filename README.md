# Synkro — Remote Android Management System

Synkro is a free, open-source, self-hosted remote Android device management system that lets a device owner remotely monitor, manage, and control their Android phone (Android 10–15+) from a Linux or Windows desktop over Tailscale.

> **Current Phase: Architecture & Planning Complete (Pre-Implementation)**  
> No application code has been implemented yet. This repository currently contains the complete architecture, Android privilege feasibility research, communication contracts, machine-readable schemas, and multi-agent implementation roadmap.

---

## Architecture at a Glance

- **Android Server (`server/android/`)**: Standalone Kotlin Android application embedding a Ktor CIO HTTPS/WSS server (`:8443`) and a dedicated TLS binary stream server (`:8444`), exposing a dual-mode screen streaming/input engine (Shizuku + `scrcpy-server` 3.x primary; `MediaProjection` + `AccessibilityService` fallback).
- **Desktop Client (`client/desktop/`)**: Standalone Tauri v2 application (Rust backend + React/TypeScript UI) paired with a native Rust FFmpeg (`libavcodec`) + `wgpu` low-latency video/input window for Linux and Windows.
- **Shared Contracts (`shared/`)**: Single source of truth for REST (OpenAPI 3.1), WebSocket events, JSON Schemas (Draft 2020-12), error handling, versioning, and the Synkro Binary Stream Protocol (`SBSP/1`).
- **Transport**: Tailscale (WireGuard P2P mesh with automatic DERP fallback) plus application-layer TLS 1.3 certificate pinning and Ed25519-backed authentication.

---

## Repository Structure

```text
Synkro/
├── README.md                                 # Project entry point
├── docs/                                     # System design & technical research
│   ├── PROJECT.md                            # Overview, objectives, scope, feasibility matrix
│   ├── REQUIREMENTS.md                       # Functional & non-functional requirements
│   ├── ARCHITECTURE.md                       # System, server, client, and network architecture
│   ├── TECH_STACK.md                         # Technology choices, trade-offs, justifications
│   ├── SECURITY.md                           # Threat model, auth, TLS pinning, permissions
│   └── ANDROID_PRIVILEGES.md                 # Deep-dive matrix on Android 10–15+ privilege mechanisms
├── shared/                                   # Contract single source of truth (immutable without ADR)
│   ├── contracts/
│   │   ├── API_SPECIFICATION.md              # HTTP REST API specification
│   │   ├── WEBSOCKET_SPECIFICATION.md        # Real-time event protocol
│   │   ├── DATA_SCHEMAS.md                   # Shared domain models & invariants
│   │   ├── ERROR_HANDLING.md                 # Standardized error taxonomy & HTTP/WS mapping
│   │   ├── VERSIONING.md                     # Contract SemVer, negotiation, deprecation policy
│   │   └── openapi.yaml                      # Machine-readable OpenAPI 3.1 specification
│   ├── schemas/                              # Machine-readable JSON Schema (Draft 2020-12)
│   │   ├── common.schema.json
│   │   ├── device.schema.json
│   │   ├── stream.schema.json
│   │   ├── notification.schema.json
│   │   ├── sms.schema.json
│   │   ├── command.schema.json
│   │   ├── location.schema.json
│   │   ├── file.schema.json
│   │   ├── battery.schema.json
│   │   ├── connectivity.schema.json
│   │   └── websocket-envelope.schema.json
│   └── protocols/
│       └── STREAM_BINARY_PROTOCOL.md         # Synkro Binary Stream Protocol (SBSP/1)
├── management/                               # Project management & multi-agent coordination
│   ├── ROADMAP.md                            # Phased milestones & release gates
│   ├── TASKS.md                              # Granular S/M tasks with acceptance criteria
│   ├── DEPENDENCIES.md                       # Dependency DAG & critical path
│   ├── TESTING_STRATEGY.md                   # Unit, contract, integration, & soak testing
│   ├── DECISIONS.md                          # Architectural Decision Records (ADRs)
│   └── AGENT_COORDINATION.md                 # Server/Client AI agent handoff & contract rules
├── server/
│   └── android/
│       └── README.md                         # Android server agent onboarding & module layout
└── client/
    └── desktop/
        └── README.md                         # Desktop client agent onboarding & module layout
```

---

## Key Documentation Index

| Category | Document | Purpose |
| :--- | :--- | :--- |
| **Project Docs** | [`docs/PROJECT.md`](docs/PROJECT.md) | Scope, goals, non-goals, and feature feasibility matrix |
| | [`docs/REQUIREMENTS.md`](docs/REQUIREMENTS.md) | Numbered FR/NFR requirements and acceptance criteria |
| | [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | End-to-end system, server, client, and Tailscale network architecture |
| | [`docs/TECH_STACK.md`](docs/TECH_STACK.md) | Selected stack, evaluated alternatives, and trade-offs |
| | [`docs/SECURITY.md`](docs/SECURITY.md) | Threat model, pairing, TLS pinning, auth, and platform compliance |
| | [`docs/ANDROID_PRIVILEGES.md`](docs/ANDROID_PRIVILEGES.md) | Detailed 9-point analysis of Shizuku, ADB, scrcpy, FGS, Device Owner, etc. |
| **Contracts** | [`shared/contracts/API_SPECIFICATION.md`](shared/contracts/API_SPECIFICATION.md) | REST endpoints (`/api/v1`) |
| | [`shared/contracts/openapi.yaml`](shared/contracts/openapi.yaml) | Machine-readable OpenAPI 3.1 contract |
| | [`shared/contracts/WEBSOCKET_SPECIFICATION.md`](shared/contracts/WEBSOCKET_SPECIFICATION.md) | Real-time WSS event stream (`/ws/v1/events`) |
| | [`shared/protocols/STREAM_BINARY_PROTOCOL.md`](shared/protocols/STREAM_BINARY_PROTOCOL.md) | Low-latency video + input binary protocol (`SBSP/1`) |
| | [`shared/contracts/DATA_SCHEMAS.md`](shared/contracts/DATA_SCHEMAS.md) | Shared models referencing `shared/schemas/*.schema.json` |
| | [`shared/contracts/ERROR_HANDLING.md`](shared/contracts/ERROR_HANDLING.md) | Standard error codes, retryability, remediation |
| | [`shared/contracts/VERSIONING.md`](shared/contracts/VERSIONING.md) | API/WS/SBSP compatibility and deprecation rules |
| **Management** | [`management/ROADMAP.md`](management/ROADMAP.md) | Milestones M0–M6 and approval gates |
| | [`management/TASKS.md`](management/TASKS.md) | Ordered, agent-sized tasks with verification checklists |
| | [`management/DEPENDENCIES.md`](management/DEPENDENCIES.md) | Task dependency graph and parallelization tracks |
| | [`management/TESTING_STRATEGY.md`](management/TESTING_STRATEGY.md) | Contract verification, unit, integration, and chaos testing |
| | [`management/DECISIONS.md`](management/DECISIONS.md) | ADRs requiring owner review before Phase 3 implementation |
| | [`management/AGENT_COORDINATION.md`](management/AGENT_COORDINATION.md) | Rules for parallel Server and Client AI agent development |

---

## Core Design Principles

1. **Transparent Owner Control:** No stealth persistence, no OS permission bypasses, no `FLAG_SECURE` circumvention, and visible persistent indicators for active services and location sharing.
2. **Zero Paid Infrastructure:** Free, open-source stack communicating peer-to-peer over Tailscale's personal free tier (or local LAN) with zero mandatory cloud relays or subscriptions.
3. **Contract-First Independence:** Android server and desktop client have zero shared build systems or runtime dependencies; they integrate strictly through `shared/`.
4. **Honest Android Compatibility:** Features gracefully adapt across Android 10–15+ and clearly surface privilege boundaries via runtime capability discovery.
