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
    AuthChallengeRequest, CapabilitiesSnapshot, ChallengeResponse, CreateStreamSessionRequest,
    DeviceStatus, ErrorBody, ErrorEnvelope, HealthResponse, PairRequest, PairResponse,
    PatchStreamSessionRequest, StreamSessionResponse, TokenRefreshRequest, TokenRefreshResponse,
    VerifyChallengeRequest, SYNKRO_CLIENT_VERSION_HEADER, SYNKRO_CONTRACT_VERSION,
    SYNKRO_CONTRACT_VERSION_HEADER, SYNKRO_PROTOCOL_VERSION_HEADER, SYNKRO_REQUEST_ID_HEADER,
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
}
