import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type {
  CapabilitiesSnapshot,
  DeviceStatus,
  HealthResponse,
} from "../../contracts/v1.ts";
import type { DesktopTransport, DeviceProfile } from "../../lib/tauri.ts";
import { CapabilityBanner } from "./CapabilityBanner.tsx";
import { PairingWizard } from "./PairingWizard.tsx";
import { parsePairingUri } from "./pairingUri.ts";
import { classifyPairingError, createDevicesStore } from "./store.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SHARED_VALID_FIXTURES_DIR = path.resolve(
  __dirname,
  "../../../../../shared/fixtures/json/valid",
);

function loadValidFixture<T>(filename: string): T {
  const raw = fs.readFileSync(
    path.join(SHARED_VALID_FIXTURES_DIR, filename),
    "utf8",
  );
  return JSON.parse(raw) as T;
}

const VALID_SPKI = "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU";

function createMockTransport(overrides: Partial<DesktopTransport> = {}): DesktopTransport {
  const statusFixture = loadValidFixture<DeviceStatus>("device-status.json");
  const capsFixture = loadValidFixture<CapabilitiesSnapshot>(
    "device-capabilities.json",
  );
  const healthFixture = loadValidFixture<HealthResponse>("common-health.json");

  const baseProfile: DeviceProfile = {
    device_id: statusFixture.device_id,
    device_name: statusFixture.device_name,
    client_id: "cli_01test",
    tailscale_host: "pixel9.tailnet.ts.net",
    optional_lan_ip: null,
    spki_sha256_pin: VALID_SPKI,
    connection_state: "disconnected",
    last_rtt_ms: null,
    last_seen_seq: null,
    last_status: null,
    last_capabilities: null,
  };

  return {
    isNativeTauri: () => true,
    getDesktopRuntimeInfo: async () => ({
      app_version: "0.1.0",
      contract_version: "1.0.0",
      sbsp_protocol: "sbsp/1",
      native_video_enabled: false,
    }),
    getHostDefaults: async () => ({
      client_os: "linux",
      client_name: "workstation-linux",
    }),
    listDeviceProfiles: async () => [baseProfile],
    getDeviceAuthState: async () => "authenticated",
    fetchDeviceHealth: async () => healthFixture,
    pairDevice: async (params) => ({
      ...baseProfile,
      tailscale_host: params.host,
      spki_sha256_pin: params.spkiSha256Pin,
    }),
    fetchDeviceStatus: async () => statusFixture,
    fetchDeviceCapabilities: async () => capsFixture,
    connectDeviceEvents: async () => {},
    disconnectDeviceEvents: async () => {},
    revokeDevice: async () => {},
    removeLocalDeviceProfile: async () => {},
    startMirrorSession: async () => {
      throw new Error("not mocked");
    },
    stopMirrorSession: async () => {},
    sendMirrorGlobalAction: async () => {},
    sendMirrorClipboard: async () => {},
    sendMirrorText: async () => {},
    requestMirrorKeyframe: async () => {},
    updateMirrorSession: async () => { throw new Error("unused"); },
    setMirrorScreenOff: async () => {
      throw new Error("not mocked");
    },
    listNotifications: async () => ({ items: [] }),
    dismissNotification: async () => {},
    dismissAllNotifications: async () => {},
    invokeNotificationAction: async () => {},
    fetchNotificationIcon: async () => "data:image/png;base64,",
    getBattery: async () => {
      throw new Error("not mocked");
    },
    getBatteryConfig: async () => {
      throw new Error("not mocked");
    },
    updateBatteryConfig: async () => {
      throw new Error("not mocked");
    },
    getConnectivity: async () => {
      throw new Error("not mocked");
    },
    toggleRadio: async () => {
      throw new Error("not mocked");
    },
    listenDeviceEvents: async () => () => {},
    listenMirrorEvents: async () => () => {},
    ...overrides,
  };
}

describe("Cross-app QR pairing URI parser (matches Android S-06)", () => {
  it("parses valid URI with URL-encoded SPKI and device name", () => {
    const uri = `synkro://pair?v=1&host=pixel9.tailnet.ts.net&port=8443&code=k7m9p2xq&spki=${encodeURIComponent(
      VALID_SPKI,
    )}&name=${encodeURIComponent("Pixel 9 Pro")}`;

    const res = parsePairingUri(uri);
    expect(res.ok).toBe(true);
    if (res.ok) {
      expect(res.value.version).toBe(1);
      expect(res.value.host).toBe("pixel9.tailnet.ts.net");
      expect(res.value.port).toBe(8443);
      expect(res.value.code).toBe("K7M9P2XQ");
      expect(res.value.spki).toBe(VALID_SPKI);
      expect(res.value.deviceName).toBe("Pixel 9 Pro");
    }
  });

  it("defaults port to 8443 when omitted and rejects invalid scheme/SPKI/code/port", () => {
    const noPort = parsePairingUri(
      `synkro://pair?v=1&host=100.88.12.34&code=ABCD1234&spki=${encodeURIComponent(VALID_SPKI)}`,
    );
    expect(noPort.ok).toBe(true);
    if (noPort.ok) {
      expect(noPort.value.port).toBe(8443);
      expect(noPort.value.deviceName).toBeNull();
    }

    expect(parsePairingUri("https://pair?v=1&host=a&code=ABCD1234&spki=" + VALID_SPKI).ok).toBe(
      false,
    );
    expect(parsePairingUri("synkro://pair?v=1&host=a&code=SHORT&spki=" + VALID_SPKI).ok).toBe(
      false,
    );
    expect(
      parsePairingUri("synkro://pair?v=1&host=a&code=ABCD1234&spki=sha256:bad").ok,
    ).toBe(false);
    expect(
      parsePairingUri(
        `synkro://pair?v=1&host=a&port=70000&code=ABCD1234&spki=${encodeURIComponent(VALID_SPKI)}`,
      ).ok,
    ).toBe(false);
  });
});

describe("Zustand devices store lifecycle & live WS events", () => {
  it("handles pairing, device switching, connect/disconnect, capability.changed, sync.required, and CLIENT_REVOKED", async () => {
    const capsFixture = loadValidFixture<CapabilitiesSnapshot>(
      "device-capabilities.json",
    );
    const transport = createMockTransport();
    const store = createDevicesStore(() => transport);

    const paired = await store.getState().pairDevice({
      host: "pixel9.tailnet.ts.net",
      apiPort: 8443,
      spkiSha256Pin: VALID_SPKI,
      pairingCode: "K7M9P2XQ",
      clientName: "dev-laptop",
      clientOs: "linux",
    });
    expect(store.getState().selectedDeviceId).toBe(paired.device_id);
    expect(store.getState().profiles.length).toBe(1);

    await store.getState().connectDevice(paired.device_id);
    store.getState().handleDeviceEvent({
      device_id: paired.device_id,
      event: {
        kind: "connected",
        auth_ok: {
          device_id: paired.device_id,
          client_id: paired.client_id,
          server_version: "0.1.0",
          contract_version: "1.0.0",
          heartbeat_interval_ms: 15000,
          replay_status: "none",
          replayed_count: 0,
        },
      },
    });
    store.getState().handleDeviceEvent({
      device_id: paired.device_id,
      event: { kind: "heartbeat_rtt", rtt_ms: 14, server_time_ms: 1765361730000 },
    });

    // Live capability.changed updates cached capabilities & monotonic seq
    store.getState().handleDeviceEvent({
      device_id: paired.device_id,
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_cap_1",
          type: "capability.changed",
          seq: 55,
          timestamp: "2026-12-10T10:20:00.000Z",
          payload: capsFixture as unknown as Record<string, unknown>,
        },
      },
    });
    const afterCap = store.getState().profiles[0];
    expect(afterCap?.connection_state).toBe("connected");
    expect(afterCap?.last_rtt_ms).toBe(14);
    expect(afterCap?.last_seen_seq).toBe(55);
    expect(afterCap?.last_capabilities?.features.sms.degraded).toBe(true);

    // sync.required adds a warning alert cleared upon refreshDeviceSnapshot
    store.getState().handleDeviceEvent({
      device_id: paired.device_id,
      event: {
        kind: "sync_required",
        payload: {
          reason: "buffer_overflow",
          domains: ["notifications", "capabilities"],
        },
      },
    });
    expect(
      store
        .getState()
        .deviceAlerts[paired.device_id]?.some((a) => a.code === "SYNC_REQUIRED"),
    ).toBe(true);

    await store.getState().refreshDeviceSnapshot(paired.device_id);
    expect(
      store
        .getState()
        .deviceAlerts[paired.device_id]?.some((a) => a.code === "SYNC_REQUIRED"),
    ).toBe(false);

    // CLIENT_REVOKED transitions connection state to revoked and raises danger alert
    store.getState().handleDeviceEvent({
      device_id: paired.device_id,
      event: { kind: "stopped", reason: "client_revoked" },
    });
    expect(store.getState().profiles[0]?.connection_state).toBe("revoked");
    expect(store.getState().authStates[paired.device_id]).toBe("revoked");
    expect(
      store
        .getState()
        .deviceAlerts[paired.device_id]?.some(
          (a) => a.code === "CLIENT_REVOKED",
        ),
    ).toBe(true);
  });

  it("classifies pairing errors clearly for PAIRING_REJECTED, PAIRING_TIMEOUT, PAIRING_LOCKED, and SPKI mismatch", () => {
    expect(classifyPairingError("HTTP 403 PAIRING_REJECTED").code).toBe(
      "PAIRING_REJECTED",
    );
    expect(classifyPairingError("HTTP 408 PAIRING_TIMEOUT").code).toBe(
      "PAIRING_TIMEOUT",
    );
    expect(classifyPairingError("HTTP 429 PAIRING_LOCKED").code).toBe(
      "PAIRING_LOCKED",
    );
    expect(classifyPairingError("server SPKI pin mismatch").code).toBe(
      "SPKI_MISMATCH",
    );
  });

  it("removes a stale local device profile without requiring server revocation", async () => {
    let removedId: string | null = null;
    const transport = createMockTransport({
      removeLocalDeviceProfile: async (deviceId) => {
        removedId = deviceId;
      },
    });
    const store = createDevicesStore(() => transport);

    await store.getState().loadProfiles();
    expect(store.getState().profiles.length).toBe(1);
    const id = store.getState().profiles[0]?.device_id;
    expect(id).toBeTruthy();

    await store.getState().removeLocalProfile(id!);
    expect(removedId).toBe(id);
    expect(store.getState().profiles.length).toBe(0);
    expect(store.getState().selectedDeviceId).toBeNull();
  });
});

describe("SSR rendering of CapabilityBanner & PairingWizard (Node environment)", () => {
  it("renders all 9 features and degraded SMS remediation from canonical device-capabilities.json", () => {
    const caps = loadValidFixture<CapabilitiesSnapshot>(
      "device-capabilities.json",
    );
    const html = renderToStaticMarkup(
      React.createElement(CapabilityBanner, { capabilities: caps }),
    );

    expect(html).toContain("Screen Stream");
    expect(html).toContain("Screen Input");
    expect(html).toContain("Notifications");
    expect(html).toContain("SMS");
    expect(html).toContain("Remote Console");
    expect(html).toContain("Location");
    expect(html).toContain("Files");
    expect(html).toContain("Connectivity");
    expect(html).toContain("Battery");
    expect(html).toContain("Active &amp; Authorized");
    expect(html).toContain("degraded");
    expect(html).toContain(
      "Deleting or marking SMS read requires the Default SMS App role.",
    );
    expect(html).toContain("/Android/data, /Android/obb");
  });

  it("renders actionable remediation banners when permissions or Shizuku privileges are missing", () => {
    const base = loadValidFixture<CapabilitiesSnapshot>(
      "device-capabilities.json",
    );
    const restrictedCaps: CapabilitiesSnapshot = {
      ...base,
      shizuku_active: false,
      shizuku_authorized: false,
      features: {
        ...base.features,
        notifications: {
          status: "permission_required",
          degraded: false,
          details: { restricted_setting_hint: true },
          remediation:
            "Enable Allow restricted settings in Android App Info, then grant Notification Access.",
        },
        commands: {
          status: "privilege_required",
          degraded: false,
          details: { readonly_enabled: false },
          remediation:
            "Start Shizuku via Wireless Debugging to unlock diagnostic commands.",
        },
      },
    };

    const html = renderToStaticMarkup(
      React.createElement(CapabilityBanner, { capabilities: restrictedCaps }),
    );
    expect(html).toContain("permission_required");
    expect(html).toContain("privilege_required");
    expect(html).toContain("Allow restricted settings");
    expect(html).toContain("Start Shizuku via Wireless Debugging");
  });

  it("renders PairingWizard waiting-for-approval state and actionable PAIRING_LOCKED error", () => {
    const waitingHtml = renderToStaticMarkup(
      React.createElement(PairingWizard, {
        stage: "awaiting_approval",
        error: null,
        lastHealthCheck: null,
        onVerifyHealth: async () => {},
        onPair: async () => {},
      }),
    );
    expect(waitingHtml).toContain("Waiting for on-device approval");
    expect(waitingHtml).toContain("up to 60 seconds");

    const errorHtml = renderToStaticMarkup(
      React.createElement(PairingWizard, {
        stage: "error",
        error: classifyPairingError("HTTP 429 PAIRING_LOCKED"),
        lastHealthCheck: null,
        onVerifyHealth: async () => {},
        onPair: async () => {},
      }),
    );
    expect(errorHtml).toContain("PAIRING_LOCKED");
    expect(errorHtml).toContain("5-attempt lockout");
  });
});
