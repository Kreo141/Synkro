import { create, type StoreApi, type UseBoundStore } from "zustand";
import type {
  BatteryAlertEvent,
  BatteryConfig,
  BatteryStatus,
  ConnectivityStatus,
  RadioToggleRequest,
  RadioType,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type DesktopTransport,
  type DeviceEventEnvelope,
} from "../../lib/tauri.ts";

export interface TelemetryAlertItem extends BatteryAlertEvent {
  id: string;
}

export interface TelemetryFeedback {
  kind: "success" | "error";
  message: string;
}

export interface ClassifiedRadioError {
  code:
    | "RADIO_SAFETY_BLOCKED"
    | "FEATURE_DISABLED_BY_OWNER"
    | "PRIVILEGE_REQUIRED"
    | "UNKNOWN";
  title: string;
  message: string;
  canForce: boolean;
  radio: RadioType;
  enabled: boolean;
}

export interface TelemetryStoreState {
  batteryByDevice: Record<string, BatteryStatus | null>;
  batteryConfigByDevice: Record<string, BatteryConfig | null>;
  connectivityByDevice: Record<string, ConnectivityStatus | null>;
  alertsByDevice: Record<string, TelemetryAlertItem[]>;
  loadedDevices: Record<string, boolean>;
  loadingByDevice: Record<string, boolean>;
  savingConfigByDevice: Record<string, boolean>;
  togglingRadioByDevice: Record<string, RadioType | null>;
  errorByDevice: Record<string, string | null>;
  configFeedbackByDevice: Record<string, TelemetryFeedback | null>;
  radioErrorByDevice: Record<string, ClassifiedRadioError | null>;

  loadTelemetry: (deviceId: string) => Promise<void>;
  saveBatteryConfig: (
    deviceId: string,
    config: BatteryConfig,
  ) => Promise<boolean>;
  toggleRadio: (
    deviceId: string,
    request: RadioToggleRequest,
  ) => Promise<boolean>;
  dismissAlert: (deviceId: string, alertId: string) => void;
  clearConfigFeedback: (deviceId: string) => void;
  clearRadioError: (deviceId: string) => void;
  handleDeviceEvent: (envelope: DeviceEventEnvelope) => void;
}

export type TelemetryStore = UseBoundStore<StoreApi<TelemetryStoreState>>;

const MAX_RETAINED_ALERTS = 20;

function errorMessage(err: unknown): string {
  if (err instanceof Error) return err.message;
  return String(err);
}

export function validateBatteryConfig(config: BatteryConfig): string | null {
  if (
    !Number.isInteger(config.low_threshold_percent) ||
    config.low_threshold_percent < 5 ||
    config.low_threshold_percent > 50
  ) {
    return "Low battery threshold must be an integer between 5% and 50%.";
  }
  if (
    !Number.isInteger(config.critical_threshold_percent) ||
    config.critical_threshold_percent < 1 ||
    config.critical_threshold_percent > 30
  ) {
    return "Critical battery threshold must be an integer between 1% and 30%.";
  }
  if (config.critical_threshold_percent >= config.low_threshold_percent) {
    return "Critical threshold must be strictly less than low battery threshold.";
  }
  if (
    !Number.isFinite(config.high_temp_celsius) ||
    config.high_temp_celsius < 35 ||
    config.high_temp_celsius > 60
  ) {
    return "High temperature threshold must be between 35°C and 60°C.";
  }
  if (
    !Number.isInteger(config.synkro_power_save.cap_stream_fps) ||
    config.synkro_power_save.cap_stream_fps < 5 ||
    config.synkro_power_save.cap_stream_fps > 60
  ) {
    return "Power-save stream FPS cap must be between 5 and 60.";
  }
  if (
    !Number.isInteger(config.synkro_power_save.cap_stream_max_dimension) ||
    config.synkro_power_save.cap_stream_max_dimension < 480 ||
    config.synkro_power_save.cap_stream_max_dimension > 1920
  ) {
    return "Power-save max stream dimension must be between 480 and 1920 px.";
  }
  return null;
}

export function classifyRadioError(
  err: unknown,
  request: RadioToggleRequest,
): ClassifiedRadioError {
  const raw = errorMessage(err);
  if (raw.includes("RADIO_SAFETY_BLOCKED")) {
    return {
      code: "RADIO_SAFETY_BLOCKED",
      title: "Sole Active Radio Safety Guard",
      message:
        "Refused to disable the only active network radio because it would sever remote Tailscale connectivity. Confirm with force only if you are near the device.",
      canForce: !request.enabled && !request.force,
      radio: request.radio,
      enabled: request.enabled,
    };
  }
  if (raw.includes("FEATURE_DISABLED_BY_OWNER")) {
    return {
      code: "FEATURE_DISABLED_BY_OWNER",
      title: "Radio Toggles Disabled on Android",
      message:
        "Remote radio toggles are disabled by default on Android. Enable the Connectivity Radio Toggle switch in Synkro Android settings to allow this action.",
      canForce: false,
      radio: request.radio,
      enabled: request.enabled,
    };
  }
  if (raw.includes("PRIVILEGE_REQUIRED")) {
    return {
      code: "PRIVILEGE_REQUIRED",
      title: "Shizuku Privilege Required",
      message:
        "Toggling Wi-Fi or Mobile Data requires Shizuku (uid 2000) to be running and authorized for Synkro on the Android device.",
      canForce: false,
      radio: request.radio,
      enabled: request.enabled,
    };
  }
  return {
    code: "UNKNOWN",
    title: "Radio Toggle Failed",
    message: raw,
    canForce: false,
    radio: request.radio,
    enabled: request.enabled,
  };
}

function isBatteryStatusPayload(value: unknown): value is BatteryStatus {
  if (typeof value !== "object" || value === null) return false;
  const v = value as Record<string, unknown>;
  return (
    typeof v.level_percent === "number" &&
    typeof v.is_charging === "boolean" &&
    typeof v.plug_source === "string" &&
    typeof v.health === "string" &&
    typeof v.temperature_c === "number" &&
    typeof v.voltage_mv === "number" &&
    typeof v.power_save_mode === "boolean" &&
    typeof v.updated_at === "string"
  );
}

function isBatteryAlertPayload(value: unknown): value is BatteryAlertEvent {
  if (typeof value !== "object" || value === null) return false;
  const v = value as Record<string, unknown>;
  return (
    typeof v.alert_type === "string" &&
    typeof v.level_percent === "number" &&
    typeof v.temperature_c === "number" &&
    typeof v.power_save_applied === "boolean" &&
    typeof v.triggered_at === "string"
  );
}

function isConnectivityStatusPayload(
  value: unknown,
): value is ConnectivityStatus {
  if (typeof value !== "object" || value === null) return false;
  const v = value as Record<string, unknown>;
  return (
    typeof v.online === "boolean" &&
    typeof v.active_transport === "string" &&
    typeof v.wifi === "object" &&
    v.wifi !== null &&
    typeof v.cellular === "object" &&
    v.cellular !== null &&
    typeof v.tailscale === "object" &&
    v.tailscale !== null &&
    typeof v.battery_optimization_exempt === "boolean" &&
    typeof v.updated_at === "string"
  );
}

export function createTelemetryStore(
  transportProvider: () => DesktopTransport = getDesktopTransport,
): TelemetryStore {
  return create<TelemetryStoreState>((set, get) => ({
    batteryByDevice: {},
    batteryConfigByDevice: {},
    connectivityByDevice: {},
    alertsByDevice: {},
    loadedDevices: {},
    loadingByDevice: {},
    savingConfigByDevice: {},
    togglingRadioByDevice: {},
    errorByDevice: {},
    configFeedbackByDevice: {},
    radioErrorByDevice: {},

    async loadTelemetry(deviceId) {
      set((state) => ({
        loadingByDevice: { ...state.loadingByDevice, [deviceId]: true },
        errorByDevice: { ...state.errorByDevice, [deviceId]: null },
      }));

      const transport = transportProvider();
      const [battRes, cfgRes, connRes] = await Promise.allSettled([
        transport.getBattery(deviceId),
        transport.getBatteryConfig(deviceId),
        transport.getConnectivity(deviceId),
      ]);

      const errors: string[] = [];
      set((state) => {
        const nextBattery = { ...state.batteryByDevice };
        const nextConfig = { ...state.batteryConfigByDevice };
        const nextConnectivity = { ...state.connectivityByDevice };

        if (battRes.status === "fulfilled") {
          nextBattery[deviceId] = battRes.value;
        } else {
          errors.push(`Battery: ${errorMessage(battRes.reason)}`);
        }

        if (cfgRes.status === "fulfilled") {
          nextConfig[deviceId] = cfgRes.value;
        } else {
          errors.push(`Battery config: ${errorMessage(cfgRes.reason)}`);
        }

        if (connRes.status === "fulfilled") {
          nextConnectivity[deviceId] = connRes.value;
        } else {
          errors.push(`Connectivity: ${errorMessage(connRes.reason)}`);
        }

        return {
          batteryByDevice: nextBattery,
          batteryConfigByDevice: nextConfig,
          connectivityByDevice: nextConnectivity,
          loadedDevices: { ...state.loadedDevices, [deviceId]: true },
          loadingByDevice: { ...state.loadingByDevice, [deviceId]: false },
          errorByDevice: {
            ...state.errorByDevice,
            [deviceId]: errors.length > 0 ? errors.join(" · ") : null,
          },
        };
      });
    },

    async saveBatteryConfig(deviceId, config) {
      const validationError = validateBatteryConfig(config);
      if (validationError) {
        set((state) => ({
          configFeedbackByDevice: {
            ...state.configFeedbackByDevice,
            [deviceId]: { kind: "error", message: validationError },
          },
        }));
        return false;
      }

      set((state) => ({
        savingConfigByDevice: { ...state.savingConfigByDevice, [deviceId]: true },
        configFeedbackByDevice: {
          ...state.configFeedbackByDevice,
          [deviceId]: null,
        },
      }));

      try {
        const saved = await transportProvider().updateBatteryConfig(
          deviceId,
          config,
        );
        set((state) => ({
          batteryConfigByDevice: {
            ...state.batteryConfigByDevice,
            [deviceId]: saved,
          },
          savingConfigByDevice: {
            ...state.savingConfigByDevice,
            [deviceId]: false,
          },
          configFeedbackByDevice: {
            ...state.configFeedbackByDevice,
            [deviceId]: {
              kind: "success",
              message: "Battery protection & power-saver config saved.",
            },
          },
        }));
        return true;
      } catch (err) {
        set((state) => ({
          savingConfigByDevice: {
            ...state.savingConfigByDevice,
            [deviceId]: false,
          },
          configFeedbackByDevice: {
            ...state.configFeedbackByDevice,
            [deviceId]: { kind: "error", message: errorMessage(err) },
          },
        }));
        return false;
      }
    },

    async toggleRadio(deviceId, request) {
      set((state) => ({
        togglingRadioByDevice: {
          ...state.togglingRadioByDevice,
          [deviceId]: request.radio,
        },
        radioErrorByDevice: { ...state.radioErrorByDevice, [deviceId]: null },
      }));

      try {
        const updated = await transportProvider().toggleRadio(deviceId, request);
        set((state) => ({
          connectivityByDevice: {
            ...state.connectivityByDevice,
            [deviceId]: updated,
          },
          togglingRadioByDevice: {
            ...state.togglingRadioByDevice,
            [deviceId]: null,
          },
        }));
        return true;
      } catch (err) {
        set((state) => ({
          togglingRadioByDevice: {
            ...state.togglingRadioByDevice,
            [deviceId]: null,
          },
          radioErrorByDevice: {
            ...state.radioErrorByDevice,
            [deviceId]: classifyRadioError(err, request),
          },
        }));
        return false;
      }
    },

    dismissAlert(deviceId, alertId) {
      set((state) => ({
        alertsByDevice: {
          ...state.alertsByDevice,
          [deviceId]: (state.alertsByDevice[deviceId] ?? []).filter(
            (a) => a.id !== alertId,
          ),
        },
      }));
    },

    clearConfigFeedback(deviceId) {
      set((state) => ({
        configFeedbackByDevice: {
          ...state.configFeedbackByDevice,
          [deviceId]: null,
        },
      }));
    },

    clearRadioError(deviceId) {
      set((state) => ({
        radioErrorByDevice: { ...state.radioErrorByDevice, [deviceId]: null },
      }));
    },

    handleDeviceEvent(envelope) {
      const { device_id: deviceId, event } = envelope;

      if (event.kind === "sync_required") {
        const domains = event.payload.domains;
        if (domains.includes("battery") || domains.includes("connectivity")) {
          void get().loadTelemetry(deviceId);
        }
        return;
      }

      if (event.kind === "connected") {
        if (get().loadedDevices[deviceId]) {
          void get().loadTelemetry(deviceId);
        }
        return;
      }

      if (event.kind !== "domain_event") {
        return;
      }

      const { id, type, payload } = event.envelope;
      if (type === "battery.changed") {
        if (!isBatteryStatusPayload(payload)) return;
        set((state) => ({
          batteryByDevice: { ...state.batteryByDevice, [deviceId]: payload },
          loadedDevices: { ...state.loadedDevices, [deviceId]: true },
        }));
        return;
      }

      if (type === "battery.alert") {
        if (!isBatteryAlertPayload(payload)) return;
        const item: TelemetryAlertItem = {
          ...payload,
          id: `${id}:${payload.triggered_at}`,
        };
        set((state) => {
          const existing = state.alertsByDevice[deviceId] ?? [];
          const deduped = existing.filter((a) => a.id !== item.id);
          return {
            alertsByDevice: {
              ...state.alertsByDevice,
              [deviceId]: [item, ...deduped].slice(0, MAX_RETAINED_ALERTS),
            },
          };
        });
        return;
      }

      if (type === "connectivity.changed") {
        if (!isConnectivityStatusPayload(payload)) return;
        set((state) => ({
          connectivityByDevice: {
            ...state.connectivityByDevice,
            [deviceId]: payload,
          },
          loadedDevices: { ...state.loadedDevices, [deviceId]: true },
        }));
      }
    },
  }));
}

export const useTelemetryStore = createTelemetryStore();
