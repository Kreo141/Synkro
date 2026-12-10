//! Networking subsystem: SPKI-pinned TLS 1.3 HTTP client & WSS event client (Tasks C-02 & C-04).
//!
//! - [`tls`]: Custom `rustls::client::danger::ServerCertVerifier` enforcing TLS 1.3 + SHA-256 SPKI pin
//! - [`http`]: `SynkroHttpClient` (`reqwest` + pinned `rustls`) with canonical `ErrorEnvelope` parsing
//! - [`ws`]: Persistent `tokio-tungstenite` WSS client with heartbeat, backoff & `resume_from_seq`

pub mod http;
pub mod tls;
pub mod ws;

use crate::contracts::{SYNKRO_DEFAULT_API_PORT, SYNKRO_DEFAULT_STREAM_PORT};

/// Connection target specification for a paired Android device.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct DeviceEndpoint {
    pub host: String,
    pub api_port: u16,
    pub stream_port: u16,
    /// Canonical `sha256:<base64url>` SPKI certificate pin.
    pub spki_sha256_pin: String,
}

impl DeviceEndpoint {
    #[must_use]
    pub fn new(host: impl Into<String>, spki_sha256_pin: impl Into<String>) -> Self {
        Self {
            host: host.into(),
            api_port: SYNKRO_DEFAULT_API_PORT,
            stream_port: SYNKRO_DEFAULT_STREAM_PORT,
            spki_sha256_pin: spki_sha256_pin.into(),
        }
    }

    #[must_use]
    pub fn api_base_url(&self) -> String {
        format!("https://{}:{}/api/v1", self.host, self.api_port)
    }

    #[must_use]
    pub fn ws_events_url(&self) -> String {
        format!("wss://{}:{}/ws/v1/events", self.host, self.api_port)
    }
}
