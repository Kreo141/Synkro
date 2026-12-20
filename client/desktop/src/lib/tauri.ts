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
  type CreateStreamSessionRequest,
  type PatchStreamSessionRequest,
  type DeviceStatus,
  type ErrorBody,
  type HealthResponse,
  type StreamSessionResponse,
  type WsAuthOkPayload,
  type WsEnvelope,
  type WsServerShuttingDownPayload,
  type WsSyncRequiredPayload,
} from "../contracts/v1.ts";

export const TAURI_SYNKRO_EVENT_CHANNEL = "synkro://device-event" as const;
export const TAURI_MIRROR_TELEMETRY_EVENT = "synkro://mirror-telemetry" as const;
export const TAURI_MIRROR_STATE_EVENT = "synkro://mirror-state" as const;
export const TAURI_MIRROR_CLIPBOARD_EVENT = "synkro://mirror-clipboard" as const;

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

export interface MirrorTelemetry {
  fps: number;
  rtt_ms: number | null;
  decoder_backend: string;
  backend_mode: string;
  width: number;
  height: number;
  rotation_deg: number;
  dropped_frames: number;
  bitrate_bps: number;
  screen_on: boolean;
  flag_secure: boolean;
  turn_screen_off: boolean;
}

export type MirrorChildEvent =
  | { kind: "awaiting_consent" }
  | { kind: "control_error"; reason: string }
  | { kind: "connection_lost"; reason: string }
  | {
      kind: "connected";
      width: number;
      height: number;
      rotation_deg: number;
      decoder_backend: string;
      backend_mode: string;
      input_capabilities: number;
    }
  | ({ kind: "telemetry" } & MirrorTelemetry)
  | { kind: "clipboard_received"; sequence: number; text: string }
  | { kind: "screen_off_toggle_requested" }
  | { kind: "stream_error"; code: string; reason: string }
  | { kind: "stalled"; silent_for_ms: number }
  | { kind: "closed"; reason: string };

export interface MirrorEventEnvelope {
  device_id: string;
  session_id: string;
  event: MirrorChildEvent;
}

export interface MirrorStartResult {
  session: StreamSessionResponse;
  launched: boolean;
  message: string;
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
  removeLocalDeviceProfile(deviceId: string): Promise<void>;
  startMirrorSession(
    deviceId: string,
    request?: CreateStreamSessionRequest,
  ): Promise<MirrorStartResult>;
  stopMirrorSession(): Promise<void>;
  sendMirrorGlobalAction(actionId: number): Promise<void>;
  sendMirrorClipboard(text: string, pasteImmediately: boolean): Promise<void>;
  sendMirrorText(text: string): Promise<void>;
  requestMirrorKeyframe(): Promise<void>;
  updateMirrorSession(request: PatchStreamSessionRequest): Promise<StreamSessionResponse>;
  setMirrorScreenOff(turnScreenOff: boolean): Promise<StreamSessionResponse>;
  listenDeviceEvents(
    handler: (envelope: DeviceEventEnvelope) => void,
  ): Promise<() => void>;
  listenMirrorEvents(
    handler: (envelope: MirrorEventEnvelope) => void,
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

  async removeLocalDeviceProfile(deviceId: string): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("remove_local_device_profile", { deviceId });
  }

  async startMirrorSession(
    deviceId: string,
    request?: CreateStreamSessionRequest,
  ): Promise<MirrorStartResult> {
    if (!this.isNativeTauri()) {
      throw new Error(
        "Native screen mirroring requires the Tauri desktop runtime with native-video enabled.",
      );
    }
    return invoke<MirrorStartResult>("start_mirror_session", {
      deviceId,
      request: request ?? null,
    });
  }

  async stopMirrorSession(): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("stop_mirror_session");
  }

  async sendMirrorGlobalAction(actionId: number): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("send_mirror_global_action", { actionId });
  }

  async sendMirrorClipboard(
    text: string,
    pasteImmediately: boolean,
  ): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("send_mirror_clipboard", { text, pasteImmediately });
  }

  async sendMirrorText(text: string): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("send_mirror_text", { text });
  }

  async requestMirrorKeyframe(): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("request_mirror_keyframe");
  }

  async updateMirrorSession(request: PatchStreamSessionRequest): Promise<StreamSessionResponse> {
    if (!this.isNativeTauri()) throw new Error("Stream settings require the Tauri runtime.");
    return invoke<StreamSessionResponse>("update_mirror_session", { request });
  }

  async setMirrorScreenOff(
    turnScreenOff: boolean,
  ): Promise<StreamSessionResponse> {
    if (!this.isNativeTauri()) {
      throw new Error(
        "Screen-off control requires an active native mirror session.",
      );
    }
    return invoke<StreamSessionResponse>("set_mirror_screen_off", {
      turnScreenOff,
    });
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

  async listenMirrorEvents(
    handler: (envelope: MirrorEventEnvelope) => void,
  ): Promise<() => void> {
    if (!this.isNativeTauri()) {
      return () => {};
    }
    const unlisteners = await Promise.all([
      listen<MirrorEventEnvelope>(TAURI_MIRROR_TELEMETRY_EVENT, (event) => {
        handler(event.payload);
      }),
      listen<MirrorEventEnvelope>(TAURI_MIRROR_STATE_EVENT, (event) => {
        handler(event.payload);
      }),
      listen<MirrorEventEnvelope>(TAURI_MIRROR_CLIPBOARD_EVENT, (event) => {
        handler(event.payload);
      }),
    ]);
    return () => {
      for (const unlisten of unlisteners) {
        unlisten();
      }
    };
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
