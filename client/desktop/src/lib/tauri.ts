/**
 * Typed Tauri v2 IPC bridge (`invoke` + `listen`) with injectable transport
 * for Vitest unit tests and graceful browser preview degradation.
 */
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import {
  SYNKRO_CONTRACT_VERSION,
  SYNKRO_SBSP_PROTOCOL,
  type BatteryConfig,
  type BatteryStatus,
  type CapabilitiesSnapshot,
  type ClientOs,
  type CommandCatalogResponse,
  type CommandJob,
  type ConnectivityStatus,
  type CreateStreamSessionRequest,
  type DeviceStatus,
  type ErrorBody,
  type ExecuteCommandRequest,
  type FileEntry,
  type FileListResponse,
  type HealthResponse,
  type LocationAccuracyMode,
  type LocationConfig,
  type LocationFix,
  type LocationHistoryResponse,
  type MkdirRequest,
  type MoveFileRequest,
  type NotificationListResponse,
  type PatchStreamSessionRequest,
  type RadioToggleRequest,
  type SendSmsRequest,
  type SendSmsResponse,
  type SmsConversationListResponse,
  type SmsMessageListResponse,
  type SmsSubscriptionListResponse,
  type StorageRootListResponse,
  type StreamSessionResponse,
  type UpdateLocationConfigRequest,
  type WsAuthOkPayload,
  type WsEnvelope,
  type WsServerShuttingDownPayload,
  type WsSyncRequiredPayload,
} from "../contracts/v1.ts";

export const TAURI_SYNKRO_EVENT_CHANNEL = "synkro://device-event" as const;
export const TAURI_MIRROR_TELEMETRY_EVENT = "synkro://mirror-telemetry" as const;
export const TAURI_MIRROR_STATE_EVENT = "synkro://mirror-state" as const;
export const TAURI_MIRROR_CLIPBOARD_EVENT = "synkro://mirror-clipboard" as const;
export const TAURI_TRANSFER_EVENT_CHANNEL = "synkro://transfer-updated" as const;

export type TransferDirection = "upload" | "download";

export type TransferStatus =
  | "queued"
  | "running"
  | "paused"
  | "verifying"
  | "completed"
  | "failed"
  | "canceled";

export interface TransferItem {
  transfer_id: string;
  device_id: string;
  direction: TransferDirection;
  root_id: string;
  remote_path: string;
  local_path: string;
  upload_id: string | null;
  overwrite: boolean;
  total_bytes: number;
  transferred_bytes: number;
  status: TransferStatus;
  sha256: string | null;
  error: string | null;
  created_at_ms: number;
  updated_at_ms: number;
}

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
  listNotifications(
    deviceId: string,
    includeOngoing?: boolean,
  ): Promise<NotificationListResponse>;
  dismissNotification(deviceId: string, notificationKey: string): Promise<void>;
  dismissAllNotifications(deviceId: string): Promise<void>;
  invokeNotificationAction(
    deviceId: string,
    notificationKey: string,
    actionId: string,
    replyText?: string | null,
  ): Promise<void>;
  fetchNotificationIcon(deviceId: string, packageName: string): Promise<string>;
  getBattery(deviceId: string): Promise<BatteryStatus>;
  getBatteryConfig(deviceId: string): Promise<BatteryConfig>;
  updateBatteryConfig(
    deviceId: string,
    config: BatteryConfig,
  ): Promise<BatteryConfig>;
  getConnectivity(deviceId: string): Promise<ConnectivityStatus>;
  toggleRadio(
    deviceId: string,
    request: RadioToggleRequest,
  ): Promise<ConnectivityStatus>;
  listSmsConversations(
    deviceId: string,
    limit?: number,
    cursor?: string | null,
  ): Promise<SmsConversationListResponse>;
  listSmsMessages(
    deviceId: string,
    threadId: string,
    limit?: number,
    cursor?: string | null,
  ): Promise<SmsMessageListResponse>;
  sendSms(
    deviceId: string,
    request: SendSmsRequest,
  ): Promise<SendSmsResponse>;
  listSmsSubscriptions(deviceId: string): Promise<SmsSubscriptionListResponse>;
  getCurrentLocation(
    deviceId: string,
    options?: {
      accuracy?: LocationAccuracyMode;
      timeoutMs?: number;
      maxAgeMs?: number;
    },
  ): Promise<LocationFix>;
  getLocationConfig(deviceId: string): Promise<LocationConfig>;
  updateLocationConfig(
    deviceId: string,
    request: UpdateLocationConfigRequest,
  ): Promise<LocationConfig>;
  getLocationHistory(
    deviceId: string,
    options?: {
      since?: string | null;
      limit?: number;
      cursor?: string | null;
    },
  ): Promise<LocationHistoryResponse>;
  listStorageRoots(deviceId: string): Promise<StorageRootListResponse>;
  listFiles(
    deviceId: string,
    rootId: string,
    remotePath: string,
    options?: {
      limit?: number;
      cursor?: string | null;
      sort?: "name" | "modified" | "size";
    },
  ): Promise<FileListResponse>;
  statFile(
    deviceId: string,
    rootId: string,
    remotePath: string,
    computeSha256?: boolean,
  ): Promise<FileEntry>;
  createDirectory(deviceId: string, request: MkdirRequest): Promise<FileEntry>;
  moveFile(deviceId: string, request: MoveFileRequest): Promise<FileEntry>;
  deleteFile(
    deviceId: string,
    rootId: string,
    remotePath: string,
    recursive?: boolean,
  ): Promise<void>;
  enqueueFileUpload(
    deviceId: string,
    rootId: string,
    remotePath: string,
    localPath: string,
    overwrite?: boolean,
  ): Promise<TransferItem>;
  enqueueFileDownload(
    deviceId: string,
    rootId: string,
    remotePath: string,
    localPath: string,
  ): Promise<TransferItem>;
  listFileTransfers(deviceId?: string | null): Promise<TransferItem[]>;
  pauseFileTransfer(transferId: string): Promise<TransferItem>;
  resumeFileTransfer(transferId: string): Promise<TransferItem>;
  cancelFileTransfer(transferId: string): Promise<TransferItem>;
  getCommandCatalog(deviceId: string): Promise<CommandCatalogResponse>;
  executeCommand(
    deviceId: string,
    request: ExecuteCommandRequest,
  ): Promise<CommandJob>;
  getCommandJob(deviceId: string, commandId: string): Promise<CommandJob>;
  cancelCommandJob(deviceId: string, commandId: string): Promise<void>;
  listenDeviceEvents(
    handler: (envelope: DeviceEventEnvelope) => void,
  ): Promise<() => void>;
  listenMirrorEvents(
    handler: (envelope: MirrorEventEnvelope) => void,
  ): Promise<() => void>;
  listenTransferEvents(
    handler: (item: TransferItem) => void,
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

  async listNotifications(
    deviceId: string,
    includeOngoing = true,
  ): Promise<NotificationListResponse> {
    if (!this.isNativeTauri()) {
      return { items: [] };
    }
    return invoke<NotificationListResponse>("list_notifications", {
      deviceId,
      includeOngoing,
    });
  }

  async dismissNotification(
    deviceId: string,
    notificationKey: string,
  ): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("dismiss_notification", { deviceId, notificationKey });
  }

  async dismissAllNotifications(deviceId: string): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("dismiss_all_notifications", { deviceId });
  }

  async invokeNotificationAction(
    deviceId: string,
    notificationKey: string,
    actionId: string,
    replyText?: string | null,
  ): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("invoke_notification_action", {
      deviceId,
      notificationKey,
      actionId,
      replyText: replyText ?? null,
    });
  }

  async fetchNotificationIcon(
    deviceId: string,
    packageName: string,
  ): Promise<string> {
    if (!this.isNativeTauri()) {
      throw new Error(
        "Notification icons require the native Tauri desktop runtime.",
      );
    }
    return invoke<string>("fetch_notification_icon", { deviceId, packageName });
  }

  async getBattery(deviceId: string): Promise<BatteryStatus> {
    if (!this.isNativeTauri()) {
      throw new Error("Battery telemetry requires the native Tauri desktop runtime.");
    }
    return invoke<BatteryStatus>("get_battery", { deviceId });
  }

  async getBatteryConfig(deviceId: string): Promise<BatteryConfig> {
    if (!this.isNativeTauri()) {
      throw new Error("Battery config requires the native Tauri desktop runtime.");
    }
    return invoke<BatteryConfig>("get_battery_config", { deviceId });
  }

  async updateBatteryConfig(
    deviceId: string,
    config: BatteryConfig,
  ): Promise<BatteryConfig> {
    if (!this.isNativeTauri()) {
      throw new Error("Updating battery config requires the native Tauri desktop runtime.");
    }
    return invoke<BatteryConfig>("update_battery_config", { deviceId, config });
  }

  async getConnectivity(deviceId: string): Promise<ConnectivityStatus> {
    if (!this.isNativeTauri()) {
      throw new Error("Connectivity telemetry requires the native Tauri desktop runtime.");
    }
    return invoke<ConnectivityStatus>("get_connectivity", { deviceId });
  }

  async toggleRadio(
    deviceId: string,
    request: RadioToggleRequest,
  ): Promise<ConnectivityStatus> {
    if (!this.isNativeTauri()) {
      throw new Error("Radio toggles require the native Tauri desktop runtime.");
    }
    return invoke<ConnectivityStatus>("toggle_radio", { deviceId, request });
  }

  async listSmsConversations(
    deviceId: string,
    limit?: number,
    cursor?: string | null,
  ): Promise<SmsConversationListResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("SMS requires the native Tauri desktop runtime.");
    }
    return invoke<SmsConversationListResponse>("list_sms_conversations", {
      deviceId,
      limit: limit ?? null,
      cursor: cursor ?? null,
    });
  }

  async listSmsMessages(
    deviceId: string,
    threadId: string,
    limit?: number,
    cursor?: string | null,
  ): Promise<SmsMessageListResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("SMS requires the native Tauri desktop runtime.");
    }
    return invoke<SmsMessageListResponse>("list_sms_messages", {
      deviceId,
      threadId,
      limit: limit ?? null,
      cursor: cursor ?? null,
    });
  }

  async sendSms(
    deviceId: string,
    request: SendSmsRequest,
  ): Promise<SendSmsResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("Sending SMS requires the native Tauri desktop runtime.");
    }
    return invoke<SendSmsResponse>("send_sms", { deviceId, request });
  }

  async listSmsSubscriptions(
    deviceId: string,
  ): Promise<SmsSubscriptionListResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("SMS subscriptions require the native Tauri desktop runtime.");
    }
    return invoke<SmsSubscriptionListResponse>("list_sms_subscriptions", {
      deviceId,
    });
  }

  async getCurrentLocation(
    deviceId: string,
    options?: {
      accuracy?: LocationAccuracyMode;
      timeoutMs?: number;
      maxAgeMs?: number;
    },
  ): Promise<LocationFix> {
    if (!this.isNativeTauri()) {
      throw new Error("Location monitoring requires the native Tauri desktop runtime.");
    }
    return invoke<LocationFix>("get_current_location", {
      deviceId,
      accuracy: options?.accuracy ?? null,
      timeoutMs: options?.timeoutMs ?? null,
      maxAgeMs: options?.maxAgeMs ?? null,
    });
  }

  async getLocationConfig(deviceId: string): Promise<LocationConfig> {
    if (!this.isNativeTauri()) {
      throw new Error("Location config requires the native Tauri desktop runtime.");
    }
    return invoke<LocationConfig>("get_location_config", { deviceId });
  }

  async updateLocationConfig(
    deviceId: string,
    request: UpdateLocationConfigRequest,
  ): Promise<LocationConfig> {
    if (!this.isNativeTauri()) {
      throw new Error("Updating location config requires the native Tauri desktop runtime.");
    }
    return invoke<LocationConfig>("update_location_config", { deviceId, request });
  }

  async getLocationHistory(
    deviceId: string,
    options?: {
      since?: string | null;
      limit?: number;
      cursor?: string | null;
    },
  ): Promise<LocationHistoryResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("Location history requires the native Tauri desktop runtime.");
    }
    return invoke<LocationHistoryResponse>("get_location_history", {
      deviceId,
      since: options?.since ?? null,
      limit: options?.limit ?? null,
      cursor: options?.cursor ?? null,
    });
  }

  async listStorageRoots(deviceId: string): Promise<StorageRootListResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("File explorer requires the native Tauri desktop runtime.");
    }
    return invoke<StorageRootListResponse>("list_storage_roots", { deviceId });
  }

  async listFiles(
    deviceId: string,
    rootId: string,
    remotePath: string,
    options?: {
      limit?: number;
      cursor?: string | null;
      sort?: "name" | "modified" | "size";
    },
  ): Promise<FileListResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("File explorer requires the native Tauri desktop runtime.");
    }
    return invoke<FileListResponse>("list_files", {
      deviceId,
      rootId,
      remotePath,
      limit: options?.limit ?? null,
      cursor: options?.cursor ?? null,
      sort: options?.sort ?? null,
    });
  }

  async statFile(
    deviceId: string,
    rootId: string,
    remotePath: string,
    computeSha256 = false,
  ): Promise<FileEntry> {
    if (!this.isNativeTauri()) {
      throw new Error("File stat requires the native Tauri desktop runtime.");
    }
    return invoke<FileEntry>("stat_file", {
      deviceId,
      rootId,
      remotePath,
      computeSha256,
    });
  }

  async createDirectory(
    deviceId: string,
    request: MkdirRequest,
  ): Promise<FileEntry> {
    if (!this.isNativeTauri()) {
      throw new Error("Creating directories requires the native Tauri desktop runtime.");
    }
    return invoke<FileEntry>("create_directory", { deviceId, request });
  }

  async moveFile(
    deviceId: string,
    request: MoveFileRequest,
  ): Promise<FileEntry> {
    if (!this.isNativeTauri()) {
      throw new Error("Moving files requires the native Tauri desktop runtime.");
    }
    return invoke<FileEntry>("move_file", { deviceId, request });
  }

  async deleteFile(
    deviceId: string,
    rootId: string,
    remotePath: string,
    recursive = false,
  ): Promise<void> {
    if (!this.isNativeTauri()) {
      throw new Error("Deleting files requires the native Tauri desktop runtime.");
    }
    await invoke<void>("delete_file", {
      deviceId,
      rootId,
      remotePath,
      recursive,
    });
  }

  async enqueueFileUpload(
    deviceId: string,
    rootId: string,
    remotePath: string,
    localPath: string,
    overwrite = true,
  ): Promise<TransferItem> {
    if (!this.isNativeTauri()) {
      throw new Error("File uploads require the native Tauri desktop runtime.");
    }
    return invoke<TransferItem>("enqueue_file_upload", {
      deviceId,
      rootId,
      remotePath,
      localPath,
      overwrite,
    });
  }

  async enqueueFileDownload(
    deviceId: string,
    rootId: string,
    remotePath: string,
    localPath: string,
  ): Promise<TransferItem> {
    if (!this.isNativeTauri()) {
      throw new Error("File downloads require the native Tauri desktop runtime.");
    }
    return invoke<TransferItem>("enqueue_file_download", {
      deviceId,
      rootId,
      remotePath,
      localPath,
    });
  }

  async listFileTransfers(deviceId?: string | null): Promise<TransferItem[]> {
    if (!this.isNativeTauri()) {
      return [];
    }
    return invoke<TransferItem[]>("list_file_transfers", {
      deviceId: deviceId ?? null,
    });
  }

  async pauseFileTransfer(transferId: string): Promise<TransferItem> {
    if (!this.isNativeTauri()) {
      throw new Error("Transfer controls require the native Tauri desktop runtime.");
    }
    return invoke<TransferItem>("pause_file_transfer", { transferId });
  }

  async resumeFileTransfer(transferId: string): Promise<TransferItem> {
    if (!this.isNativeTauri()) {
      throw new Error("Transfer controls require the native Tauri desktop runtime.");
    }
    return invoke<TransferItem>("resume_file_transfer", { transferId });
  }

  async cancelFileTransfer(transferId: string): Promise<TransferItem> {
    if (!this.isNativeTauri()) {
      throw new Error("Transfer controls require the native Tauri desktop runtime.");
    }
    return invoke<TransferItem>("cancel_file_transfer", { transferId });
  }

  async getCommandCatalog(deviceId: string): Promise<CommandCatalogResponse> {
    if (!this.isNativeTauri()) {
      throw new Error("Remote console requires the native Tauri desktop runtime.");
    }
    return invoke<CommandCatalogResponse>("get_command_catalog", { deviceId });
  }

  async executeCommand(
    deviceId: string,
    request: ExecuteCommandRequest,
  ): Promise<CommandJob> {
    if (!this.isNativeTauri()) {
      throw new Error("Command execution requires the native Tauri desktop runtime.");
    }
    return invoke<CommandJob>("execute_command", { deviceId, request });
  }

  async getCommandJob(deviceId: string, commandId: string): Promise<CommandJob> {
    if (!this.isNativeTauri()) {
      throw new Error("Command status requires the native Tauri desktop runtime.");
    }
    return invoke<CommandJob>("get_command_job", { deviceId, commandId });
  }

  async cancelCommandJob(deviceId: string, commandId: string): Promise<void> {
    if (!this.isNativeTauri()) {
      return;
    }
    await invoke<void>("cancel_command_job", { deviceId, commandId });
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

  async listenTransferEvents(
    handler: (item: TransferItem) => void,
  ): Promise<() => void> {
    if (!this.isNativeTauri()) {
      return () => {};
    }
    const unlisten = await listen<TransferItem>(
      TAURI_TRANSFER_EVENT_CHANNEL,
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

/**
 * Reusable test double factory with sensible defaults for Vitest suites.
 */
export function createStubDesktopTransport(
  overrides: Partial<DesktopTransport> = {},
): DesktopTransport {
  const unimpl = (name: string) => async (): Promise<never> => {
    throw new Error(`stub DesktopTransport.${name} not implemented`);
  };
  return {
    isNativeTauri: () => true,
    getDesktopRuntimeInfo: async () => ({
      app_version: "0.1.0",
      contract_version: SYNKRO_CONTRACT_VERSION,
      sbsp_protocol: SYNKRO_SBSP_PROTOCOL,
      native_video_enabled: false,
    }),
    getHostDefaults: async () => ({
      client_os: "linux",
      client_name: "workstation",
    }),
    listDeviceProfiles: async () => [],
    getDeviceAuthState: async () => "authenticated",
    fetchDeviceHealth: unimpl("fetchDeviceHealth"),
    pairDevice: unimpl("pairDevice"),
    fetchDeviceStatus: unimpl("fetchDeviceStatus"),
    fetchDeviceCapabilities: unimpl("fetchDeviceCapabilities"),
    connectDeviceEvents: async () => {},
    disconnectDeviceEvents: async () => {},
    revokeDevice: async () => {},
    removeLocalDeviceProfile: async () => {},
    startMirrorSession: unimpl("startMirrorSession"),
    stopMirrorSession: async () => {},
    sendMirrorGlobalAction: async () => {},
    sendMirrorClipboard: async () => {},
    sendMirrorText: async () => {},
    requestMirrorKeyframe: async () => {},
    updateMirrorSession: unimpl("updateMirrorSession"),
    setMirrorScreenOff: unimpl("setMirrorScreenOff"),
    listNotifications: async () => ({ items: [] }),
    dismissNotification: async () => {},
    dismissAllNotifications: async () => {},
    invokeNotificationAction: async () => {},
    fetchNotificationIcon: async () => "data:image/png;base64,iVBORw0KGgo=",
    getBattery: unimpl("getBattery"),
    getBatteryConfig: unimpl("getBatteryConfig"),
    updateBatteryConfig: unimpl("updateBatteryConfig"),
    getConnectivity: unimpl("getConnectivity"),
    toggleRadio: unimpl("toggleRadio"),
    listSmsConversations: async () => ({ items: [], next_cursor: null, has_more: false }),
    listSmsMessages: async () => ({ items: [], next_cursor: null, has_more: false }),
    sendSms: unimpl("sendSms"),
    listSmsSubscriptions: async () => ({ items: [] }),
    getCurrentLocation: unimpl("getCurrentLocation"),
    getLocationConfig: unimpl("getLocationConfig"),
    updateLocationConfig: unimpl("updateLocationConfig"),
    getLocationHistory: async () => ({ items: [], next_cursor: null, has_more: false }),
    listStorageRoots: async () => ({ items: [] }),
    listFiles: async (_d, rootId, remotePath) => ({
      root_id: rootId,
      path: remotePath,
      items: [],
      next_cursor: null,
      has_more: false,
    }),
    statFile: unimpl("statFile"),
    createDirectory: unimpl("createDirectory"),
    moveFile: unimpl("moveFile"),
    deleteFile: async () => {},
    enqueueFileUpload: unimpl("enqueueFileUpload"),
    enqueueFileDownload: unimpl("enqueueFileDownload"),
    listFileTransfers: async () => [],
    pauseFileTransfer: unimpl("pauseFileTransfer"),
    resumeFileTransfer: unimpl("resumeFileTransfer"),
    cancelFileTransfer: unimpl("cancelFileTransfer"),
    getCommandCatalog: async () => ({
      policy: {
        readonly_enabled: true,
        mutating_enabled: false,
        arbitrary_shell_enabled: false,
      },
      templates: [],
    }),
    executeCommand: unimpl("executeCommand"),
    getCommandJob: unimpl("getCommandJob"),
    cancelCommandJob: async () => {},
    listenDeviceEvents: async () => () => {},
    listenMirrorEvents: async () => () => {},
    listenTransferEvents: async () => () => {},
    ...overrides,
  };
}
