import fs from "node:fs";
import path from "node:path";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type {
  LocationConfig,
  LocationFix,
  LocationHistoryResponse,
} from "../../contracts/v1.ts";
import { createStubDesktopTransport, type DeviceProfile } from "../../lib/tauri.ts";
import { LocationPanel } from "./LocationPanel.tsx";
import {
  buildAccuracyCircleCoordinates,
  createLocationStore,
  formatLocationStateReason,
} from "./store.ts";

const VALID_FIXTURES_DIR = path.resolve(
  __dirname,
  "../../../../../shared/fixtures/json/valid",
);

function loadValidFixture<T>(filename: string): T {
  return JSON.parse(
    fs.readFileSync(path.join(VALID_FIXTURES_DIR, filename), "utf8"),
  ) as T;
}

const SAMPLE_DEVICE: DeviceProfile = {
  device_id: "dev_pixel9",
  device_name: "Pixel 9 Pro",
  client_id: "cli_desktop",
  tailscale_host: "pixel9.tailnet.ts.net",
  optional_lan_ip: null,
  spki_sha256_pin: "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU",
  connection_state: "connected",
  last_rtt_ms: 14,
  last_seen_seq: 100,
  last_status: null,
  last_capabilities: null,
};

describe("Location Monitoring store & MapLibre GL view (Task C-14)", () => {
  it("loads golden fixtures, acquires on-demand fix, updates config, and handles owner-pause WSS events", async () => {
    const fixFixture = loadValidFixture<LocationFix>("location-fix.json");
    const cfgFixture = loadValidFixture<LocationConfig>("location-config.json");
    const historyFixture = loadValidFixture<LocationHistoryResponse>(
      "location-history.json",
    );

    const transport = createStubDesktopTransport({
      getLocationConfig: async () => cfgFixture,
      getLocationHistory: async () => historyFixture,
      getCurrentLocation: async () => ({
        ...fixFixture,
        latitude: 37.78,
        acquired_at: "2026-12-10T10:30:00.000Z",
      }),
      updateLocationConfig: async (_dev, req) => ({
        ...cfgFixture,
        enabled: req.enabled,
        interval_seconds: req.interval_seconds,
        accuracy: req.accuracy,
        paused_by_owner: false,
      }),
    });

    const store = createLocationStore(() => transport);
    await store.getState().loadLocation(SAMPLE_DEVICE.device_id);

    expect(
      store.getState().configByDevice[SAMPLE_DEVICE.device_id]?.active_engine,
    ).toBe("framework_location_manager");
    expect(
      store.getState().historyByDevice[SAMPLE_DEVICE.device_id]?.length,
    ).toBeGreaterThan(0);

    // On-demand refresh
    const fresh = await store
      .getState()
      .refreshCurrentLocation(SAMPLE_DEVICE.device_id, "high_accuracy");
    expect(fresh?.latitude).toBe(37.78);
    expect(
      store.getState().latestFixByDevice[SAMPLE_DEVICE.device_id]?.latitude,
    ).toBe(37.78);

    // Update periodic config
    const saved = await store.getState().saveLocationConfig(
      SAMPLE_DEVICE.device_id,
      {
        enabled: true,
        interval_seconds: 900,
        accuracy: "high_accuracy",
      },
    );
    expect(saved).toBe(true);
    expect(
      store.getState().configByDevice[SAMPLE_DEVICE.device_id]?.interval_seconds,
    ).toBe(900);

    // Live owner-shade pause WS event
    store.getState().handleDeviceEvent({
      device_id: SAMPLE_DEVICE.device_id,
      event: {
        kind: "domain_event",
        envelope: {
          id: "evt_loc_pause",
          type: "location.state_changed",
          seq: 201,
          timestamp: "2026-12-10T10:35:00.000Z",
          payload: {
            enabled: false,
            reason: "paused_by_owner_notification",
          },
        },
      },
    });

    expect(
      store.getState().configByDevice[SAMPLE_DEVICE.device_id]?.enabled,
    ).toBe(false);
    expect(
      store.getState().configByDevice[SAMPLE_DEVICE.device_id]?.paused_by_owner,
    ).toBe(true);
  });

  it("computes closed geodesic accuracy circle coordinates and formats state reasons", () => {
    const ring = buildAccuracyCircleCoordinates(37.7749, -122.4194, 50, 32);
    expect(ring).toHaveLength(33);
    expect(ring[0]?.[0]).toBeCloseTo(ring[32]?.[0] ?? 0, 6);
    expect(ring[0]?.[1]).toBeCloseTo(ring[32]?.[1] ?? 0, 6);
    expect(formatLocationStateReason("battery_saver_paused")).toContain(
      "Battery Saver",
    );
  });

  it("renders LocationPanel via SSR with MapLibre placeholder, telemetry, and periodic controls", () => {
    const fixFixture = loadValidFixture<LocationFix>("location-fix.json");
    const cfgFixture = loadValidFixture<LocationConfig>("location-config.json");
    const html = renderToStaticMarkup(
      React.createElement(LocationPanel, {
        device: SAMPLE_DEVICE,
        latestFix: fixFixture,
        history: [fixFixture],
        historyHasMore: false,
        config: { ...cfgFixture, paused_by_owner: true },
        stateNotice: {
          enabled: false,
          reason: "paused_by_owner_notification",
        },
        loading: false,
        fetchingCurrent: false,
        savingConfig: false,
        error: null,
        feedback: null,
        onRefreshAll: () => {},
        onFetchCurrent: async () => fixFixture,
        onSaveConfig: async () => true,
        onLoadMoreHistory: () => {},
        onClearFeedback: () => {},
      }),
    );

    expect(html).toContain("Location Monitoring");
    expect(html).toContain("MapLibre GL");
    expect(html).toContain("37.77490, -122.41940");
    expect(html).toContain("paused immediately from the Android notification shade");
    expect(html).toContain("framework_location_manager");
  });
});
