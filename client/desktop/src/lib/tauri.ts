/**
 * Typed Tauri v2 IPC bridge (`invoke` + `listen`) with injectable transport
 * for Vitest unit tests and graceful browser preview degradation.
 */
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import {
  SYNKRO_CONTRACT_VERSION,
  SYNKRO_SBSP_PROTOCOL,
  type CapabilitiesSnapshot,
  type ClientOs,
  type DeviceStatus,
  type ErrorBody,
  type HealthResponse,
  type WsAuthOkPayload,
  type WsEnvelope,
  type WsServerShuttingDownPayload,
  type WsSyncRequiredPayload,
} from "../contracts/v1.ts";

export const TAURI_SYNKRO_EVENT_CHANNEL = "synkro://device-event" as const;

export interface DesktopRuntimeInfo {
  app_version: string;
  contract_version: string;
  sbsp_protocol: string;
  native_video_enabled: boolean;
}

export interface HostDefaults {
  client_os: ClientOs;
  client_name: string;
}

export type AuthState =
  | "unpaired"
  | "authenticated"
  | "refreshing"
  | "challenge_required"
  | "revoked";

export type DeviceConnectionState =
  | "disconnected"
  | "connecting"
  | "connected"
  | "reconnecting"
  | "revoked"
  | "owner_stopped";

export interface DeviceProfile {
  device_id: string;
  device_name: string;
  client_id: string;
  tailscale_host: string;
  optional_lan_ip: string | null;
  spki_sha256_pin: string;
  connection_state: DeviceConnectionState;
  last_rtt_ms: number | null;
  last_seen_seq: number | null;
  last_status: DeviceStatus | null;
  last_capabilities: CapabilitiesSnapshot | null;
}

export type WsStopReason =
  | "shutdown_requested"
  | "client_revoked"
  | "protocol_unsupported"
  | "owner_stopped_server";

export type WsClientEvent =
  | { kind: "connected"; auth_ok: WsAuthOkPayload }
  | {
      kind: "disconnected";
      will_reconnect: boolean;
      backoff_ms: number | null;
    }
  | { kind: "heartbeat_rtt"; rtt_ms: number; server_time_ms: number }
  | { kind: "sync_required"; payload: WsSyncRequiredPayload }
  | { kind: "server_shutting_down"; payload: WsServerShuttingDownPayload }
  | {
      kind: "server_error";
      correlation_id: string | null;
      error: ErrorBody;
    }
  | { kind: "domain_event"; envelope: WsEnvelope<Record<string, unknown>> }
  | { kind: "stopped"; reason: WsStopReason };

export interface DeviceEventEnvelope {
  device_id: string;
  event: WsClientEvent;
}

export interface FetchDeviceHealthParams {
  host: string;
  apiPort?: number;
  spkiSha256Pin: string;
}

export interface PairDeviceParams {
  host: string;
  apiPort?: number;
  spkiSha256Pin: string;
  pairingCode: string;
  clientName: string;
  clientOs: ClientOs;
}

export interface DesktopTransport {
  isNativeTauri(): boolean;
  getDesktopRuntimeInfo(): Promise<DesktopRuntimeInfo>;
  getHostDefaults(): Promise<HostDefaults>;
  listDeviceProfiles(): Promise<DeviceProfile[]>;
  getDeviceAuthState(deviceId: string): Promise<AuthState>;
  fetchDeviceHealth(params: FetchDeviceHealthParams): Promise<HealthResponse>;
  pairDevice(params: PairDeviceParams): Promise<DeviceProfile>;
  fetchDeviceStatus(deviceId: string): Promise<DeviceStatus>;
  fetchDeviceCapabilities(deviceId: string): Promise<CapabilitiesSnapshot>;
  connectDeviceEvents(deviceId: string): Promise<void>;
  disconnectDeviceEvents(deviceId: string): Promise<void>;
  revokeDevice(deviceId: string): Promise<void>;
  listenDeviceEvents(
    handler: (envelope: DeviceEventEnvelope) => void,
  ): Promise<() => void>;
}

function hasTauriInternals(): boolean {
  return (
    typeof globalThis !== "undefined" &&
    "__TAURI_INTERNALS__" in (globalThis as Record<string, unknown>)
  );
}

function detectBrowserClientOs(): ClientOs {
  if (
    typeof navigator !== "undefined" &&
    navigator.userAgent.toLowerCase().includes("win")
  ) {
    return "windows";
  }
  return "linux";
}

class TauriDesktopTransport implements DesktopTransport {
  isNativeTauri(): boolean {
    return hasTauriInternals();
  }

  async getDesktopRuntimeInfo(): Promise<DesktopRuntimeInfo> {
    if (!this.isNativeTauri()) {
      return {
        app_version: "0.1.0",
        contract_version: SYNKRO_CONTRACT_VERSION,
        sbsp_protocol: SYNKRO_SBSP_PROTOCOL,
        native_video_enabled: false,
      };
    }
    return invoke<DesktopRuntimeInfo>("get_desktop_runtime_info");
  }

  async getHostDefaults(): Promise<HostDefaults> {
    if (!this.isNativeTauri()) {
      return {
        client_os: detectBrowserClientOs(),
        client_name: "synkro-desktop",
      };
    }
    return invoke<HostDefaults>("get_host_defaults");
  }

  async listDeviceProfiles(): Promise<DeviceProfile[]> {
    if (!this.isNativeTauri()) {
      return [];
    }
    return invoke<DeviceProfile[]>("list_device_profiles");
  }

  async getDeviceAuthState(deviceId: string): Promise<AuthState> {
    if (!this.isNativeTauri()) {
      return "unpaired";
    }
    return invoke<AuthState>("get_device_auth_state", { deviceId });
  }

  async fetchDeviceHealth(
    params: FetchDeviceHealthParams,
  ): Promise<HealthResponse> {
    if (!this.isNativeTauri()) {
      throw new Error(
        "TLS 1.3 SPKI-pinned networking requires the native Tauri desktop runtime.",
      );
    }
    return invoke<HealthResponse>("fetch_device_health", {
      host: params.host,
      apiPort: params.apiPort ?? null,
      spkiSha256Pin: params.spkiSha256Pin,
    });
  }

  async pairDevice(params: PairDeviceParams): Promise<DeviceProfile> {
    if (!this.isNativeTauri()) {
      throw new Error(
        "Device pairing requires the native Tauri desktop runtime (OS keychain + SPKI pinning).",
      );
    }
    return invoke<DeviceProfile>("pair_device", {
      host: params.host,
      apiPort: params.apiPort ?? null,
      spkiSha256Pin: params.spkiSha256Pin,
      pairingCode: params.pairingCode,
      clientName: params.clientName,
      clientOs: params.clientOs,
    });
  }

  async fetchDeviceStatus(deviceId: string): Promise<DeviceStatus> {
    if (!this.isNativeTauri()) {
      throw new Error("Device status requires the native Tauri desktop runtime.");
    }
    return invoke<DeviceStatus>("fetch_device_status", { deviceId });
  }

  async fetchDeviceCapabilities(
    deviceId: string,
  ): Promise<CapabilitiesSnapshot> {
    if (!this.isNativeTauri()) {
      throw new Error(
        "Device capabilities require the native Tauri desktop runtime.",
      );
    }
    return invoke<CapabilitiesSnapshot>("fetch_device_capabilities", {
      deviceId,
    });
  }

  async connectDeviceEvents(deviceId: string): Promise<void> {
    if (!this.isNativeTauri()) {
      throw new Error("WebSocket event sync requires the native Tauri desktop runtime.");
    }
    await invoke<void>("connect_device_events", { deviceId });
  }

  async disconnectDeviceEvents(deviceId: string): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("disconnect_device_events", { deviceId });
  }

  async revokeDevice(deviceId: string): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("revoke_device", { deviceId });
  }

  async listenDeviceEvents(
    handler: (envelope: DeviceEventEnvelope) => void,
  ): Promise<() => void> {
    if (!this.isNativeTauri()) {
      return () => {};
    }
    const unlisten = await listen<DeviceEventEnvelope>(
      TAURI_SYNKRO_EVENT_CHANNEL,
      (event) => {
        handler(event.payload);
      },
    );
    return unlisten;
  }
}

const defaultTransport: DesktopTransport = new TauriDesktopTransport();
let activeTransport: DesktopTransport = defaultTransport;

export function getDesktopTransport(): DesktopTransport {
  return activeTransport;
}

export function setDesktopTransport(transport: DesktopTransport): void {
  activeTransport = transport;
}

export function resetDesktopTransport(): void {
  activeTransport = defaultTransport;
}
