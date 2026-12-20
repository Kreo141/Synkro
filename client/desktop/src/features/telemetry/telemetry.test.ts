import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import type {
  BatteryAlertEvent,
  BatteryConfig,
  BatteryStatus,
  ConnectivityStatus,
} from "../../contracts/v1.ts";
import type { DesktopTransport, DeviceProfile } from "../../lib/tauri.ts";
import { TelemetryPanel } from "./TelemetryPanel.tsx";
import {
  classifyRadioError,
  createTelemetryStore,
  validateBatteryConfig,
} from "./store.ts";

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

const SAMPLE_DEVICE: DeviceProfile = {
  device_id: "dev_pixel9",
  device_name: "Pixel 9 Pro",
  client_id: "cli_desktop1",
  tailscale_host: "100.88.12.34",
  optional_lan_ip: null,
  spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU",
  connection_state: "connected",
  last_rtt_ms: 12,
  last_seen_seq: 200,
  last_status: null,
  last_capabilities: null,
};

function createTelemetryMockTransport(
  overrides: Partial<DesktopTransport> = {},
): DesktopTransport {
  const battery = loadValidFixture<BatteryStatus>("battery-status.json");
  const batteryConfig = loadValidFixture<BatteryConfig>("battery-config.json");
  const connectivity = loadValidFixture<ConnectivityStatus>(
    "connectivity-status.json",
  );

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
      client_name: "workstation",
    }),
    listDeviceProfiles: async () => [SAMPLE_DEVICE],
    getDeviceAuthState: async () => "authenticated",
    fetchDeviceHealth: async () => {
      throw new Error("unused");
    },
    pairDevice: async () => SAMPLE_DEVICE,
    fetchDeviceStatus: async () => {
      throw new Error("unused");
    },
    fetchDeviceCapabilities: async () => {
      throw new Error("unused");
    },
    connectDeviceEvents: async () => {},
    disconnectDeviceEvents: async () => {},
    revokeDevice: async () => {},
    removeLocalDeviceProfile: async () => {},
    startMirrorSession: async () => {
      throw new Error("unused");
    },
    stopMirrorSession: async () => {},
    sendMirrorGlobalAction: async () => {},
    sendMirrorClipboard: async () => {},
    sendMirrorText: async () => {},
    requestMirrorKeyframe: async () => {},
    updateMirrorSession: async () => {
      throw new Error("unused");
    },
    setMirrorScreenOff: async () => {
      throw new Error("unused");
    },
    listNotifications: async () => ({ items: [] }),
    dismissNotification: async () => {},
    dismissAllNotifications: async () => {},
    invokeNotificationAction: async () => {},
    fetchNotificationIcon: async () => "data:image/png;base64,",
    getBattery: async () => battery,
    getBatteryConfig: async () => batteryConfig,
    updateBatteryConfig: async (_dev, cfg) => cfg,
    getConnectivity: async () => connectivity,
    toggleRadio: async () => connectivity,
    listenDeviceEvents: async () => () => {},
    listenMirrorEvents: async () => () => {},
    ...overrides,
  };
}

describe("Battery & Connectivity telemetry store (Task C-12)", () => {
  it("loads golden battery, battery config, and connectivity fixtures and applies live WS events", async () => {
    const transport = createTelemetryMockTransport();
    const store = createTelemetryStore(() => transport);

    await store.getState().loadTelemetry("dev_pixel9");
    expect(store.getState().batteryByDevice.dev_pixel9?.level_percent).toBe(78);
    expect(
      store.getState().batteryConfigByDevice.dev_pixel9?.low_threshold_percent,
    ).toBe(20);
    expect(
      store.getState().connectivityByDevice.dev_pixel9?.tailscale.tailscale_ip,
    ).toBe("100.88.12.34");

    // Live battery.changed
    const updatedBattery: BatteryStatus = {
      ...loadValidFixture<BatteryStatus>("battery-status.json"),
      level_percent: 18,
      power_save_mode: true,
    };
    store.getState().handleDeviceEvent({
      device_id: "dev_pixel9",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_b1",
          type: "battery.changed",
          seq: 201,
          timestamp: "2026-12-10T10:30:00.000Z",
          payload: updatedBattery as unknown as Record<string, unknown>,
        },
      },
    });
    expect(store.getState().batteryByDevice.dev_pixel9?.level_percent).toBe(18);
    expect(store.getState().batteryByDevice.dev_pixel9?.power_save_mode).toBe(
      true,
    );

    // Live battery.alert + dismiss
    const alertPayload: BatteryAlertEvent = {
      alert_type: "low",
      level_percent: 18,
      temperature_c: 34.5,
      power_save_applied: true,
      triggered_at: "2026-12-10T10:30:01.000Z",
    };
    store.getState().handleDeviceEvent({
      device_id: "dev_pixel9",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_b2",
          type: "battery.alert",
          seq: 202,
          timestamp: "2026-12-10T10:30:01.000Z",
          payload: alertPayload as unknown as Record<string, unknown>,
        },
      },
    });
    const alerts = store.getState().alertsByDevice.dev_pixel9 ?? [];
    expect(alerts).toHaveLength(1);
    expect(alerts[0]?.alert_type).toBe("low");

    store.getState().dismissAlert("dev_pixel9", alerts[0]!.id);
    expect(store.getState().alertsByDevice.dev_pixel9).toHaveLength(0);

    // Live connectivity.changed
    const updatedConn: ConnectivityStatus = {
      ...loadValidFixture<ConnectivityStatus>("connectivity-status.json"),
      active_transport: "cellular",
      wifi: {
        connected: false,
        ssid: null,
        rssi_dbm: null,
        link_speed_mbps: null,
        local_ip: null,
      },
    };
    store.getState().handleDeviceEvent({
      device_id: "dev_pixel9",
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_c1",
          type: "connectivity.changed",
          seq: 203,
          timestamp: "2026-12-10T10:31:00.000Z",
          payload: updatedConn as unknown as Record<string, unknown>,
        },
      },
    });
    expect(
      store.getState().connectivityByDevice.dev_pixel9?.active_transport,
    ).toBe("cellular");
  });

  it("enforces BatteryConfig invariants and saves valid config via PUT /api/v1/battery/config", async () => {
    const updateSpy = vi.fn(async (_dev: string, cfg: BatteryConfig) => cfg);
    const transport = createTelemetryMockTransport({
      updateBatteryConfig: updateSpy,
    });
    const store = createTelemetryStore(() => transport);

    const baseCfg = loadValidFixture<BatteryConfig>("battery-config.json");
    const invalidCfg: BatteryConfig = {
      ...baseCfg,
      low_threshold_percent: 15,
      critical_threshold_percent: 15,
    };
    expect(validateBatteryConfig(invalidCfg)).toContain("strictly less");
    const invalidOk = await store
      .getState()
      .saveBatteryConfig("dev_pixel9", invalidCfg);
    expect(invalidOk).toBe(false);
    expect(updateSpy).not.toHaveBeenCalled();

    const validCfg: BatteryConfig = {
      ...baseCfg,
      low_threshold_percent: 25,
      critical_threshold_percent: 10,
      high_temp_celsius: 44,
    };
    const validOk = await store
      .getState()
      .saveBatteryConfig("dev_pixel9", validCfg);
    expect(validOk).toBe(true);
    expect(updateSpy).toHaveBeenCalledWith("dev_pixel9", validCfg);
    expect(
      store.getState().configFeedbackByDevice.dev_pixel9?.kind,
    ).toBe("success");
  });

  it("classifies RADIO_SAFETY_BLOCKED, FEATURE_DISABLED_BY_OWNER, and PRIVILEGE_REQUIRED errors", async () => {
    const req = { radio: "wifi" as const, enabled: false, force: false };

    const safety = classifyRadioError(
      new Error("API error (HTTP 409) [RADIO_SAFETY_BLOCKED]: sole radio"),
      req,
    );
    expect(safety.code).toBe("RADIO_SAFETY_BLOCKED");
    expect(safety.canForce).toBe(true);

    const disabled = classifyRadioError(
      new Error("API error (HTTP 403) [FEATURE_DISABLED_BY_OWNER]: off"),
      req,
    );
    expect(disabled.code).toBe("FEATURE_DISABLED_BY_OWNER");
    expect(disabled.canForce).toBe(false);

    const priv = classifyRadioError(
      new Error("API error (HTTP 501) [PRIVILEGE_REQUIRED]: no shizuku"),
      req,
    );
    expect(priv.code).toBe("PRIVILEGE_REQUIRED");
    expect(priv.canForce).toBe(false);

    const transport = createTelemetryMockTransport({
      toggleRadio: async () => {
        throw new Error(
          "API error (HTTP 409) [RADIO_SAFETY_BLOCKED]: Cannot disable sole active radio.",
        );
      },
    });
    const store = createTelemetryStore(() => transport);
    const ok = await store.getState().toggleRadio("dev_pixel9", req);
    expect(ok).toBe(false);
    expect(store.getState().radioErrorByDevice.dev_pixel9?.code).toBe(
      "RADIO_SAFETY_BLOCKED",
    );
    expect(store.getState().radioErrorByDevice.dev_pixel9?.canForce).toBe(true);
  });

  it("renders TelemetryPanel SSR with battery gauge, alerts, config form, and radio safety error", () => {
    const battery = loadValidFixture<BatteryStatus>("battery-status.json");
    const batteryConfig = loadValidFixture<BatteryConfig>("battery-config.json");
    const connectivity = loadValidFixture<ConnectivityStatus>(
      "connectivity-status.json",
    );

    const html = renderToStaticMarkup(
      React.createElement(TelemetryPanel, {
        device: SAMPLE_DEVICE,
        battery,
        batteryConfig,
        connectivity,
        alerts: [
          {
            id: "evt_1:2026-12-10T10:20:00Z",
            alert_type: "high_temperature",
            level_percent: 78,
            temperature_c: 43.2,
            power_save_applied: true,
            triggered_at: "2026-12-10T10:20:00.000Z",
          },
        ],
        loading: false,
        savingConfig: false,
        togglingRadio: null,
        error: null,
        configFeedback: null,
        radioError: {
          code: "RADIO_SAFETY_BLOCKED",
          title: "Sole Active Radio Safety Guard",
          message: "Refused to disable the only active network radio.",
          canForce: true,
          radio: "wifi",
          enabled: false,
        },
        onRefresh: () => {},
        onSaveBatteryConfig: async () => true,
        onToggleRadio: async () => true,
        onDismissAlert: () => {},
        onClearConfigFeedback: () => {},
        onClearRadioError: () => {},
      }),
    );

    expect(html).toContain("78%");
    expect(html).toContain("31.4 °C");
    expect(html).toContain("HomeWiFi-5G");
    expect(html).toContain("100.88.12.34");
    expect(html).toContain("high temperature");
    expect(html).toContain("Force Disable Anyway");
  });
});
