//! SPKI-pinned TLS 1.3 HTTP REST client (`reqwest` + `rustls`).
//!
//! Conforms to `shared/contracts/API_SPECIFICATION.md`, `ERROR_HANDLING.md`, and `VERSIONING.md`:
//! - Enforces TLS 1.3 + exact SPKI pinning via [`crate::net::tls::build_tls13_pinned_http_config`].
//! - Attaches `X-Synkro-Client-Version`, `X-Synkro-Protocol-Version: 1.0.0`, and UUIDv4 `X-Request-Id`
//!   on every outgoing request.
//! - Uses a 70-second timeout on `POST /api/v1/auth/pair` (blocking up to 60s for on-device approval).
//! - Parses canonical `ErrorEnvelope` (`{ "error": ErrorBody }`) into typed [`SynkroClientError::Api`].

use std::time::Duration;

use reqwest::header::{HeaderMap, HeaderName, HeaderValue, AUTHORIZATION, CONTENT_TYPE};
use reqwest::{Client, Method, Response, StatusCode};
use serde::de::DeserializeOwned;
use serde::Serialize;
use thiserror::Error;
use tracing::{debug, warn};
use uuid::Uuid;

use crate::contracts::{
    AuthChallengeRequest, BatteryConfig, BatteryStatus, CapabilitiesSnapshot, ChallengeResponse,
    CommandCatalogResponse, CommandJob, CompleteUploadResponse, ConnectivityStatus,
    CreateStreamSessionRequest, DeviceStatus, ErrorBody, ErrorEnvelope, ExecuteCommandRequest,
    FileEntry, FileListResponse, HealthResponse, InitUploadRequest, LocationAccuracyMode,
    LocationConfig, LocationFix, LocationHistoryResponse, MkdirRequest, MoveFileRequest,
    NotificationActionRequest, NotificationListResponse, PairRequest, PairResponse,
    PatchStreamSessionRequest, RadioToggleRequest, SendSmsRequest, SendSmsResponse,
    SmsConversationListResponse, SmsMessageListResponse, SmsSubscriptionListResponse,
    StorageRootListResponse, StreamSessionResponse, TokenRefreshRequest, TokenRefreshResponse,
    UpdateLocationConfigRequest, UploadSession, VerifyChallengeRequest,
    SYNKRO_CLIENT_VERSION_HEADER, SYNKRO_CONTRACT_VERSION, SYNKRO_CONTRACT_VERSION_HEADER,
    SYNKRO_PROTOCOL_VERSION_HEADER, SYNKRO_REQUEST_ID_HEADER,
};
use crate::net::tls::{build_tls13_pinned_http_config, TlsPinError};
use crate::net::DeviceEndpoint;

pub const DEFAULT_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
pub const DEFAULT_REQUEST_TIMEOUT: Duration = Duration::from_secs(15);
/// Blocking `POST /api/v1/auth/pair` awaits owner approval for up to 60s on Android (`408 PAIRING_TIMEOUT`).
pub const PAIRING_REQUEST_TIMEOUT: Duration = Duration::from_secs(70);

/// Formats an error together with its full `.source()` chain so nested TLS alerts,
/// SPKI mismatch reasons, and TCP socket diagnostics are preserved instead of truncated.
#[must_use]
pub fn format_error_chain(err: &dyn std::error::Error) -> String {
    let mut parts: Vec<String> = Vec::new();
    let mut current: Option<&dyn std::error::Error> = Some(err);
    while let Some(e) = current {
        let msg = e.to_string();
        if !msg.is_empty() && parts.last().map(String::as_str) != Some(msg.as_str()) {
            parts.push(msg);
        }
        current = e.source();
    }
    parts.join(": ")
}

/// Metadata and bytes returned by `GET /api/v1/files/download` (full or RFC 9110 `206 Partial Content`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DownloadedRange {
    pub total_size: u64,
    pub etag: Option<String>,
    pub status_code: u16,
    pub bytes: Vec<u8>,
}

#[derive(Debug, Error)]
pub enum SynkroClientError {
    #[error("TLS SPKI pinning error: {0}")]
    TlsPin(#[from] TlsPinError),

    #[error("HTTP transport error: {0}")]
    Transport(String),

    #[error("API error (HTTP {status}) [{code}]: {message}", code = .error.code, message = .error.message)]
    Api { status: u16, error: ErrorBody },

    #[error("unexpected non-JSON HTTP error response (status {status}): {body}")]
    UnexpectedStatus { status: u16, body: String },

    #[error("failed to serialize/deserialize JSON payload: {0}")]
    Serialization(#[from] serde_json::Error),

    #[error("client credentials have been revoked on the Android device")]
    ClientRevoked,

    #[error("authentication error: {0}")]
    Auth(String),
}

impl SynkroClientError {
    #[must_use]
    pub fn error_code(&self) -> Option<&str> {
        match self {
            Self::Api { error, .. } => Some(error.code.as_str()),
            _ => None,
        }
    }

    #[must_use]
    pub fn http_status(&self) -> Option<u16> {
        match self {
            Self::Api { status, .. } | Self::UnexpectedStatus { status, .. } => Some(*status),
            _ => None,
        }
    }

    #[must_use]
    pub fn is_token_expired(&self) -> bool {
        matches!(
            self,
            Self::Api { status: 401, error } if error.code == "TOKEN_EXPIRED"
        )
    }

    #[must_use]
    pub fn is_refresh_token_revoked(&self) -> bool {
        matches!(
            self,
            Self::Api { status: 401, error } if error.code == "REFRESH_TOKEN_REVOKED"
        )
    }

    #[must_use]
    pub fn is_client_revoked(&self) -> bool {
        matches!(self, Self::ClientRevoked)
            || matches!(
                self,
                Self::Api { status: 403, error } if error.code == "CLIENT_REVOKED"
            )
    }

    #[must_use]
    pub fn is_retryable(&self) -> bool {
        match self {
            Self::Api { error, .. } => error.retryable,
            Self::Transport(_) => true,
            _ => false,
        }
    }
}

/// SPKI-pinned HTTPS REST client for a single Android device endpoint.
#[derive(Debug, Clone)]
pub struct SynkroHttpClient {
    endpoint: DeviceEndpoint,
    client_version: String,
    http: Client,
}

impl SynkroHttpClient {
    pub fn new(endpoint: DeviceEndpoint) -> Result<Self, SynkroClientError> {
        let tls_config = build_tls13_pinned_http_config(&endpoint.spki_sha256_pin)?;
        let http = Client::builder()
            .use_preconfigured_tls(tls_config)
            .connect_timeout(DEFAULT_CONNECT_TIMEOUT)
            .timeout(DEFAULT_REQUEST_TIMEOUT)
            .build()
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;

        Ok(Self {
            endpoint,
            client_version: env!("CARGO_PKG_VERSION").to_owned(),
            http,
        })
    }

    #[must_use]
    pub fn with_client_version(mut self, client_version: impl Into<String>) -> Self {
        self.client_version = client_version.into();
        self
    }

    #[must_use]
    pub fn endpoint(&self) -> &DeviceEndpoint {
        &self.endpoint
    }

    #[must_use]
    pub fn client_version(&self) -> &str {
        &self.client_version
    }

    fn build_url(&self, path: &str) -> String {
        let trimmed = path.trim_start_matches('/');
        format!("{}/{}", self.endpoint.api_base_url(), trimmed)
    }

    fn standard_headers(&self, access_token: Option<&str>) -> Result<HeaderMap, SynkroClientError> {
        let mut headers = HeaderMap::new();
        headers.insert(
            HeaderName::from_static("x-synkro-client-version"),
            HeaderValue::from_str(&self.client_version)
                .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?,
        );
        headers.insert(
            HeaderName::from_static("x-synkro-protocol-version"),
            HeaderValue::from_static(SYNKRO_CONTRACT_VERSION),
        );
        let request_id = Uuid::new_v4().to_string();
        headers.insert(
            HeaderName::from_static("x-request-id"),
            HeaderValue::from_str(&request_id)
                .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?,
        );

        debug_assert_eq!(SYNKRO_CLIENT_VERSION_HEADER, "X-Synkro-Client-Version");
        debug_assert_eq!(SYNKRO_PROTOCOL_VERSION_HEADER, "X-Synkro-Protocol-Version");
        debug_assert_eq!(SYNKRO_REQUEST_ID_HEADER, "X-Request-Id");

        if let Some(token) = access_token {
            let bearer = format!("Bearer {token}");
            let mut val = HeaderValue::from_str(&bearer)
                .map_err(|e| SynkroClientError::Auth(format!("invalid bearer token header: {e}")))?;
            val.set_sensitive(true);
            headers.insert(AUTHORIZATION, val);
        }

        Ok(headers)
    }

    async fn parse_json_response<T: DeserializeOwned>(
        &self,
        response: Response,
    ) -> Result<T, SynkroClientError> {
        let status = response.status();
        self.log_contract_version_header(&response);

        let body_bytes = response
            .bytes()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;

        if status.is_success() {
            let parsed = serde_json::from_slice::<T>(&body_bytes)?;
            return Ok(parsed);
        }

        Err(parse_error_response(status, &body_bytes))
    }

    async fn parse_empty_response(&self, response: Response) -> Result<(), SynkroClientError> {
        let status = response.status();
        self.log_contract_version_header(&response);

        if status.is_success() {
            return Ok(());
        }

        let body_bytes = response
            .bytes()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        Err(parse_error_response(status, &body_bytes))
    }

    fn log_contract_version_header(&self, response: &Response) {
        if let Some(version) = response
            .headers()
            .get(SYNKRO_CONTRACT_VERSION_HEADER)
            .and_then(|v| v.to_str().ok())
        {
            if version != SYNKRO_CONTRACT_VERSION {
                debug!(
                    server_contract_version = version,
                    client_contract_version = SYNKRO_CONTRACT_VERSION,
                    "server reported different minor contract version"
                );
            }
        }
    }

    // -----------------------------------------------------------------------
    // Unauthenticated Endpoints
    // -----------------------------------------------------------------------

    /// `GET /api/v1/health`
    pub async fn health(&self) -> Result<HealthResponse, SynkroClientError> {
        let headers = self.standard_headers(None)?;
        let resp = self
            .http
            .get(self.build_url("/health"))
            .headers(headers)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `POST /api/v1/auth/pair` (long-poll up to 60s awaiting on-device approval; 70s client timeout).
    pub async fn pair(&self, req: &PairRequest) -> Result<PairResponse, SynkroClientError> {
        let headers = self.standard_headers(None)?;
        let resp = self
            .http
            .post(self.build_url("/auth/pair"))
            .headers(headers)
            .header(CONTENT_TYPE, "application/json; charset=utf-8")
            .timeout(PAIRING_REQUEST_TIMEOUT)
            .json(req)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `POST /api/v1/auth/token`
    pub async fn refresh_token(
        &self,
        req: &TokenRefreshRequest,
    ) -> Result<TokenRefreshResponse, SynkroClientError> {
        let headers = self.standard_headers(None)?;
        let resp = self
            .http
            .post(self.build_url("/auth/token"))
            .headers(headers)
            .header(CONTENT_TYPE, "application/json; charset=utf-8")
            .json(req)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `POST /api/v1/auth/challenge`
    pub async fn auth_challenge(
        &self,
        req: &AuthChallengeRequest,
    ) -> Result<ChallengeResponse, SynkroClientError> {
        let headers = self.standard_headers(None)?;
        let resp = self
            .http
            .post(self.build_url("/auth/challenge"))
            .headers(headers)
            .header(CONTENT_TYPE, "application/json; charset=utf-8")
            .json(req)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `POST /api/v1/auth/verify`
    pub async fn auth_verify(
        &self,
        req: &VerifyChallengeRequest,
    ) -> Result<TokenRefreshResponse, SynkroClientError> {
        let headers = self.standard_headers(None)?;
        let resp = self
            .http
            .post(self.build_url("/auth/verify"))
            .headers(headers)
            .header(CONTENT_TYPE, "application/json; charset=utf-8")
            .json(req)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    // -----------------------------------------------------------------------
    // Authenticated Endpoints
    // -----------------------------------------------------------------------

    /// `POST /api/v1/auth/revoke` (self-revocation, NO request body, `204 No Content`).
    pub async fn revoke_self(&self, access_token: &str) -> Result<(), SynkroClientError> {
        let headers = self.standard_headers(Some(access_token))?;
        let resp = self
            .http
            .post(self.build_url("/auth/revoke"))
            .headers(headers)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_empty_response(resp).await
    }

    /// `GET /api/v1/device/status`
    pub async fn device_status(
        &self,
        access_token: &str,
    ) -> Result<DeviceStatus, SynkroClientError> {
        self.authenticated_json::<(), DeviceStatus>(Method::GET, "/device/status", access_token, None)
            .await
    }

    /// `GET /api/v1/capabilities`
    pub async fn capabilities(
        &self,
        access_token: &str,
    ) -> Result<CapabilitiesSnapshot, SynkroClientError> {
        self.authenticated_json::<(), CapabilitiesSnapshot>(
            Method::GET,
            "/capabilities",
            access_token,
            None,
        )
        .await
    }

    // -----------------------------------------------------------------------
    // Screen Streaming Sessions (`POST/GET/PATCH/DELETE /api/v1/stream/sessions`)
    // -----------------------------------------------------------------------

    /// `POST /api/v1/stream/sessions`
    ///
    /// Handles both `201 Created` (Shizuku ready immediately with `stream_token`)
    /// and `202 Accepted` (`awaiting_device_consent` MediaProjection fallback with `stream_token: null`).
    pub async fn create_stream_session(
        &self,
        access_token: &str,
        req: &CreateStreamSessionRequest,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        self.authenticated_json(Method::POST, "/stream/sessions", access_token, Some(req))
            .await
    }

    /// `GET /api/v1/stream/sessions/{sessionId}`
    pub async fn get_stream_session(
        &self,
        access_token: &str,
        session_id: &str,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        validate_path_segment("session_id", session_id)?;
        self.authenticated_json::<(), StreamSessionResponse>(
            Method::GET,
            &format!("/stream/sessions/{session_id}"),
            access_token,
            None,
        )
        .await
    }

    /// `PATCH /api/v1/stream/sessions/{sessionId}`
    pub async fn patch_stream_session(
        &self,
        access_token: &str,
        session_id: &str,
        req: &PatchStreamSessionRequest,
    ) -> Result<StreamSessionResponse, SynkroClientError> {
        validate_path_segment("session_id", session_id)?;
        self.authenticated_json(
            Method::PATCH,
            &format!("/stream/sessions/{session_id}"),
            access_token,
            Some(req),
        )
        .await
    }

    /// `DELETE /api/v1/stream/sessions/{sessionId}` (`204 No Content`)
    pub async fn delete_stream_session(
        &self,
        access_token: &str,
        session_id: &str,
    ) -> Result<(), SynkroClientError> {
        validate_path_segment("session_id", session_id)?;
        self.authenticated_no_content::<()>(
            Method::DELETE,
            &format!("/stream/sessions/{session_id}"),
            access_token,
            None,
        )
        .await
    }

    /// `POST /api/v1/stream/sessions/{sessionId}/keyframe` (`202 Accepted`)
    pub async fn request_stream_keyframe(
        &self,
        access_token: &str,
        session_id: &str,
    ) -> Result<(), SynkroClientError> {
        validate_path_segment("session_id", session_id)?;
        self.authenticated_no_content::<()>(
            Method::POST,
            &format!("/stream/sessions/{session_id}/keyframe"),
            access_token,
            None,
        )
        .await
    }

    // -----------------------------------------------------------------------
    // Notifications (`/api/v1/notifications*`, Task C-11)
    // -----------------------------------------------------------------------

    /// `GET /api/v1/notifications?include_ongoing={true|false}`
    pub async fn list_notifications(
        &self,
        access_token: &str,
        include_ongoing: bool,
    ) -> Result<NotificationListResponse, SynkroClientError> {
        self.authenticated_json::<(), NotificationListResponse>(
            Method::GET,
            &format!("/notifications?include_ongoing={include_ongoing}"),
            access_token,
            None,
        )
        .await
    }

    /// `DELETE /api/v1/notifications/{notificationKey}` (`204 No Content`)
    pub async fn dismiss_notification(
        &self,
        access_token: &str,
        notification_key: &str,
    ) -> Result<(), SynkroClientError> {
        let encoded_key = percent_encode_path_segment("notification_key", notification_key)?;
        self.authenticated_no_content::<()>(
            Method::DELETE,
            &format!("/notifications/{encoded_key}"),
            access_token,
            None,
        )
        .await
    }

    /// `DELETE /api/v1/notifications?confirm=true` (`204 No Content`)
    pub async fn dismiss_all_notifications(
        &self,
        access_token: &str,
    ) -> Result<(), SynkroClientError> {
        self.authenticated_no_content::<()>(
            Method::DELETE,
            "/notifications?confirm=true",
            access_token,
            None,
        )
        .await
    }

    /// `POST /api/v1/notifications/{notificationKey}/actions/{actionId}` (`204 No Content`)
    pub async fn invoke_notification_action(
        &self,
        access_token: &str,
        notification_key: &str,
        action_id: &str,
        req: Option<&NotificationActionRequest>,
    ) -> Result<(), SynkroClientError> {
        let encoded_key = percent_encode_path_segment("notification_key", notification_key)?;
        let encoded_action = percent_encode_path_segment("action_id", action_id)?;
        self.authenticated_no_content(
            Method::POST,
            &format!("/notifications/{encoded_key}/actions/{encoded_action}"),
            access_token,
            req,
        )
        .await
    }

    /// Convenience wrapper for `RemoteInput` inline reply via
    /// `POST /api/v1/notifications/{notificationKey}/actions/{actionId}`.
    pub async fn reply_notification(
        &self,
        access_token: &str,
        notification_key: &str,
        action_id: &str,
        reply_text: impl Into<String>,
    ) -> Result<(), SynkroClientError> {
        let req = NotificationActionRequest {
            reply_text: Some(reply_text.into()),
        };
        self.invoke_notification_action(access_token, notification_key, action_id, Some(&req))
            .await
    }

    /// `GET /api/v1/notifications/icons/{packageName}` (returns raw PNG bytes).
    pub async fn fetch_notification_icon(
        &self,
        access_token: &str,
        package_name: &str,
    ) -> Result<Vec<u8>, SynkroClientError> {
        let encoded_pkg = percent_encode_path_segment("package_name", package_name)?;
        let headers = self.standard_headers(Some(access_token))?;
        let resp = self
            .http
            .get(self.build_url(&format!("/notifications/icons/{encoded_pkg}")))
            .headers(headers)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;

        let status = resp.status();
        self.log_contract_version_header(&resp);
        let body_bytes = resp
            .bytes()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;

        if status.is_success() {
            return Ok(body_bytes.to_vec());
        }
        Err(parse_error_response(status, &body_bytes))
    }

    // -----------------------------------------------------------------------
    // Battery Monitoring & Protection (`/api/v1/battery*`, Task C-12)
    // -----------------------------------------------------------------------

    /// `GET /api/v1/battery`
    pub async fn get_battery(&self, access_token: &str) -> Result<BatteryStatus, SynkroClientError> {
        self.authenticated_json::<(), BatteryStatus>(Method::GET, "/battery", access_token, None)
            .await
    }

    /// `GET /api/v1/battery/config`
    pub async fn get_battery_config(
        &self,
        access_token: &str,
    ) -> Result<BatteryConfig, SynkroClientError> {
        self.authenticated_json::<(), BatteryConfig>(
            Method::GET,
            "/battery/config",
            access_token,
            None,
        )
        .await
    }

    /// `PUT /api/v1/battery/config`
    pub async fn update_battery_config(
        &self,
        access_token: &str,
        config: &BatteryConfig,
    ) -> Result<BatteryConfig, SynkroClientError> {
        self.authenticated_json(Method::PUT, "/battery/config", access_token, Some(config))
            .await
    }

    // -----------------------------------------------------------------------
    // Connectivity & Guarded Radio Toggle (`/api/v1/connectivity*`, Task C-12)
    // -----------------------------------------------------------------------

    /// `GET /api/v1/connectivity`
    pub async fn get_connectivity(
        &self,
        access_token: &str,
    ) -> Result<ConnectivityStatus, SynkroClientError> {
        self.authenticated_json::<(), ConnectivityStatus>(
            Method::GET,
            "/connectivity",
            access_token,
            None,
        )
        .await
    }

    /// `POST /api/v1/connectivity/radio`
    pub async fn toggle_radio(
        &self,
        access_token: &str,
        req: &RadioToggleRequest,
    ) -> Result<ConnectivityStatus, SynkroClientError> {
        self.authenticated_json(Method::POST, "/connectivity/radio", access_token, Some(req))
            .await
    }

    // -----------------------------------------------------------------------
    // SMS Management (`/api/v1/sms*`, Task C-13)
    // -----------------------------------------------------------------------

    /// `GET /api/v1/sms/conversations?limit=<n>&cursor=<c>`
    pub async fn list_sms_conversations(
        &self,
        access_token: &str,
        limit: Option<u32>,
        cursor: Option<&str>,
    ) -> Result<SmsConversationListResponse, SynkroClientError> {
        let mut params: Vec<String> = Vec::new();
        if let Some(l) = limit {
            params.push(format!("limit={l}"));
        }
        if let Some(c) = cursor.filter(|v| !v.is_empty()) {
            params.push(format!("cursor={}", percent_encode_query_component(c)));
        }
        let path = if params.is_empty() {
            "/sms/conversations".to_owned()
        } else {
            format!("/sms/conversations?{}", params.join("&"))
        };
        self.authenticated_json::<(), SmsConversationListResponse>(
            Method::GET,
            &path,
            access_token,
            None,
        )
        .await
    }

    /// `GET /api/v1/sms/conversations/{threadId}/messages?limit=<n>&cursor=<c>`
    pub async fn list_sms_messages(
        &self,
        access_token: &str,
        thread_id: &str,
        limit: Option<u32>,
        cursor: Option<&str>,
    ) -> Result<SmsMessageListResponse, SynkroClientError> {
        let encoded_thread = percent_encode_path_segment("thread_id", thread_id)?;
        let mut params: Vec<String> = Vec::new();
        if let Some(l) = limit {
            params.push(format!("limit={l}"));
        }
        if let Some(c) = cursor.filter(|v| !v.is_empty()) {
            params.push(format!("cursor={}", percent_encode_query_component(c)));
        }
        let path = if params.is_empty() {
            format!("/sms/conversations/{encoded_thread}/messages")
        } else {
            format!(
                "/sms/conversations/{encoded_thread}/messages?{}",
                params.join("&")
            )
        };
        self.authenticated_json::<(), SmsMessageListResponse>(
            Method::GET,
            &path,
            access_token,
            None,
        )
        .await
    }

    /// `POST /api/v1/sms/send` (`202 Accepted`)
    pub async fn send_sms(
        &self,
        access_token: &str,
        req: &SendSmsRequest,
    ) -> Result<SendSmsResponse, SynkroClientError> {
        self.authenticated_json(Method::POST, "/sms/send", access_token, Some(req))
            .await
    }

    /// `GET /api/v1/sms/subscriptions`
    pub async fn list_sms_subscriptions(
        &self,
        access_token: &str,
    ) -> Result<SmsSubscriptionListResponse, SynkroClientError> {
        self.authenticated_json::<(), SmsSubscriptionListResponse>(
            Method::GET,
            "/sms/subscriptions",
            access_token,
            None,
        )
        .await
    }

    // -----------------------------------------------------------------------
    // Location Monitoring (`/api/v1/location*`, Task C-14)
    // -----------------------------------------------------------------------

    /// `GET /api/v1/location/current?accuracy=...&timeout_ms=...&max_age_ms=...`
    pub async fn get_current_location(
        &self,
        access_token: &str,
        accuracy: Option<&LocationAccuracyMode>,
        timeout_ms: Option<u32>,
        max_age_ms: Option<u64>,
    ) -> Result<LocationFix, SynkroClientError> {
        let mut params: Vec<String> = Vec::new();
        if let Some(acc) = accuracy {
            let acc_str = match acc {
                LocationAccuracyMode::Balanced => "balanced",
                LocationAccuracyMode::HighAccuracy => "high_accuracy",
                LocationAccuracyMode::Unknown => "balanced",
            };
            params.push(format!("accuracy={acc_str}"));
        }
        if let Some(t) = timeout_ms {
            params.push(format!("timeout_ms={t}"));
        }
        if let Some(m) = max_age_ms {
            params.push(format!("max_age_ms={m}"));
        }
        let path = if params.is_empty() {
            "/location/current".to_owned()
        } else {
            format!("/location/current?{}", params.join("&"))
        };
        let http_timeout = Duration::from_millis((timeout_ms.unwrap_or(15_000) as u64).min(60_000) + 5_000);
        let headers = self.standard_headers(Some(access_token))?;
        let resp = self
            .http
            .request(Method::GET, self.build_url(&path))
            .headers(headers)
            .timeout(http_timeout)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `GET /api/v1/location/config`
    pub async fn get_location_config(
        &self,
        access_token: &str,
    ) -> Result<LocationConfig, SynkroClientError> {
        self.authenticated_json::<(), LocationConfig>(
            Method::GET,
            "/location/config",
            access_token,
            None,
        )
        .await
    }

    /// `PUT /api/v1/location/config`
    pub async fn update_location_config(
        &self,
        access_token: &str,
        req: &UpdateLocationConfigRequest,
    ) -> Result<LocationConfig, SynkroClientError> {
        self.authenticated_json(Method::PUT, "/location/config", access_token, Some(req))
            .await
    }

    /// `GET /api/v1/location/history?since=...&limit=...&cursor=...`
    pub async fn get_location_history(
        &self,
        access_token: &str,
        since: Option<&str>,
        limit: Option<u32>,
        cursor: Option<&str>,
    ) -> Result<LocationHistoryResponse, SynkroClientError> {
        let mut params: Vec<String> = Vec::new();
        if let Some(s) = since.filter(|v| !v.is_empty()) {
            params.push(format!("since={}", percent_encode_query_component(s)));
        }
        if let Some(l) = limit {
            params.push(format!("limit={l}"));
        }
        if let Some(c) = cursor.filter(|v| !v.is_empty()) {
            params.push(format!("cursor={}", percent_encode_query_component(c)));
        }
        let path = if params.is_empty() {
            "/location/history".to_owned()
        } else {
            format!("/location/history?{}", params.join("&"))
        };
        self.authenticated_json::<(), LocationHistoryResponse>(
            Method::GET,
            &path,
            access_token,
            None,
        )
        .await
    }

    // -----------------------------------------------------------------------
    // Remote File Management (`/api/v1/files*`, Tasks C-15 & C-16)
    // -----------------------------------------------------------------------

    /// `GET /api/v1/files/roots`
    pub async fn list_storage_roots(
        &self,
        access_token: &str,
    ) -> Result<StorageRootListResponse, SynkroClientError> {
        self.authenticated_json::<(), StorageRootListResponse>(
            Method::GET,
            "/files/roots",
            access_token,
            None,
        )
        .await
    }

    /// `GET /api/v1/files?root_id=...&path=...&limit=...&cursor=...&sort=...`
    pub async fn list_files(
        &self,
        access_token: &str,
        root_id: &str,
        remote_path: &str,
        limit: Option<u32>,
        cursor: Option<&str>,
        sort: Option<&str>,
    ) -> Result<FileListResponse, SynkroClientError> {
        let mut params = vec![
            format!("root_id={}", percent_encode_query_component(root_id)),
            format!("path={}", percent_encode_query_component(remote_path)),
        ];
        if let Some(l) = limit {
            params.push(format!("limit={l}"));
        }
        if let Some(c) = cursor.filter(|v| !v.is_empty()) {
            params.push(format!("cursor={}", percent_encode_query_component(c)));
        }
        if let Some(s) = sort.filter(|v| !v.is_empty()) {
            params.push(format!("sort={}", percent_encode_query_component(s)));
        }
        let path = format!("/files?{}", params.join("&"));
        self.authenticated_json::<(), FileListResponse>(Method::GET, &path, access_token, None)
            .await
    }

    /// `GET /api/v1/files/stat?root_id=...&path=...&compute_sha256=...`
    pub async fn stat_file(
        &self,
        access_token: &str,
        root_id: &str,
        remote_path: &str,
        compute_sha256: bool,
    ) -> Result<FileEntry, SynkroClientError> {
        let path = format!(
            "/files/stat?root_id={}&path={}&compute_sha256={}",
            percent_encode_query_component(root_id),
            percent_encode_query_component(remote_path),
            if compute_sha256 { "true" } else { "false" }
        );
        self.authenticated_json::<(), FileEntry>(Method::GET, &path, access_token, None)
            .await
    }

    /// `POST /api/v1/files/mkdir`
    pub async fn create_directory(
        &self,
        access_token: &str,
        req: &MkdirRequest,
    ) -> Result<FileEntry, SynkroClientError> {
        self.authenticated_json(Method::POST, "/files/mkdir", access_token, Some(req))
            .await
    }

    /// `PATCH /api/v1/files/move`
    pub async fn move_file(
        &self,
        access_token: &str,
        req: &MoveFileRequest,
    ) -> Result<FileEntry, SynkroClientError> {
        self.authenticated_json(Method::PATCH, "/files/move", access_token, Some(req))
            .await
    }

    /// `DELETE /api/v1/files?root_id=...&path=...&recursive=...`
    pub async fn delete_file(
        &self,
        access_token: &str,
        root_id: &str,
        remote_path: &str,
        recursive: bool,
    ) -> Result<(), SynkroClientError> {
        let path = format!(
            "/files?root_id={}&path={}&recursive={}",
            percent_encode_query_component(root_id),
            percent_encode_query_component(remote_path),
            if recursive { "true" } else { "false" }
        );
        self.authenticated_no_content::<()>(Method::DELETE, &path, access_token, None)
            .await
    }

    /// `GET /api/v1/files/download?root_id=...&path=...` with optional RFC 9110 `Range` header.
    pub async fn download_file_range(
        &self,
        access_token: &str,
        root_id: &str,
        remote_path: &str,
        range_inclusive: Option<(u64, u64)>,
    ) -> Result<DownloadedRange, SynkroClientError> {
        let path = format!(
            "/files/download?root_id={}&path={}",
            percent_encode_query_component(root_id),
            percent_encode_query_component(remote_path),
        );
        let mut headers = self.standard_headers(Some(access_token))?;
        if let Some((start, end)) = range_inclusive {
            let val = HeaderValue::from_str(&format!("bytes={start}-{end}"))
                .map_err(|e| SynkroClientError::Transport(e.to_string()))?;
            headers.insert(reqwest::header::RANGE, val);
        }
        let resp = self
            .http
            .request(Method::GET, self.build_url(&path))
            .headers(headers)
            .timeout(Duration::from_secs(60))
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;

        let status = resp.status();
        if !status.is_success() {
            let err_bytes = resp
                .bytes()
                .await
                .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
            return Err(parse_error_response(status, &err_bytes));
        }

        let total_size = resp
            .headers()
            .get("x-synkro-file-size")
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.parse::<u64>().ok())
            .or_else(|| {
                resp.headers()
                    .get(reqwest::header::CONTENT_RANGE)
                    .and_then(|v| v.to_str().ok())
                    .and_then(|s| s.rsplit('/').next())
                    .and_then(|s| s.parse::<u64>().ok())
            });
        let etag = resp
            .headers()
            .get(reqwest::header::ETAG)
            .and_then(|v| v.to_str().ok())
            .map(ToOwned::to_owned);
        let bytes = resp
            .bytes()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?
            .to_vec();

        Ok(DownloadedRange {
            total_size: total_size.unwrap_or(bytes.len() as u64),
            etag,
            status_code: status.as_u16(),
            bytes,
        })
    }

    /// `POST /api/v1/files/uploads`
    pub async fn init_upload(
        &self,
        access_token: &str,
        req: &InitUploadRequest,
    ) -> Result<UploadSession, SynkroClientError> {
        self.authenticated_json(Method::POST, "/files/uploads", access_token, Some(req))
            .await
    }

    /// `GET /api/v1/files/uploads/{uploadId}`
    pub async fn get_upload_status(
        &self,
        access_token: &str,
        upload_id: &str,
    ) -> Result<UploadSession, SynkroClientError> {
        let encoded = percent_encode_path_segment("upload_id", upload_id)?;
        let path = format!("/files/uploads/{encoded}");
        self.authenticated_json::<(), UploadSession>(Method::GET, &path, access_token, None)
            .await
    }

    /// `PATCH /api/v1/files/uploads/{uploadId}` with raw binary chunk + `X-Upload-Offset` + `X-Chunk-Sha256`.
    pub async fn upload_chunk(
        &self,
        access_token: &str,
        upload_id: &str,
        offset: u64,
        chunk_sha256: Option<&str>,
        chunk_bytes: Vec<u8>,
    ) -> Result<UploadSession, SynkroClientError> {
        let encoded = percent_encode_path_segment("upload_id", upload_id)?;
        let path = format!("/files/uploads/{encoded}");
        let mut headers = self.standard_headers(Some(access_token))?;
        headers.insert(
            CONTENT_TYPE,
            HeaderValue::from_static("application/octet-stream"),
        );
        headers.insert(
            HeaderName::from_static("x-upload-offset"),
            HeaderValue::from_str(&offset.to_string())
                .map_err(|e| SynkroClientError::Transport(e.to_string()))?,
        );
        if let Some(sha) = chunk_sha256 {
            headers.insert(
                HeaderName::from_static("x-chunk-sha256"),
                HeaderValue::from_str(sha)
                    .map_err(|e| SynkroClientError::Transport(e.to_string()))?,
            );
        }
        let resp = self
            .http
            .request(Method::PATCH, self.build_url(&path))
            .headers(headers)
            .timeout(Duration::from_secs(60))
            .body(chunk_bytes)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `POST /api/v1/files/uploads/{uploadId}/complete`
    pub async fn complete_upload(
        &self,
        access_token: &str,
        upload_id: &str,
    ) -> Result<CompleteUploadResponse, SynkroClientError> {
        let encoded = percent_encode_path_segment("upload_id", upload_id)?;
        let path = format!("/files/uploads/{encoded}/complete");
        let headers = self.standard_headers(Some(access_token))?;
        let resp = self
            .http
            .request(Method::POST, self.build_url(&path))
            .headers(headers)
            .timeout(Duration::from_secs(120))
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `DELETE /api/v1/files/uploads/{uploadId}`
    pub async fn abort_upload(
        &self,
        access_token: &str,
        upload_id: &str,
    ) -> Result<(), SynkroClientError> {
        let encoded = percent_encode_path_segment("upload_id", upload_id)?;
        let path = format!("/files/uploads/{encoded}");
        self.authenticated_no_content::<()>(Method::DELETE, &path, access_token, None)
            .await
    }

    // -----------------------------------------------------------------------
    // Remote Debugging & Command Execution (`/api/v1/commands*`, Task C-17)
    // -----------------------------------------------------------------------

    /// `GET /api/v1/commands/catalog`
    pub async fn get_command_catalog(
        &self,
        access_token: &str,
    ) -> Result<CommandCatalogResponse, SynkroClientError> {
        self.authenticated_json::<(), CommandCatalogResponse>(
            Method::GET,
            "/commands/catalog",
            access_token,
            None,
        )
        .await
    }

    /// `POST /api/v1/commands/execute` (`200 OK` sync or `202 Accepted` streaming)
    pub async fn execute_command(
        &self,
        access_token: &str,
        req: &ExecuteCommandRequest,
    ) -> Result<CommandJob, SynkroClientError> {
        let timeout_ms = req.timeout_ms.unwrap_or(30_000).min(300_000);
        let http_timeout = Duration::from_millis(timeout_ms + 5_000);
        let headers = self.standard_headers(Some(access_token))?;
        let resp = self
            .http
            .request(Method::POST, self.build_url("/commands/execute"))
            .headers(headers)
            .header(CONTENT_TYPE, "application/json; charset=utf-8")
            .timeout(http_timeout)
            .json(req)
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// `GET /api/v1/commands/{commandId}`
    pub async fn get_command_job(
        &self,
        access_token: &str,
        command_id: &str,
    ) -> Result<CommandJob, SynkroClientError> {
        let encoded = percent_encode_path_segment("command_id", command_id)?;
        let path = format!("/commands/{encoded}");
        self.authenticated_json::<(), CommandJob>(Method::GET, &path, access_token, None)
            .await
    }

    /// `POST /api/v1/commands/{commandId}/cancel` (`202 Accepted`)
    pub async fn cancel_command_job(
        &self,
        access_token: &str,
        command_id: &str,
    ) -> Result<(), SynkroClientError> {
        let encoded = percent_encode_path_segment("command_id", command_id)?;
        let path = format!("/commands/{encoded}/cancel");
        self.authenticated_no_content::<()>(Method::POST, &path, access_token, None)
            .await
    }

    /// Generic authenticated JSON request helper for all `/api/v1/*` endpoints.
    pub async fn authenticated_json<Req, Resp>(
        &self,
        method: Method,
        path: &str,
        access_token: &str,
        body: Option<&Req>,
    ) -> Result<Resp, SynkroClientError>
    where
        Req: Serialize + ?Sized,
        Resp: DeserializeOwned,
    {
        let headers = self.standard_headers(Some(access_token))?;
        let mut req_builder = self.http.request(method, self.build_url(path)).headers(headers);
        if let Some(payload) = body {
            req_builder = req_builder
                .header(CONTENT_TYPE, "application/json; charset=utf-8")
                .json(payload);
        }
        let resp = req_builder
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_json_response(resp).await
    }

    /// Generic authenticated request helper expecting empty `2xx` (`204 No Content` / `202 Accepted`).
    pub async fn authenticated_no_content<Req>(
        &self,
        method: Method,
        path: &str,
        access_token: &str,
        body: Option<&Req>,
    ) -> Result<(), SynkroClientError>
    where
        Req: Serialize + ?Sized,
    {
        let headers = self.standard_headers(Some(access_token))?;
        let mut req_builder = self.http.request(method, self.build_url(path)).headers(headers);
        if let Some(payload) = body {
            req_builder = req_builder
                .header(CONTENT_TYPE, "application/json; charset=utf-8")
                .json(payload);
        }
        let resp = req_builder
            .send()
            .await
            .map_err(|e| SynkroClientError::Transport(format_error_chain(&e)))?;
        self.parse_empty_response(resp).await
    }
}

fn validate_path_segment(name: &str, value: &str) -> Result<(), SynkroClientError> {
    if value.is_empty()
        || value.contains('/')
        || value.contains('\\')
        || value.contains('?')
        || value.contains('#')
        || value.contains("..")
    {
        return Err(SynkroClientError::Transport(format!(
            "invalid path segment '{name}': must be non-empty without path/query delimiters"
        )));
    }
    Ok(())
}

/// Percent-encodes a single URL path segment per RFC 3986 unreserved characters
/// (`A-Z`, `a-z`, `0-9`, `-`, `_`, `.`, `~`) so Android notification keys containing `|`
/// or other punctuation are transmitted safely without path/query ambiguity.
pub(crate) fn percent_encode_path_segment(
    name: &str,
    value: &str,
) -> Result<String, SynkroClientError> {
    if value.is_empty() {
        return Err(SynkroClientError::Transport(format!(
            "invalid path segment '{name}': must be non-empty"
        )));
    }
    let mut encoded = String::with_capacity(value.len());
    for byte in value.as_bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            encoded.push(*byte as char);
        } else {
            use std::fmt::Write as _;
            let _ = write!(&mut encoded, "%{byte:02X}");
        }
    }
    Ok(encoded)
}

/// Percent-encodes a URL query parameter value per RFC 3986 unreserved characters.
pub(crate) fn percent_encode_query_component(value: &str) -> String {
    let mut encoded = String::with_capacity(value.len());
    for byte in value.as_bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            encoded.push(*byte as char);
        } else {
            use std::fmt::Write as _;
            let _ = write!(&mut encoded, "%{byte:02X}");
        }
    }
    encoded
}

/// Parses an HTTP error response body into canonical [`SynkroClientError::Api`].
pub fn parse_error_response(status: StatusCode, body_bytes: &[u8]) -> SynkroClientError {
    match serde_json::from_slice::<ErrorEnvelope>(body_bytes) {
        Ok(envelope) => SynkroClientError::Api {
            status: status.as_u16(),
            error: envelope.error,
        },
        Err(parse_err) => {
            warn!(
                status = status.as_u16(),
                error = %parse_err,
                "failed to parse canonical ErrorEnvelope from server error response"
            );
            SynkroClientError::UnexpectedStatus {
                status: status.as_u16(),
                body: String::from_utf8_lossy(body_bytes).into_owned(),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_canonical_error_envelope_into_typed_client_error() {
        let raw = br#"{
            "error": {
                "code": "TOKEN_EXPIRED",
                "category": "auth",
                "message": "Access token expired.",
                "details": {},
                "retryable": true,
                "retry_after_ms": null,
                "remediation": null,
                "request_id": "req_01",
                "timestamp": "2026-12-10T10:20:00.000Z"
            }
        }"#;

        let err = parse_error_response(StatusCode::UNAUTHORIZED, raw);
        assert!(err.is_token_expired());
        assert!(err.is_retryable());
        assert!(!err.is_client_revoked());
        assert_eq!(err.error_code(), Some("TOKEN_EXPIRED"));
    }

    #[test]
    fn recognizes_client_revoked_and_refresh_token_revoked_errors() {
        let revoked_raw = br#"{
            "error": {
                "code": "CLIENT_REVOKED",
                "category": "auth",
                "message": "Client revoked by owner.",
                "details": {},
                "retryable": false,
                "request_id": "req_02",
                "timestamp": "2026-12-10T10:20:00.000Z"
            }
        }"#;
        let revoked_err = parse_error_response(StatusCode::FORBIDDEN, revoked_raw);
        assert!(revoked_err.is_client_revoked());
        assert!(!revoked_err.is_retryable());

        let rt_raw = br#"{
            "error": {
                "code": "REFRESH_TOKEN_REVOKED",
                "category": "auth",
                "message": "Refresh token family revoked.",
                "details": {},
                "retryable": false,
                "request_id": "req_03",
                "timestamp": "2026-12-10T10:20:00.000Z"
            }
        }"#;
        let rt_err = parse_error_response(StatusCode::UNAUTHORIZED, rt_raw);
        assert!(rt_err.is_refresh_token_revoked());
    }

    #[test]
    fn standard_headers_attach_version_and_request_id() {
        let pin = "sha256:47DEQpj8HBSa-_TImW-5JCeuQeRkm5NMpJWZG3hSuFU";
        let client = SynkroHttpClient::new(DeviceEndpoint::new("pixel9.tailnet.ts.net", pin))
            .unwrap()
            .with_client_version("0.1.0");

        let headers = client.standard_headers(Some("jwt-secret-token")).unwrap();
        assert_eq!(headers.get("x-synkro-client-version").unwrap(), "0.1.0");
        assert_eq!(
            headers.get("x-synkro-protocol-version").unwrap(),
            SYNKRO_CONTRACT_VERSION
        );
        let req_id = headers.get("x-request-id").unwrap().to_str().unwrap();
        assert!(Uuid::parse_str(req_id).is_ok());

        let auth = headers.get(AUTHORIZATION).unwrap();
        assert!(auth.is_sensitive());
        assert_eq!(auth.to_str().unwrap(), "Bearer jwt-secret-token");
    }

    #[test]
    fn formats_multi_level_error_source_chain_without_consecutive_duplicates() {
        #[derive(Debug)]
        struct ChainErr {
            msg: &'static str,
            cause: Option<Box<ChainErr>>,
        }

        impl std::fmt::Display for ChainErr {
            fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str(self.msg)
            }
        }

        impl std::error::Error for ChainErr {
            fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
                self.cause
                    .as_deref()
                    .map(|e| e as &(dyn std::error::Error + 'static))
            }
        }

        let err = ChainErr {
            msg: "error sending request for url (https://100.88.12.34:8443/api/v1/health)",
            cause: Some(Box::new(ChainErr {
                msg: "client error (Connect)",
                cause: Some(Box::new(ChainErr {
                    msg: "client error (Connect)",
                    cause: Some(Box::new(ChainErr {
                        msg: "server SPKI pin mismatch (expected sha256:aaa, got sha256:bbb)",
                        cause: None,
                    })),
                })),
            })),
        };

        let transport_err = SynkroClientError::Transport(format_error_chain(&err));
        let rendered = transport_err.to_string();
        assert_eq!(
            rendered,
            "HTTP transport error: error sending request for url (https://100.88.12.34:8443/api/v1/health): client error (Connect): server SPKI pin mismatch (expected sha256:aaa, got sha256:bbb)"
        );
    }

    #[test]
    fn percent_encodes_notification_keys_and_rejects_empty_segments() {
        let encoded = percent_encode_path_segment(
            "notification_key",
            "0|org.thoughtcrime.securesms|42|null|10234",
        )
        .unwrap();
        assert_eq!(
            encoded,
            "0%7Corg.thoughtcrime.securesms%7C42%7Cnull%7C10234"
        );

        let pkg = percent_encode_path_segment("package_name", "org.thoughtcrime.securesms").unwrap();
        assert_eq!(pkg, "org.thoughtcrime.securesms");

        let slash = percent_encode_path_segment("notification_key", "a/b?c#d").unwrap();
        assert_eq!(slash, "a%2Fb%3Fc%23d");

        assert!(percent_encode_path_segment("notification_key", "").is_err());
    }

    #[tokio::test]
    #[allow(deprecated)]
    async fn m3_endpoints_roundtrip_over_pinned_tls13_loopback() {
        use std::sync::Arc;
        use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;
        use tokio_rustls::TlsAcceptor;
        use crate::contracts::{RadioType, SynkroPowerSaveConfig};
        use crate::net::tls::compute_spki_pin_from_cert_der;

        let _ = rustls::crypto::ring::default_provider().install_default();

        let certified = rcgen::generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
        let cert_der = CertificateDer::from(certified.cert.der().to_vec());
        let key_der = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
            certified.key_pair.serialize_der(),
        ));
        let spki_pin = compute_spki_pin_from_cert_der(cert_der.as_ref()).unwrap();

        let server_cfg = rustls::ServerConfig::builder_with_protocol_versions(&[&rustls::version::TLS13])
            .with_no_client_auth()
            .with_single_cert(vec![cert_der], key_der)
            .unwrap();
        let acceptor = TlsAcceptor::from(Arc::new(server_cfg));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();

        let fixtures_dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../../shared/fixtures/json/valid");
        let notif_list_body =
            std::fs::read_to_string(fixtures_dir.join("notification-list.json")).unwrap();
        let battery_status_body =
            std::fs::read_to_string(fixtures_dir.join("battery-status.json")).unwrap();
        let battery_config_body =
            std::fs::read_to_string(fixtures_dir.join("battery-config.json")).unwrap();
        let connectivity_body =
            std::fs::read_to_string(fixtures_dir.join("connectivity-status.json")).unwrap();
        let sample_png: Vec<u8> = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];

        let server_task = tokio::spawn(async move {
            for _ in 0..10 {
                let (tcp, _) = listener.accept().await.unwrap();
                let mut tls = acceptor.accept(tcp).await.unwrap();
                let mut buf = vec![0u8; 8192];
                let n = tls.read(&mut buf).await.unwrap();
                let req_str = String::from_utf8_lossy(&buf[..n]);
                let first_line = req_str.lines().next().unwrap_or("");
                let mut parts = first_line.split_whitespace();
                let method = parts.next().unwrap_or("");
                let path = parts.next().unwrap_or("");

                let (status_line, content_type, body_bytes): (&str, &str, Vec<u8>) =
                    match (method, path) {
                        ("GET", "/api/v1/notifications?include_ongoing=true") => (
                            "200 OK",
                            "application/json",
                            notif_list_body.as_bytes().to_vec(),
                        ),
                        (
                            "DELETE",
                            "/api/v1/notifications/0%7Corg.thoughtcrime.securesms%7C42%7Cnull%7C10234",
                        ) => ("204 No Content", "text/plain", Vec::new()),
                        ("DELETE", "/api/v1/notifications?confirm=true") => {
                            ("204 No Content", "text/plain", Vec::new())
                        }
                        (
                            "POST",
                            "/api/v1/notifications/0%7Corg.thoughtcrime.securesms%7C42%7Cnull%7C10234/actions/reply_0",
                        ) => {
                            assert!(req_str.contains("On my way"));
                            ("204 No Content", "text/plain", Vec::new())
                        }
                        ("GET", "/api/v1/notifications/icons/org.thoughtcrime.securesms") => {
                            ("200 OK", "image/png", sample_png.clone())
                        }
                        ("GET", "/api/v1/battery") => (
                            "200 OK",
                            "application/json",
                            battery_status_body.as_bytes().to_vec(),
                        ),
                        ("GET", "/api/v1/battery/config") | ("PUT", "/api/v1/battery/config") => (
                            "200 OK",
                            "application/json",
                            battery_config_body.as_bytes().to_vec(),
                        ),
                        ("GET", "/api/v1/connectivity") => (
                            "200 OK",
                            "application/json",
                            connectivity_body.as_bytes().to_vec(),
                        ),
                        ("POST", "/api/v1/connectivity/radio") => {
                            let err = r#"{
                                "error": {
                                    "code": "RADIO_SAFETY_BLOCKED",
                                    "category": "conflict",
                                    "message": "Cannot disable sole active radio without force=true.",
                                    "details": { "radio": "wifi" },
                                    "retryable": false,
                                    "request_id": "req_radio_01",
                                    "timestamp": "2026-12-10T10:20:00.000Z"
                                }
                            }"#;
                            ("409 Conflict", "application/json", err.as_bytes().to_vec())
                        }
                        other => panic!("unexpected M3 request: {other:?}"),
                    };

                let header = format!(
                    "HTTP/1.1 {status_line}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    body_bytes.len()
                );
                tls.write_all(header.as_bytes()).await.unwrap();
                if !body_bytes.is_empty() {
                    tls.write_all(&body_bytes).await.unwrap();
                }
                tls.shutdown().await.unwrap();
            }
        });

        let mut endpoint = DeviceEndpoint::new("127.0.0.1", spki_pin);
        endpoint.api_port = port;
        let client = SynkroHttpClient::new(endpoint).unwrap();

        let list = client.list_notifications("tok", true).await.unwrap();
        assert_eq!(list.items.len(), 1);
        let key = &list.items[0].key;

        client.dismiss_notification("tok", key).await.unwrap();
        client.dismiss_all_notifications("tok").await.unwrap();
        client
            .reply_notification("tok", key, "reply_0", "On my way")
            .await
            .unwrap();
        let icon = client
            .fetch_notification_icon("tok", "org.thoughtcrime.securesms")
            .await
            .unwrap();
        assert_eq!(&icon[..4], &[0x89, b'P', b'N', b'G']);

        let batt = client.get_battery("tok").await.unwrap();
        assert_eq!(batt.level_percent, 78);

        let cfg = client.get_battery_config("tok").await.unwrap();
        assert_eq!(cfg.low_threshold_percent, 20);
        let updated = client
            .update_battery_config(
                "tok",
                &BatteryConfig {
                    low_threshold_percent: 25,
                    critical_threshold_percent: 10,
                    high_temp_celsius: 43.0,
                    local_notification_enabled: true,
                    synkro_power_save: SynkroPowerSaveConfig {
                        enabled: true,
                        cap_stream_fps: 15,
                        cap_stream_max_dimension: 720,
                        pause_periodic_location: true,
                    },
                },
            )
            .await
            .unwrap();
        assert_eq!(updated.low_threshold_percent, 20);

        let conn = client.get_connectivity("tok").await.unwrap();
        assert!(conn.online);

        let radio_err = client
            .toggle_radio(
                "tok",
                &RadioToggleRequest {
                    radio: RadioType::Wifi,
                    enabled: false,
                    force: false,
                },
            )
            .await
            .unwrap_err();
        assert_eq!(radio_err.error_code(), Some("RADIO_SAFETY_BLOCKED"));
        assert_eq!(radio_err.http_status(), Some(409));

        server_task.await.unwrap();
    }
}
