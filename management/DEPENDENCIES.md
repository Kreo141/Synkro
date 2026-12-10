# Synkro — Task Dependencies & Parallelization Plan

## 1. End-to-End Dependency DAG

```mermaid
flowchart TD
    M0["M0: Owner Approval &\nContract Freeze (X-01)"]

    subgraph ServerTrack["Android Server Agent Track"]
        S01["S-01: Gradle Scaffold"] --> S02["S-02: TLS 1.3 + SPKI"]
        S02 --> S03["S-03: Ktor + Errors"]
        S03 --> S04["S-04: Auth + Audit DB"]
        S04 --> S05["S-05: WSS + specialUse FGS"]
        S05 --> S06["S-06: Capabilities + Shizuku + UI"]
        S06 --> S07["S-07: SBSP/1 Server"]
        S07 --> S08["S-08: ShizukuScrcpyAdapter"]
        S08 --> S09["S-09: ScreenOff + Clipboard"]
        S07 --> S10["S-10: MediaProjection Fallback"]
        S10 --> S11["S-11: Accessibility Input"]
        S06 --> S12["S-12: Notifications"]
        S07 --> S13["S-13: Battery + PowerSave"]
        S06 --> S14["S-14: Connectivity"]
        S06 --> S15["S-15: SMS Read"]
        S15 --> S16["S-16: SMS Send + Sync"]
        S06 --> S17["S-17: Location Engine + FGS"]
        S06 --> S18["S-18: Storage + File CRUD"]
        S18 --> S19["S-19: Resumable Transfers"]
        S06 --> S20["S-20: Command Policy + Shizuku Exec"]
    end

    subgraph ClientTrack["Desktop Client Agent Track"]
        C01["C-01: Tauri v2 Scaffold"] --> C02["C-02: rustls SPKI + Keyring"]
        C02 --> C03["C-03: Pairing + JWT Refresh"]
        C03 --> C04["C-04: WSS Reconnect + Replay"]
        C04 --> C05["C-05: Pairing + Capabilities UI"]
        C01 --> C06["C-06: FFmpeg + wgpu Spike"]
        C04 --> C07["C-07: SBSP/1 Client"]
        C06 --> C07
        C07 --> C08["C-08: Native Mirror Viewport"]
        C08 --> C09["C-09: Input + Clipboard"]
        C08 --> C10["C-10: Stream Controls UI"]
        C05 --> C11["C-11: Notification UI"]
        C05 --> C12["C-12: Battery + Net UI"]
        C05 --> C13["C-13: SMS UI"]
        C05 --> C14["C-14: MapLibre Location UI"]
        C03 --> C15["C-15: Rust Transfer Queue"]
        C15 --> C16["C-16: File Explorer UI"]
        C05 --> C16
        C05 --> C17["C-17: xterm.js Console UI"]
    end

    M0 --> S01
    M0 --> C01

    S06 --> IG1["IG-1: Auth + WSS + Tailscale"]
    C05 --> IG1
    S09 --> IG2["IG-2: Screen Streaming MVP"]
    S11 --> IG2
    C09 --> IG2
    C10 --> IG2
    S12 --> IG3["IG-3: Notif + Battery + Net"]
    S13 --> IG3
    S14 --> IG3
    C11 --> IG3
    C12 --> IG3
    S16 --> IG4["IG-4: SMS + Location"]
    S17 --> IG4
    C13 --> IG4
    C14 --> IG4
    S19 --> IG5["IG-5: Files + Commands"]
    S20 --> IG5
    C16 --> IG5
    C17 --> IG5

    IG2 --> I06["I-06..I-08: Hardening & Release 1.0"]
    IG3 --> I06
    IG4 --> I06
    IG5 --> I06
```

---

## 2. Critical Path Analysis

The **longest sequential critical path** runs through the primary Screen Streaming MVP:
1. `M0 (Contract Freeze)` → `S-01` → `S-02` → `S-03` → `S-04` → `S-05` → `S-06` → `S-07` → `S-08 (ShizukuScrcpyAdapter)` → `IG-2` → `I-07 (OEM Matrix)` → `I-08 (Release 1.0)`.
2. Parallel critical path on Desktop: `M0` → `C-01` → `C-06 (FFmpeg + wgpu Spike)` → `C-07` → `C-08` → `C-09` → `IG-2`.

**Fail-Fast Mitigation:** `C-06` (native Rust video decode/render across Linux & Windows) starts **immediately after `C-01`** in parallel with auth/networking so any Linux VA-API/Wayland or Windows D3D11VA packaging issue surfaces in Week 1 rather than blocking Milestone 2.

---

## 3. Feature Module Independence (Parallel Wave Opportunities)

Once **IG-1** (`S-06` & `C-05`) is complete, feature domains are mutually independent and can be built in parallel or reordered without breaking earlier features:
- **Wave A (Primary):** Screen Streaming (`S-07..S-11` || `C-07..C-10`)
- **Wave B (Independent):** Notifications (`S-12` || `C-11`), Battery (`S-13` || `C-12`), Connectivity (`S-14` || `C-12`)
- **Wave C (Independent):** SMS (`S-15..S-16` || `C-13`), Location (`S-17` || `C-14`)
- **Wave D (Independent):** Files (`S-18..S-19` || `C-15..C-16`), Commands (`S-20` || `C-17`)

---

## 4. External Prerequisites (Before Phase 3 Implementation)

| Prerequisite | Needed For | Notes |
| :--- | :--- | :--- |
| **Tailscale Account (Free Personal)** | IG-1 onwards | Install Tailscale on test Android phone(s) and Linux/Windows dev machines. |
| **Shizuku App on Physical Android Device** | S-06, S-08, S-20 | Pair via Wireless Debugging (Android 11+) or USB ADB (Android 10). |
| **Pinned `scrcpy-server` 3.x Release Binary** | S-08 | Download official release JAR, record SHA-256 checksum in `server/android/`, verify Apache-2.0 attribution. |
| **LGPL-2.1 FFmpeg Dev Libraries (`libavcodec`, `libavutil`)** | C-06 | System/vcpkg/bundled LGPL shared libraries on Linux & Windows (no `--enable-gpl`). |
| **Physical Android Test Devices** | IG-2, IG-4, I-07 | Emulators cannot accurately validate hardware `MediaCodec`, carrier SMS delivery reports, Shizuku Wireless Debugging, or OEM `INJECT_EVENTS` (Xiaomi/Samsung). |
