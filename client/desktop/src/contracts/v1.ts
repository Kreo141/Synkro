/**
 * Synkro Desktop Client — Contract Types v1.0.0
 *
 * Strictly aligned with the immutable `contracts-v1.0.0` baseline:
 * - `shared/contracts/openapi.yaml`
 * - `shared/contracts/WEBSOCKET_SPECIFICATION.md`
 * - `shared/contracts/ERROR_HANDLING.md`
 * - `shared/contracts/VERSIONING.md`
 * - `shared/schemas/*.schema.json`
 *
 * Postel's Law (`VERSIONING.md`):
 * Consumers MUST tolerate unknown JSON object properties, unrecognized WebSocket
 * event types, and unknown future enum values gracefully without crashing.
 */

export const SYNKRO_CONTRACT_VERSION = "1.0.0" as const;
export const SYNKRO_SUPPORTED_MAJOR_VERSION = 1 as const;
export const SYNKRO_PROTOCOL_VERSION_HEADER = "X-Synkro-Protocol-Version" as const;
export const SYNKRO_CONTRACT_VERSION_HEADER = "X-Synkro-Contract-Version" as const;
export const SYNKRO_REQUEST_ID_HEADER = "X-Request-Id" as const;
export const SYNKRO_DEFAULT_API_PORT = 8443 as const;
export const SYNKRO_DEFAULT_STREAM_PORT = 8444 as const;
export const SYNKRO_SBSP_PROTOCOL = "sbsp/1" as const;

export const WS_CLOSE_CODES = {
  AUTH_REQUIRED_OR_TIMEOUT: 4001,
  HEARTBEAT_TIMEOUT: 4002,
  CLIENT_REVOKED: 4003,
  PROTOCOL_UNSUPPORTED: 4004,
  SERVER_STOPPED_BY_OWNER: 4005,
  SLOW_CONSUMER: 4008,
} as const;

export type WsCloseCode = (typeof WS_CLOSE_CODES)[keyof typeof WS_CLOSE_CODES];

export type Rfc3339Timestamp = string;

/** Allows graceful forward compatibility for minor-version enum additions. */
export type OpenEnum<T extends string> = T | (string & {});

// ---------------------------------------------------------------------------
// 1. Common & Authentication (`common.schema.json`)
// ---------------------------------------------------------------------------

export type ErrorCategory =
  | "auth"
  | "permission"
  | "privilege"
  | "validation"
  | "not_found"
  | "conflict"
  | "rate_limit"
  | "platform_limit"
  | "network"
  | "internal";

export type KnownErrorCode =
  | "AUTH_REQUIRED"
  | "TOKEN_EXPIRED"
  | "TOKEN_INVALID"
  | "REFRESH_TOKEN_REVOKED"
  | "CLIENT_REVOKED"
  | "PAIRING_DISABLED"
  | "PAIRING_CODE_INVALID"
  | "PAIRING_CODE_EXPIRED"
  | "PAIRING_REJECTED"
  | "PAIRING_TIMEOUT"
  | "PAIRING_LOCKED"
  | "PERMISSION_DENIED"
  | "RESTRICTED_SETTING_LOCKED"
  | "PRIVILEGE_REQUIRED"
  | "FEATURE_DISABLED_BY_OWNER"
  | "COMMAND_POLICY_DISABLED"
  | "OS_PLATFORM_RESTRICTION"
  | "VALIDATION_ERROR"
  | "INVALID_PROTOCOL_VERSION"
  | "RESOURCE_NOT_FOUND"
  | "PATH_OUTSIDE_ROOT"
  | "PATH_RESTRICTED_BY_OS"
  | "FILE_ALREADY_EXISTS"
  | "UPLOAD_OFFSET_MISMATCH"
  | "CHECKSUM_MISMATCH"
  | "INSUFFICIENT_STORAGE"
  | "NOTIFICATION_NOT_CLEARABLE"
  | "NOTIFICATION_ACTION_UNSUPPORTED"
  | "STREAM_SESSION_ACTIVE"
  | "STREAM_CONSENT_DENIED"
  | "STREAM_CONSENT_TIMEOUT"
  | "RADIO_SAFETY_BLOCKED"
  | "RATE_LIMITED"
  | "COMMAND_TIMEOUT"
  | "COMMAND_EXECUTION_FAILED"
  | "LOCATION_DISABLED"
  | "LOCATION_UNAVAILABLE"
  | "SMS_SEND_FAILED"
  | "ENCODER_UNAVAILABLE"
  | "INTERNAL_ERROR";

export interface ErrorBody {
  code: OpenEnum<KnownErrorCode>;
  category: OpenEnum<ErrorCategory>;
  message: string;
  details: Record<string, unknown>;
  retryable: boolean;
  retry_after_ms?: number | null;
  remediation?: string | null;
  request_id: string;
  timestamp: Rfc3339Timestamp;
}

export interface ErrorEnvelope {
  error: ErrorBody;
}

export type HealthStatus = "ok" | "degraded";

export interface HealthResponse {
  status: OpenEnum<HealthStatus>;
  device_id: string;
  server_version: string;
  contract_version: string;
  supported_major_versions: number[];
}

export type ClientOs = "linux" | "windows";

export interface PairRequest {
  pairing_code: string;
  client_name: string;
  client_os: ClientOs;
  /** Base64url-encoded 32-byte Ed25519 public key */
  client_public_key: string;
}

export interface PairResponse {
  device_id: string;
  device_name: string;
  client_id: string;
  access_token: string;
  refresh_token: string;
  expires_in_seconds: number;
  spki_sha256: string;
}

export interface TokenRefreshRequest {
  client_id: string;
  refresh_token: string;
}

export interface TokenRefreshResponse {
  access_token: string;
  refresh_token: string;
  expires_in_seconds: number;
}

export interface AuthChallengeRequest {
  client_id: string;
}

export interface ChallengeResponse {
  challenge_id: string;
  nonce_b64url: string;
  expires_at: Rfc3339Timestamp;
}

export interface VerifyChallengeRequest {
  client_id: string;
  challenge_id: string;
  signature_b64url: string;
}

// ---------------------------------------------------------------------------
// 2. Device Status & Capabilities (`device.schema.json`)
// ---------------------------------------------------------------------------

export type FeatureStatus =
  | "available"
  | "permission_required"
  | "privilege_required"
  | "disabled_by_owner"
  | "unsupported_on_os";

export interface CapabilityEntry {
  status: OpenEnum<FeatureStatus>;
  degraded: boolean;
  details: Record<string, unknown>;
  remediation?: string | null;
}

export type RotationDeg = 0 | 90 | 180 | 270;

export interface DisplayMetrics {
  width_px: number;
  height_px: number;
  density_dpi: number;
  refresh_rate_hz: number;
  rotation_deg: RotationDeg;
}

export interface DeviceStatus {
  device_id: string;
  device_name: string;
  manufacturer: string;
  model: string;
  android_release: string;
  api_level: number;
  display: DisplayMetrics;
  uptime_seconds: number;
  server_version: string;
  contract_version: string;
  timestamp: Rfc3339Timestamp;
}

export interface FeatureCapabilitiesMap {
  screen_stream: CapabilityEntry;
  screen_input: CapabilityEntry;
  notifications: CapabilityEntry;
  sms: CapabilityEntry;
  commands: CapabilityEntry;
  location: CapabilityEntry;
  files: CapabilityEntry;
  connectivity: CapabilityEntry;
  battery: CapabilityEntry;
}

export interface CapabilitiesSnapshot {
  updated_at: Rfc3339Timestamp;
  shizuku_active: boolean;
  shizuku_authorized: boolean;
  features: FeatureCapabilitiesMap;
}

// ---------------------------------------------------------------------------
// 3. Screen Streaming (`stream.schema.json`)
// ---------------------------------------------------------------------------

export type StreamCodec = "h264" | "h265" | "av1";
export type StreamBackendPreference = "auto" | "shizuku_scrcpy" | "media_projection";
export type StreamActiveBackend = "shizuku_scrcpy" | "media_projection";
export type StreamState =
  | "awaiting_device_consent"
  | "ready"
  | "streaming"
  | "stopped"
  | "failed";

export interface CreateStreamSessionRequest {
  preferred_backend?: StreamBackendPreference;
  codec?: StreamCodec;
  max_dimension?: number;
  max_fps?: number;
  bitrate_bps?: number;
  turn_screen_off?: boolean;
  input_enabled?: boolean;
  replace_existing?: boolean;
}

export interface PatchStreamSessionRequest {
  max_dimension?: number;
  max_fps?: number;
  bitrate_bps?: number;
  turn_screen_off?: boolean;
}

export interface StreamStats {
  encoded_frames: number;
  dropped_frames: number;
  current_fps: number;
  current_bitrate_bps: number;
}

export interface StreamSessionResponse {
  session_id: string;
  state: OpenEnum<StreamState>;
  backend: OpenEnum<StreamActiveBackend>;
  protocol: "sbsp/1";
  stream_port: number;
  /** Single-use 32-byte unpadded base64url token (43 chars); null while awaiting consent or consumed */
  stream_token?: string | null;
  stream_token_expires_at?: Rfc3339Timestamp | null;
  codec: OpenEnum<StreamCodec>;
  width: number;
  height: number;
  max_fps: number;
  bitrate_bps: number;
  turn_screen_off: boolean;
  input_enabled: boolean;
  stats?: StreamStats;
  created_at: Rfc3339Timestamp;
}

export interface StreamStateEvent {
  session_id: string;
  state: OpenEnum<StreamState>;
  backend: OpenEnum<StreamActiveBackend>;
  reason?: string | null;
}

// ---------------------------------------------------------------------------
// 4. WebSocket Real-Time Envelope & Control Payloads (`websocket-envelope.schema.json`)
// ---------------------------------------------------------------------------

export type WsTopic =
  | "notifications"
  | "sms"
  | "battery"
  | "location"
  | "connectivity"
  | "commands"
  | "stream"
  | "capabilities";

export const ALL_WS_TOPICS: readonly WsTopic[] = [
  "notifications",
  "sms",
  "battery",
  "location",
  "connectivity",
  "commands",
  "stream",
  "capabilities",
] as const;

export interface WsEnvelope<TPayload = Record<string, unknown>> {
  id: string;
  type: string;
  seq?: number | null;
  timestamp: Rfc3339Timestamp;
  correlation_id?: string | null;
  payload: TPayload;
}

export interface WsAuthPayload {
  access_token: string;
  client_version: string;
  protocol_version: string;
  resume_from_seq?: number | null;
  subscriptions?: WsTopic[];
}

export type WsReplayStatus = "none" | "replayed" | "gap_detected";

export interface WsAuthOkPayload {
  device_id: string;
  client_id: string;
  server_version: string;
  contract_version: string;
  heartbeat_interval_ms: number;
  replay_status: OpenEnum<WsReplayStatus>;
  replayed_count: number;
}

export interface WsPingPayload {
  client_time_ms: number;
}

export interface WsPongPayload {
  client_time_ms: number;
  server_time_ms: number;
}

export interface WsSubscribePayload {
  topics: WsTopic[];
}

export interface WsAckPayload {
  seq: number;
}

export interface WsCommandCancelPayload {
  command_id: string;
}

export type WsSyncRequiredReason = "buffer_overflow" | "server_restarted";

export interface WsSyncRequiredPayload {
  reason: OpenEnum<WsSyncRequiredReason>;
  domains: Array<OpenEnum<WsTopic>>;
}

export type WsShutdownReason = "owner_kill_switch" | "os_shutdown" | "update";

export interface WsServerShuttingDownPayload {
  reason: OpenEnum<WsShutdownReason>;
  reconnect_after_ms?: number | null;
}

// ---------------------------------------------------------------------------
// 5. Notifications (`notification.schema.json`)
// ---------------------------------------------------------------------------

export interface NotificationAction {
  action_id: string;
  title: string;
  supports_reply: boolean;
  reply_placeholder?: string | null;
}

export interface NotificationItem {
  key: string;
  package_name: string;
  app_name: string;
  title?: string | null;
  text?: string | null;
  big_text?: string | null;
  sub_text?: string | null;
  group_key?: string | null;
  category?: string | null;
  posted_at: Rfc3339Timestamp;
  is_clearable: boolean;
  is_ongoing: boolean;
  is_redacted_sensitive?: boolean;
  actions: NotificationAction[];
}

export interface NotificationListResponse {
  items: NotificationItem[];
}

export interface NotificationActionRequest {
  reply_text?: string | null;
}

export type NotificationRemovedReason =
  | "user_dismissed"
  | "remote_dismissed"
  | "app_canceled"
  | "timeout"
  | "other";

export interface NotificationRemovedEvent {
  key: string;
  reason: OpenEnum<NotificationRemovedReason>;
}

// ---------------------------------------------------------------------------
// 6. SMS Management (`sms.schema.json`)
// ---------------------------------------------------------------------------

export type SmsMessageStatus =
  | "received"
  | "queued"
  | "sending"
  | "sent"
  | "delivered"
  | "failed";

export type SmsDirection = "inbound" | "outbound";

export interface SmsSubscription {
  subscription_id: number;
  slot_index: number;
  display_name: string;
  carrier_name?: string | null;
  phone_number?: string | null;
  is_default: boolean;
}

export interface SmsSubscriptionListResponse {
  items: SmsSubscription[];
}

export interface SmsConversation {
  thread_id: string;
  addresses: string[];
  contact_name?: string | null;
  snippet: string;
  unread_count: number;
  message_count: number;
  last_message_at: Rfc3339Timestamp;
}

export interface SmsMessage {
  message_id: string;
  client_message_id?: string | null;
  thread_id: string;
  direction: OpenEnum<SmsDirection>;
  address: string;
  contact_name?: string | null;
  body: string;
  status: OpenEnum<SmsMessageStatus>;
  read?: boolean;
  subscription_id?: number | null;
  timestamp: Rfc3339Timestamp;
}

export interface SmsConversationListResponse {
  items: SmsConversation[];
  next_cursor?: string | null;
  has_more: boolean;
}

export interface SmsMessageListResponse {
  items: SmsMessage[];
  next_cursor?: string | null;
  has_more: boolean;
}

export interface SendSmsRequest {
  /** UUID v4/v7 idempotency key */
  client_message_id: string;
  recipient: string;
  body: string;
  subscription_id?: number | null;
}

export interface SendSmsResponse {
  message_id: string;
  client_message_id: string;
  status: OpenEnum<SmsMessageStatus>;
  parts_count: number;
  accepted_at: Rfc3339Timestamp;
}

export interface SmsStatusEvent {
  message_id: string;
  client_message_id?: string | null;
  status: OpenEnum<SmsMessageStatus>;
  error_code?: string | null;
  updated_at: Rfc3339Timestamp;
}

// ---------------------------------------------------------------------------
// 7. Remote Debugging & Command Execution (`command.schema.json`)
// ---------------------------------------------------------------------------

export type CommandPrivilege = "standard" | "shizuku";
export type CommandRiskTier = "readonly" | "mutating" | "arbitrary";

export interface CommandTemplate {
  template_id: string;
  name: string;
  description: string;
  privilege: OpenEnum<CommandPrivilege>;
  risk_tier: OpenEnum<CommandRiskTier>;
  allowed_now: boolean;
  args_schema?: Record<string, unknown>;
}

export interface CommandPolicy {
  readonly_enabled: boolean;
  mutating_enabled: boolean;
  arbitrary_shell_enabled: boolean;
}

export interface CommandCatalogResponse {
  policy: CommandPolicy;
  templates: CommandTemplate[];
}

export interface ExecuteTemplateCommandRequest {
  mode: "template";
  template_id: string;
  template_args?: Record<string, unknown>;
  command?: null;
  timeout_ms?: number;
  max_output_bytes?: number;
  stream_output?: boolean;
}

export interface ExecuteShellCommandRequest {
  mode: "shell";
  template_id?: null;
  template_args?: Record<string, unknown>;
  command: string;
  timeout_ms?: number;
  max_output_bytes?: number;
  stream_output?: boolean;
}

export type ExecuteCommandRequest =
  | ExecuteTemplateCommandRequest
  | ExecuteShellCommandRequest;

export type CommandJobStatus =
  | "running"
  | "completed"
  | "timed_out"
  | "canceled"
  | "failed";

export interface CommandJob {
  command_id: string;
  status: OpenEnum<CommandJobStatus>;
  exit_code?: number | null;
  stdout?: string | null;
  stderr?: string | null;
  truncated: boolean;
  duration_ms?: number | null;
  started_at: Rfc3339Timestamp;
  completed_at?: Rfc3339Timestamp | null;
}

export type CommandOutputStream = "stdout" | "stderr";

export interface CommandOutputEvent {
  command_id: string;
  stream: OpenEnum<CommandOutputStream>;
  chunk: string;
  offset_bytes: number;
  truncated: boolean;
}

export type CommandCompletedStatus =
  | "completed"
  | "timed_out"
  | "canceled"
  | "failed";

export interface CommandCompletedEvent {
  command_id: string;
  exit_code?: number | null;
  status: OpenEnum<CommandCompletedStatus>;
  duration_ms: number;
  truncated: boolean;
}

// ---------------------------------------------------------------------------
// 8. Location Monitoring (`location.schema.json`)
// ---------------------------------------------------------------------------

export type LocationAccuracyMode = "balanced" | "high_accuracy";
export type LocationProvider = "gps" | "network" | "fused" | "passive" | "unknown";
export type LocationIntervalSeconds = 60 | 300 | 900 | 3600;
export type LocationEngine = "framework_location_manager" | "gms_fused";

export interface LocationFix {
  latitude: number;
  longitude: number;
  accuracy_meters: number;
  altitude_meters?: number | null;
  speed_mps?: number | null;
  bearing_deg?: number | null;
  provider: OpenEnum<LocationProvider>;
  is_mock?: boolean;
  acquired_at: Rfc3339Timestamp;
}

export interface UpdateLocationConfigRequest {
  enabled: boolean;
  interval_seconds: LocationIntervalSeconds;
  accuracy: LocationAccuracyMode;
}

export interface LocationConfig {
  enabled: boolean;
  interval_seconds: LocationIntervalSeconds;
  accuracy: OpenEnum<LocationAccuracyMode>;
  active_engine: OpenEnum<LocationEngine>;
  paused_by_owner: boolean;
}

export interface LocationHistoryResponse {
  items: LocationFix[];
  next_cursor?: string | null;
  has_more: boolean;
}

export type LocationStateReason =
  | "updated_by_client"
  | "paused_by_owner_notification"
  | "gps_disabled"
  | "permission_revoked"
  | "battery_saver_paused";

export interface LocationStateEvent {
  enabled: boolean;
  reason: OpenEnum<LocationStateReason>;
}

// ---------------------------------------------------------------------------
// 9. Remote File Management (`file.schema.json`)
// ---------------------------------------------------------------------------

export type StorageAccessMode = "all_files" | "saf" | "legacy";

export interface StorageRoot {
  root_id: string;
  label: string;
  access_mode: OpenEnum<StorageAccessMode>;
  writable: boolean;
  total_bytes: number;
  free_bytes: number;
  restricted_paths?: string[];
}

export interface StorageRootListResponse {
  items: StorageRoot[];
}

export type FileEntryType = "file" | "directory" | "symlink";

export interface FileEntry {
  root_id: string;
  path: string;
  name: string;
  type: OpenEnum<FileEntryType>;
  size_bytes: number;
  mime_type?: string | null;
  modified_at: Rfc3339Timestamp;
  readable: boolean;
  writable: boolean;
  os_restricted: boolean;
  sha256?: string | null;
}

export interface FileListResponse {
  root_id: string;
  path: string;
  items: FileEntry[];
  next_cursor?: string | null;
  has_more: boolean;
}

export interface MkdirRequest {
  root_id: string;
  path: string;
}

export interface MoveFileRequest {
  root_id: string;
  source_path: string;
  destination_path: string;
  overwrite?: boolean;
}

export interface InitUploadRequest {
  root_id: string;
  path: string;
  total_size: number;
  /** Lowercase 64-character hex SHA-256 digest */
  sha256: string;
  overwrite?: boolean;
}

export interface UploadSession {
  upload_id: string;
  root_id: string;
  path: string;
  total_size: number;
  offset: number;
  remaining_bytes: number;
  chunk_size_bytes: number;
  expires_at: Rfc3339Timestamp;
}

export interface CompleteUploadResponse {
  upload_id: string;
  file: FileEntry;
  verified_sha256: string;
}

// ---------------------------------------------------------------------------
// 10. Connectivity (`connectivity.schema.json`)
// ---------------------------------------------------------------------------

export interface WifiInfo {
  connected: boolean;
  ssid?: string | null;
  rssi_dbm?: number | null;
  link_speed_mbps?: number | null;
  local_ip?: string | null;
}

export type CellularNetworkType = "5g" | "lte" | "3g" | "2g" | "unknown";

export interface CellularInfo {
  connected: boolean;
  network_type?: OpenEnum<CellularNetworkType> | null;
  carrier_name?: string | null;
  is_metered?: boolean;
}

export interface TailscaleInfo {
  vpn_active: boolean;
  tailscale_ip?: string | null;
  interface_name?: string | null;
}

export type ActiveTransport = "wifi" | "cellular" | "ethernet" | "none";

export interface ConnectivityStatus {
  online: boolean;
  active_transport: OpenEnum<ActiveTransport>;
  wifi: WifiInfo;
  cellular: CellularInfo;
  tailscale: TailscaleInfo;
  battery_optimization_exempt: boolean;
  updated_at: Rfc3339Timestamp;
}

export type RadioType = "wifi" | "mobile_data";

export interface RadioToggleRequest {
  radio: RadioType;
  enabled: boolean;
  force?: boolean;
}

// ---------------------------------------------------------------------------
// 11. Battery Monitoring & Protection (`battery.schema.json`)
// ---------------------------------------------------------------------------

export type PlugSource = "none" | "ac" | "usb" | "wireless" | "dock" | "unknown";
export type BatteryHealth =
  | "good"
  | "overheat"
  | "dead"
  | "over_voltage"
  | "cold"
  | "unknown";

export interface BatteryStatus {
  level_percent: number;
  is_charging: boolean;
  plug_source: OpenEnum<PlugSource>;
  health: OpenEnum<BatteryHealth>;
  temperature_c: number;
  voltage_mv: number;
  power_save_mode: boolean;
  updated_at: Rfc3339Timestamp;
}

export interface SynkroPowerSaveConfig {
  enabled: boolean;
  cap_stream_fps: number;
  cap_stream_max_dimension: number;
  pause_periodic_location: boolean;
}

export interface BatteryConfig {
  low_threshold_percent: number;
  critical_threshold_percent: number;
  high_temp_celsius: number;
  local_notification_enabled: boolean;
  synkro_power_save: SynkroPowerSaveConfig;
}

export type BatteryAlertType =
  | "low"
  | "critical"
  | "high_temperature"
  | "recovered";

export interface BatteryAlertEvent {
  alert_type: OpenEnum<BatteryAlertType>;
  level_percent: number;
  temperature_c: number;
  power_save_applied: boolean;
  triggered_at: Rfc3339Timestamp;
}

// ---------------------------------------------------------------------------
// 12. Runtime Contract Guards (Zero-Dependency, Postel's Law Compliant)
// ---------------------------------------------------------------------------

const ERROR_CODE_REGEX = /^[A-Z0-9_]+$/;
const WS_TYPE_REGEX = /^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)*$/;
const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/;
const STREAM_TOKEN_REGEX = /^[A-Za-z0-9_-]{43}$/;
const VALID_ROTATIONS = new Set<number>([0, 90, 180, 270]);

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function isHealthResponse(value: unknown): value is HealthResponse {
  if (!isRecord(value)) return false;
  return (
    typeof value["status"] === "string" &&
    typeof value["device_id"] === "string" &&
    typeof value["server_version"] === "string" &&
    typeof value["contract_version"] === "string" &&
    Array.isArray(value["supported_major_versions"]) &&
    value["supported_major_versions"].every(
      (v) => typeof v === "number" && Number.isInteger(v) && v >= 1,
    )
  );
}

export function isErrorEnvelope(value: unknown): value is ErrorEnvelope {
  if (!isRecord(value) || !isRecord(value["error"])) return false;
  const err = value["error"];
  return (
    typeof err["code"] === "string" &&
    ERROR_CODE_REGEX.test(err["code"]) &&
    typeof err["category"] === "string" &&
    typeof err["message"] === "string" &&
    isRecord(err["details"]) &&
    typeof err["retryable"] === "boolean" &&
    typeof err["request_id"] === "string" &&
    typeof err["timestamp"] === "string"
  );
}

export function isDeviceStatus(value: unknown): value is DeviceStatus {
  if (!isRecord(value) || !isRecord(value["display"])) return false;
  const display = value["display"];
  return (
    typeof value["device_id"] === "string" &&
    typeof value["device_name"] === "string" &&
    typeof value["manufacturer"] === "string" &&
    typeof value["model"] === "string" &&
    typeof value["android_release"] === "string" &&
    typeof value["api_level"] === "number" &&
    value["api_level"] >= 29 &&
    typeof value["uptime_seconds"] === "number" &&
    value["uptime_seconds"] >= 0 &&
    typeof value["server_version"] === "string" &&
    typeof value["contract_version"] === "string" &&
    typeof value["timestamp"] === "string" &&
    typeof display["width_px"] === "number" &&
    display["width_px"] >= 1 &&
    typeof display["height_px"] === "number" &&
    display["height_px"] >= 1 &&
    typeof display["density_dpi"] === "number" &&
    display["density_dpi"] >= 72 &&
    typeof display["refresh_rate_hz"] === "number" &&
    display["refresh_rate_hz"] >= 1 &&
    typeof display["rotation_deg"] === "number" &&
    VALID_ROTATIONS.has(display["rotation_deg"])
  );
}

export function isCapabilitiesSnapshot(
  value: unknown,
): value is CapabilitiesSnapshot {
  if (!isRecord(value) || !isRecord(value["features"])) return false;
  const requiredFeatures = [
    "screen_stream",
    "screen_input",
    "notifications",
    "sms",
    "commands",
    "location",
    "files",
    "connectivity",
    "battery",
  ] as const;
  const features = value["features"];
  return (
    typeof value["updated_at"] === "string" &&
    typeof value["shizuku_active"] === "boolean" &&
    typeof value["shizuku_authorized"] === "boolean" &&
    requiredFeatures.every((key) => {
      const entry = features[key];
      return (
        isRecord(entry) &&
        typeof entry["status"] === "string" &&
        typeof entry["degraded"] === "boolean" &&
        isRecord(entry["details"])
      );
    })
  );
}

export function isStreamSessionResponse(
  value: unknown,
): value is StreamSessionResponse {
  if (!isRecord(value)) return false;
  const token = value["stream_token"];
  const tokenOk =
    token === undefined ||
    token === null ||
    (typeof token === "string" && STREAM_TOKEN_REGEX.test(token));
  return (
    typeof value["session_id"] === "string" &&
    typeof value["state"] === "string" &&
    typeof value["backend"] === "string" &&
    value["protocol"] === SYNKRO_SBSP_PROTOCOL &&
    typeof value["stream_port"] === "number" &&
    value["stream_port"] >= 1 &&
    value["stream_port"] <= 65535 &&
    tokenOk &&
    typeof value["codec"] === "string" &&
    typeof value["width"] === "number" &&
    value["width"] >= 0 &&
    typeof value["height"] === "number" &&
    value["height"] >= 0 &&
    typeof value["max_fps"] === "number" &&
    value["max_fps"] >= 5 &&
    typeof value["bitrate_bps"] === "number" &&
    value["bitrate_bps"] >= 250_000 &&
    typeof value["turn_screen_off"] === "boolean" &&
    typeof value["input_enabled"] === "boolean" &&
    typeof value["created_at"] === "string"
  );
}

export function isWsEnvelope(value: unknown): value is WsEnvelope {
  if (!isRecord(value)) return false;
  const seq = value["seq"];
  const seqOk =
    seq === undefined ||
    seq === null ||
    (typeof seq === "number" && Number.isInteger(seq) && seq >= 0);
  return (
    typeof value["id"] === "string" &&
    value["id"].length >= 1 &&
    typeof value["type"] === "string" &&
    WS_TYPE_REGEX.test(value["type"]) &&
    seqOk &&
    typeof value["timestamp"] === "string" &&
    isRecord(value["payload"])
  );
}

export function isValidSha256Hex(value: string): boolean {
  return SHA256_HEX_REGEX.test(value);
}
