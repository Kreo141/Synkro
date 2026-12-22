//! Canonical `contracts-v1.0.0` Rust DTOs for the Synkro Desktop Client.
//!
//! Strictly aligned with:
//! - `shared/contracts/openapi.yaml`
//! - `shared/contracts/WEBSOCKET_SPECIFICATION.md`
//! - `shared/contracts/ERROR_HANDLING.md`
//! - `shared/contracts/VERSIONING.md`
//! - `shared/schemas/*.schema.json`
//!
//! ## Postel's Law (`shared/contracts/VERSIONING.md`)
//! 1. Response and event structs NEVER use `#[serde(deny_unknown_fields)]`.
//! 2. Response and event enums include `#[serde(other)] Unknown` for graceful
//!    forward compatibility with future minor-version additions.
//! 3. Unrecognized WebSocket event `type` strings deserialize cleanly via
//!    [`WsEnvelope`] so clients can log-and-ignore without disconnecting.

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

pub const SYNKRO_CONTRACT_VERSION: &str = "1.0.0";
pub const SYNKRO_SUPPORTED_MAJOR_VERSION: u32 = 1;
pub const SYNKRO_CLIENT_VERSION_HEADER: &str = "X-Synkro-Client-Version";
pub const SYNKRO_SERVER_VERSION_HEADER: &str = "X-Synkro-Server-Version";
pub const SYNKRO_PROTOCOL_VERSION_HEADER: &str = "X-Synkro-Protocol-Version";
pub const SYNKRO_CONTRACT_VERSION_HEADER: &str = "X-Synkro-Contract-Version";
pub const SYNKRO_REQUEST_ID_HEADER: &str = "X-Request-Id";
pub const SYNKRO_DEFAULT_API_PORT: u16 = 8443;
pub const SYNKRO_DEFAULT_STREAM_PORT: u16 = 8444;
pub const SYNKRO_SBSP_PROTOCOL: &str = "sbsp/1";

/// Custom WebSocket close codes defined in `WEBSOCKET_SPECIFICATION.md`.
pub mod ws_close_code {
    pub const AUTH_REQUIRED_OR_TIMEOUT: u16 = 4001;
    pub const HEARTBEAT_TIMEOUT: u16 = 4002;
    pub const CLIENT_REVOKED: u16 = 4003;
    pub const PROTOCOL_UNSUPPORTED: u16 = 4004;
    pub const SERVER_STOPPED_BY_OWNER: u16 = 4005;
    pub const SLOW_CONSUMER: u16 = 4008;
}

// ---------------------------------------------------------------------------
// 1. Common & Authentication (`common.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ErrorCategory {
    Auth,
    Permission,
    Privilege,
    Validation,
    NotFound,
    Conflict,
    RateLimit,
    PlatformLimit,
    Network,
    Internal,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ErrorBody {
    pub code: String,
    pub category: ErrorCategory,
    pub message: String,
    #[serde(default)]
    pub details: Map<String, Value>,
    pub retryable: bool,
    #[serde(default)]
    pub retry_after_ms: Option<u64>,
    #[serde(default)]
    pub remediation: Option<String>,
    pub request_id: String,
    pub timestamp: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ErrorEnvelope {
    pub error: ErrorBody,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HealthStatus {
    Ok,
    Degraded,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HealthResponse {
    pub status: HealthStatus,
    pub device_id: String,
    pub server_version: String,
    pub contract_version: String,
    pub supported_major_versions: Vec<u32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ClientOs {
    Linux,
    Windows,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairRequest {
    pub pairing_code: String,
    pub client_name: String,
    pub client_os: ClientOs,
    pub client_public_key: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairResponse {
    pub device_id: String,
    pub device_name: String,
    pub client_id: String,
    pub access_token: String,
    pub refresh_token: String,
    pub expires_in_seconds: u64,
    pub spki_sha256: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TokenRefreshRequest {
    pub client_id: String,
    pub refresh_token: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TokenRefreshResponse {
    pub access_token: String,
    pub refresh_token: String,
    pub expires_in_seconds: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AuthChallengeRequest {
    pub client_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ChallengeResponse {
    pub challenge_id: String,
    pub nonce_b64url: String,
    pub expires_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct VerifyChallengeRequest {
    pub client_id: String,
    pub challenge_id: String,
    pub signature_b64url: String,
}

// ---------------------------------------------------------------------------
// 2. Device Status & Capabilities (`device.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum FeatureStatus {
    Available,
    PermissionRequired,
    PrivilegeRequired,
    DisabledByOwner,
    UnsupportedOnOs,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CapabilityEntry {
    pub status: FeatureStatus,
    pub degraded: bool,
    #[serde(default)]
    pub details: Map<String, Value>,
    #[serde(default)]
    pub remediation: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DisplayMetrics {
    pub width_px: u32,
    pub height_px: u32,
    pub density_dpi: u32,
    pub refresh_rate_hz: f64,
    pub rotation_deg: u16,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct DeviceStatus {
    pub device_id: String,
    pub device_name: String,
    pub manufacturer: String,
    pub model: String,
    pub android_release: String,
    pub api_level: u32,
    pub display: DisplayMetrics,
    pub uptime_seconds: u64,
    pub server_version: String,
    pub contract_version: String,
    pub timestamp: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct FeatureCapabilitiesMap {
    pub screen_stream: CapabilityEntry,
    pub screen_input: CapabilityEntry,
    pub notifications: CapabilityEntry,
    pub sms: CapabilityEntry,
    pub commands: CapabilityEntry,
    pub location: CapabilityEntry,
    pub files: CapabilityEntry,
    pub connectivity: CapabilityEntry,
    pub battery: CapabilityEntry,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CapabilitiesSnapshot {
    pub updated_at: String,
    pub shizuku_active: bool,
    pub shizuku_authorized: bool,
    pub features: FeatureCapabilitiesMap,
}

// ---------------------------------------------------------------------------
// 3. Screen Streaming (`stream.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StreamCodec {
    H264,
    H265,
    Av1,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StreamBackendPreference {
    Auto,
    ShizukuScrcpy,
    MediaProjection,
}

/// Alias matching `stream.schema.json#/$defs/StreamBackend`.
pub type StreamBackend = StreamBackendPreference;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StreamActiveBackend {
    ShizukuScrcpy,
    MediaProjection,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StreamState {
    AwaitingDeviceConsent,
    Ready,
    Streaming,
    Stopped,
    Failed,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct CreateStreamSessionRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub preferred_backend: Option<StreamBackendPreference>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub codec: Option<StreamCodec>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_dimension: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_fps: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bitrate_bps: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub turn_screen_off: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub input_enabled: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub replace_existing: Option<bool>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PatchStreamSessionRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_dimension: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_fps: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bitrate_bps: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub turn_screen_off: Option<bool>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct StreamStats {
    pub encoded_frames: u64,
    pub dropped_frames: u64,
    pub current_fps: f64,
    pub current_bitrate_bps: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct StreamSessionResponse {
    pub session_id: String,
    pub state: StreamState,
    pub backend: StreamActiveBackend,
    pub protocol: String,
    pub stream_port: u16,
    #[serde(default)]
    pub stream_token: Option<String>,
    #[serde(default)]
    pub stream_token_expires_at: Option<String>,
    pub codec: StreamCodec,
    pub width: u32,
    pub height: u32,
    pub max_fps: u32,
    pub bitrate_bps: u64,
    pub turn_screen_off: bool,
    pub input_enabled: bool,
    #[serde(default)]
    pub stats: Option<StreamStats>,
    pub created_at: String,
}

impl StreamSessionResponse {
    #[must_use]
    pub fn is_supported_sbsp_protocol(&self) -> bool {
        self.protocol == SYNKRO_SBSP_PROTOCOL
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StreamStateEvent {
    pub session_id: String,
    pub state: StreamState,
    pub backend: StreamActiveBackend,
    #[serde(default)]
    pub reason: Option<String>,
}

// ---------------------------------------------------------------------------
// 4. WebSocket Envelope & Control Payloads (`websocket-envelope.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WsTopic {
    Notifications,
    Sms,
    Battery,
    Location,
    Connectivity,
    Commands,
    Stream,
    Capabilities,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct WsEnvelope<T = Value> {
    pub id: String,
    #[serde(rename = "type")]
    pub event_type: String,
    #[serde(default)]
    pub seq: Option<u64>,
    pub timestamp: String,
    #[serde(default)]
    pub correlation_id: Option<String>,
    pub payload: T,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsAuthPayload {
    pub access_token: String,
    pub client_version: String,
    pub protocol_version: String,
    #[serde(default)]
    pub resume_from_seq: Option<u64>,
    #[serde(default)]
    pub subscriptions: Option<Vec<WsTopic>>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WsReplayStatus {
    None,
    Replayed,
    GapDetected,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsAuthOkPayload {
    pub device_id: String,
    pub client_id: String,
    pub server_version: String,
    pub contract_version: String,
    pub heartbeat_interval_ms: u64,
    pub replay_status: WsReplayStatus,
    pub replayed_count: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsPingPayload {
    pub client_time_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsPongPayload {
    pub client_time_ms: u64,
    pub server_time_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsSubscribePayload {
    pub topics: Vec<WsTopic>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsAckPayload {
    pub seq: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsCommandCancelPayload {
    pub command_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WsSyncRequiredReason {
    BufferOverflow,
    ServerRestarted,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsSyncRequiredPayload {
    pub reason: WsSyncRequiredReason,
    pub domains: Vec<WsTopic>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WsShutdownReason {
    OwnerKillSwitch,
    OsShutdown,
    Update,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WsServerShuttingDownPayload {
    pub reason: WsShutdownReason,
    #[serde(default)]
    pub reconnect_after_ms: Option<u64>,
}

// ---------------------------------------------------------------------------
// 5. Notifications (`notification.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NotificationAction {
    pub action_id: String,
    pub title: String,
    pub supports_reply: bool,
    #[serde(default)]
    pub reply_placeholder: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NotificationItem {
    pub key: String,
    pub package_name: String,
    pub app_name: String,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub big_text: Option<String>,
    #[serde(default)]
    pub sub_text: Option<String>,
    #[serde(default)]
    pub group_key: Option<String>,
    #[serde(default)]
    pub category: Option<String>,
    pub posted_at: String,
    pub is_clearable: bool,
    pub is_ongoing: bool,
    #[serde(default)]
    pub is_redacted_sensitive: bool,
    pub actions: Vec<NotificationAction>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NotificationListResponse {
    pub items: Vec<NotificationItem>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct NotificationActionRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reply_text: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NotificationRemovedReason {
    UserDismissed,
    RemoteDismissed,
    AppCanceled,
    Timeout,
    Other,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NotificationRemovedEvent {
    pub key: String,
    pub reason: NotificationRemovedReason,
}

// ---------------------------------------------------------------------------
// 6. SMS Management (`sms.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SmsMessageStatus {
    Received,
    Queued,
    Sending,
    Sent,
    Delivered,
    Failed,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SmsDirection {
    Inbound,
    Outbound,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsSubscription {
    pub subscription_id: i32,
    pub slot_index: u32,
    pub display_name: String,
    #[serde(default)]
    pub carrier_name: Option<String>,
    #[serde(default)]
    pub phone_number: Option<String>,
    pub is_default: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsSubscriptionListResponse {
    pub items: Vec<SmsSubscription>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsConversation {
    pub thread_id: String,
    pub addresses: Vec<String>,
    #[serde(default)]
    pub contact_name: Option<String>,
    pub snippet: String,
    pub unread_count: u64,
    pub message_count: u64,
    pub last_message_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsMessage {
    pub message_id: String,
    #[serde(default)]
    pub client_message_id: Option<String>,
    pub thread_id: String,
    pub direction: SmsDirection,
    pub address: String,
    #[serde(default)]
    pub contact_name: Option<String>,
    pub body: String,
    pub status: SmsMessageStatus,
    #[serde(default)]
    pub read: Option<bool>,
    #[serde(default)]
    pub subscription_id: Option<i32>,
    pub timestamp: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsConversationListResponse {
    pub items: Vec<SmsConversation>,
    #[serde(default)]
    pub next_cursor: Option<String>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsMessageListResponse {
    pub items: Vec<SmsMessage>,
    #[serde(default)]
    pub next_cursor: Option<String>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SendSmsRequest {
    pub client_message_id: String,
    pub recipient: String,
    pub body: String,
    #[serde(default)]
    pub subscription_id: Option<i32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SendSmsResponse {
    pub message_id: String,
    pub client_message_id: String,
    pub status: SmsMessageStatus,
    pub parts_count: u32,
    pub accepted_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsStatusEvent {
    pub message_id: String,
    #[serde(default)]
    pub client_message_id: Option<String>,
    pub status: SmsMessageStatus,
    #[serde(default)]
    pub error_code: Option<String>,
    pub updated_at: String,
}

// ---------------------------------------------------------------------------
// 7. Remote Debugging & Command Execution (`command.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CommandPrivilege {
    Standard,
    Shizuku,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CommandRiskTier {
    Readonly,
    Mutating,
    Arbitrary,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CommandTemplate {
    pub template_id: String,
    pub name: String,
    pub description: String,
    pub privilege: CommandPrivilege,
    pub risk_tier: CommandRiskTier,
    pub allowed_now: bool,
    #[serde(default)]
    pub args_schema: Option<Map<String, Value>>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CommandPolicy {
    pub readonly_enabled: bool,
    pub mutating_enabled: bool,
    pub arbitrary_shell_enabled: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CommandCatalogResponse {
    pub policy: CommandPolicy,
    pub templates: Vec<CommandTemplate>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ExecuteCommandMode {
    Template,
    Shell,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ExecuteCommandRequest {
    pub mode: ExecuteCommandMode,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub template_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub template_args: Option<Map<String, Value>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub command: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub timeout_ms: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_output_bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stream_output: Option<bool>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CommandJobStatus {
    Running,
    Completed,
    TimedOut,
    Canceled,
    Failed,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CommandJob {
    pub command_id: String,
    pub status: CommandJobStatus,
    #[serde(default)]
    pub exit_code: Option<i32>,
    #[serde(default)]
    pub stdout: Option<String>,
    #[serde(default)]
    pub stderr: Option<String>,
    pub truncated: bool,
    #[serde(default)]
    pub duration_ms: Option<u64>,
    pub started_at: String,
    #[serde(default)]
    pub completed_at: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CommandOutputStream {
    Stdout,
    Stderr,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CommandOutputEvent {
    pub command_id: String,
    pub stream: CommandOutputStream,
    pub chunk: String,
    pub offset_bytes: u64,
    pub truncated: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CommandCompletedEvent {
    pub command_id: String,
    #[serde(default)]
    pub exit_code: Option<i32>,
    pub status: CommandJobStatus,
    pub duration_ms: u64,
    pub truncated: bool,
}

// ---------------------------------------------------------------------------
// 8. Location Monitoring (`location.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LocationAccuracyMode {
    Balanced,
    HighAccuracy,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LocationProvider {
    Gps,
    Network,
    Fused,
    Passive,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LocationEngine {
    FrameworkLocationManager,
    GmsFused,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LocationFix {
    pub latitude: f64,
    pub longitude: f64,
    pub accuracy_meters: f64,
    #[serde(default)]
    pub altitude_meters: Option<f64>,
    #[serde(default)]
    pub speed_mps: Option<f64>,
    #[serde(default)]
    pub bearing_deg: Option<f64>,
    pub provider: LocationProvider,
    #[serde(default)]
    pub is_mock: bool,
    pub acquired_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UpdateLocationConfigRequest {
    pub enabled: bool,
    pub interval_seconds: u32,
    pub accuracy: LocationAccuracyMode,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LocationConfig {
    pub enabled: bool,
    pub interval_seconds: u32,
    pub accuracy: LocationAccuracyMode,
    pub active_engine: LocationEngine,
    pub paused_by_owner: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct LocationHistoryResponse {
    pub items: Vec<LocationFix>,
    #[serde(default)]
    pub next_cursor: Option<String>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LocationStateReason {
    UpdatedByClient,
    PausedByOwnerNotification,
    GpsDisabled,
    PermissionRevoked,
    BatterySaverPaused,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LocationStateEvent {
    pub enabled: bool,
    pub reason: LocationStateReason,
}

// ---------------------------------------------------------------------------
// 9. Remote File Management (`file.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StorageAccessMode {
    AllFiles,
    Saf,
    Legacy,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StorageRoot {
    pub root_id: String,
    pub label: String,
    pub access_mode: StorageAccessMode,
    pub writable: bool,
    pub total_bytes: u64,
    pub free_bytes: u64,
    #[serde(default)]
    pub restricted_paths: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StorageRootListResponse {
    pub items: Vec<StorageRoot>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum FileEntryType {
    File,
    Directory,
    Symlink,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileEntry {
    pub root_id: String,
    pub path: String,
    pub name: String,
    #[serde(rename = "type")]
    pub entry_type: FileEntryType,
    pub size_bytes: u64,
    #[serde(default)]
    pub mime_type: Option<String>,
    pub modified_at: String,
    pub readable: bool,
    pub writable: bool,
    pub os_restricted: bool,
    #[serde(default)]
    pub sha256: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileListResponse {
    pub root_id: String,
    pub path: String,
    pub items: Vec<FileEntry>,
    #[serde(default)]
    pub next_cursor: Option<String>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MkdirRequest {
    pub root_id: String,
    pub path: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MoveFileRequest {
    pub root_id: String,
    pub source_path: String,
    pub destination_path: String,
    #[serde(default)]
    pub overwrite: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct InitUploadRequest {
    pub root_id: String,
    pub path: String,
    pub total_size: u64,
    pub sha256: String,
    #[serde(default)]
    pub overwrite: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UploadSession {
    pub upload_id: String,
    pub root_id: String,
    pub path: String,
    pub total_size: u64,
    pub offset: u64,
    pub remaining_bytes: u64,
    pub chunk_size_bytes: u64,
    pub expires_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CompleteUploadResponse {
    pub upload_id: String,
    pub file: FileEntry,
    pub verified_sha256: String,
}

// ---------------------------------------------------------------------------
// 10. Connectivity (`connectivity.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WifiInfo {
    pub connected: bool,
    #[serde(default)]
    pub ssid: Option<String>,
    #[serde(default)]
    pub rssi_dbm: Option<i32>,
    #[serde(default)]
    pub link_speed_mbps: Option<u32>,
    #[serde(default)]
    pub local_ip: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum CellularNetworkType {
    #[serde(rename = "5g")]
    FiveG,
    #[serde(rename = "lte")]
    Lte,
    #[serde(rename = "3g")]
    ThreeG,
    #[serde(rename = "2g")]
    TwoG,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CellularInfo {
    pub connected: bool,
    #[serde(default)]
    pub network_type: Option<CellularNetworkType>,
    #[serde(default)]
    pub carrier_name: Option<String>,
    #[serde(default)]
    pub is_metered: Option<bool>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TailscaleInfo {
    pub vpn_active: bool,
    #[serde(default)]
    pub tailscale_ip: Option<String>,
    #[serde(default)]
    pub interface_name: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ActiveTransport {
    Wifi,
    Cellular,
    Ethernet,
    None,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ConnectivityStatus {
    pub online: bool,
    pub active_transport: ActiveTransport,
    pub wifi: WifiInfo,
    pub cellular: CellularInfo,
    pub tailscale: TailscaleInfo,
    pub battery_optimization_exempt: bool,
    pub updated_at: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RadioType {
    Wifi,
    MobileData,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RadioToggleRequest {
    pub radio: RadioType,
    pub enabled: bool,
    #[serde(default)]
    pub force: bool,
}

// ---------------------------------------------------------------------------
// 11. Battery Monitoring & Protection (`battery.schema.json`)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PlugSource {
    None,
    Ac,
    Usb,
    Wireless,
    Dock,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BatteryHealth {
    Good,
    Overheat,
    Dead,
    OverVoltage,
    Cold,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BatteryStatus {
    pub level_percent: u8,
    pub is_charging: bool,
    pub plug_source: PlugSource,
    pub health: BatteryHealth,
    pub temperature_c: f64,
    pub voltage_mv: u32,
    pub power_save_mode: bool,
    pub updated_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SynkroPowerSaveConfig {
    pub enabled: bool,
    pub cap_stream_fps: u32,
    pub cap_stream_max_dimension: u32,
    pub pause_periodic_location: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BatteryConfig {
    pub low_threshold_percent: u8,
    pub critical_threshold_percent: u8,
    pub high_temp_celsius: f64,
    pub local_notification_enabled: bool,
    pub synkro_power_save: SynkroPowerSaveConfig,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BatteryAlertType {
    Low,
    Critical,
    HighTemperature,
    Recovered,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BatteryAlertEvent {
    pub alert_type: BatteryAlertType,
    pub level_percent: u8,
    pub temperature_c: f64,
    pub power_save_applied: bool,
    pub triggered_at: String,
}

// ---------------------------------------------------------------------------
// Unit Tests — Canonical `contracts-v1.0.0` Fixtures & Postel's Law
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::{Path, PathBuf};

    fn shared_valid_fixture_path(filename: &str) -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../../shared/fixtures/json/valid")
            .join(filename)
    }

    fn load_valid_fixture<T: serde::de::DeserializeOwned>(filename: &str) -> T {
        let path = shared_valid_fixture_path(filename);
        let raw = fs::read_to_string(&path)
            .unwrap_or_else(|e| panic!("failed to read fixture {}: {e}", path.display()));
        serde_json::from_str(&raw)
            .unwrap_or_else(|e| panic!("failed to deserialize fixture {}: {e}", path.display()))
    }

    #[test]
    fn deserializes_all_canonical_valid_fixtures() {
        let health: HealthResponse = load_valid_fixture("common-health.json");
        assert_eq!(health.status, HealthStatus::Ok);
        assert_eq!(health.contract_version, SYNKRO_CONTRACT_VERSION);

        let err: ErrorEnvelope = load_valid_fixture("common-error-envelope.json");
        assert_eq!(err.error.code, "PERMISSION_DENIED");
        assert_eq!(err.error.category, ErrorCategory::Permission);

        let pair_req: PairRequest = load_valid_fixture("common-pair-request.json");
        assert_eq!(pair_req.client_os, ClientOs::Linux);

        let pair_res: PairResponse = load_valid_fixture("common-pair-response.json");
        assert!(pair_res.spki_sha256.starts_with("sha256:"));

        let status: DeviceStatus = load_valid_fixture("device-status.json");
        assert!(status.api_level >= 29);

        let caps: CapabilitiesSnapshot = load_valid_fixture("device-capabilities.json");
        assert_eq!(caps.features.screen_stream.status, FeatureStatus::Available);

        let stream_req: CreateStreamSessionRequest =
            load_valid_fixture("stream-create-request.json");
        assert_eq!(stream_req.codec, Some(StreamCodec::H264));

        let stream_ready: StreamSessionResponse =
            load_valid_fixture("stream-session-response.json");
        assert!(stream_ready.is_supported_sbsp_protocol());
        assert_eq!(stream_ready.state, StreamState::Ready);
        assert_eq!(stream_ready.stream_token.as_deref().map(str::len), Some(43));

        let stream_wait: StreamSessionResponse =
            load_valid_fixture("stream-awaiting-consent.json");
        assert_eq!(stream_wait.state, StreamState::AwaitingDeviceConsent);
        assert!(stream_wait.stream_token.is_none());

        let ws_env: WsEnvelope<WsAuthPayload> = load_valid_fixture("ws-envelope-auth.json");
        assert_eq!(ws_env.event_type, "auth");

        let ws_auth: WsAuthPayload = load_valid_fixture("ws-auth-payload.json");
        assert_eq!(ws_auth.protocol_version, SYNKRO_CONTRACT_VERSION);

        let ws_auth_ok: WsAuthOkPayload = load_valid_fixture("ws-auth-ok-payload.json");
        assert_eq!(ws_auth_ok.replay_status, WsReplayStatus::Replayed);

        let ws_sync: WsSyncRequiredPayload = load_valid_fixture("ws-sync-required.json");
        assert_eq!(ws_sync.reason, WsSyncRequiredReason::BufferOverflow);

        let ws_shutdown: WsServerShuttingDownPayload =
            load_valid_fixture("ws-server-shutting-down.json");
        assert_eq!(ws_shutdown.reason, WsShutdownReason::OwnerKillSwitch);

        let notif_list: NotificationListResponse = load_valid_fixture("notification-list.json");
        assert!(!notif_list.items.is_empty());

        let notif_removed: NotificationRemovedEvent =
            load_valid_fixture("notification-removed.json");
        assert_eq!(
            notif_removed.reason,
            NotificationRemovedReason::RemoteDismissed
        );

        let sms_convs: SmsConversationListResponse = load_valid_fixture("sms-conversations.json");
        assert!(!sms_convs.items.is_empty());

        let sms_send: SendSmsRequest = load_valid_fixture("sms-send-request.json");
        assert!(!sms_send.body.is_empty());

        let sms_status: SmsStatusEvent = load_valid_fixture("sms-status-event.json");
        assert_eq!(sms_status.status, SmsMessageStatus::Delivered);

        let cmd_catalog: CommandCatalogResponse = load_valid_fixture("command-catalog.json");
        assert!(!cmd_catalog.templates.is_empty());

        let cmd_exec: ExecuteCommandRequest =
            load_valid_fixture("command-execute-template.json");
        assert_eq!(cmd_exec.mode, ExecuteCommandMode::Template);

        let cmd_job: CommandJob = load_valid_fixture("command-job.json");
        assert_eq!(cmd_job.status, CommandJobStatus::Completed);

        let loc_fix: LocationFix = load_valid_fixture("location-fix.json");
        assert!((-90.0..=90.0).contains(&loc_fix.latitude));

        let loc_cfg: LocationConfig = load_valid_fixture("location-config.json");
        assert!([60, 300, 900, 3600].contains(&loc_cfg.interval_seconds));

        let loc_update: UpdateLocationConfigRequest =
            load_valid_fixture("location-update-config.json");
        assert!([60, 300, 900, 3600].contains(&loc_update.interval_seconds));

        let loc_hist: LocationHistoryResponse = load_valid_fixture("location-history.json");
        assert!(!loc_hist.items.is_empty());

        let file_roots: StorageRootListResponse = load_valid_fixture("file-roots.json");
        assert!(!file_roots.items.is_empty());

        let file_list: FileListResponse = load_valid_fixture("file-list.json");
        assert!(!file_list.items.is_empty());

        let upload_init: InitUploadRequest = load_valid_fixture("file-upload-init.json");
        assert_eq!(upload_init.sha256.len(), 64);

        let conn: ConnectivityStatus = load_valid_fixture("connectivity-status.json");
        assert!(conn.tailscale.vpn_active);

        let radio: RadioToggleRequest = load_valid_fixture("connectivity-radio-toggle.json");
        assert_eq!(radio.radio, RadioType::Wifi);

        let batt: BatteryStatus = load_valid_fixture("battery-status.json");
        assert!(batt.level_percent <= 100);

        let batt_cfg: BatteryConfig = load_valid_fixture("battery-config.json");
        assert!(batt_cfg.critical_threshold_percent < batt_cfg.low_threshold_percent);
    }

    #[test]
    fn postels_law_ignores_unknown_json_fields_on_responses_and_events() {
        let json = r#"{
            "status": "ok",
            "device_id": "dev_123",
            "server_version": "1.2.0",
            "contract_version": "1.1.0",
            "supported_major_versions": [1],
            "future_minor_field": { "nested": true },
            "extra_number": 42
        }"#;
        let parsed: HealthResponse =
            serde_json::from_str(json).expect("must ignore unknown fields per VERSIONING.md");
        assert_eq!(parsed.status, HealthStatus::Ok);
        assert_eq!(parsed.contract_version, "1.1.0");
    }

    #[test]
    fn postels_law_falls_back_gracefully_on_unknown_enums_and_ws_event_types() {
        let batt_json = r#"{
            "level_percent": 65,
            "is_charging": true,
            "plug_source": "solar_future_source",
            "health": "quantum_good",
            "temperature_c": 30.0,
            "voltage_mv": 4100,
            "power_save_mode": false,
            "updated_at": "2026-12-10T10:20:00.000Z"
        }"#;
        let batt: BatteryStatus =
            serde_json::from_str(batt_json).expect("must handle unknown enum variants");
        assert_eq!(batt.plug_source, PlugSource::Unknown);
        assert_eq!(batt.health, BatteryHealth::Unknown);

        let ws_json = r#"{
            "id": "evt_future_01",
            "type": "audio.stream_started",
            "seq": 999,
            "timestamp": "2026-12-10T10:20:00.000Z",
            "payload": { "codec": "opus" },
            "future_envelope_field": "ignored"
        }"#;
        let env: WsEnvelope =
            serde_json::from_str(ws_json).expect("must tolerate unknown WS event types");
        assert_eq!(env.event_type, "audio.stream_started");
        assert_eq!(env.seq, Some(999));
    }
}
