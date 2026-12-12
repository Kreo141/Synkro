/**
 * Zustand store managing paired devices, active selection, live WebSocket events,
 * capabilities caching, pairing flow state, and actionable revocation/sync alerts.
 */
import { create } from "zustand";
import {
  isCapabilitiesSnapshot,
  type HealthResponse,
} from "../../contracts/v1.ts";
import {
  getDesktopTransport,
  type AuthState,
  type DesktopTransport,
  type DeviceEventEnvelope,
  type DeviceProfile,
  type PairDeviceParams,
} from "../../lib/tauri.ts";

export type DeviceAlertSeverity = "info" | "warning" | "danger";
export type DeviceAlertCode =
  | "CLIENT_REVOKED"
  | "SERVER_STOPPED_BY_OWNER"
  | "PROTOCOL_UNSUPPORTED"
  | "SYNC_REQUIRED"
  | "SERVER_ERROR";

export interface DeviceAlert {
  id: string;
  code: DeviceAlertCode;
  severity: DeviceAlertSeverity;
  title: string;
  message: string;
  remediation?: string | null;
  createdAt: string;
}

export type PairingStage =
  | "idle"
  | "verifying_health"
  | "awaiting_approval"
  | "paired"
  | "error";

export interface PairingErrorInfo {
  code: string | null;
  title: string;
  message: string;
}

export function classifyPairingError(rawError: string): PairingErrorInfo {
  const upper = rawError.toUpperCase();
  if (upper.includes("PAIRING_REJECTED")) {
    return {
      code: "PAIRING_REJECTED",
      title: "Pairing Denied on Android",
      message:
        "The device owner tapped Deny on the Android approval dialog. Re-open pairing on the phone to try again.",
    };
  }
  if (upper.includes("PAIRING_TIMEOUT")) {
    return {
      code: "PAIRING_TIMEOUT",
      title: "Approval Timed Out (60s)",
      message:
        "No approval was received on the Android device within 60 seconds. Keep the phone unlocked and retry.",
    };
  }
  if (upper.includes("PAIRING_LOCKED")) {
    return {
      code: "PAIRING_LOCKED",
      title: "Pairing Temporarily Locked",
      message:
        "Too many failed pairing attempts triggered the 5-attempt lockout on Android. Wait for the cooldown or reset pairing on the phone.",
    };
  }
  if (upper.includes("PAIRING_CODE_INVALID")) {
    return {
      code: "PAIRING_CODE_INVALID",
      title: "Invalid Pairing Code",
      message:
        "The 8-character pairing code did not match. Double-check the code shown in the Android Synkro app.",
    };
  }
  if (upper.includes("PAIRING_CODE_EXPIRED")) {
    return {
      code: "PAIRING_CODE_EXPIRED",
      title: "Pairing Code Expired",
      message:
        "The 5-minute pairing window has expired on Android. Generate a fresh pairing code or QR on the phone.",
    };
  }
  if (upper.includes("PAIRING_DISABLED")) {
    return {
      code: "PAIRING_DISABLED",
      title: "Pairing Mode Not Open",
      message:
        "Open Synkro on your Android device and tap 'Pair New Device' before submitting.",
    };
  }
  if (upper.includes("SPKI") || upper.includes("PIN MISMATCH")) {
    return {
      code: "SPKI_MISMATCH",
      title: "TLS Certificate Pin Mismatch",
      message:
        "The Android server's TLS 1.3 SPKI fingerprint did not match the pinned fingerprint. Verify you are connecting to the right device and re-scan the QR code.",
    };
  }
  return {
    code: null,
    title: "Pairing Failed",
    message: rawError,
  };
}

export interface DevicesStoreState {
  profiles: DeviceProfile[];
  selectedDeviceId: string | null;
  authStates: Record<string, AuthState>;
  deviceAlerts: Record<string, DeviceAlert[]>;
  busyDeviceIds: Record<string, boolean>;
  pairingOpen: boolean;
  pairingStage: PairingStage;
  pairingError: PairingErrorInfo | null;
  lastHealthCheck: HealthResponse | null;

  loadProfiles: () => Promise<void>;
  selectDevice: (deviceId: string | null) => void;
  openPairingWizard: () => void;
  closePairingWizard: () => void;
  resetPairingFeedback: () => void;
  verifyDeviceHealth: (
    host: string,
    apiPort: number | undefined,
    spkiSha256Pin: string,
  ) => Promise<HealthResponse>;
  pairDevice: (params: PairDeviceParams) => Promise<DeviceProfile>;
  connectDevice: (deviceId: string) => Promise<void>;
  disconnectDevice: (deviceId: string) => Promise<void>;
  refreshDeviceSnapshot: (deviceId: string) => Promise<void>;
  revokeDevice: (deviceId: string) => Promise<void>;
  removeLocalProfile: (deviceId: string) => Promise<void>;
  handleDeviceEvent: (envelope: DeviceEventEnvelope) => void;
  dismissAlert: (deviceId: string, alertId: string) => void;
}

function appendAlert(
  existing: Record<string, DeviceAlert[]>,
  deviceId: string,
  alert: Omit<DeviceAlert, "id" | "createdAt">,
): Record<string, DeviceAlert[]> {
  const prev = existing[deviceId] ?? [];
  // Deduplicate active alerts with identical code so repeated reconnects don't spam banners.
  const filtered = prev.filter((item) => item.code !== alert.code);
  const nextAlert: DeviceAlert = {
    ...alert,
    id: `${alert.code}_${Date.now()}_${filtered.length}`,
    createdAt: new Date().toISOString(),
  };
  return {
    ...existing,
    [deviceId]: [nextAlert, ...filtered],
  };
}

export function createDevicesStore(
  resolveTransport: () => DesktopTransport = getDesktopTransport,
) {
  return create<DevicesStoreState>((set, get) => ({
    profiles: [],
    selectedDeviceId: null,
    authStates: {},
    deviceAlerts: {},
    busyDeviceIds: {},
    pairingOpen: false,
    pairingStage: "idle",
    pairingError: null,
    lastHealthCheck: null,

    loadProfiles: async () => {
      const transport = resolveTransport();
      const profiles = await transport.listDeviceProfiles();
      const selected = get().selectedDeviceId;
      const nextSelected =
        selected && profiles.some((p) => p.device_id === selected)
          ? selected
          : (profiles[0]?.device_id ?? null);
      set({ profiles, selectedDeviceId: nextSelected });
    },

    selectDevice: (deviceId) => {
      set({ selectedDeviceId: deviceId });
    },

    openPairingWizard: () => {
      set({
        pairingOpen: true,
        pairingStage: "idle",
        pairingError: null,
        lastHealthCheck: null,
      });
    },

    closePairingWizard: () => {
      set({ pairingOpen: false, pairingStage: "idle", pairingError: null });
    },

    resetPairingFeedback: () => {
      set({ pairingStage: "idle", pairingError: null, lastHealthCheck: null });
    },

    verifyDeviceHealth: async (host, apiPort, spkiSha256Pin) => {
      set({
        pairingStage: "verifying_health",
        pairingError: null,
        lastHealthCheck: null,
      });
      try {
        const health = await resolveTransport().fetchDeviceHealth({
          host,
          apiPort,
          spkiSha256Pin,
        });
        set({ pairingStage: "idle", lastHealthCheck: health });
        return health;
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({
          pairingStage: "error",
          pairingError: classifyPairingError(msg),
        });
        throw err;
      }
    },

    pairDevice: async (params) => {
      set({ pairingStage: "awaiting_approval", pairingError: null });
      try {
        const transport = resolveTransport();
        const profile = await transport.pairDevice(params);
        set((state) => {
          const withoutDup = state.profiles.filter(
            (p) => p.device_id !== profile.device_id,
          );
          return {
            profiles: [...withoutDup, profile],
            selectedDeviceId: profile.device_id,
            authStates: {
              ...state.authStates,
              [profile.device_id]: "authenticated",
            },
            pairingStage: "paired",
            pairingOpen: false,
            pairingError: null,
          };
        });
        return profile;
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        set({
          pairingStage: "error",
          pairingError: classifyPairingError(msg),
        });
        throw err;
      }
    },

    connectDevice: async (deviceId) => {
      set((state) => ({
        busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: true },
        profiles: state.profiles.map((p) =>
          p.device_id === deviceId
            ? { ...p, connection_state: "connecting" }
            : p,
        ),
      }));
      try {
        await resolveTransport().connectDeviceEvents(deviceId);
      } finally {
        set((state) => ({
          busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: false },
        }));
      }
    },

    disconnectDevice: async (deviceId) => {
      set((state) => ({
        busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: true },
      }));
      try {
        await resolveTransport().disconnectDeviceEvents(deviceId);
        set((state) => ({
          profiles: state.profiles.map((p) =>
            p.device_id === deviceId
              ? { ...p, connection_state: "disconnected", last_rtt_ms: null }
              : p,
          ),
        }));
      } finally {
        set((state) => ({
          busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: false },
        }));
      }
    },

    refreshDeviceSnapshot: async (deviceId) => {
      set((state) => ({
        busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: true },
      }));
      try {
        const transport = resolveTransport();
        const [status, capabilities] = await Promise.all([
          transport.fetchDeviceStatus(deviceId),
          transport.fetchDeviceCapabilities(deviceId),
        ]);
        set((state) => ({
          profiles: state.profiles.map((p) =>
            p.device_id === deviceId
              ? { ...p, last_status: status, last_capabilities: capabilities }
              : p,
          ),
          // Clear any stale sync.required alert once fresh REST snapshots succeed.
          deviceAlerts: {
            ...state.deviceAlerts,
            [deviceId]: (state.deviceAlerts[deviceId] ?? []).filter(
              (a) => a.code !== "SYNC_REQUIRED",
            ),
          },
        }));
      } finally {
        set((state) => ({
          busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: false },
        }));
      }
    },

    revokeDevice: async (deviceId) => {
      set((state) => ({
        busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: true },
      }));
      try {
        await resolveTransport().revokeDevice(deviceId);
        set((state) => {
          const remaining = state.profiles.filter(
            (p) => p.device_id !== deviceId,
          );
          const nextSelected =
            state.selectedDeviceId === deviceId
              ? (remaining[0]?.device_id ?? null)
              : state.selectedDeviceId;
          const nextAlerts = { ...state.deviceAlerts };
          delete nextAlerts[deviceId];
          const nextAuth = { ...state.authStates };
          delete nextAuth[deviceId];
          return {
            profiles: remaining,
            selectedDeviceId: nextSelected,
            deviceAlerts: nextAlerts,
            authStates: nextAuth,
          };
        });
      } finally {
        set((state) => ({
          busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: false },
        }));
      }
    },

    removeLocalProfile: async (deviceId) => {
      set((state) => ({
        busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: true },
      }));
      try {
        await resolveTransport().removeLocalDeviceProfile(deviceId);
        set((state) => {
          const remaining = state.profiles.filter(
            (p) => p.device_id !== deviceId,
          );
          const nextSelected =
            state.selectedDeviceId === deviceId
              ? (remaining[0]?.device_id ?? null)
              : state.selectedDeviceId;
          const nextAlerts = { ...state.deviceAlerts };
          delete nextAlerts[deviceId];
          const nextAuth = { ...state.authStates };
          delete nextAuth[deviceId];
          return {
            profiles: remaining,
            selectedDeviceId: nextSelected,
            deviceAlerts: nextAlerts,
            authStates: nextAuth,
          };
        });
      } finally {
        set((state) => ({
          busyDeviceIds: { ...state.busyDeviceIds, [deviceId]: false },
        }));
      }
    },

    handleDeviceEvent: (envelope) => {
      const { device_id: deviceId, event } = envelope;
      set((state) => {
        let profiles = state.profiles;
        let authStates = state.authStates;
        let deviceAlerts = state.deviceAlerts;

        switch (event.kind) {
          case "connected":
            profiles = profiles.map((p) =>
              p.device_id === deviceId
                ? { ...p, connection_state: "connected" }
                : p,
            );
            authStates = { ...authStates, [deviceId]: "authenticated" };
            deviceAlerts = {
              ...deviceAlerts,
              [deviceId]: (deviceAlerts[deviceId] ?? []).filter(
                (a) => a.code !== "SERVER_STOPPED_BY_OWNER",
              ),
            };
            break;

          case "disconnected":
            profiles = profiles.map((p) =>
              p.device_id === deviceId
                ? {
                    ...p,
                    connection_state: event.will_reconnect
                      ? "reconnecting"
                      : "disconnected",
                  }
                : p,
            );
            break;

          case "heartbeat_rtt":
            profiles = profiles.map((p) =>
              p.device_id === deviceId
                ? { ...p, last_rtt_ms: event.rtt_ms }
                : p,
            );
            break;

          case "sync_required":
            deviceAlerts = appendAlert(deviceAlerts, deviceId, {
              code: "SYNC_REQUIRED",
              severity: "warning",
              title: "Full Snapshot Refresh Required",
              message: `Missed WebSocket events (${event.payload.reason}). Refreshing domains: ${event.payload.domains.join(", ")}.`,
              remediation: "Click 'Refresh Snapshot' to reload live REST state.",
            });
            break;

          case "server_shutting_down":
            deviceAlerts = appendAlert(deviceAlerts, deviceId, {
              code: "SERVER_STOPPED_BY_OWNER",
              severity: "warning",
              title: "Android Server Shutting Down",
              message: `Server signaled shutdown (${event.payload.reason}).`,
              remediation:
                event.payload.reason === "owner_kill_switch"
                  ? "Restart the Synkro server on the Android device when ready to reconnect."
                  : null,
            });
            break;

          case "server_error":
            deviceAlerts = appendAlert(deviceAlerts, deviceId, {
              code:
                event.error.code === "CLIENT_REVOKED"
                  ? "CLIENT_REVOKED"
                  : "SERVER_ERROR",
              severity: "danger",
              title: `Server Error (${event.error.code})`,
              message: event.error.message,
              remediation: event.error.remediation ?? null,
            });
            break;

          case "domain_event": {
            const wsEnv = event.envelope;
            const nextSeq = wsEnv.seq ?? null;
            const updatedCaps =
              wsEnv.type === "capability.changed" &&
              isCapabilitiesSnapshot(wsEnv.payload)
                ? wsEnv.payload
                : null;

            profiles = profiles.map((p) => {
              if (p.device_id !== deviceId) return p;
              const monotonicSeq =
                nextSeq !== null &&
                (p.last_seen_seq === null || nextSeq > p.last_seen_seq)
                  ? nextSeq
                  : p.last_seen_seq;
              return {
                ...p,
                last_seen_seq: monotonicSeq,
                last_capabilities: updatedCaps ?? p.last_capabilities,
              };
            });
            break;
          }

          case "stopped":
            if (event.reason === "client_revoked") {
              profiles = profiles.map((p) =>
                p.device_id === deviceId
                  ? { ...p, connection_state: "revoked", last_rtt_ms: null }
                  : p,
              );
              authStates = { ...authStates, [deviceId]: "revoked" };
              deviceAlerts = appendAlert(deviceAlerts, deviceId, {
                code: "CLIENT_REVOKED",
                severity: "danger",
                title: "Desktop Client Revoked",
                message:
                  "This desktop client was revoked on the Android device. Automatic reconnection has been halted.",
                remediation:
                  "Open the Pairing Wizard and pair this desktop again from the Android Synkro app.",
              });
            } else if (event.reason === "owner_stopped_server") {
              profiles = profiles.map((p) =>
                p.device_id === deviceId
                  ? {
                      ...p,
                      connection_state: "owner_stopped",
                      last_rtt_ms: null,
                    }
                  : p,
              );
              deviceAlerts = appendAlert(deviceAlerts, deviceId, {
                code: "SERVER_STOPPED_BY_OWNER",
                severity: "warning",
                title: "Server Stopped by Device Owner",
                message:
                  "The Android server was stopped via the on-device Kill Switch. Auto-reconnect is paused.",
                remediation:
                  "Start the Synkro server on Android, then click Connect.",
              });
            } else if (event.reason === "protocol_unsupported") {
              profiles = profiles.map((p) =>
                p.device_id === deviceId
                  ? {
                      ...p,
                      connection_state: "disconnected",
                      last_rtt_ms: null,
                    }
                  : p,
              );
              deviceAlerts = appendAlert(deviceAlerts, deviceId, {
                code: "PROTOCOL_UNSUPPORTED",
                severity: "danger",
                title: "Contract Major Version Mismatch",
                message:
                  "The Android server rejected this client's protocol major version (close code 4004).",
                remediation:
                  "Upgrade Synkro Desktop and Synkro Android to matching major contract versions.",
              });
            } else {
              profiles = profiles.map((p) =>
                p.device_id === deviceId
                  ? {
                      ...p,
                      connection_state: "disconnected",
                      last_rtt_ms: null,
                    }
                  : p,
              );
            }
            break;
        }

        return { profiles, authStates, deviceAlerts };
      });
    },

    dismissAlert: (deviceId, alertId) => {
      set((state) => ({
        deviceAlerts: {
          ...state.deviceAlerts,
          [deviceId]: (state.deviceAlerts[deviceId] ?? []).filter(
            (a) => a.id !== alertId,
          ),
        },
      }));
    },
  }));
}

export const useDevicesStore = createDevicesStore();
