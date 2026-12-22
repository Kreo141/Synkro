import { create } from "zustand";
import type {
  LocationAccuracyMode,
  LocationConfig,
  LocationFix,
  LocationIntervalSeconds,
  LocationStateEvent,
  UpdateLocationConfigRequest,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type DesktopTransport,
  type DeviceEventEnvelope,
} from "../../lib/tauri.ts";

export interface LocationFeedback {
  kind: "success" | "error" | "warning";
  message: string;
}

export interface LocationStoreState {
  latestFixByDevice: Record<string, LocationFix | null>;
  historyByDevice: Record<string, LocationFix[]>;
  historyCursorByDevice: Record<string, string | null>;
  historyHasMoreByDevice: Record<string, boolean>;
  configByDevice: Record<string, LocationConfig | null>;
  stateNoticeByDevice: Record<string, LocationStateEvent | null>;
  loadingByDevice: Record<string, boolean>;
  fetchingCurrentByDevice: Record<string, boolean>;
  savingConfigByDevice: Record<string, boolean>;
  errorByDevice: Record<string, string | null>;
  feedbackByDevice: Record<string, LocationFeedback | null>;

  loadLocation: (deviceId: string) => Promise<void>;
  loadMoreHistory: (deviceId: string) => Promise<void>;
  refreshCurrentLocation: (
    deviceId: string,
    accuracy?: LocationAccuracyMode,
  ) => Promise<LocationFix | null>;
  saveLocationConfig: (
    deviceId: string,
    request: UpdateLocationConfigRequest,
  ) => Promise<boolean>;
  clearFeedback: (deviceId: string) => void;
  handleDeviceEvent: (envelope: DeviceEventEnvelope) => void;
}

export const ALLOWED_LOCATION_INTERVALS: readonly LocationIntervalSeconds[] = [
  60, 300, 900, 3600,
];

/**
 * Computes a GeoJSON Polygon approximating a geodesic circle around `(lat, lng)`
 * with `radiusMeters` for rendering the GPS/network accuracy radius on MapLibre GL.
 */
export function buildAccuracyCircleCoordinates(
  latitude: number,
  longitude: number,
  radiusMeters: number,
  points = 48,
): Array<[number, number]> {
  const safeRadius = Math.max(1, radiusMeters);
  const earthRadiusMeters = 6_371_008.8;
  const latRad = (latitude * Math.PI) / 180;
  const angularDist = safeRadius / earthRadiusMeters;
  const ring: Array<[number, number]> = [];

  for (let i = 0; i <= points; i++) {
    const bearing = (i / points) * 2 * Math.PI;
    const destLat = Math.asin(
      Math.sin(latRad) * Math.cos(angularDist) +
        Math.cos(latRad) * Math.sin(angularDist) * Math.cos(bearing),
    );
    const destLng =
      (longitude * Math.PI) / 180 +
      Math.atan2(
        Math.sin(bearing) * Math.sin(angularDist) * Math.cos(latRad),
        Math.cos(angularDist) - Math.sin(latRad) * Math.sin(destLat),
      );
    ring.push([(destLng * 180) / Math.PI, (destLat * 180) / Math.PI]);
  }
  return ring;
}

export function formatLocationStateReason(reason: string): string {
  switch (reason) {
    case "paused_by_owner_notification":
      return "Periodic tracking was paused immediately from the Android notification shade.";
    case "battery_saver_paused":
      return "Periodic tracking is temporarily paused by Synkro Battery Saver.";
    case "gps_disabled":
      return "Android Location / GPS was disabled on the device.";
    case "permission_revoked":
      return "Location permission was revoked on the Android device.";
    case "updated_by_client":
      return "Periodic tracking configuration updated.";
    default:
      return `Location state changed (${reason}).`;
  }
}

function asLocationFix(payload: Record<string, unknown>): LocationFix | null {
  if (
    typeof payload.latitude !== "number" ||
    typeof payload.longitude !== "number" ||
    typeof payload.accuracy_meters !== "number" ||
    typeof payload.acquired_at !== "string"
  ) {
    return null;
  }
  return payload as unknown as LocationFix;
}

function asLocationStateEvent(
  payload: Record<string, unknown>,
): LocationStateEvent | null {
  if (
    typeof payload.enabled !== "boolean" ||
    typeof payload.reason !== "string"
  ) {
    return null;
  }
  return payload as unknown as LocationStateEvent;
}

export function createLocationStore(
  transportProvider: () => DesktopTransport = getDesktopTransport,
) {
  return create<LocationStoreState>((set, get) => ({
    latestFixByDevice: {},
    historyByDevice: {},
    historyCursorByDevice: {},
    historyHasMoreByDevice: {},
    configByDevice: {},
    stateNoticeByDevice: {},
    loadingByDevice: {},
    fetchingCurrentByDevice: {},
    savingConfigByDevice: {},
    errorByDevice: {},
    feedbackByDevice: {},

    loadLocation: async (deviceId: string) => {
      set((state) => ({
        loadingByDevice: { ...state.loadingByDevice, [deviceId]: true },
        errorByDevice: { ...state.errorByDevice, [deviceId]: null },
      }));

      try {
        const transport = transportProvider();
        const [config, history] = await Promise.all([
          transport.getLocationConfig(deviceId),
          transport.getLocationHistory(deviceId, { limit: 100 }),
        ]);

        const latest =
          history.items[0] ?? get().latestFixByDevice[deviceId] ?? null;

        set((state) => ({
          configByDevice: { ...state.configByDevice, [deviceId]: config },
          historyByDevice: { ...state.historyByDevice, [deviceId]: history.items },
          historyCursorByDevice: {
            ...state.historyCursorByDevice,
            [deviceId]: history.next_cursor ?? null,
          },
          historyHasMoreByDevice: {
            ...state.historyHasMoreByDevice,
            [deviceId]: history.has_more,
          },
          latestFixByDevice: { ...state.latestFixByDevice, [deviceId]: latest },
          loadingByDevice: { ...state.loadingByDevice, [deviceId]: false },
        }));
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          loadingByDevice: { ...state.loadingByDevice, [deviceId]: false },
          errorByDevice: { ...state.errorByDevice, [deviceId]: message },
        }));
      }
    },

    loadMoreHistory: async (deviceId: string) => {
      const cursor = get().historyCursorByDevice[deviceId];
      if (!cursor || !get().historyHasMoreByDevice[deviceId]) return;
      try {
        const res = await transportProvider().getLocationHistory(deviceId, {
          limit: 100,
          cursor,
        });
        set((state) => {
          const existing = state.historyByDevice[deviceId] ?? [];
          return {
            historyByDevice: {
              ...state.historyByDevice,
              [deviceId]: [...existing, ...res.items],
            },
            historyCursorByDevice: {
              ...state.historyCursorByDevice,
              [deviceId]: res.next_cursor ?? null,
            },
            historyHasMoreByDevice: {
              ...state.historyHasMoreByDevice,
              [deviceId]: res.has_more,
            },
          };
        });
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          errorByDevice: { ...state.errorByDevice, [deviceId]: message },
        }));
      }
    },

    refreshCurrentLocation: async (
      deviceId: string,
      accuracy: LocationAccuracyMode = "high_accuracy",
    ) => {
      set((state) => ({
        fetchingCurrentByDevice: {
          ...state.fetchingCurrentByDevice,
          [deviceId]: true,
        },
        feedbackByDevice: { ...state.feedbackByDevice, [deviceId]: null },
      }));

      try {
        const fix = await transportProvider().getCurrentLocation(deviceId, {
          accuracy,
          timeoutMs: 15_000,
          maxAgeMs: 0,
        });
        set((state) => {
          const existing = state.historyByDevice[deviceId] ?? [];
          const nextHistory = [
            fix,
            ...existing.filter((item) => item.acquired_at !== fix.acquired_at),
          ];
          return {
            latestFixByDevice: { ...state.latestFixByDevice, [deviceId]: fix },
            historyByDevice: {
              ...state.historyByDevice,
              [deviceId]: nextHistory,
            },
            fetchingCurrentByDevice: {
              ...state.fetchingCurrentByDevice,
              [deviceId]: false,
            },
            feedbackByDevice: {
              ...state.feedbackByDevice,
              [deviceId]: {
                kind: "success",
                message: `Acquired ${fix.provider} fix (±${Math.round(fix.accuracy_meters)}m).`,
              },
            },
          };
        });
        return fix;
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          fetchingCurrentByDevice: {
            ...state.fetchingCurrentByDevice,
            [deviceId]: false,
          },
          feedbackByDevice: {
            ...state.feedbackByDevice,
            [deviceId]: { kind: "error", message },
          },
        }));
        return null;
      }
    },

    saveLocationConfig: async (
      deviceId: string,
      request: UpdateLocationConfigRequest,
    ) => {
      set((state) => ({
        savingConfigByDevice: {
          ...state.savingConfigByDevice,
          [deviceId]: true,
        },
        feedbackByDevice: { ...state.feedbackByDevice, [deviceId]: null },
      }));

      try {
        const updated = await transportProvider().updateLocationConfig(
          deviceId,
          request,
        );
        set((state) => ({
          configByDevice: { ...state.configByDevice, [deviceId]: updated },
          stateNoticeByDevice: {
            ...state.stateNoticeByDevice,
            [deviceId]: null,
          },
          savingConfigByDevice: {
            ...state.savingConfigByDevice,
            [deviceId]: false,
          },
          feedbackByDevice: {
            ...state.feedbackByDevice,
            [deviceId]: {
              kind: "success",
              message: updated.enabled
                ? `Periodic location enabled (every ${updated.interval_seconds}s). Visible indicator active on Android.`
                : "Periodic location monitoring disabled.",
            },
          },
        }));
        return true;
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        set((state) => ({
          savingConfigByDevice: {
            ...state.savingConfigByDevice,
            [deviceId]: false,
          },
          feedbackByDevice: {
            ...state.feedbackByDevice,
            [deviceId]: { kind: "error", message },
          },
        }));
        return false;
      }
    },

    clearFeedback: (deviceId: string) =>
      set((state) => ({
        feedbackByDevice: { ...state.feedbackByDevice, [deviceId]: null },
      })),

    handleDeviceEvent: (envelope: DeviceEventEnvelope) => {
      const { device_id, event } = envelope;
      if (event.kind === "sync_required") {
        if (event.payload.domains.includes("location")) {
          void get().loadLocation(device_id);
        }
        return;
      }
      if (event.kind !== "domain_event") return;

      const { type: eventType, payload } = event.envelope;
      if (eventType === "location.updated") {
        const fix = asLocationFix(payload);
        if (!fix) return;
        set((state) => {
          const existing = state.historyByDevice[device_id] ?? [];
          const nextHistory = [
            fix,
            ...existing.filter((item) => item.acquired_at !== fix.acquired_at),
          ];
          return {
            latestFixByDevice: { ...state.latestFixByDevice, [device_id]: fix },
            historyByDevice: {
              ...state.historyByDevice,
              [device_id]: nextHistory,
            },
          };
        });
        return;
      }

      if (eventType === "location.state_changed") {
        const stateEvt = asLocationStateEvent(payload);
        if (!stateEvt) return;
        set((state) => {
          const existingCfg = state.configByDevice[device_id];
          const nextCfg: LocationConfig | null = existingCfg
            ? {
                ...existingCfg,
                enabled: stateEvt.enabled,
                paused_by_owner:
                  stateEvt.reason === "paused_by_owner_notification"
                    ? true
                    : stateEvt.enabled
                      ? false
                      : existingCfg.paused_by_owner,
              }
            : null;
          return {
            configByDevice: { ...state.configByDevice, [device_id]: nextCfg },
            stateNoticeByDevice: {
              ...state.stateNoticeByDevice,
              [device_id]: stateEvt,
            },
          };
        });
      }
    },
  }));
}

export const useLocationStore = createLocationStore();
